package com.mustayot.recall.pronunciation

import com.mustayot.recall.pronunciation.net.HttpEngine
import com.mustayot.recall.pronunciation.net.HttpEngineRequest
import com.mustayot.recall.pronunciation.net.HttpEngineResponse
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.SocketTimeoutException

/**
 * 可编排的假 HTTP 传输（只用于测试）。
 *
 * 用它就能精确复现「404 / 429 + Retry-After / 503 / 超时 / 跳到 http / 声明 9 MiB / HTML 冒充音频」
 * 这些真实网络上不容易稳定复现的情况，而不是拿真网络当测试。
 */
class ScriptedHttpEngine : HttpEngine {

    data class ScriptedResponse(
        val status: Int,
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray = ByteArray(0),
        val throwThis: Throwable? = null,
    ) {
        fun withHeader(name: String, value: String) = copy(headers = headers + (name to value))
    }

    private val routes = mutableMapOf<String, MutableList<ScriptedResponse>>()
    private val defaults = mutableMapOf<String, ScriptedResponse>()

    /** 按顺序消费的响应列表（最后一个会被重复使用）。 */
    fun enqueue(url: String, vararg responses: ScriptedResponse) {
        routes.getOrPut(url) { mutableListOf() }.addAll(responses)
    }

    fun always(url: String, response: ScriptedResponse) {
        defaults[url] = response
    }

    val requests = mutableListOf<HttpEngineRequest>()

    var streamsOpened = 0
        private set

    /** 让第一次 execute 阻塞这么久（毫秒），用于稳定复现「并发同一 URL」的窗口。 */
    var blockFirstExecuteMs: Long = 0

    override fun execute(request: HttpEngineRequest): HttpEngineResponse {
        requests += request
        if (blockFirstExecuteMs > 0 && requests.size == 1) {
            Thread.sleep(blockFirstExecuteMs)
        }
        val queue = routes[request.url]
        val scripted = when {
            queue != null && queue.isNotEmpty() -> if (queue.size > 1) queue.removeAt(0) else queue.first()
            defaults.containsKey(request.url) -> defaults.getValue(request.url)
            else -> ScriptedResponse(status = 404, body = "not found".toByteArray())
        }
        scripted.throwThis?.let { throw it }

        return object : HttpEngineResponse {
            override val statusCode: Int = scripted.status

            override fun header(name: String): String? =
                scripted.headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

            override fun openStream(): InputStream {
                streamsOpened++
                return ByteArrayInputStream(scripted.body)
            }

            override fun close() = Unit
        }
    }

    companion object {
        fun timeout(): ScriptedResponse =
            ScriptedResponse(status = 0, throwThis = SocketTimeoutException("Read timed out"))
    }
}
