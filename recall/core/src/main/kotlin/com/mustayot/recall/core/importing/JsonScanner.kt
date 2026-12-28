package com.mustayot.recall.core.importing

/**
 * 流式 JSON 守卫（R03）。
 *
 * 存在的理由：`ImportsValidator` 原来先把整份 JSON 读成 `String` 再比大小，这在"粘贴 3 GB 文本"
 * 的场景下等于没有限额。这里改成**分块读取 + 累计计数**，并在读取过程中直接拒绝异常输入：
 *
 *  - 累计字节：超过 [ImportLimits.MAX_DOCUMENT_BYTES] → [EntryTooLarge]（`DOCUMENT`）；
 *  - 单个字符串 token：超过 [ImportLimits.MAX_TEXT_BYTES] → [EntryTooLarge]（`FIELD`）；
 *  - 嵌套深度：超过 [ImportLimits.MAX_JSON_DEPTH] → [EntryTooLarge]（`STRUCTURE`）；
 *  - 同一对象内的重复键：交给调用方报 `DUPLICATE_JSON_KEY`（`kotlinx.serialization` 会静默取最后一个值）；
 *  - 顶层 `entries` 数组的元素个数：交给调用方判 `TOO_MANY_ENTRIES`。
 *
 * 它不是一个完整 JSON 解析器：只做最少的记账（字符串/token 边界、括号配对、当前对象键集合），
 * 语法错误留给第二遍的流式解码器报告。这样两遍各管一件事，谁也不替谁兜底。
 */
object JsonScanner {

    /** 扫描结果。 */
    data class Report(
        /** 读出的总字节数（真实计数）。 */
        val bytes: Long,
        /** 观察到的最长字符串 token 字节数。 */
        val maxTokenBytes: Int,
        /** 观察到的最大嵌套深度（`{` 与 `[` 合计）。 */
        val maxDepth: Int,
        /** 顶层 `entries` 数组的元素个数。 */
        val entryCount: Int,
        /** 同一对象内重复出现的键名。 */
        val duplicateKeys: List<String>,
        /** 根对象是否出现了 `format` / `schemaVersion` / `deck` / `entries` 之外的顶层键。 */
        val unknownRootKeys: List<String>,
    )

    private val KNOWN_ROOT_KEYS = setOf("format", "schemaVersion", "deck", "entries")

    /**
     * 扫描 [input]（应当是一个 [LimitedInputStream]），读完全部内容后返回统计。
     *
     * @throws EntryTooLarge 任何限额被突破时立刻抛出（不会读完全部内容）。
     */
    fun scan(
        input: LimitedInputStream,
        maxFieldBytes: Int = ImportLimits.MAX_TEXT_BYTES,
        maxDepth: Int = ImportLimits.MAX_JSON_DEPTH,
        maxKeyBytes: Int = ImportLimits.MAX_KEY_BYTES_FOR_DEDUP,
    ): Report {
        val path = input.path
        val buffer = ByteArray(ImportLimits.READ_CHUNK_BYTES)
        var inString = false
        var escaped = false
        var tokenBytes = 0
        var tokenTruncated = false
        val token = StringBuilder()
        var objectDepth = 0
        var arrayDepth = 0
        var depthSeen = 0
        var entryCount = 0
        var maxToken = 0
        val keySets = ArrayList<MutableSet<String>>()
        val duplicates = LinkedHashSet<String>()
        val rootKeys = LinkedHashSet<String>()
        var pendingKey: String? = null

        while (true) {
            val n = input.read(buffer, 0, buffer.size)
            if (n <= 0) break
            for (k in 0 until n) {
                val c = buffer[k].toInt() and 0xFF
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (c == 0x5C) { // '\\'
                        escaped = true
                    } else if (c == 0x22) { // '"'
                        inString = false
                        if (tokenBytes > maxToken) maxToken = tokenBytes
                        pendingKey = if (tokenTruncated) null else token.toString()
                        continue
                    }
                    tokenBytes++
                    if (tokenBytes > maxFieldBytes) {
                        throw EntryTooLarge(
                            path = path,
                            scope = LimitScope.FIELD,
                            limit = maxFieldBytes.toLong(),
                            bytesRead = tokenBytes.toLong(),
                            detail = "单个字符串字段超限",
                        )
                    }
                    if (!tokenTruncated) {
                        if (tokenBytes <= maxKeyBytes) {
                            token.append(c.toChar())
                        } else {
                            tokenTruncated = true
                            token.setLength(0)
                        }
                    }
                    continue
                }

                when (c) {
                    0x22 -> { // '"' 开始字符串
                        inString = true
                        escaped = false
                        tokenBytes = 0
                        tokenTruncated = false
                        token.setLength(0)
                    }

                    0x7B -> { // '{'
                        if (objectDepth == 1 && arrayDepth == 1) entryCount++
                        objectDepth++
                        keySets.add(LinkedHashSet())
                        val depth = objectDepth + arrayDepth
                        if (depth > depthSeen) depthSeen = depth
                        if (depth > maxDepth) {
                            throw EntryTooLarge(
                                path = path,
                                scope = LimitScope.STRUCTURE,
                                limit = maxDepth.toLong(),
                                bytesRead = depth.toLong(),
                                detail = "JSON 嵌套过深",
                            )
                        }
                    }

                    0x7D -> { // '}'
                        if (objectDepth > 0) {
                            objectDepth--
                            keySets.removeAt(keySets.size - 1)
                        }
                    }

                    0x5B -> { // '['
                        arrayDepth++
                        val depth = objectDepth + arrayDepth
                        if (depth > depthSeen) depthSeen = depth
                        if (depth > maxDepth) {
                            throw EntryTooLarge(
                                path = path,
                                scope = LimitScope.STRUCTURE,
                                limit = maxDepth.toLong(),
                                bytesRead = depth.toLong(),
                                detail = "JSON 嵌套过深",
                            )
                        }
                    }

                    0x5D -> if (arrayDepth > 0) arrayDepth--

                    0x20, 0x09, 0x0A, 0x0D -> Unit // 空白不影响 pendingKey 判定

                    else -> {
                        // 非空白字符：判定刚结束的字符串 token 到底是「键」还是「值」
                        val key = pendingKey
                        if (key != null) {
                            pendingKey = null
                            if (c == 0x3A && objectDepth > 0) { // ':'
                                val bucket = keySets[objectDepth - 1]
                                if (!bucket.add(key)) duplicates += key
                                if (objectDepth == 1) rootKeys += key
                            }
                        }
                    }
                }
            }
        }

        return Report(
            bytes = input.bytesRead,
            maxTokenBytes = maxToken,
            maxDepth = depthSeen,
            entryCount = entryCount,
            duplicateKeys = duplicates.toList(),
            unknownRootKeys = rootKeys.filterNot { it in KNOWN_ROOT_KEYS },
        )
    }
}
