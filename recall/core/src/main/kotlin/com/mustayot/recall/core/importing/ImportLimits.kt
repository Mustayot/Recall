package com.mustayot.recall.core.importing

/**
 * 导入资源限额（R1 整改 **R03**）。**所有数字只在这里定义一次**：
 * [ImportProtocol]、[com.mustayot.recall.core.flashdeck.FlashdeckLimits] 都直接引用本对象，
 * 禁止在别处另起一套阈值（两套阈值必然漂移，最终等于没有限额）。
 *
 * 为什么这些数字必须存在，以及为什么必须在**读取过程中**生效：
 *  - 导入的输入来自用户选中的任意文件，可能是有意构造的 ZIP bomb、10 GB JSON、单字段 500 MB 的字符串。
 *    一旦"先读进内存再比大小"，进程在比较之前就已经 OOM，限额等于不存在。
 *  - 因此读取一律经过 [LimitedInputStream]：每次最多向底层流要 [READ_CHUNK_BYTES] 字节，
 *    累计超过上限立刻抛 [EntryTooLarge]，**绝不会**把整个文件读成 `ByteArray`/`String` 再判断。
 *  - JSON 也不先整串读入：先用 [JsonScanner] 分块扫描（累计字节 / 单字段 token / 嵌套深度 / 条目数），
 *    再用 `kotlinx.serialization` 的流式 `decodeFromStream` 解析。
 *
 * 取值理由逐条见下方注释；改动这些数字必须同步 `docs/import_v1.schema.json` 与 README。
 */
object ImportLimits {

    // ────────────────────────── JSON 文档 ──────────────────────────

    /**
     * 单个导入文档（`deck.json` 或粘贴文本）的最大字节数：**64 MiB**。
     *
     * 理由：10,000 条词义在正常书写下约 2–6 MiB（中文按 3 字节/字估算），64 MiB 留出 10 倍余量；
     * 超过这个量级只可能是异常或恶意输入，没有"合法但更大"的场景。
     */
    const val MAX_DOCUMENT_BYTES: Long = 64L * 1024 * 1024

    /**
     * 单个文本字段的最大 UTF-8 字节数：**16 KiB**。
     *
     * 理由：16 KiB ≈ 5,400 个汉字，远超任何释义 / 例句 / 近义辨析 / 提示语的实际长度。
     * 把单字段封顶的价值在于：一条词义的驻留内存有确定上界，恶意文件无法用「一个字段」吃掉整个堆。
     */
    const val MAX_TEXT_BYTES: Int = 16 * 1024

    /** 单次导入最多词义数：**10,000**。与 `docs/import_v1.schema.json` 的 `maxItems` 一致。 */
    const val MAX_SENSES: Int = 10_000

    /**
     * 单个词义最多读音数：**4**。
     *
     * 理由：异音同形词（read /riːd/ 与 /rɛd/）、原形与过去式、强读与弱读，4 个足够覆盖真实场景；
     * 同时挡住「一条词义挂十万个读音」这种放大攻击。
     */
    const val MAX_PRONUNCIATIONS_PER_ENTRY: Int = 4

    /** 单个列表字段（collocations / tags / synonyms …）最多项数：**50**。 */
    const val MAX_LIST_ITEMS: Int = 50

    /** 词库名称最大字节数：**256**。UI 一行放得下，也避免名称做键时溢出。 */
    const val MAX_DECK_NAME_BYTES: Int = 256

    /**
     * JSON 嵌套深度上限：**8**。
     *
     * 理由：本协议最深是 `entries[].pronunciations[].sources[]`，共 4 层；留一倍余量。
     * 深度上限是「递归解析 / 递归扫描把栈打穿」的兜底。
     */
    const val MAX_JSON_DEPTH: Int = 8

    /** 重复键判定时保留的键名长度上限（只影响去重比较，不影响校验结论）。 */
    const val MAX_KEY_BYTES_FOR_DEDUP: Int = 512

    // ────────────────────────── 读取方式 ──────────────────────────

    /**
     * 每次向底层流最多索取的字节数：**32 KiB**。
     *
     * 理由：单次读取必须远小于任何上限，才能保证「峰值内存是常量级，而不是文件多大就吃多大」。
     * 测试可以用自造 InputStream 记录「最大单次读取长度」来断言这一点（R03 验收要求）。
     */
    const val READ_CHUNK_BYTES: Int = 32 * 1024

    // ────────────────────────── .flashdeck 包 ──────────────────────────

    /** 整个包（压缩态）的最大字节数：**512 MiB**。超过即拒绝，不需要先解压。 */
    const val MAX_PACKAGE_BYTES: Long = 512L * 1024 * 1024

    /** 解压后累计字节上限：**512 MiB**，ZIP bomb 的主要防线（声明大小不可信，按实际计数）。 */
    const val MAX_TOTAL_EXTRACTED_BYTES: Long = 512L * 1024 * 1024

    /**
     * 单个包内条目（音频）的最大字节数：**8 MiB**。
     *
     * 理由（R1-A §3）：真人单词录音通常在 20–100 KiB；8 MiB 足够 3 分钟 128 kbps MP3，
     * 再多就不是"单词发音"了。
     */
    const val MAX_ENTRY_BYTES: Long = 8L * 1024 * 1024

    /** 包内条目总数上限：**10,064**（10,000 音频 + manifest + deck + 余量）。 */
    const val MAX_PACKAGE_ENTRIES: Int = 10_064

    /**
     * 单个条目名（UTF-8）最大字节数：**255**。
     *
     * 理由：常见文件系统上限；同时挡住「超长文件名」把中央目录撑爆的攻击。
     */
    const val MAX_ENTRY_NAME_BYTES: Int = 255

    /** `manifest.json` 最大字节数：**4 MiB**（10,000 条 × 约 130 字节 ≈ 1.3 MiB）。 */
    const val MAX_MANIFEST_BYTES: Long = 4L * 1024 * 1024

    /**
     * 中央目录（含 EOCD）最大字节数：**4 MiB**。
     *
     * 理由：流式校验只保留「包尾这么多字节」用于解析中央目录；超过即拒绝，
     * 否则恶意包可以用巨大中央目录撑爆内存。10,000 条目 × 约 130 字节约 1.3 MiB，4 MiB 有余量。
     */
    const val MAX_CENTRAL_DIRECTORY_BYTES: Int = 4 * 1024 * 1024
}
