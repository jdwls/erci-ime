package com.erci.engine.ai

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.charset.StandardCharsets

/** 自定义模型的连接参数。密钥只进 Authorization 请求头，不写日志、不拼进 URL。 */
data class AiConfig(val endpoint: String, val model: String, val apiKey: String = "")

/**
 * 最小 OpenAI 兼容 Chat Completions 客户端（JDK HttpURLConnection，无第三方依赖）。
 * 只接受 HTTPS；明文 HTTP 仅限本机回环，避免把可选密钥发到不安全的远端连接。
 */
object AiClient {
    const val CONNECT_TIMEOUT_MS = 10_000
    const val READ_TIMEOUT_MS = 30_000
    const val MAX_RESPONSE_BYTES = 512 * 1024

    enum class Error {
        INVALID_CONFIG, BAD_ENDPOINT, INSECURE_ENDPOINT, TIMEOUT, NETWORK,
        HTTP_UNAUTHORIZED, HTTP_NOT_FOUND, HTTP_RATE_LIMITED, HTTP_SERVER, HTTP_OTHER,
        RESPONSE_TOO_LARGE, EMPTY_RESPONSE, BAD_RESPONSE,
    }

    sealed class Outcome {
        data class Success(val text: String) : Outcome()
        data class Failure(val error: Error, val httpStatus: Int = 0) : Outcome()
    }

    fun polish(config: AiConfig, text: String): Outcome = request(config, text, translate = false)

    /** 语音“翻译”动作：使用同一个用户自配 Chat Completions 模型，仅切换 system prompt。 */
    fun translate(config: AiConfig, text: String): Outcome = request(config, text, translate = true)

    private fun request(config: AiConfig, text: String, translate: Boolean): Outcome {
        val model = config.model.trim()
        if (model.isEmpty() || text.isBlank()) return Outcome.Failure(Error.INVALID_CONFIG)
        val uri = try {
            URI(config.endpoint.trim())
        } catch (_: Exception) {
            return Outcome.Failure(Error.BAD_ENDPOINT)
        }
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()
        if (uri.isAbsolute && scheme in setOf("https", "http") && !host.isNullOrEmpty()) {
            // 合法可用的地址
        } else return Outcome.Failure(Error.BAD_ENDPOINT)
        if (scheme != "https" && host !in LOOPBACK_HOSTS) return Outcome.Failure(Error.INSECURE_ENDPOINT)

        val payload = (if (translate) AiProtocol.buildTranslateRequest(model, text) else AiProtocol.buildChatRequest(model, text))
            .toByteArray(StandardCharsets.UTF_8)
        var connection: HttpURLConnection? = null
        return try {
            connection = (uri.toURL().openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "ErciIME-AI/1.0")
                if (config.apiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${config.apiKey.trim()}")
                }
            }
            connection.outputStream.use { it.write(payload) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { readLimited(it) }
            if (body == null) return Outcome.Failure(Error.EMPTY_RESPONSE, status)
            val textBody = body.toString(StandardCharsets.UTF_8)
            if (status !in 200..299) {
                val error = when (status) {
                    401, 403 -> Error.HTTP_UNAUTHORIZED
                    404 -> Error.HTTP_NOT_FOUND
                    429 -> Error.HTTP_RATE_LIMITED
                    in 500..599 -> Error.HTTP_SERVER
                    else -> Error.HTTP_OTHER
                }
                return Outcome.Failure(error, status)
            }
            val raw = try {
                AiProtocol.extractAssistantText(textBody.httpSafe())
            } catch (_: AiProtocol.FormatException) {
                // 解析失败是服务端返回格式问题，不应当成网络连接失败误导用户排查。
                return Outcome.Failure(Error.BAD_RESPONSE, status)
            } ?: return Outcome.Failure(Error.EMPTY_RESPONSE, status)
            val cleaned = AiProtocol.cleanModelOutput(raw)
                ?: return Outcome.Failure(Error.EMPTY_RESPONSE, status)
            Outcome.Success(cleaned)
        } catch (_: SocketTimeoutException) {
            Outcome.Failure(Error.TIMEOUT)
        } catch (_: TooLargeException) {
            Outcome.Failure(Error.RESPONSE_TOO_LARGE)
        } catch (_: Exception) {
            Outcome.Failure(Error.NETWORK)
        } finally {
            connection?.disconnect()
        }
    }

    fun message(outcome: Outcome.Failure): String {
        val status = if (outcome.httpStatus > 0) "（HTTP ${outcome.httpStatus}）" else ""
        return when (outcome.error) {
            Error.INVALID_CONFIG -> "请先填写模型名称和待润色的文字"
            Error.BAD_ENDPOINT -> "接口地址无效，请填写完整的 https 地址"
            Error.INSECURE_ENDPOINT -> "远端接口必须使用 HTTPS；明文 HTTP 仅允许本机回环地址"
            Error.TIMEOUT -> "模型服务响应超时，请稍后重试"
            Error.NETWORK -> "无法连接模型服务，请检查网络和接口地址"
            Error.HTTP_UNAUTHORIZED -> "模型服务拒绝了凭据$status，请检查 API Key"
            Error.HTTP_NOT_FOUND -> "接口或模型不存在$status，请检查地址和模型名称"
            Error.HTTP_RATE_LIMITED -> "模型服务请求过多$status，请稍后重试"
            Error.HTTP_SERVER -> "模型服务暂时不可用$status"
            Error.HTTP_OTHER -> "模型服务返回异常$status"
            Error.RESPONSE_TOO_LARGE -> "模型响应过大，已拒绝接收"
            Error.EMPTY_RESPONSE -> "模型没有返回可用文本"
            Error.BAD_RESPONSE -> "模型返回格式无法解析，请确认接口兼容 OpenAI Chat Completions 且返回最终文本"
        }
    }

    private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "10.0.2.2")

    private class TooLargeException : Exception()

    /** 不信任服务端，明确按 UTF-8 解码并限制响应体大小。 */
    private fun readLimited(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        input.use {
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                if (out.size() + count > MAX_RESPONSE_BYTES) throw TooLargeException()
                out.write(buffer, 0, count)
            }
        }
        return out.toByteArray()
    }

    /** 容忍 UTF-8 BOM；其余字节照常由严格 UTF-8 解码器转为替换符，由 JSON 解析判定失败。 */
    private fun String.httpSafe(): String = if (startsWith("\uFEFF")) substring(1) else this
}
