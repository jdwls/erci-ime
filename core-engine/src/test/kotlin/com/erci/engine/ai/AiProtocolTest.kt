package com.erci.engine.ai

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AiProtocolTest {
    @Test
    fun `chat request escapes model and user content`() {
        val body = AiProtocol.buildChatRequest("my\"model\n", "他说：“好”\nC:\\temp\u0001")
        assertTrue(body.contains("\"model\":\"my\\\"model\\n\""))
        assertTrue(body.contains("\"content\":\"他说：“好”\\nC:\\\\temp\\u0001\""))
        assertTrue(body.contains("\"temperature\":0.2"))
        assertTrue(body.contains("\"stream\":false"))
        assertFalse(body.contains("\n"))
        assertEquals(2, Regex("\"role\":").findAll(body).count())
        assertTrue(body.contains("\"role\":\"system\""))
        assertTrue(body.contains("\"role\":\"user\""))
    }

    @Test
    fun `normal response content is parsed with unicode escapes and surrogate pairs`() {
        val body = """{"id":"x","choices":[{"index":0,"message":{"role":"assistant","content":"\u4f60\u597d\uff0c\u4e16\u754c \ud83d\ude00"}}]}"""
        assertEquals("你好，世界 😀", AiProtocol.extractAssistantText(body))
    }

    @Test
    fun `content parts array is joined`() {
        val body = """{"choices":[{"message":{"content":[{"type":"text","text":"第一段"},{"type":"output_text","text":"，第二段"}]}}]}"""
        assertEquals("第一段，第二段", AiProtocol.extractAssistantText(body))
    }

    @Test
    fun `legacy completion text field is accepted`() {
        val body = """{"choices":[{"text":"改好的句子"}]}"""
        assertEquals("改好的句子", AiProtocol.extractAssistantText(body))
    }

    @Test
    fun `blank content and missing choices return null`() {
        assertNull(AiProtocol.extractAssistantText("""{"choices":[{"message":{"content":"  \n\t "}}]}"""))
        assertNull(AiProtocol.extractAssistantText("""{"choices":[{"message":{"content":null}}]}"""))
        assertNull(AiProtocol.extractAssistantText("""{"choices":[]}"""))
        assertNull(AiProtocol.extractAssistantText("""{"id":"only"}"""))
        assertNull(AiProtocol.extractAssistantText("""{"choices":[{"message":{"content":123}}]}"""))
    }

    @Test
    fun `surrounding code fence and zero width characters are stripped`() {
        val fenced = "```text\n今天天气不错。\n```"
        val escapedFence = fenced.replace("\n", "\\n")
        assertEquals("今天天气不错。", AiProtocol.extractAssistantText("""{"choices":[{"message":{"content":"$escapedFence"}}]}"""))
        assertEquals("句子", AiProtocol.cleanModelOutput("\u200B\uFEFF  句子 \u200B"))
        assertEquals("普通输出", AiProtocol.cleanModelOutput("普通输出"))
    }

    @Test
    fun `malformed or non object responses throw format exception`() {
        for (body in listOf("", "{", "{\"choices\":[}", "{\"choices\":[]} trailing", "[]", "null", "{\"a\":}")) {
            assertThrows(AiProtocol.FormatException::class.java) { AiProtocol.extractAssistantText(body) }
        }
    }

    @Test
    fun `deep nesting is rejected without stack overflow`() {
        val deep = "[".repeat(70) + "]".repeat(70)
        assertThrows(AiProtocol.FormatException::class.java) { AiProtocol.extractAssistantText(deep) }
    }

    @Test
    fun `error message extraction supports common shapes without leaking whole body`() {
        assertEquals("Invalid API key", AiProtocol.extractErrorMessage("""{"error":{"message":"Invalid API key"}}"""))
        assertEquals("模型不存在", AiProtocol.extractErrorMessage("""{"error":"模型不存在"}"""))
        assertEquals("bad request", AiProtocol.extractErrorMessage("""{"message":"bad request"}"""))
        assertEquals("not found", AiProtocol.extractErrorMessage("""{"detail":"not found"}"""))
        assertNull(AiProtocol.extractErrorMessage("<html>proxy error</html>"))
        assertNull(AiProtocol.extractErrorMessage("""{"choices":[{"message":{"content":"不应显示"}}]}"""))
        val long = AiProtocol.extractErrorMessage("""{"error":{"message":"line1\nline2\n""" + "x".repeat(300) + """"}}""")
        assertTrue(long != null && long.length <= 180 && !long.contains("\n"))
    }

    @Test
    fun `empty model name is still encoded as given and never crashes`() {
        val body = AiProtocol.buildChatRequest("", "x")
        assertTrue(body.contains("\"model\":\"\""))
    }
}
