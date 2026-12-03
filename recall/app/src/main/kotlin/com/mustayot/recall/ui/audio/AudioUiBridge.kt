package com.mustayot.recall.ui.audio

import com.mustayot.recall.AppContainer
import com.mustayot.recall.pronunciation.cache.AudioCacheRepository

/**
 * UI 侧访问发音实现（发音单元）的桥（R1-A / R08）。
 *
 * Lead 已经把 `AudioCacheRepository` 装配进 `AppContainer`（`container.audioCache`，
 * `rebuildAfterRestore()` 里会一并重建），所以这里只是转一层，方便页面/ViewModel 统一取用
 * （也避免以后换实现时改一堆调用点）。
 */
object AudioUiBridge {

    fun cacheFor(container: AppContainer): AudioCacheRepository = container.audioCache

    /** 字节数 → 中文可读文案（用于「可释放空间 / 已缓存字节数」）。 */
    fun formatBytes(bytes: Long): String = when {
        bytes <= 0L -> "0 B"
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024.0)
        else -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    }
}
