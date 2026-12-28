package com.mustayot.recall.core.flashdeck

/**
 * 真实音频格式嗅探（R03 / R1-A §3）。
 *
 * 为什么不能靠扩展名：`.mp3` 里塞一个 `<!DOCTYPE html>` 的错误页是最常见的"下载失败但保存成功"事故；
 * 导入侧必须看**字节魔数**。这里只看开头若干字节，不读取整个文件。
 *
 * 判定顺序：先排除 HTML/XML 错误页，再匹配容器魔数。
 */
object MediaFormat {

    /** 支持的音频容器/编码（扩展名与 mime 用于落库与 Content-Type）。 */
    enum class AudioKind(val extension: String, val mime: String) {
        OGG("ogg", "audio/ogg"),
        MP3("mp3", "audio/mpeg"),
        WAV("wav", "audio/wav"),
        M4A("m4a", "audio/mp4"),
    }

    sealed interface Sniff {
        /** 合法音频，并给出实际容器（**以字节为准，扩展名只作一致性校验**）。 */
        data class Audio(val kind: AudioKind) : Sniff

        /** HTML / XML 错误页冒充音频（`<!DOCTYPE`、`<html`、`<?xml`、`<head`）。 */
        data class HtmlPage(val prefix: String) : Sniff

        /** 既不是已知音频魔数，也不是 HTML：一律判非法媒体。 */
        data class Unknown(val prefix: String) : Sniff
    }

    /** 建议嗅探的头部长度；OggS/ID3/RIFF 都只需前 16 字节。 */
    const val HEAD_BYTES: Int = 32

    fun sniff(head: ByteArray, length: Int = head.size): Sniff {
        val n = minOf(length, head.size)
        if (n <= 0) return Sniff.Unknown("")
        var start = 0
        // 跳过 UTF-8 BOM
        if (n >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() && head[2] == 0xBF.toByte()) start = 3
        // 跳过前导空白（错误页常以空行开头）
        while (start < n && (head[start] == 0x20.toByte() || head[start] == 0x09.toByte() ||
                head[start] == 0x0A.toByte() || head[start] == 0x0D.toByte())
        ) {
            start++
        }
        val prefix = String(head, 0, minOf(n, 16), Charsets.ISO_8859_1)
        val text = String(head, start, n - start, Charsets.ISO_8859_1).uppercase()

        if (text.startsWith("<!DOCTYPE") || text.startsWith("<HTML") || text.startsWith("<?XML") ||
            text.startsWith("<HEAD") || text.startsWith("<BODY")
        ) {
            return Sniff.HtmlPage(prefix)
        }

        if (n >= 4 && head[0] == 'O'.code.toByte() && head[1] == 'g'.code.toByte() &&
            head[2] == 'g'.code.toByte() && head[3] == 'S'.code.toByte()
        ) {
            return Sniff.Audio(AudioKind.OGG)
        }
        if (n >= 3 && head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) {
            return Sniff.Audio(AudioKind.MP3)
        }
        // MPEG 帧同步：0xFF 后跟 0xE0 掩码（覆盖 0xFFFB / 0xFFF3 / 0xFFE3 等）
        if (n >= 2 && (head[0].toInt() and 0xFF) == 0xFF && (head[1].toInt() and 0xE0) == 0xE0) {
            return Sniff.Audio(AudioKind.MP3)
        }
        if (n >= 12 && head[0] == 'R'.code.toByte() && head[1] == 'I'.code.toByte() &&
            head[2] == 'F'.code.toByte() && head[3] == 'F'.code.toByte() &&
            head[8] == 'W'.code.toByte() && head[9] == 'A'.code.toByte() &&
            head[10] == 'V'.code.toByte() && head[11] == 'E'.code.toByte()
        ) {
            return Sniff.Audio(AudioKind.WAV)
        }
        if (n >= 8 && head[4] == 'f'.code.toByte() && head[5] == 't'.code.toByte() &&
            head[6] == 'y'.code.toByte() && head[7] == 'p'.code.toByte()
        ) {
            return Sniff.Audio(AudioKind.M4A)
        }
        return Sniff.Unknown(prefix)
    }
}
