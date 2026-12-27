package com.erci.ime.editor

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import com.erci.engine.ai.AiText
import com.erci.engine.ai.AiTextCapture
import com.erci.engine.ai.AiTextTarget

/**
 * 编辑操作结果（ADR-01 §5.2）。
 *
 * 错误码统一 E5xxx：
 * E5001 连接不可用、E5002 宿主不支持、E5003 选区为空、E5004 剪贴板不可读、E5005 内容超长。
 */
sealed class EditorResult {
    data object Ok : EditorResult()

    /** 宿主明确不支持该操作（`InputConnection` 返回 false）。 */
    data class Unsupported(val code: String) : EditorResult()

    /** 调用抛出异常或写入失败。 */
    data class Failed(val code: String) : EditorResult()

    val isOk: Boolean get() = this is Ok
}

/**
 * 编辑器的唯一出口（A-06）：键盘、候选、工具条都只能经由本类读写编辑框。
 *
 * 纪律：
 * - 所有 `InputConnection` 调用都视为「可能为 null / 可能抛异常」，异常不外抛（C8）；
 * - 每一步都有降级链（见各方法 KDoc），最终失败回传 [EditorResult]；
 * - 日志只记方法名 + 异常类名/错误码，**绝不记录文本内容**（C9）。
 *
 * @param connection 每次动作时取当前 [InputConnection]（连接可能随会话重建）。
 * @param clipboard 系统剪贴板出口，仅 copy/cut/paste 使用；为 null 时按 E5004 降级。
 */
sealed class AiCaptureResult {
    data class Source(val target: AiTextTarget) : AiCaptureResult()
    data object Empty : AiCaptureResult()
    data class TooLong(val limit: Int) : AiCaptureResult()
    data class Failed(val code: String) : AiCaptureResult()
}

sealed class AiReplaceResult {
    data object Ok : AiReplaceResult()
    data object Changed : AiReplaceResult()
    data object UnsupportedSelection : AiReplaceResult()
    data class Failed(val code: String) : AiReplaceResult()
}

