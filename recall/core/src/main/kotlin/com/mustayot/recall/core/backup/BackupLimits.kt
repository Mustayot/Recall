package com.mustayot.recall.core.backup

/**
 * 备份包与解包资源上限（R02）。
 *
 * 所有上限都必须**在读取过程中**生效（边读边计数边拒绝），不允许「先整体读进内存再比较大小」：
 * 后面这种做法在 100 MB 的恶意条目上已经先把堆吃光了，检查再严格也没用。
 *
 * 数值取舍：
 *  - 单条音频 8 MiB：与 R1-A 的「单个音频下载上限」保持一致，任何合法发音都远小于它；
 *  - `data.json` **256 MiB**：契约建议的 64 MiB 在本产品规模下会把 App 自己刚导出的合法备份
 *    判成坏的——实测 10 万条 `review_events` + 1.5 万张卡片 + 5 千词义，
 *    `encodeDefaults = true` 序列化后约 70 MB（见 `evidence/r1/backup/diag-large.txt`）。
 *    这里按实测把上限放大到 256 MiB（约容纳 35 万条事件），同时保留条目数、总解压量、
 *    解压比这三道真正防 zip bomb 的闸；导出端与校验端**共用**这一个常量（`limitForEntry`），
 *    所以「自己导出的备份一定过得了自己的校验」是构造性保证；
 *  - 条目数 20000：音频是内容寻址的（一个 sha256 一个文件），20000 条足够覆盖当前产品规模；
 *  - 总解压 2 GiB：即使全部条目都顶格也不会把用户的磁盘写满（写入前还会再做可用空间检查）。
 */
object BackupLimits {
    /** 单个音频条目上限（字节）。 */
    const val MAX_MEDIA_ENTRY_BYTES: Long = 8L * 1024 * 1024

    /** `data.json` 条目上限（字节）。导出与校验共用，见类注释里的实测依据。 */
    const val MAX_DATA_ENTRY_BYTES: Long = 256L * 1024 * 1024

    /** `manifest.json` 条目上限（字节）。 */
    const val MAX_MANIFEST_ENTRY_BYTES: Long = 4L * 1024 * 1024

    /** 任意条目的兜底上限（未知根在更早的路径检查里就会被拒，这里是第二道闸）。 */
    const val MAX_ENTRY_BYTES: Long = MAX_DATA_ENTRY_BYTES

    /** 条目数上限。 */
    const val MAX_ENTRIES: Int = 20_000

    /** 所有条目解压后总字节上限。 */
    const val MAX_TOTAL_UNCOMPRESSED_BYTES: Long = 2L * 1024 * 1024 * 1024

    /** 归档文件（压缩态）自身上限。压缩包本身比解压内容还大必然是异常。 */
    const val MAX_ARCHIVE_BYTES: Long = 2L * 1024 * 1024 * 1024

    /**
     * 解压比上限。1 MiB 以上的条目才检查（小条目压缩比波动大，且总量已由条数与总字节上限兜住）。
     * 我们的导出用默认 Deflater，JSON 实测压缩比 8~15 倍，音频已压缩基本是 1 倍。
     */
    const val MAX_COMPRESSION_RATIO: Int = 200

    /** 触发解压比检查的最小条目字节数。 */
    const val COMPRESSION_RATIO_CHECK_MIN_BYTES: Long = 1L * 1024 * 1024

    /** 归档内路径最大长度。 */
    const val MAX_PATH_LENGTH: Int = 255

    /** 分页批量（导出与指纹计算共用）。 */
    const val PAGE_ROWS: Int = 500

    /** 允许的媒体扩展名。 */
    val MEDIA_EXTENSIONS: Set<String> = setOf("mp3", "ogg", "wav", "m4a")

    /** 单条目上限：按归档内路径选出适用的一条。 */
    fun limitForEntry(archivePath: String): Long = when {
        archivePath == BackupPaths.MANIFEST -> MAX_MANIFEST_ENTRY_BYTES
        archivePath == BackupPaths.DATA -> MAX_DATA_ENTRY_BYTES
        else -> MAX_MEDIA_ENTRY_BYTES
    }

    /** 人类可读的说明，用于错误信息与文档。 */
    fun describe(): String =
        "单音频 ≤ ${MAX_MEDIA_ENTRY_BYTES / 1024 / 1024} MiB，" +
            "data.json ≤ ${MAX_DATA_ENTRY_BYTES / 1024 / 1024} MiB，" +
            "条目数 ≤ $MAX_ENTRIES，" +
            "解压总量 ≤ ${MAX_TOTAL_UNCOMPRESSED_BYTES / 1024 / 1024 / 1024} GiB，" +
            "解压比 ≤ $MAX_COMPRESSION_RATIO"
}
