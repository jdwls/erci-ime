package com.erci.engine.ai

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AiTextTest {
    private fun captureAt(text: String, cursor: Int, max: Int = AiText.MAX_INPUT_CHARS): AiTextCapture =
        AiText.capture(text, cursor, cursor, max)

    private fun ready(capture: AiTextCapture): AiTextTarget {
        assertTrue(capture is AiTextCapture.Ready, "expected Ready, was $capture")
        return (capture as AiTextCapture.Ready).target
    }

    @Test
    fun `cursor inside one sentence selects the whole unfinished sentence including punctuation`() {
        val text = "今天天气很好。明天可能下雨"
        val mid = ready(captureAt(text, 3))
        assertEquals(0, mid.start)
        assertEquals(7, mid.end)
        assertEquals("今天天气很好。", mid.text)
        val last = ready(captureAt(text, text.length))
        assertEquals(7, last.start)
        assertEquals(text.length, last.end)
        assertEquals("明天可能下雨", last.text)
    }

    @Test
    fun `non empty selection wins even when reversed or partial`() {
        val text = "请把这句话改得通顺一点。"
        assertEquals(AiTextTarget(2, 7, "这句话改得"), ready(AiText.capture(text, 7, 2)))
        assertEquals("这句话", ready(AiText.capture(text, 2, 5)).text)
    }

    @Test
    fun `whitespace-only selection is empty`() {
        assertSame(AiTextCapture.Empty, AiText.capture("第一句。 第二句", 4, 5))
        assertSame(AiTextCapture.Empty, AiText.capture("   \n ", 0, 4))
    }

    @Test
    fun `selection too long is rejected at exact boundary`() {
        val text = "12345"
        assertTrue(AiText.capture(text, 0, 5, maxChars = 5) is AiTextCapture.Ready)
        assertSame(AiTextCapture.TooLong, AiText.capture(text, 0, 5, maxChars = 4))
    }

    @Test
    fun `long sentence is rejected while a selection of allowed length is not`() {
        val long = "字".repeat(801)
        assertSame(AiTextCapture.TooLong, captureAt(long, long.length))
        assertEquals(800, ready(AiText.capture(long, 0, 800, maxChars = 800)).text.length)
    }

    @Test
    fun `cursor after sentence final closing quote keeps the whole quoted sentence`() {
        val text = "他说：“你好。”"
        val target = ready(captureAt(text, text.length))
        assertEquals(0, target.start)
        assertEquals(text.length, target.end)
        assertEquals(text, target.text)
    }

    @Test
    fun `cursor after trailing space still selects previous finished sentence`() {
        val text = "第一句！ 第二句"
        val target = ready(captureAt(text, 5))
        assertEquals(0, target.start)
        assertEquals(4, target.end)
        assertEquals("第一句！", target.text)
    }

    @Test
    fun `next sentence is selected when typing it`() {
        val text = "第一句！？第二句\n第三句"
        val second = ready(captureAt(text, text.indexOf("第二句") + 1))
        assertEquals("第二句", second.text)
        assertEquals(text.indexOf("第二句"), second.start)
        val third = ready(captureAt(text, text.length))
        assertEquals("第三句", third.text)
        assertEquals(text.indexOf("第三句"), third.start)
    }

    @Test
    fun `newlines remain untouched and are not part of replacement`() {
        val text = "第一行\n第二行"
        val first = ready(captureAt(text, 3))
        assertEquals("第一行", first.text)
        assertEquals(0, first.start)
        assertEquals(3, first.end)
        val second = ready(captureAt(text, text.length))
        assertEquals("第二行", second.text)

        val previousAfterNewline = ready(captureAt("第一行\n", 4))
        assertEquals("第一行", previousAfterNewline.text)
        assertEquals(3, previousAfterNewline.end)
    }

    @Test
    fun `leading indentation and trailing spaces are excluded`() {
        val text = "  第一句。  "
        val target = ready(captureAt(text, text.length))
        assertEquals(AiTextTarget(2, 6, "第一句。"), target)
        val atStart = ready(captureAt("  你好世界", 0))
        assertEquals("你好世界", atStart.text)
        assertEquals(2, atStart.start)
    }

    @Test
    fun `english sentence punctuation and decimal point`() {
        val text = "Version 1.2 is ready. Next one"
        val first = ready(captureAt(text, 20))
        assertEquals("Version 1.2 is ready.", first.text)
        val second = ready(captureAt(text, text.length))
        assertEquals("Next one", second.text)
    }

    @Test
    fun `cursor on a blank line picks the previous sentence`() {
        val text = "刚刚写完。\n   "
        val target = ready(captureAt(text, text.length))
        assertEquals("刚刚写完。", target.text)
        assertEquals(0, target.start)
        assertEquals(5, target.end)
    }

    @Test
    fun `out of range and negative selection returns empty`() {
        assertSame(AiTextCapture.Empty, AiText.capture("你好", -1, 0))
        assertSame(AiTextCapture.Empty, AiText.capture("你好", 0, 3))
        assertSame(AiTextCapture.Empty, AiText.capture("你好", 3, 3))
    }

    @Test
    fun `empty text returns empty`() {
        assertSame(AiTextCapture.Empty, captureAt("", 0))
    }

    @Test
    fun `cursor at punctuation boundary with repeated marks includes them`() {
        val text = "真的吗？！ 下一句"
        val target = ready(captureAt(text, 5))
        assertEquals("真的吗？！", target.text)
        assertEquals(0, target.start)
        assertEquals(5, target.end)
    }
}
