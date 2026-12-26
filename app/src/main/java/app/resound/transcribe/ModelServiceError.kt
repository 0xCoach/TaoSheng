package app.resound.transcribe

import java.net.*
import java.io.InterruptedIOException

/** 只返回固定文案和地址的主机端口，不回显异常原文、密钥、路径。 */
fun modelServiceError(endpoint: String, error: Throwable, fallback: String, status: Int = 0): String {
    if (status == 401 || status == 403) return "鉴权失败，请检查密钥"
    val causes = generateSequence(error) { it.cause }.take(8).toList()
    return when {
        causes.any { it is UnknownHostException } -> "找不到这个地址，请检查拼写"
        error.isModelServiceTimeout() -> app.resound.net.WAIT_TIMEOUT_TEXT
        causes.any { it is ConnectException || it is NoRouteToHostException } -> {
            val uri = runCatching { URI(endpoint.trim()) }.getOrNull()
            val host = uri?.host.orEmpty()
            val port = uri?.port?.takeIf { it >= 0 } ?: if (uri?.scheme == "https") 443 else 80
            "连不上 $host:$port：确认服务已启动，手机和它在同一网络" +
                if (OpenAiEndpoint.kind(endpoint.replaceFirst("https://", "http://")) == EndpointKind.LocalHttp)
                    "。Ollama 需在电脑上设置 OLLAMA_HOST=0.0.0.0 才能被局域网访问" else ""
        }
        else -> fallback
    }
}

internal fun Throwable.isModelServiceTimeout() = generateSequence(this) { it.cause }.take(8).any {
    it is InterruptedIOException || it is io.ktor.client.plugins.HttpRequestTimeoutException ||
        it is io.ktor.client.network.sockets.ConnectTimeoutException || it is io.ktor.client.network.sockets.SocketTimeoutException
}

/** 连接没建起来，请求和录音都没发出去。总时限中断分不清发到哪一步，不算在内。 */
internal fun Throwable.isModelServiceUnsent() = generateSequence(this) { it.cause }.take(8).any {
    it is UnknownHostException || it is ConnectException || it is NoRouteToHostException ||
        it is io.ktor.client.network.sockets.ConnectTimeoutException
}