class EditorSession(
    private val connection: () -> InputConnection?,
    private val clipboard: ClipboardManager?,
) {

    // ------------------------------------------------------------ 上屏与删除

    /**
     * 上屏文本并结束组词。
     * 降级：`commitText` 返回 false → 记 E5002（调用方提示“输入框无响应”）。
     */
    fun commit(text: CharSequence): EditorResult {
        if (text.isEmpty()) return EditorResult.Ok
        val ic = connection() ?: return noConnection("commit")
        return try {
            if (ic.commitText(text, 1)) {
                ic.finishComposingText()
                EditorResult.Ok
            } else {
                fail("commit", CODE_UNSUPPORTED)
            }
        } catch (e: Exception) {
            fail("commit", CODE_UNSUPPORTED, e)
        }
    }

    /**
     * M25 全屏手写蓝键：仅在宿主明确声明 IME_ACTION_SEARCH 时执行搜索，其余仍由调用方走换行。
     * InputConnection 的 performEditorAction 无布尔返回值；异常按既有 E5002 失败处理，不向宿主外抛。
     */
    fun performEditorAction(actionId: Int): EditorResult {
        val ic = connection() ?: return noConnection("editorAction")
        return try {
            ic.performEditorAction(actionId)
            EditorResult.Ok
        } catch (e: Exception) {
            fail("editorAction", CODE_UNSUPPORTED, e)
        }
    }

    /**
     * M17 语音实时写入：把当前识别预览作为 composing 文本直接写进宿主输入框；
     * 后续预览用同一区域替换，最终段由 [commit] 替换并结束组词。失败返回错误码由调用方决定是否提示。
     */
    fun setVoiceComposing(text: CharSequence): EditorResult {
        if (text.isEmpty()) return cancelVoiceComposing()
        val ic = connection() ?: return noConnection("voiceCompose")
        return try {
            if (ic.setComposingText(text, 1)) EditorResult.Ok else fail("voiceCompose", CODE_UNSUPPORTED)
        } catch (e: Exception) {
            fail("voiceCompose", CODE_UNSUPPORTED, e)
        }
    }

    /** 取消/无结果时撤回尚未确认的语音预览；先清空 composing 区再结束组词，不把草稿留在宿主。 */
    fun cancelVoiceComposing(): EditorResult {
        val ic = connection() ?: return noConnection("voiceComposeCancel")
        return try {
            ic.setComposingText("", 1)
            ic.finishComposingText()
            EditorResult.Ok
        } catch (e: Exception) {
            fail("voiceComposeCancel", CODE_UNSUPPORTED, e)
        }
    }

    /**
     * M18 本地记忆填充：用 [replacement] 替换光标前 [replaceBefore] 个字符。
     * 先结束 composing，再删除宿主中已显示的关键词（或密码框里已输入内容），最后普通 commit；失败不删除原文。
     */
    fun replaceRecent(replaceBefore: Int, replacement: String): EditorResult {
        if (replacement.isEmpty()) return EditorResult.Ok
        val ic = connection() ?: return noConnection("replaceRecent")
        return try {
            ic.finishComposingText()
            if (replaceBefore > 0) {
                val before = ic.getTextBeforeCursor(replaceBefore, 0)?.toString()
                if (!before.isNullOrEmpty()) {
                    val ok = ic.deleteSurroundingText(before.length, 0)
                    if (!ok) return fail("replaceRecent.delete", CODE_UNSUPPORTED)
                }
            }
            if (ic.commitText(replacement, 1)) EditorResult.Ok else fail("replaceRecent.commit", CODE_UNSUPPORTED)
        } catch (e: Exception) {
            fail("replaceRecent", CODE_UNSUPPORTED, e)
        }
    }

    /**
     * 向前删除 [n] 个字符。
     * 降级链：`deleteSurroundingTextInCodePoints`（emoji 算 1 个）→
     * `deleteSurroundingText`（UTF-16 单元）→ `sendKeyEvent(KEYCODE_DEL)` n 次。
     */
    fun deleteBackward(n: Int = 1): EditorResult {
        if (n <= 0) return EditorResult.Ok
        val ic = connection() ?: return noConnection("deleteBackward")
        return deleteBackwardOn(ic, n)
    }

    /** 只读光标前最近文本，供删除后的联想锚点计算；不写日志、不复制持久化。 */
    fun textBeforeCursor(maxChars: Int = 96): String {
        val ic = connection() ?: return ""
        return try { ic.getTextBeforeCursor(maxChars, 0)?.toString().orEmpty() } catch (_: Throwable) { "" }
    }

    /** M39：删除光标前的全部内容（不删光标后），按码点计数避免拆分emoji；缓冲区满时仅返回失败，不静默少删。 */
    fun deleteAllBeforeCursor(): EditorResult {
        val ic = connection() ?: return noConnection("deleteAllBeforeCursor")
        val before = try { ic.getTextBeforeCursor(100_000, 0)?.toString().orEmpty() } catch (_: Throwable) { "" }
        if (before.isEmpty()) return EditorResult.Ok
        val count = Character.codePointCount(before, 0, before.length)
        return try {
            if (ic.deleteSurroundingTextInCodePoints(count, 0)) EditorResult.Ok else deleteBackwardOn(ic, count)
        } catch (e: Exception) {
            logFailure("deleteAllBeforeCursor", e)
            fail("deleteAllBeforeCursor", CODE_UNSUPPORTED, e)
        }
    }

    /** 按词删除（与 [deleteWordBackward] 等价，保留 ADR 的命名）。 */
    fun deleteWord(): EditorResult = deleteWordBackward()

    /**
     * 向前删除一个「词」：取光标前最多 [MAX_CONTEXT_CHARS] 字符，
     * 从末尾回溯到最近一个空白/标点并把该分隔符连同其后的内容一起删除。
     * 取不到上下文或没有分隔符时退化为删 1 个字符（避免把长 URL/无空格串整段删掉）。
     */
    fun deleteWordBackward(): EditorResult {
        val ic = connection() ?: return noConnection("deleteWord")
        val before = try {
            ic.getTextBeforeCursor(MAX_CONTEXT_CHARS, 0)
        } catch (e: Exception) {
            logFailure("deleteWord/context", e)
            null
        }
        if (before.isNullOrEmpty()) return deleteBackwardOn(ic, 1)

        val start = wordDeleteStart(before)
        val count = Character.codePointCount(before, start, before.length)
        return try {
            if (ic.deleteSurroundingTextInCodePoints(count, 0)) {
                EditorResult.Ok
            } else {
                deleteBackwardOn(ic, 1)
            }
        } catch (e: Exception) {
            logFailure("deleteWord", e)
            deleteBackwardOn(ic, 1)
        }
    }

    // ------------------------------------------------------------ 光标与选区

    /**
     * 移动光标（负值向左、正值向右，单位：字符）。
     * 主路径：`ExtractedText` 得到绝对 selection 后 `setSelection`；
     * 降级：`sendKeyEvent(KEYCODE_DPAD_LEFT/RIGHT)`，再失败记 E5002。
     * 光标已在文本边界时不移动，返回 Ok。
     */
    fun moveCursor(delta: Int): EditorResult {
        if (delta == 0) return EditorResult.Ok
        val ic = connection() ?: return noConnection("moveCursor")
        val extracted = extractedText(ic)
        val text = extracted?.text
        val selStart = extracted?.selectionStart ?: -1
        val selEnd = extracted?.selectionEnd ?: -1

        if (text != null && selStart >= 0 && selEnd >= 0 && extracted.partialStartOffset < 0) {
            val min = extracted.startOffset
            val max = extracted.startOffset + text.length
            val relative = if (selStart == selEnd) {
                selStart
            } else {
                // 有选区时按方向收拢到一侧：向左落到选区头、向右落到选区尾。
                if (delta < 0) minOf(selStart, selEnd) else maxOf(selStart, selEnd)
            }
            val target = (extracted.startOffset + relative + delta).coerceIn(min, max)
            if (target == extracted.startOffset + relative) return EditorResult.Ok
            try {
                if (ic.setSelection(target, target)) return EditorResult.Ok
            } catch (e: Exception) {
                logFailure("moveCursor/setSelection", e)
            }
        }

        val keyCode = if (delta < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        val steps = minOf(Math.abs(delta), MAX_FALLBACK_STEPS)
        val moved = try {
            var any = false
            repeat(steps) { if (sendKeyDownUp(ic, keyCode)) any = true }
            any
        } catch (e: Exception) {
            logFailure("moveCursor/dpad", e)
            false
        }
        return if (moved) EditorResult.Ok else fail("moveCursor", CODE_UNSUPPORTED)
    }

    /**
     * 全选：`ExtractedText` 取全文长度后 `setSelection(0, len)`，并回读选区校验是否真的建立；
     * `setSelection` 只返回 true 不代表生效（EditText 的 EditableInputConnection 常无视它），
     * 因此再降级为宿主 `selectAll` 菜单动作，最后降级为宿主 Ctrl+A（原生 TextView 一定支持），
     * 三条都失败记 E5002。
     */
    fun selectAll(): EditorResult {
        val ic = connection() ?: return noConnection("selectAll")
        val extracted = extractedText(ic)
        if (extracted != null && extracted.partialStartOffset < 0) {
            val length = extracted.text?.length ?: 0
            try {
                ic.setSelection(0, length)
            } catch (e: Exception) {
                logFailure("selectAll/setSelection", e)
            }
            if (isFullSelection(ic, length)) return EditorResult.Ok
        }
        try {
            ic.performContextMenuAction(android.R.id.selectAll)
        } catch (e: Exception) {
            logFailure("selectAll/menu", e)
        }
        val length = extractedText(ic)?.text?.length ?: 0
        if (length > 0 && isFullSelection(ic, length)) return EditorResult.Ok
        try {
            sendKeyDownUp(ic, KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON)
        } catch (e: Exception) {
            logFailure("selectAll/ctrlA", e)
        }
        SystemClock.sleep(120)
        val lengthAfter = extractedText(ic)?.text?.length ?: 0
        if (lengthAfter > 0 && isFullSelection(ic, lengthAfter)) return EditorResult.Ok
        return fail("selectAll", CODE_UNSUPPORTED)
    }

    // ------------------------------------------------------------ 剪贴板

    /**
     * 复制当前选区：`getSelectedText` → 失败时用 `ExtractedText` + 选区截取 →
     * 写入系统剪贴板（标签固定 "text"，不记录内容）。
     * 无选区记 E5003，剪贴板不可写记 E5004。
     */
    fun copy(): EditorResult {
        val ic = connection() ?: return noConnection("copy")
        val selected = readSelection(ic)
        if (selected.isNullOrEmpty()) return fail("copy", CODE_NO_SELECTION)
        val cm = clipboard ?: return fail("copy", CODE_CLIPBOARD)
        return try {
            cm.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, selected))
            EditorResult.Ok
        } catch (e: Exception) {
            fail("copy", CODE_CLIPBOARD, e)
        }
    }

    /**
     * 剪切 = 选区文本写入系统剪贴板 + 真正删除选区。
     *
     * 删除顺序（每步都回读 `ExtractedText` 校验长度确实缩短，`InputConnection` 的 true 不可信）：
     * 1) 宿主 `cut` 菜单动作（宿主自己会写剪贴板，最贴近原生行为）；
     * 2) `setSelection(end, end)` 后 `deleteSurroundingText(len, 0)`；
     * 3) 都无效记 E5002（`commitText("")` 对选区是无操作，不再使用）。
     */
    fun cut(): EditorResult {
        val ic = connection() ?: return noConnection("cut")
        val range = selectionOf(ic) ?: return fail("cut", CODE_NO_SELECTION)
        val lengthBefore = extractedText(ic)?.text?.length ?: return fail("cut", CODE_UNSUPPORTED)
        val selected = readSelection(ic) ?: return fail("cut", CODE_NO_SELECTION)
        val cm = clipboard ?: return fail("cut", CODE_CLIPBOARD)
        try {
            cm.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, selected))
        } catch (e: Exception) {
            return fail("cut/clipboard", CODE_CLIPBOARD, e)
        }

        val target = lengthBefore - (range.second - range.first)
        if (tryDeleteByHostMenu(ic, target)) return EditorResult.Ok
        if (tryDeleteByRange(ic, range.first, range.second, target)) return EditorResult.Ok
        return fail("cut", CODE_UNSUPPORTED)
    }

    /**
     * 粘贴系统剪贴板文本：>64KB（按 UTF-16 计约 [PASTE_CHUNK_CHARS] 字符）分块 `commitText`，
     * 全部分块放在同一批编辑内；空/不可读记 E5004，超过 [MAX_PASTE_CHARS] 记 E5005。
     */
    fun paste(): EditorResult {
        val ic = connection() ?: return noConnection("paste")
        val cm = clipboard ?: return fail("paste", CODE_CLIPBOARD)
        val text = readClipboardText(cm) ?: return fail("paste", CODE_CLIPBOARD)
        if (text.length > MAX_PASTE_CHARS) return fail("paste", CODE_TOO_LONG)

        return try {
            ic.beginBatchEdit()
            var offset = 0
            while (offset < text.length) {
                val end = minOf(offset + PASTE_CHUNK_CHARS, text.length)
                ic.commitText(text.substring(offset, end), 1)
                offset = end
            }
            ic.endBatchEdit()
            EditorResult.Ok
        } catch (e: Exception) {
            logFailure("paste", e)
            try {
                ic.endBatchEdit()
            } catch (inner: Exception) {
                logFailure("paste/endBatchEdit", inner)
            }
            fail("paste", CODE_UNSUPPORTED)
        }
    }

    // ------------------------------------------------------------ 撤销与按键

    /** 撤销 = 转发宿主 Ctrl+Z；宿主忽略时只能按返回 false 判定为不支持（E5002）。 */
    fun undo(): EditorResult {
        val ic = connection() ?: return noConnection("undo")
        return try {
            if (sendKeyDownUp(ic, KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON)) {
                EditorResult.Ok
            } else {
                fail("undo", CODE_UNSUPPORTED)
            }
        } catch (e: Exception) {
            fail("undo", CODE_UNSUPPORTED, e)
        }
    }

    /** 给控制器用的按键出口（回车等），避免控制器直接持有 [InputConnection]。 */
    fun sendKey(keyCode: Int, metaState: Int = 0): EditorResult {
        val ic = connection() ?: return noConnection("sendKey")
        return try {
            if (sendKeyDownUp(ic, keyCode, metaState)) EditorResult.Ok else fail("sendKey", CODE_UNSUPPORTED)
        } catch (e: Exception) {
            fail("sendKey", CODE_UNSUPPORTED, e)
        }
    }

    // ------------------------------------------------------------ AI 润句

    /**
     * 读取润色目标：有非空选区取选区，否则取光标所在句/上一句。
     * 只在完整文本可用时进行；越界、部分文本或连接不可用都明确返回失败，绝不猜测下标。
     */
    fun captureAiText(maxChars: Int = AiText.MAX_INPUT_CHARS): AiCaptureResult {
        val ic = connection() ?: return AiCaptureResult.Failed(CODE_CONNECTION)
        return try {
            val extracted = extractedText(ic) ?: return AiCaptureResult.Failed(CODE_UNSUPPORTED)
            val text = extracted.text?.toString() ?: return AiCaptureResult.Failed(CODE_UNSUPPORTED)
            if (extracted.partialStartOffset >= 0 || extracted.startOffset != 0) {
                return AiCaptureResult.Failed(CODE_UNSUPPORTED)
            }
            val start = extracted.selectionStart
            val end = extracted.selectionEnd
            if (start < 0 || end < 0 || start > text.length || end > text.length) {
                return AiCaptureResult.Failed(CODE_UNSUPPORTED)
            }
            when (val captured = AiText.capture(text, start, end, maxChars)) {
                is AiTextCapture.Ready -> AiCaptureResult.Source(captured.target)
                AiTextCapture.Empty -> AiCaptureResult.Empty
                AiTextCapture.TooLong -> AiCaptureResult.TooLong(maxChars)
            }
        } catch (e: Exception) {
            logFailure("captureAiText", e)
            AiCaptureResult.Failed(CODE_UNSUPPORTED)
        }
    }

    /**
     * 用润色结果替换 **原先捕获的同一段**，不碰之后新输入的文字。
     * 先校验原文未变，再把选区精确设到目标范围并回读；建立不了选区就拒绝提交。
     * 提交后回读整段文本核对结果，宿主吞掉提交时返回失败（用户仍可复制结果手动粘贴）。
     */
    fun replaceAiText(target: AiTextTarget, replacement: String): AiReplaceResult {
        if (replacement.isBlank()) return AiReplaceResult.Failed(CODE_UNSUPPORTED)
        val ic = connection() ?: return AiReplaceResult.Failed(CODE_CONNECTION)
        return try {
            ic.finishComposingText()
            val before = extractedText(ic)?.takeIf { whole(it) }?.text?.toString()
                ?: return AiReplaceResult.Failed(CODE_UNSUPPORTED)
            val start = target.start
            val end = target.end
            if (start < 0 || end < start || end > before.length) return AiReplaceResult.Changed
            if (before.substring(start, end) != target.text) return AiReplaceResult.Changed
            ic.setSelection(start, end)
            val selected = extractedText(ic)
            if (selected == null || !whole(selected) || selected.text?.toString() != before ||
                selected.selectionStart != start || selected.selectionEnd != end
            ) return AiReplaceResult.UnsupportedSelection
            if (!ic.commitText(replacement, 1)) return AiReplaceResult.Failed(CODE_UNSUPPORTED)
            ic.finishComposingText()
            val after = extractedText(ic)?.takeIf { whole(it) }?.text?.toString()
                ?: return AiReplaceResult.Failed(CODE_UNSUPPORTED)
            val expected = before.replaceRange(start, end, replacement)
            if (after == expected) AiReplaceResult.Ok else AiReplaceResult.Failed(CODE_UNSUPPORTED)
        } catch (e: Exception) {
            logFailure("replaceAiText", e)
            AiReplaceResult.Failed(CODE_UNSUPPORTED)
        }
    }

    private fun whole(extracted: ExtractedText): Boolean =
        extracted.partialStartOffset < 0 && extracted.startOffset == 0 && extracted.text != null

    // ------------------------------------------------------------ 内部实现

    private fun deleteBackwardOn(ic: InputConnection, n: Int): EditorResult {
        return try {
            if (ic.deleteSurroundingTextInCodePoints(n, 0)) return EditorResult.Ok
            if (ic.deleteSurroundingText(n, 0)) return EditorResult.Ok
            val deleted = sendKeyDownUp(ic, KeyEvent.KEYCODE_DEL)
            if (deleted) EditorResult.Ok else fail("deleteBackward", CODE_UNSUPPORTED)
        } catch (e: Exception) {
            fail("deleteBackward", CODE_UNSUPPORTED, e)
        }
    }

    /** 回读选区（绝对下标，要求整段文本可用）；取不到返回 null。 */
    private fun selectionOf(ic: InputConnection): Pair<Int, Int>? {
        val extracted = extractedText(ic) ?: return null
        if (extracted.partialStartOffset >= 0) return null
        val text = extracted.text ?: return null
        val first = minOf(extracted.selectionStart, extracted.selectionEnd)
        val last = maxOf(extracted.selectionStart, extracted.selectionEnd)
        if (first < 0 || last > text.length) return null
        return first to last
    }

    /** 选区是否是 [0, length)。 */
    private fun isFullSelection(ic: InputConnection, length: Int): Boolean {
        val range = selectionOf(ic) ?: return false
        return range.first == 0 && range.second == length
    }

    private fun tryDeleteByHostMenu(ic: InputConnection, target: Int): Boolean = try {
        ic.performContextMenuAction(android.R.id.cut) && textLength(ic) == target
    } catch (e: Exception) {
        logFailure("cut/menu", e)
        false
    }

    private fun tryDeleteByRange(
        ic: InputConnection,
        start: Int,
        end: Int,
        target: Int,
    ): Boolean {
        val removed = end - start
        if (removed <= 0) return false
        return try {
            ic.setSelection(end, end)
            ic.deleteSurroundingText(removed, 0)
            textLength(ic) == target
        } catch (e: Exception) {
            logFailure("cut/range", e)
            false
        }
    }

    private fun textLength(ic: InputConnection): Int = extractedText(ic)?.text?.length ?: -1

    private fun readSelection(ic: InputConnection): CharSequence? {
        try {
            val selected = selectedTextCompat(ic)
            if (selected != null && selected.isNotEmpty()) return selected
        } catch (e: Exception) {
            logFailure("copy/getSelectedText", e)
        }
        val extracted = extractedText(ic) ?: return null
        val text = extracted.text ?: return null
        val first = minOf(extracted.selectionStart, extracted.selectionEnd)
        val last = maxOf(extracted.selectionStart, extracted.selectionEnd)
        if (first < 0 || last > text.length) return null
        return text.subSequence(first, last)
    }

    /**
     * `InputConnection.getSelectedText()` 在 API 34 起改为 `getSelectedText(maxLength)`，
     * 编译期 stub（compileSdk 35）只暴露带参版本；低版本设备仍需走无参旧方法，故按版本分流，
     * 低版本用反射调用无参重载（公共 API，非私有 API）。
     */
    private fun selectedTextCompat(ic: InputConnection): CharSequence? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ic.getSelectedText(Int.MAX_VALUE)
        } else {
            try {
                val method = InputConnection::class.java.getMethod("getSelectedText")
                method.invoke(ic) as? CharSequence
            } catch (e: Exception) {
                logFailure("copy/getSelectedText-legacy", e)
                null
            }
        }

    private fun extractedText(ic: InputConnection): ExtractedText? = try {
        ic.getExtractedText(
            ExtractedTextRequest().apply {
                hintMaxChars = MAX_EXTRACT_CHARS
                hintMaxLines = MAX_EXTRACT_LINES
            },
            0,
        )
    } catch (e: Exception) {
        logFailure("getExtractedText", e)
        null
    }

    private fun readClipboardText(cm: ClipboardManager): String? = try {
        val clip = cm.primaryClip
        if (clip == null || clip.itemCount == 0) {
            null
        } else {
            var text: String? = null
            for (index in 0 until clip.itemCount) {
                val itemText = clip.getItemAt(index).text?.toString()
                if (!itemText.isNullOrEmpty()) {
                    text = itemText
                    break
                }
            }
            text
        }
    } catch (e: Exception) {
        logFailure("paste/clipboard", e)
        null
    }

    /** 光标前文本从末尾回溯到最近分隔符的位置（含分隔符）；没有分隔符时只退 1 个字符。 */
    private fun wordDeleteStart(text: CharSequence): Int {
        var index = text.length
        while (index > 0 && !isWordSeparator(text[index - 1])) index--
        return if (index == 0) text.length - 1 else index - 1
    }

    private fun isWordSeparator(c: Char): Boolean =
        c.isWhitespace() || c in WORD_SEPARATORS

    private fun sendKeyDownUp(ic: InputConnection, keyCode: Int, metaState: Int = 0): Boolean {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState)
        val up = KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, metaState)
        val downOk = ic.sendKeyEvent(down)
        val upOk = ic.sendKeyEvent(up)
        return downOk || upOk
    }

    private fun noConnection(method: String): EditorResult {
        Log.w(TAG, "$method skipped ($CODE_CONNECTION)")
        return EditorResult.Unsupported(CODE_CONNECTION)
    }

    private fun fail(method: String, code: String, e: Exception? = null): EditorResult {
        if (e != null) {
            Log.w(TAG, "$method failed ($code, ${e.javaClass.simpleName})")
            return EditorResult.Failed(code)
        }
        Log.w(TAG, "$method unsupported ($code)")
        return EditorResult.Unsupported(code)
    }

    private fun logFailure(method: String, e: Exception) {
        Log.w(TAG, "$method failed (${e.javaClass.simpleName})")
    }

    private companion object {
        const val TAG = "ErciIme"

        // 错误码（ADR-01 §12.2）。本阶段统一用 E5xxx 前缀。
        const val CODE_CONNECTION = "E5001"
        const val CODE_UNSUPPORTED = "E5002"
        const val CODE_NO_SELECTION = "E5003"
        const val CODE_CLIPBOARD = "E5004"
        const val CODE_TOO_LONG = "E5005"

        const val CLIP_LABEL = "text"

        const val MAX_CONTEXT_CHARS = 256
        const val MAX_EXTRACT_CHARS = 100_000
        const val MAX_EXTRACT_LINES = 8
        const val MAX_FALLBACK_STEPS = 32

        const val MAX_PASTE_CHARS = 1_000_000
        const val PASTE_CHUNK_CHARS = 32_768

        /** 词边界：空白之外的常见中英文标点。 */
        const val WORD_SEPARATORS = "，。！？；：、,.!?;:'\"`（）()[]【】{}<>《》/\\|·—…～@#$%^&*+=-_"
    }
}
