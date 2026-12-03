package com.mustayot.recall.pronunciation.media

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.File

/** 一次实测解码的结果。字段来自解码器回读，不是文件名推断。 */
data class AudioDecodeInfo(
    val durationMs: Long?,
    val sampleRateHz: Int?,
    val channels: Int?,
)

class UndecodableAudioException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 「能不能真的解码」的探针。
 *
 * JVM/Robolectric 里没有可用的媒体解码栈，所以这里做成接口：
 *  - 生产： [AndroidMediaDecoderProbe]（`MediaMetadataRetriever` 真的打开文件并读时长）；
 *  - 测试/无解码环境： [UnavailableAudioDecoder] 明确表示「本次没有解码能力」，
 *    绝不允许它假装成功 —— 上层据此只写 `formatVerified`（魔数/结构）而不写 `durationMs`。
 */
interface AudioDecoder {
    /**
     * 打不开或读不到时长就抛 [UndecodableAudioException]。
     */
    fun probe(file: File): AudioDecodeInfo

    /** 本次运行环境是否具备真实解码能力（false 时 durationMs 一律 null）。 */
    val canDecode: Boolean
}

/**
 * Android 侧真实解码校验：`setDataSource` 成功 + `METADATA_KEY_DURATION` 可读，才算「能解码」。
 *
 * 声道数没有对应的 `METADATA_KEY_*` 常量，所以走 `MediaExtractor` 读音频轨的
 * `MediaFormat.KEY_CHANNEL_COUNT`；读不到就留 null（**不编数**）。
 */
class AndroidMediaDecoderProbe : AudioDecoder {

    override val canDecode: Boolean = true

    override fun probe(file: File): AudioDecodeInfo {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
        } catch (e: Exception) {
            retriever.release()
            throw UndecodableAudioException("系统无法打开该音频：${e.message}", e)
        }
        try {
            val durationRaw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?: run {
                    throw UndecodableAudioException("读不到时长元数据，无法确认可解码")
                }
            val duration = durationRaw.toLongOrNull()
                ?: throw UndecodableAudioException("时长元数据非法：$durationRaw")
            if (duration <= 0L) throw UndecodableAudioException("时长 $duration ms 非法")
            val sampleRate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)
                ?.toIntOrNull()
            return AudioDecodeInfo(
                durationMs = duration,
                sampleRateHz = sampleRate,
                channels = audioChannelCount(file),
            )
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** 从音频轨的 MediaFormat 取声道数；取不到返回 null（不猜）。 */
    private fun audioChannelCount(file: File): Int? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            var found: Int? = null
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    found = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    } else {
                        null
                    }
                    break
                }
            }
            found
        } catch (e: Exception) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }
}

/** 没有解码能力的环境（JVM 单测、Robolectric 阴影解码器）。如实返回「不能解码」，不许假装。 */
object UnavailableAudioDecoder : AudioDecoder {
    override val canDecode: Boolean = false

    override fun probe(file: File): AudioDecodeInfo =
        throw UndecodableAudioException("当前运行环境没有媒体解码能力（JVM 单元测试），无法实测可解码性")
}
