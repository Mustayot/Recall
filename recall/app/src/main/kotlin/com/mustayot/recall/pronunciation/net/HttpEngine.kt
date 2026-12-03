package com.mustayot.recall.pronunciation.net

import java.io.IOException
import java.io.InputStream

/**
 * 最小 HTTP 传输抽象（R1-A 第 3 节）。
 *
 * 存在的唯一目的是让「网络策略」与「真实 socket」分离：
 *  - 策略（只许 https、重定向白名单、8 MiB 上限、429 退避、请求合并、同主机限流）全部写在
 *    [HttpFetcher] 里，纯 Kotlin，JVM 单测可以注入 [FakeHttpEngine] 精确复现 404/429/超时/HTML 冒充；
 *  - 生产实现 [JdkHttpEngine] 基于 `java.net.HttpURLConnection`，不引入任何新依赖。
 *
 * 注意：这里刻意**不**用 HttpURLConnection 的自动重定向（`instanceFollowRedirects = true`），
 * 因为自动跟随会把「跳到 http:// 或未知主机」这种恶意/意外重定向悄悄变成合法请求。
 */
interface HttpEngine {

    /** 同步执行一次请求（调用方负责放到 IO 线程）。非 2xx 不抛异常，由上层判定。 */
    fun execute(request: HttpEngineRequest): HttpEngineResponse
}

data class HttpEngineRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val connectTimeoutMs: Int,
    val readTimeoutMs: Int,
)

/**
 * 一次响应。明确「先看状态码/响应头，再决定要不要读 body」，
 * 这样才能在读到字节前就用 Content-Length 拒绝超限、在 429 时读出 Retry-After。
 */
interface HttpEngineResponse : AutoCloseable {

    val statusCode: Int

    fun header(name: String): String?

    /** 打开 body 流。实现方不得做任何大小缓冲。 */
    fun openStream(): InputStream

    override fun close()
}

/** 只允许 https、只允许白名单主机、重定向上限 —— 违反即抛。 */
class HttpPolicyViolationException(message: String) : IOException(message)

/** 音频体积超过上限（8 MiB）：边读边计数，超了立刻抛，绝不「先读完再判断」。 */
class AudioTooLargeException(message: String) : IOException(message)

/**
 * 非 2xx。`retryAfterMillis` 是服务端通过 `Retry-After` 给出的等待时间（可能为 null）。
 */
class HttpStatusException(
    val statusCode: Int,
    message: String,
    val retryAfterMillis: Long? = null,
) : IOException(message)
