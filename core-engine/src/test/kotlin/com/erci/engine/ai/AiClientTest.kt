package com.erci.engine.ai

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference

/** 用本机回环上的真实 HTTP 服务验证客户端协议；不访问外网，不使用任何真实密钥。 */
class AiClientTest {
    private fun withServer(
        status: Int,
        response: String,
        block: (endpoint: String, seenAuth: AtomicReference<String?>, seenBody: AtomicReference<String>) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val seenAuth = AtomicReference<String?>()
        val seenBody = AtomicReference("")
        server.createContext("/v1/chat/completions") { exchange ->
            seenAuth.set(exchange.requestHeaders.getFirst("Authorization"))
            seenBody.set(exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8))
            val bytes = response.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}/v1/chat/completions", seenAuth, seenBody)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `polish posts chat request with bearer token and returns cleaned answer`() {
        val reply = """{"choices":[{"message":{"role":"assistant","content":"```text\n改好的句子\n```"}}]}"""
        withServer(200, reply) { endpoint, seenAuth, seenBody ->
            val outcome = AiClient.polish(AiConfig(endpoint, "local-model", "sk-test-only"), "原始句子")
            assertEquals(AiClient.Outcome.Success("改好的句子"), outcome)
            assertEquals("Bearer sk-test-only", seenAuth.get())
            val body = seenBody.get()
            assertTrue(body.contains("\"model\":\"local-model\""))
            assertTrue(body.contains("\"content\":\"原始句子\""))
            assertTrue(body.contains("\"stream\":false"))
        }
    }

    @Test
    fun `non success status maps to bounded status error`() {
        withServer(429, """{"error":{"message":"sensitive upstream detail"}}""") { endpoint, _, _ ->
            val result = AiClient.polish(AiConfig(endpoint, "m"), "要润色的句子") as AiClient.Outcome.Failure
            assertEquals(AiClient.Error.HTTP_RATE_LIMITED, result.error)
            assertEquals(429, result.httpStatus)
            assertTrue(!AiClient.message(result).contains("sensitive upstream detail"))
        }
    }

    @Test
    fun `malformed success payload is reported as bad response not network`() {
        withServer(200, "not-json-at-all") { endpoint, _, _ ->
            val result = AiClient.polish(AiConfig(endpoint, "m"), "要润色的句子") as AiClient.Outcome.Failure
            assertEquals(AiClient.Error.BAD_RESPONSE, result.error)
            assertEquals(200, result.httpStatus)
            assertTrue(AiClient.message(result).contains("格式无法解析"))
        }
    }

    @Test
    fun `empty choices and remote plaintext endpoint are rejected`() {
        withServer(200, """{"choices":[]}""") { endpoint, _, _ ->
            val empty = AiClient.polish(AiConfig(endpoint, "m"), "句子") as AiClient.Outcome.Failure
            assertEquals(AiClient.Error.EMPTY_RESPONSE, empty.error)
        }
        // 不发任何请求：在连接前就拒绝远端明文地址。
        val insecure = AiClient.polish(AiConfig("http://example.invalid/v1/chat/completions", "m"), "句子")
        assertEquals(AiClient.Outcome.Failure(AiClient.Error.INSECURE_ENDPOINT), insecure)
        val invalid = AiClient.polish(AiConfig("file:///tmp/model", "m"), "句子")
        assertEquals(AiClient.Outcome.Failure(AiClient.Error.BAD_ENDPOINT), invalid)
    }
}
