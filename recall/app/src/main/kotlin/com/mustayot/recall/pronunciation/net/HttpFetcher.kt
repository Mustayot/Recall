package com.mustayot.recall.pronunciation.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.net.URI
import kotlin.random.Random

/**
 * 下载/查询策略配置。默认值按 R1-A 第 3 节的口径定：connect 15s / read 30s / 单文件 8 MiB / 最多 3 次重试。
 */
data class HttpFetcherConfig(
    val connectTimeoutMs: Int = 15_000,
    val readTimeoutMs: Int = 30_000,
    val maxBytes: Long = MAX_AUDIO_BYTES,
    /** 最多跟随 3 跳重定向（每一跳都必须仍是 https + 白名单主机）。 */
    val maxRedirects: Int = 3,
    /** 总尝试次数（含第一次）。 */
    val maxAttempts: Int = 3,
    val baseBackoffMs: Long = 500,
    /** 同主机两次请求的最小间隔。 */
    val minHostIntervalMs: Long = 200,
    /** 服务端 Retry-After 超过这个值就直接失败，不陪着无限等。 */
    val maxRetryAfterMs: Long = 60_000,
    val userAgent: String = DEFAULT_USER_AGENT,
) {
    companion object {
        /** 单个音频 8 MiB 上限（R1-A 第 3 节）。 */
        const val MAX_AUDIO_BYTES: Long = 8L * 1024L * 1024L

        /**
         * Wikimedia 的 User-Agent 政策要求写明「应用 + 联系方式」。
         * 这里给出项目名、版本与可追踪的联系地址；改这里就等于改全应用的身份。
         */
        const val DEFAULT_USER_AGENT: String =
            "RecallAndroid/1.0.0 (Android vocabulary trainer; " +
                "+https://github.com/mustayot/recall; contact: mustayot@users.noreply.github.com)"
    }
}

/**
 * 带完整网络策略的抓取器（R1-A 第 3 节）。
 *
 * 策略清单（每条都有对应单测）：
 *  1. **只许 https**：http / ftp / file 一律 [HttpPolicyViolationException]，连 TCP 都不开；
 *  2. **主机白名单**：只有 [allowedHosts] 里的主机能连，避免「任意 URL 请求」；
 *  3. **手动重定向**：最多 [HttpFetcherConfig.maxRedirects] 跳，每跳都要重新过 1、2 两道检查；
 *     跳到 http 或未知主机立刻拒绝（不是「跟随后再校验」）；
 *  4. **8 MiB 硬上限**：先用 Content-Length 预判，再在流式读取时逐块累计，超限立即抛且不落盘；
 *  5. **429/503 遵守 Retry-After**，其它 5xx / 超时 / IO 失败走指数退避 + 抖动；
 *  6. **同 URL in-flight 合并**：并发的相同查询只发一次请求，其余等结果（词库批量下载很重要）；
 *  7. **同主机串行 + 最小间隔 200ms**：对 Wikimedia 友好，也避免把我们自己限流打死；
 *  8. **User-Agent 带应用名与联系方式**。
 *
 * 这里只做「传输」，「这个字节流到底是不是音频」由
 * [com.mustayot.recall.pronunciation.media.AudioFormatInspector] 判，两者职责不混。
 */
