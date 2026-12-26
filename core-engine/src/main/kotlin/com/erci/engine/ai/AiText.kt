package com.erci.engine.ai

/** 一段准备交给语言模型润色的原文，以及写回时需要替换的 UTF-16 位置。 */
data class AiTextTarget(
    val start: Int,
    val end: Int,
    val text: String,
)

sealed class AiTextCapture {
    data class Ready(val target: AiTextTarget) : AiTextCapture()
    data object Empty : AiTextCapture()
    data object TooLong : AiTextCapture()
}

/**
 * 从输入框全文里取“当前要润色的一段”：有选区用选区，否则取光标所在的句子。
 * 纯 JVM 逻辑，边界情况由单元测试覆盖；不读取也不记录任何文本内容。
 */
object AiText {
    const val MAX_INPUT_CHARS = 800

    private const val TERMINATORS = "。！？!?；;."
    private const val CLOSERS = "”’\"'）)]】》」』"

    fun capture(
        fullText: String,
        selectionStart: Int,
        selectionEnd: Int,
        maxChars: Int = MAX_INPUT_CHARS,
    ): AiTextCapture {
        if (selectionStart < 0 || selectionEnd < 0 ||
            selectionStart > fullText.length || selectionEnd > fullText.length
        ) return AiTextCapture.Empty
        val first = minOf(selectionStart, selectionEnd)
        val last = maxOf(selectionStart, selectionEnd)
        if (last > first) {
            val selected = fullText.substring(first, last)
            if (selected.isBlank()) return AiTextCapture.Empty
            if (selected.length > maxChars) return AiTextCapture.TooLong
            return AiTextCapture.Ready(AiTextTarget(first, last, selected))
        }

        val cursor = first.coerceIn(0, fullText.length)
        // 光标右侧紧跟空白时，先忽略这些空白，再以光标左侧的内容为锚点。
        var anchor = cursor
        while (anchor > 0 && fullText[anchor - 1].isHorizontalSpace()) anchor--
        if (anchor == 0) {
            // 光标在文首（可能前有空白）：从第一个非空白字符开始向后取。
            anchor = cursor
            while (anchor < fullText.length && fullText[anchor].isHorizontalSpace()) anchor++
        }

        var start = 0
        var end = fullText.length
        if (anchor > 0) {
            val leftIndex = anchor - 1
            // 光标可能停在句末后引号/右括号之后：往前越过这些闭合符，再看是否紧贴句末标点。
            var punctuation = leftIndex
            while (punctuation >= 0 && fullText[punctuation] in CLOSERS) punctuation--
            if (fullText[leftIndex] == '\n') {
                // 光标在空行或下一行行首：取上一行刚写完的句子，不把换行符卷进替换范围。
                end = anchor
                var k = leftIndex - 1
                while (k >= 0 && isSentenceEndAt(fullText, k)) k--
                while (k >= 0 && !isSentenceEndAt(fullText, k) && fullText[k] != '\n') k--
                start = k + 1
            } else if (punctuation >= 0 && isSentenceEndAt(fullText, punctuation)) {
                // 光标在句末（连同可选后引号）之后：取刚写完的这一句；闭合符与连续标点都纳入替换。
                end = anchor
                var k = punctuation - 1
                while (k >= 0 && isSentenceEndAt(fullText, k)) k--
                while (k >= 0 && !isSentenceEndAt(fullText, k) && fullText[k] != '\n') k--
                start = k + 1
            } else {
                var s = leftIndex
                while (s >= 0 && !isSentenceEndAt(fullText, s) && fullText[s] != '\n') s--
                start = s + 1
                scanForward(fullText, anchor, maxChars)?.let { end = it }
                    ?: return AiTextCapture.TooLong
            }
        } else if (anchor < fullText.length) {
            scanForward(fullText, anchor, maxChars)?.let { end = it }
                ?: return AiTextCapture.TooLong
        }

        // 去掉段首缩进与句尾空白（包括换行），但保留原文句子内部的换行和标点。
        while (start < end && fullText[start].isWhitespace()) start++
        while (end > start && fullText[end - 1].isWhitespace()) end--
        if (start >= end) return AiTextCapture.Empty
        val sentence = fullText.substring(start, end)
        if (sentence.isBlank()) return AiTextCapture.Empty
        if (sentence.length > maxChars) return AiTextCapture.TooLong
        return AiTextCapture.Ready(AiTextTarget(start, end, sentence))
    }

    private fun scanForward(text: String, from: Int, maxChars: Int): Int? {
        var e = from
        var length = 0
        while (e < text.length) {
            val c = text[e]
            if (isSentenceEndAt(text, e) || c == '\n') {
                // 句末标点属于当前句，紧跟的后引号也一并识别；换行符是分隔，不包含在替换范围里。
                if (c != '\n') {
                    e++
                    while (e < text.length && text[e] in CLOSERS) e++
                }
                return e
            }
            if (length >= maxChars) return null
            e++
            length++
        }
        return e
    }

    private fun isSentenceEndAt(text: String, index: Int): Boolean {
        val c = text[index]
        if (c !in TERMINATORS) return false
        // 小数点（如 1.2）不是句子边界；英文句点仍作为句末。
        if (c == '.' && index > 0 && index + 1 < text.length &&
            text[index - 1].isDigit() && text[index + 1].isDigit()
        ) return false
        return true
    }

    private fun Char.isHorizontalSpace(): Boolean = this == ' ' || this == '\t' || this == '　'
}
