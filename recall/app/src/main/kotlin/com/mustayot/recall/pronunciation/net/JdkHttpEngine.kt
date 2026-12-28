package com.mustayot.recall.pronunciation.net

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 生产用 HTTP 传输：`java.net.HttpURLConnection`（不引入新依赖）。
 *
 * 刻意关闭自动重定向：重定向策略（https-only + 主机白名单 + 最多 3 跳）必须由
 * [HttpFetcher] 显式判断，交给 JDK 自动跟随等于把「恶意跳转」变成合法请求。
 *
 * 明文流量另外还有两层钳制：Manifest 的 `network_security_config` 关闭 clearText，
 * 以及 [HttpFetcher.validateUrl] 只认 `https`。
 */
class JdkHttpEngine : HttpEngine {

    override fun execute(request: HttpEngineRequest): HttpEngineResponse {
        val connection = (URL(request.url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = request.connectTimeoutMs
            readTimeout = request.readTimeoutMs
            requestMethod = request.method
            request.headers.forEach { (name, value) -> setRequestProperty(name, value) }
            useCaches = false
        }
        connection.connect()
        return object : HttpEngineResponse {
            override val statusCode: Int = connection.responseCode

            override fun header(name: String): String? = connection.getHeaderField(name)

            override fun openStream(): InputStream =
                connection.inputStream ?: error("响应没有 body（status=$statusCode）")

            override fun close() {
                runCatching { connection.disconnect() }
            }
        }
    }
}