class HttpFetcher(
    private val engine: HttpEngine,
    private val allowedHosts: Set<String>,
    private val config: HttpFetcherConfig = HttpFetcherConfig(),
    /** 单调时钟（毫秒）。测试注入假时钟即可断言限流间隔。 */
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** 等待实现。测试注入记录器即可断言「遵守了 Retry-After / 退避」。 */
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
    private val random: Random = Random.Default,
) {

    data class FetchedBytes(
        val finalUrl: String,
        val bytes: ByteArray,
        val contentType: String?,
        val attempts: Int,
        /** 本次一共睡了多少毫秒（退避 + Retry-After + 限流）。 */
        val waitedMs: Long,
        val redirects: List<String>,
        /** true 表示这次没有真的发请求，而是合并到了同一 URL 的 in-flight 请求上。 */
        val deduped: Boolean = false,
    )

    data class DownloadedFile(
        val finalUrl: String,
        val file: File,
        val bytes: Long,
        val contentType: String?,
        val attempts: Int,
        val waitedMs: Long,
        val redirects: List<String>,
    )

    private class AttemptContext(
        val finalUrl: String,
        val status: Int,
        val contentType: String?,
        val redirects: List<String>,
    )

    private class Executed<T>(
        val finalUrl: String,
        val contentType: String?,
        val value: T,
        val attempts: Int,
        val waitedMs: Long,
        val redirects: List<String>,
    )

    // ── 同主机串行 + 最小间隔 ──
    private val hostLock = Mutex()
    private val hostMutexes = mutableMapOf<String, Mutex>()
    private val hostLastStart = mutableMapOf<String, Long>()

    // ── 同 URL 请求合并 ──
    private val inflightLock = Mutex()
    private val inflightBytes = mutableMapOf<String, CompletableDeferred<FetchedBytes>>()

    /** 取小 JSON（来源发现用）。并发同 URL 只发一次请求。 */
    suspend fun fetchBytes(url: String, maxBytes: Long = config.maxBytes): FetchedBytes {
        validateUrl(url)
        val key = "$url|$maxBytes"
        val existing = inflightLock.withLock { inflightBytes[key] }
        if (existing != null) {
            return existing.await().copy(attempts = 0, deduped = true)
        }
        val mine = CompletableDeferred<FetchedBytes>()
        inflightLock.withLock { inflightBytes[key] = mine }
        try {
            val result = executeWithRetry(url, maxBytes) { stream, _ -> readCapped(stream, maxBytes) }
            val fetched = FetchedBytes(
                finalUrl = result.finalUrl,
                bytes = result.value,
                contentType = result.contentType,
                attempts = result.attempts,
                waitedMs = result.waitedMs,
                redirects = result.redirects,
            )
            mine.complete(fetched)
            return fetched
        } catch (e: Throwable) {
            mine.completeExceptionally(e)
            throw e
        } finally {
            inflightLock.withLock { inflightBytes.remove(key) }
        }
    }

    /** 下载到指定文件（调用方给的是 media-tmp 里的临时文件）。超限/失败时文件可能残留，由调用方删。 */
    suspend fun downloadTo(
        url: String,
        target: File,
        maxBytes: Long = config.maxBytes,
    ): DownloadedFile {
        validateUrl(url)
        val result = executeWithRetry(url, maxBytes) { stream, _ ->
            target.parentFile?.mkdirs()
            target.outputStream().use { out -> copyCapped(stream, maxBytes, out) }
        }
        return DownloadedFile(
            finalUrl = result.finalUrl,
            file = target,
            bytes = result.value,
            contentType = result.contentType,
            attempts = result.attempts,
            waitedMs = result.waitedMs,
            redirects = result.redirects,
        )
    }

    // ── 内部实现 ──

    /**
     * 统一的重试外壳。只有「可重试错误」（429、5xx、超时、IO）才会重试；
     * 策略违规、超限、404 之类一律立即冒泡 —— 不能让「音频太大」被重试三次。
     */
    private suspend fun <T> executeWithRetry(
        url: String,
        maxBytes: Long,
        read: (InputStream, AttemptContext) -> T,
    ): Executed<T> {
        var attempt = 1
        var waited = 0L
        while (true) {
            try {
                var produced: Any? = null
                val ctx = withRedirects(url, maxBytes) { stream, context ->
                    produced = read(stream, context)
                }
                @Suppress("UNCHECKED_CAST")
                return Executed(
                    finalUrl = ctx.finalUrl,
                    contentType = ctx.contentType,
                    value = produced as T,
                    attempts = attempt,
                    waitedMs = waited,
                    redirects = ctx.redirects,
                )
            } catch (e: AudioTooLargeException) {
                throw e
            } catch (e: HttpPolicyViolationException) {
                throw e
            } catch (e: HttpStatusException) {
                if (!retryableStatus(e.statusCode) || attempt >= config.maxAttempts) throw e
                val wait = e.retryAfterMillis ?: backoffFor(attempt)
                if (wait > config.maxRetryAfterMs) throw e
                sleeper(wait)
                waited += wait
                attempt++
            } catch (e: SocketTimeoutException) {
                if (attempt >= config.maxAttempts) {
                    throw IOException("请求超时（url=$url，已尝试 $attempt 次）：${e.message}", e)
                }
                val wait = backoffFor(attempt)
                sleeper(wait)
                waited += wait
                attempt++
            } catch (e: IOException) {
                if (attempt >= config.maxAttempts) throw e
                val wait = backoffFor(attempt)
                sleeper(wait)
                waited += wait
                attempt++
            }
        }
    }

    /**
     * 手动处理重定向。每一跳都是「校验 URL → 取主机槽位 → 发请求 → 看状态码」，
     * 任何一跳指向非 https 或非白名单主机立刻抛 [HttpPolicyViolationException]。
     */
    private suspend fun withRedirects(
        url: String,
        maxBytes: Long,
        onBody: (InputStream, AttemptContext) -> Unit,
    ): AttemptContext {
        var current = url
        val redirects = mutableListOf<String>()
        var hop = 0
        while (true) {
            validateUrl(current)
            val response = withHostSlot(current) {
                engine.execute(
                    HttpEngineRequest(
                        method = "GET",
                        url = current,
                        headers = mapOf(
                            "User-Agent" to config.userAgent,
                            "Accept" to "*/*",
                            "Accept-Encoding" to "identity",
                        ),
                        connectTimeoutMs = config.connectTimeoutMs,
                        readTimeoutMs = config.readTimeoutMs,
                    ),
                )
            }
            try {
                if (response.statusCode in REDIRECT_CODES) {
                    if (hop >= config.maxRedirects) {
                        throw HttpPolicyViolationException("重定向超过 ${config.maxRedirects} 跳：$url")
                    }
                    val location = response.header("Location")
                        ?: throw HttpPolicyViolationException("重定向缺少 Location：$current")
                    val next = resolveLocation(current, location)
                    // 关键：先在「跟随前」校验目标，非法就拒绝，绝不先请求再判断。
                    validateUrl(next)
                    redirects += next
                    current = next
                    hop++
                    continue
                }
                if (response.statusCode !in 200..299) {
                    throw HttpStatusException(
                        statusCode = response.statusCode,
                        message = "HTTP ${response.statusCode}：$current",
                        retryAfterMillis = parseRetryAfter(response.header("Retry-After")),
                    )
                }
                val declared = response.header("Content-Length")?.trim()?.toLongOrNull()
                if (declared != null && declared > maxBytes) {
                    throw AudioTooLargeException("声明大小 $declared 字节超过上限 $maxBytes：$current")
                }
                val ctx = AttemptContext(
                    finalUrl = current,
                    status = response.statusCode,
                    contentType = response.header("Content-Type"),
                    redirects = redirects.toList(),
                )
                response.openStream().use { stream -> onBody(stream, ctx) }
                return ctx
            } finally {
                runCatching { response.close() }
            }
        }
    }

    private suspend fun <T> withHostSlot(url: String, block: suspend () -> T): T {
        val host = hostOf(url)
        val mutex = hostLock.withLock { hostMutexes.getOrPut(host) { Mutex() } }
        return mutex.withLock {
            // 同一主机并发 1（持锁完成整个请求），并保证两次请求开始时间间隔 >= minHostIntervalMs。
            val last = hostLastStart[host]
            if (last != null) {
                val wait = config.minHostIntervalMs - (clock() - last)
                if (wait > 0) sleeper(wait)
            }
            hostLastStart[host] = clock()
            block()
        }
    }

    /** 指数退避 + 最多 50% 抖动（避免批量下载同时砸同一主机）。 */
    private fun backoffFor(attempt: Int): Long {
        val base = config.baseBackoffMs shl (attempt - 1).coerceIn(0, 6)
        val jitterRange = (base / 2).coerceAtLeast(1)
        return base + random.nextLong(0, jitterRange + 1)
    }

    private fun retryableStatus(status: Int): Boolean = status == 429 || status in 500..599

    private fun parseRetryAfter(raw: String?): Long? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        value.toLongOrNull()?.let { seconds -> return (seconds * 1000L).coerceAtLeast(0L) }
        // HTTP-date 形式：宽松解析，解析不出来就当没有（绝不因为解析失败而卡死）。
        return runCatching {
            val target = java.time.ZonedDateTime.parse(
                value,
                java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME,
            )
            (target.toInstant().toEpochMilli() - System.currentTimeMillis()).coerceAtLeast(0L)
        }.getOrNull()
    }

    private fun readCapped(stream: InputStream, maxBytes: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        copyCapped(stream, maxBytes, out)
        return out.toByteArray()
    }

    private fun copyCapped(input: InputStream, maxBytes: Long, output: OutputStream): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            total += read
            if (total > maxBytes) {
                throw AudioTooLargeException("下载内容超过上限 $maxBytes 字节（已读到 $total 字节）")
            }
            output.write(buffer, 0, read)
        }
        output.flush()
        return total
    }

    /** https + 白名单校验。任何一条不满足都是策略违规。 */
    fun validateUrl(raw: String) {
        val uri = runCatching { URI(raw) }.getOrElse {
            throw HttpPolicyViolationException("非法 URL：$raw")
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            throw HttpPolicyViolationException("只允许 https，拒绝：$raw")
        }
        val host = uri.host?.lowercase()
        if (host.isNullOrBlank()) throw HttpPolicyViolationException("URL 缺少主机：$raw")
        if (!isHostAllowed(host)) {
            throw HttpPolicyViolationException("主机不在白名单内，拒绝：$host")
        }
    }

    fun isHostAllowed(host: String): Boolean {
        val normalized = host.lowercase()
        return allowedHosts.any { allowed ->
            val rule = allowed.lowercase()
            // 支持 `.wikimedia.org` 这种后缀规则（避免枚举所有子域）。
            if (rule.startsWith(".")) normalized.endsWith(rule) || normalized == rule.drop(1)
            else normalized == rule
        }
    }

    private fun hostOf(raw: String): String =
        runCatching { URI(raw).host?.lowercase() }.getOrNull() ?: raw.lowercase()

    companion object {
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        /** 相对 Location 需要基于当前 URL 解析（Wikimedia 会返回以 `/wiki/...` 开头的相对地址）。 */
        fun resolveLocation(base: String, location: String): String =
            runCatching { URI(base).resolve(location).toString() }.getOrElse { location }

        /** 生产默认白名单：只覆盖 R1-A 允许的来源主机。 */
        val DEFAULT_ALLOWED_HOSTS: Set<String> = setOf(
            "commons.wikimedia.org",
            "upload.wikimedia.org",
            "api.dictionaryapi.dev",
            "en.wiktionary.org",
            "kaikki.org",
        )
    }
}
