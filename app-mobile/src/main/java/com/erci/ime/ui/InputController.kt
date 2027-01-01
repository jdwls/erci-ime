package com.erci.ime.ui

import android.os.SystemClock
import android.util.Log
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.Toast
import com.erci.ime.R
import com.erci.ime.editor.EditorResult
import com.erci.ime.editor.EditorSession
import com.erci.ime.editor.AiCaptureResult
import com.erci.ime.editor.AiReplaceResult
import com.erci.engine.CandidateOrderer
import com.erci.engine.ai.AiTextTarget
import com.erci.ime.memory.UserWordStore
import com.erci.ime.ui.voice.PersonalContextStore

/**
 * 拼音缓冲状态机（M1）：字母追加 → LexiconProvider（精确前缀，无命中时离线联想）→ 刷新候选；
 * 点候选 commitText(word) 并清空；空格有候选上屏第一个、否则上屏原拼音；
 * 蓝色回车键直接提交换行字符；退格先删拼音、拼音为空再删正文一个字符；
 * 26 键/9 键切换保留拼音缓冲。
 *
 * M2 增加两层职责：
 *  - 编辑工具条回调（[EditToolbar.Listener]）：每个动作前先把拼音缓冲整体上屏，
 *    再交给 [EditorSession] 执行，避免工具条操作丢字；
 *  - 安全域（密码框）：不查询词库、不刷新候选、不用 setComposingText、不学习，
 *    字母/数字直接 commitText，面板入口在工具条上置灰且被忽略。
 *
 * 所有 InputConnection 调用都按「连接可能为 null / 抛异常」处理，失败只记异常类名
 * （C9：日志不得包含输入内容或候选内容），键盘不崩。
 */
class InputController(
    private val connection: () -> InputConnection?,
    private val candidateBar: CandidateBar,
    private val keyboardView: KeyboardView,
    private val lexiconProvider: LexiconProvider,
    private val editorSession: EditorSession,
    private val openPanel: (PanelKind) -> Unit,
) : KeyboardView.Listener, EditToolbar.Listener, AiInputBridge {

    private val buffer = StringBuilder()
    private val userWords = UserWordStore(keyboardView.context)
    /** 最近手动上屏的中文候选词（最多2个），仅本次输入会话内存；用于拼音候选的上下文重排，不持久化。 */
    private val recentContextWords = ArrayDeque<String>()
    private var candidates: List<String> = emptyList()
    private var composingActive = false

    /** 安全域（密码/敏感输入框）；进入后不联想、不学习、不碰剪贴板。 */
    private var secure = false

    /** T9 同键循环（多击）状态：同一个字母组键在 900ms 内连按则替换末字母。 */
    private var lastT9Group: String? = null
    private var lastT9At = 0L

    /** 中/英状态（键盘布局自己维护；控制器只关心缓冲与候选）。 */
    private var english = false

    /** M13 英文缓冲首字母是否大写（Shift 单次打开的句首大写）；由候选与上屏统一套用。 */
    private var englishInitialUpper = false

    /** 面板内文本框捕获目标；非空时候选、字母和删字都交给它，绝不写入宿主应用。 */
    private var textTarget: PanelTextTarget? = null

    /** M17：当前语音预览是否已写入宿主 composing 区；用于替换/提交/取消，避免留草稿或重复上屏。 */
    private var voiceComposingActive = false
    private var voicePartialText = ""

    init {
        // 候选栏右端 ×：只清空本条组词/字母草稿，已上屏正文与设置不变。
        candidateBar.onClearComposing = {
            if (!secure && textTarget == null) {
                if (buffer.isNotEmpty()) {
                    setComposing("")
                    composingActive = false
                    clearBuffer()
                } else {
                    // 联想态右侧 ×：只收起联想候选，保留已上屏文字。
                    candidateBar.setPreedit(null)
                    candidateBar.setCandidates(emptyList()) { }
                }
            }
        }
    }

    // ------------------------------------------------------------ 键盘回调

    override fun onLetter(letter: Char) {
        if (letter !in 'a'..'z') return
        lastT9Group = null
        if (secure) {
            // 安全域：只做直接上屏，不建 composing、不查词库（避免宿主记录与学习）。
            if (letter.isLetterOrDigit()) commitDirect(letter.toString())
            return
        }
        buffer.append(letter)
        refreshCandidates()
    }

    override fun onT9Key(letters: String) {
        if (letters.isEmpty()) return
        if (secure) {
            commitDirect(letters[0].toString())
            return
        }
        val now = SystemClock.uptimeMillis()
        val cycling = letters == lastT9Group &&
            now - lastT9At <= T9_CYCLE_MS &&
            buffer.isNotEmpty() &&
            letters.indexOf(buffer[buffer.length - 1]) >= 0
        if (cycling) {
            val current = letters.indexOf(buffer[buffer.length - 1])
            buffer.setCharAt(buffer.length - 1, letters[(current + 1) % letters.length])
        } else {
            buffer.append(letters[0])
        }
        lastT9Group = letters
        lastT9At = now
        refreshCandidates()
    }

    override fun onSpace() {
        if (secure) {
            commitDirect(" ")
            return
        }
        if (english) {
            // 英文：空格确认首候选并补一个词间空格；词库无命中时原样上屏缓冲，绝不吞字。
            if (buffer.isNotEmpty()) {
                val word = candidates.firstOrNull() ?: englishCaseLike(buffer.toString())
                commitText("$word ")
                clearBuffer()
            } else {
                commitText(" ")
            }
            recentContextWords.clear()
            return
        }
        when {
            candidates.isNotEmpty() -> {
                val chosen = candidates.first()
                recordPersonalSelection(chosen, null)
                rememberCandidate(chosen)
                commitText(chosen)
                rememberContextWord(chosen)
                clearBuffer()
                showAssociations(chosen)
            }

            buffer.isNotEmpty() -> {
                commitText(buffer.toString())
                clearBuffer()
                recentContextWords.clear()
            }

            else -> { commitText(" "); recentContextWords.clear() }
        }
    }

    override fun onBackspace() {
        lastT9Group = null
        if (secure) {
            editorSession.deleteBackward(1)
            return
        }
        if (buffer.isNotEmpty()) {
            buffer.deleteCharAt(buffer.length - 1)
            if (buffer.isEmpty()) englishInitialUpper = false
            refreshCandidates()
        } else {
            val target = textTarget
            if (target != null) {
                target.deleteBackward()
            } else {
                val result = editorSession.deleteBackward(1)
                report(result)
                if (result is EditorResult.Ok) { recentContextWords.clear(); refreshAssociationsAfterDeletion() }
            }
        }
    }

    /** M39：删除已上屏文字后，从光标前剩余文字找最长可识别锚点，联想随之前移而不是保留旧词。 */
    private fun refreshAssociationsAfterDeletion() {
        if (secure || english || buffer.isNotEmpty()) return
        val tail = editorSession.textBeforeCursor(96).takeLastWhile(::isHan)
        for (len in minOf(tail.length, 8) downTo 1) {
            val anchor = tail.takeLast(len)
            if (lexiconProvider.associate(anchor).isNotEmpty()) {
                showAssociations(anchor)
                return
            }
        }
        candidateBar.setPreedit(null)
        candidateBar.setCandidates(emptyList()) { }
    }

    private fun isHan(c: Char): Boolean = c == '\u3007' || c in '\u3400'..'\u9FFF' || c in '\uF900'..'\uFAFF'

    override fun onDeleteAllBeforeCursor() {
        lastT9Group = null
        if (buffer.isNotEmpty()) {
            setComposing("")
            composingActive = false
            clearBuffer()
        }
        report(editorSession.deleteAllBeforeCursor())
        recentContextWords.clear()
        candidateBar.setPreedit(null)
        candidateBar.setCandidates(emptyList()) { }
    }

    override fun onEnter() {
        if (textTarget != null) {
            finishTextCapture()
            return
        }
        // 有拼音/英文缓冲时先把缓冲原样上屏，再换行，避免用户已输入的内容被丢弃。
        if (buffer.isNotEmpty()) {
            commitText(if (english) englishCaseLike(buffer.toString()) else buffer.toString())
            clearBuffer()
        }
        // M39：换行时一律收起候选联想，不把旧联想词留在新行输入位置。
        candidateBar.setPreedit(null)
        candidateBar.setCandidates(emptyList()) { }
        // M12：右下角蓝键从“搜索”改为“换行”，直接提交换行字符而不触发宿主的搜索/发送动作。
        recentContextWords.clear()
        editorSession.commit("\n")
    }

    /** M25 全屏手写蓝键：宿主声明搜索时执行搜索 action；未完成拼音仍先原样落盘，不丢用户输入。 */
    fun onSearchAction() {
        if (textTarget != null) {
            finishTextCapture()
            return
        }
        if (buffer.isNotEmpty()) {
            val raw = buffer.toString()
            commitText(if (english) englishCaseLike(raw) else raw)
            clearBuffer()
        }
        report(editorSession.performEditorAction(EditorInfo.IME_ACTION_SEARCH))
    }

    override fun onModeSwitch(mode: KeyboardView.Mode) {
        // 布局切换由 KeyboardView 自身完成；这里只清 T9 多击状态，拼音缓冲保留。
        lastT9Group = null
        lastT9At = 0L
    }

    override fun onMoveCursor(delta: Int) {
        if (textTarget != null) return
        // 空格滑移：先把拼音缓冲上屏再移动光标，避免 composing 区间移动导致宿主错乱。
        flushBuffer()
        recentContextWords.clear()
        if (delta != 0) editorSession.moveCursor(delta)
    }

    /**
     * M13 英文模式：字母进入独立英文缓冲并查询 `english_lexicon.bin`，候选栏预览补全词；
     * 空格/点候选提交完整词，继续输入或切换语言时保留原样拼写。安全域仍直输、不查词库。
     */
    override fun onEnglishKey(letter: Char) {
        lastT9Group = null
        lastT9At = 0L
        if (!letter.isLetter()) return
        if (secure) {
            commitDirect(letter.toString())
            return
        }
        if (buffer.isEmpty()) englishInitialUpper = letter.isUpperCase()
        buffer.append(letter.lowercaseChar())
        refreshCandidates()
    }

    /** 中文“分词”键：有候选提交首候选，否则把未完成的拼音原样上屏。 */
    override fun onSegment() {
        if (secure) return
        lastT9Group = null
        lastT9At = 0L
        when {
            candidates.isNotEmpty() -> commitCandidate(candidates.first())
            buffer.isNotEmpty() -> {
                commitText(buffer.toString())
                clearBuffer()
            }
        }
    }

    /** 中/英切换：切换前把未完成的拼音原样上屏，避免丢字或留在 composing。 */
    override fun onLanguageSwitch(english: Boolean) {
        lastT9Group = null
        lastT9At = 0L
        // 先按旧语言把未完成缓冲落盘，再切换状态，避免英文大写/拼音被另一种规则误处理。
        if (!secure) flushBuffer()
        this.english = english
        englishInitialUpper = false
    }

    /** 符号/标点面板点选：先落盘拼音缓冲再上屏；安全域允许直接输入符号但不读面板历史。 */
    override fun onSymbol(text: String) {
        if (text.isEmpty()) return
        lastT9Group = null
        lastT9At = 0L
        if (secure) {
            commitDirect(text)
            return
        }
        flushBuffer()
        commitText(text)
        recentContextWords.clear()
    }

    // ------------------------------------------------------------ 工具条回调

    override fun onDeleteWord() {
        if (textTarget != null) return
        flushBuffer()
        report(editorSession.deleteWord())
        recentContextWords.clear()
    }

    /** M13 编辑工具：删一个字（按宿主/输入法的码点规则，不影响已确认的英文缓冲之外内容）。 */
    override fun onDeleteChar() {
        if (textTarget != null) return
        flushBuffer()
        report(editorSession.deleteBackward(1))
        recentContextWords.clear()
    }

    override fun onUndo() {
        if (textTarget != null) return
        flushBuffer()
        report(editorSession.undo())
        recentContextWords.clear()
    }

    override fun onCopy() {
        if (textTarget != null) return
        flushBuffer()
        report(editorSession.copy())
    }

    override fun onPaste() {
        if (textTarget != null) return
        flushBuffer()
        report(editorSession.paste())
    }

    override fun onSelectAll() {
        if (textTarget != null) return
        flushBuffer()
        report(editorSession.selectAll())
    }

    override fun onCut() {
        if (textTarget != null) return
        flushBuffer()
        report(editorSession.cut())
    }

    override fun onOpenPanel(kind: PanelKind) {
        if (textTarget != null) return
        // 安全域下不打开任何会读历史/剪贴板的面板（ADR §5.6）；纯符号/数字页不含数据，允许输入标点与数字。
        if (secure && kind != PanelKind.SYMBOLS && kind != PanelKind.NUMBERS) {
            toast(R.string.editor_secure_blocked)
            return
        }
        if (!secure) flushBuffer()
        openPanel(kind)
    }

    /**
     * 面板内搜索/常用语输入接管：收起面板回到普通键盘，候选栏持续显示提示与拼音候选。
     * 此期间 onLetter/候选/退格只写 PanelTextTarget；回车键完成并回到原页签。
     */
    override fun onPanelTextTarget(target: PanelTextTarget) {
        if (secure || textTarget != null) return
        keyboardView.closePanel()
        reset()
        textTarget = target
        candidateBar.setCaptureLabel(target.label)
    }

    private fun finishTextCapture() {
        val target = textTarget ?: return
        if (buffer.isNotEmpty()) {
            // 有未选候选时按首候选落字；没有候选就保留原始字母，避免丢输入。
            commitText(candidates.firstOrNull() ?: buffer.toString())
            clearBuffer()
        }
        textTarget = null
        candidateBar.setCaptureLabel(null)
        target.finish()
        keyboardView.reopenClipboardTab(target.tabIndex)
    }

    /** 面板里选中的剪贴板/表情/常用语文本：先清空拼音缓冲再上屏；安全域不接收面板文本。 */
    fun commitFromPanel(text: String) {
        if (text.isEmpty() || secure) return
        flushBuffer()
        report(editorSession.commit(text))
        recentContextWords.clear()
    }

    /**
     * 语音分段结果直接上屏（ADR §7.2）：先把未完成的拼音缓冲落盘，再 commit 本段语音，
     * 不建 composing、段间不补空格；多段连续上屏由服务逐段回调驱动。
     *
     * 词频学习：当前 [LexiconProvider] 只提供只读 lookup（无 learn/写入接口），
     * 这里不做静默的“假学习”，待词库侧补 API 再接（已作为偏差上报）。
     */
    fun commitVoiceText(text: String) {
        if (text.isBlank() || secure) return
        flushBuffer()
        // 先清掉本地 composing 标记；EditorSession.commit 会替换当前 composing 区并结束组词。
        voiceComposingActive = false
        voicePartialText = ""
        report(editorSession.commit(text))
        recentContextWords.clear()
    }

    /** M17 语音边说边写：识别预览直接更新到宿主输入框的 composing 区，而不是只显示在浮层里。 */
    fun showVoicePartial(text: String) {
        if (secure || text.isBlank()) return
        flushBuffer()
        if (voiceComposingActive && voicePartialText == text) return
        val result = editorSession.setVoiceComposing(text)
        if (result is EditorResult.Ok) {
            voiceComposingActive = true
            voicePartialText = text
        } else {
            // 不支持 composing 的宿主安静退回“只显示浮层”，最终段仍由 commitVoiceText 正常上屏，避免每段重复 Toast。
            voiceComposingActive = false
            voicePartialText = ""
        }
    }

    /** 取消/出错/无最终文字：撤回尚未确认的语音预览，不把草稿留在输入框。 */
    fun discardVoicePartial() {
        if (!voiceComposingActive) return
        voiceComposingActive = false
        voicePartialText = ""
        if (!secure) editorSession.cancelVoiceComposing()
    }

    /** 当前是否有真实写入宿主的语音 composing 预览（诊断/边界用）。 */
    fun isVoicePartialComposing(): Boolean = voiceComposingActive

    // ------------------------------------------------------------ AI 润句（文本不写日志）

    override fun captureForAi(): AiUiCapture {
        if (secure) return AiUiCapture.Unavailable("安全输入模式下不读取文本，也不能使用 AI 润色")
        flushBuffer()
        return when (val captured = editorSession.captureAiText()) {
            is AiCaptureResult.Source -> AiUiCapture.Ready(captured.target)
            AiCaptureResult.Empty -> AiUiCapture.Unavailable("当前没有可润色的文字，请把光标放在句子中或先选中一段文字")
            is AiCaptureResult.TooLong -> AiUiCapture.Unavailable(
                "选中的文字超过 ${captured.limit} 字；请选中一句话或缩短到一段短文本",
            )
            is AiCaptureResult.Failed -> AiUiCapture.Unavailable(captureFailureMessage(captured.code))
        }
    }

    override fun replaceForAi(target: AiTextTarget, replacement: String): String? {
        if (secure) return "安全输入模式下不允许改写输入框"
        if (replacement.isBlank()) return "润色结果为空，未改写输入框"
        return when (val replaced = editorSession.replaceAiText(target, replacement)) {
            AiReplaceResult.Ok -> null
            AiReplaceResult.Changed -> "原句已变化，为避免覆盖新内容，请收起后重新点 AI 润句"
            AiReplaceResult.UnsupportedSelection -> "当前输入框不支持安全替换，请点“复制结果”后手动粘贴"
            is AiReplaceResult.Failed -> if (replaced.code == "E5001") {
                "输入连接已断开，请重新点输入框后再试"
            } else {
                "输入框没有接受替换，请点“复制结果”后手动粘贴"
            }
        }
    }

    override fun openAiSettings() {
        keyboardView.onOpenAiSettings?.invoke()
    }

    private fun captureFailureMessage(code: String): String = when (code) {
        "E5005" -> "选中的文字过长，请只选中需要润色的一句或一段短文本"
        else -> "当前输入框不支持读取整段文字；可检查选区后重试，或减少一次处理的范围"
    }

    // ------------------------------------------------------------ 会话状态

    /** Service 在 onStartInputView 调用：切换安全域并清空上一会话的缓冲。 */
    fun onStartInputView(secureInput: Boolean) {
        // 新的宿主输入会话开始：丢弃任何未完成的面板文本捕获，避免旧目标截获新会话的按键。
        textTarget = null
        candidateBar.setCaptureLabel(null)
        reset()
        secure = secureInput
        keyboardView.editToolbar.setPanelEntriesEnabled(!secure)
        // 安全域不读系统剪贴板、也不把密码内容写进剪贴板（ADR §5.6）：
        // 复制/剪切/粘贴三个入口整体禁用，不只是置灰。
        keyboardView.editToolbar.setEnabled(
            EditToolbar.Action.COPY to !secure,
            EditToolbar.Action.CUT to !secure,
            EditToolbar.Action.PASTE to !secure,
        )
        candidateBar.setRestricted(secure)
        if (secure) candidateBar.setCandidates(emptyList()) { }
    }

    /**
     * 宿主 onUpdateSelection 转发。
     *
     * 复制/剪切不再按宿主上报的选区灰显：IME 侧 `setSelection` 不会触发这个回调，
     * 按上报状态灰显会让「全选 → 复制」出现按钮始终不可点的死角；
     * 空选区由 [EditorSession] 回 E5003 提示，这里只记录、不参与可用性。
     */
    @Suppress("UNUSED_PARAMETER")
    fun onUpdateSelection(newSelectionStart: Int, newSelectionEnd: Int) = Unit

    /** 词库异步加载完成时调用（主线程）：有拼音缓冲则补一次查询，避免用户早按的键拿不到候选。 */
    fun refreshIfBuffering() {
        if (!secure && buffer.isNotEmpty()) refreshCandidates()
    }

    /** M17 九键侧列“重输”：只清空当前组词缓冲与候选，不删除宿主已上屏的文字。 */
    override fun onRestartInput() {
        if (secure) return
        // 九键“重输”：不仅清本地候选缓冲，还要撤掉宿主输入框里的未确认拼音 composing 区；
        // 已上屏的正文不动。否则旧拼音会以带下划线的草稿继续留在框里。
        if (composingActive || buffer.isNotEmpty()) {
            runCatching {
                val ic = connection()
                ic?.setComposingText("", 1)
                ic?.finishComposingText()
            }
        }
        clearBuffer()
    }

    /** onFinishInput 时调用：清空拼音缓冲与候选，保留键盘布局。 */
    fun reset() {
        voiceComposingActive = false
        voicePartialText = ""
        recentContextWords.clear()
        buffer.setLength(0)
        candidates = emptyList()
        composingActive = false
        englishInitialUpper = false
        lastT9Group = null
        lastT9At = 0L
        candidateBar.setPreedit(null)
        candidateBar.setCandidates(emptyList()) { }
    }

    // ------------------------------------------------------------ 内部

    /** 工具条操作前的“缓冲先上屏”，保证拼音不丢；安全域下不该有缓冲，直接跳过。 */
    private fun flushBuffer() {
        if (secure) return
        val raw = buffer.toString()
        if (raw.isEmpty()) return
        val text = if (english) englishCaseLike(raw) else raw
        commitText(text)
        clearBuffer()
    }

    /** 英文候选的大小写跟随当前 Shift 状态；句首大写只影响首字母，不污染词库小写 key。 */
    private fun englishCaseLike(word: String): String {
        if (word.isEmpty()) return word
        if (keyboardView.isEnglishUppercase) return word.uppercase()
        if (!englishInitialUpper) return word
        return word[0].uppercaseChar() + word.substring(1)
    }


    private fun refreshCandidates() {
        if (secure) {
            candidates = emptyList()
            candidateBar.setPreedit(null)
            candidateBar.setCandidates(emptyList()) { }
            return
        }
        val prefix = buffer.toString()
        if (prefix.isEmpty()) lexiconProvider.clearCurrentSuggestions()
        candidates = if (prefix.isEmpty()) {
            emptyList()
        } else if (english) {
            lexiconProvider.suggestEnglish(prefix, MAX_CANDIDATES).map { englishCaseLike(it) }
        } else {
            // M34：精确整词组与更长前缀组永不混排。个人次数只在各自组内置顶：
            // 曾用 ru 选过“如果”，再次 ru 仍必须先出如/入/汝等，如果只能在精确组之后。
            // 无精确前缀（zmy 简拼、纠错）时 exact 集为空，个人常用词仍可整体置顶。
            val static = lexiconProvider.suggestWords(prefix, MAX_CANDIDATES)
            val exactWords = lexiconProvider.exactSuggestionWords()
            // M43：单字母时静态表只含单字；个人别名记忆也必须过滤为表内单字，
            // 否则以前用 e 选过的多字词“二级”会重新混入并抢占首候选。
            val singleLetter = prefix.length == 1 && prefix[0] in 'a'..'z'
            val recalled = userWords.suggest(prefix, MAX_CANDIDATES)
            val learned = if (singleLetter) CandidateOrderer.personalForSingleLetter(recalled, static) else recalled
            val merged = (learned + static).distinct()
            val signals = PersonalContextStore.signals(keyboardView.context, recentContextWords.lastOrNull(), prefix)
            CandidateOrderer.arrange(
                merged, exactWords, userWords.usageCounts(),
                previousWords = recentContextWords.toList(), contextScorer = lexiconProvider.contextScorer(),
                staticScores = lexiconProvider.currentStaticScores(),
                personalPairs = signals.pairCounts, personalPinyin = signals.pinyinCounts,
            ).take(MAX_CANDIDATES)
        }
        candidateBar.setPreedit(
            when {
                prefix.isEmpty() -> null
                english -> englishCaseLike(prefix)
                else -> prefix
            },
        )
        candidateBar.setCandidates(candidates) { word -> commitCandidate(word) }
        // 捕获态只在候选栏显示拼音，不向宿主下发 composing 文本。
        if (textTarget == null) updateComposing()
    }

    private fun updateComposing() {
        val raw = buffer.toString()
        val text = if (english) englishCaseLike(raw) else raw
        if (text.isEmpty()) {
            if (composingActive) {
                setComposing("")
                composingActive = false
            }
        } else {
            setComposing(text)
            composingActive = true
        }
    }

    private fun setComposing(text: String) {
        runCatching { connection()?.setComposingText(text, 1) }
            .onFailure { Log.w(TAG, "setComposingText failed (${it.javaClass.simpleName})") }
    }

    private fun commitCandidate(word: String) {
        recordPersonalSelection(word, null)
        rememberCandidate(word)
        commitText(word)
        rememberContextWord(word)
        clearBuffer()
        showAssociations(word)
    }

    /** M30 选词记忆：单字、单词、全拼、简拼（zmy→怎么样）都学实际输入别名；安全域/英文/捕获态不学。 */
    private fun rememberCandidate(word: String) {
        if (secure || english || textTarget != null) return
        val p = buffer.toString()
        if (p.length in 1..48 && word.length in 1..16 && word.all { it == '\u3007' || it in '\u3400'..'\u9FFF' || it in '\uF900'..'\uFAFF' }) {
            // M32：同时记实际输入串和词库中的真实拼音，使 w 能召回曾用 wo 选过的“我”。
            userWords.learn(p, word, lexiconProvider.pinyinOfCurrentSuggestion(word))
        }
    }

    /** M18 词语联想：提交中文词后显示离线派生出的后续词；点选即续写并继续联想。 */
    private fun showAssociations(anchor: String) {
        if (secure || english || textTarget != null || buffer.isNotEmpty()) return
        val next = lexiconProvider.associate(anchor)
        if (next.isEmpty()) {
            candidateBar.setPreedit(null)
            candidateBar.setCandidates(emptyList()) { }
            return
        }
        candidateBar.setPreedit(null)
        candidateBar.setCandidates(next) { word ->
            // M39：联想续写也是主动选词，计入个人词频，记忆页可见并可参与后续置顶。
            recordPersonalSelection(word, "")
            userWords.learnAssociation(word)
            commitText(word)
            rememberContextWord(word)
            clearBuffer()
            showAssociations(word)
        }
    }

    /** M18 本地记忆显式填充：结束当前拼音 composing，用记忆值替换关键词；密码不写日志。 */
    fun fillMemory(value: String, replaceBefore: Int, password: Boolean) {
        if (value.isEmpty()) return
        buffer.setLength(0)
        candidates = emptyList()
        composingActive = false
        englishInitialUpper = false
        voiceComposingActive = false
        voicePartialText = ""
        candidateBar.setPreedit(null)
        candidateBar.setCandidates(emptyList()) { }
        val result = editorSession.replaceRecent(replaceBefore, value)
        recentContextWords.clear()
        report(result)
        if (result is EditorResult.Ok && !password) showAssociations(value)
    }

    /** 统一入口：捕获面板文本时只写入面板输入框；否则走 EditorSession（失败只剩错误码，C9 不记文本）。 */
    private fun commitText(text: String) {
        val target = textTarget
        if (target != null) target.append(text) else editorSession.commit(text)
    }

    /**
     * 个人自适应加密小统计：只记人工/空格接受的中文候选及当时有效的前词/拼音。
     * association 时可传 pinyinOverride=null；安全域/英文/面板捕获/语音不学习。
     */
    private fun recordPersonalSelection(word: String, pinyinOverride: String?) {
        if (secure || english || textTarget != null) return
        if (word.length !in 1..16 || !word.all(::isHan)) return
        val typed = pinyinOverride ?: buffer.toString().takeIf { it.length in 1..32 && it.all { c -> c in 'a'..'z' } }
        runCatching { PersonalContextStore.learn(keyboardView.context, recentContextWords.lastOrNull(), typed, word) }
            .onFailure { Log.w(TAG, "personal context learn unavailable (${it.javaClass.simpleName})") }
    }

    /** 只把已上屏的中文候选记作后续词上下文；非中文/普通字母/标点或面板文本会断开上下文。 */
    private fun rememberContextWord(word: String) {
        if (word.length !in 1..12 || !word.all(::isHan)) { recentContextWords.clear(); return }
        if (recentContextWords.size == 2) recentContextWords.removeFirst()
        recentContextWords.addLast(word)
    }

    /** 安全域的直接上屏：不经 composing，也不刷新候选。 */
    private fun commitDirect(text: String) {
        editorSession.commit(text)
    }

    private fun clearBuffer() {
        buffer.setLength(0)
        candidates = emptyList()
        composingActive = false
        englishInitialUpper = false
        lastT9Group = null
        lastT9At = 0L
        candidateBar.setPreedit(null)
        candidateBar.setCandidates(emptyList()) { }
    }

    /** 只对失败/不支持给提示；成功静默。 */
    private fun report(result: EditorResult) {
        when (result) {
            EditorResult.Ok -> Unit
            is EditorResult.Unsupported -> toast(
                if (result.code == CODE_SELECTION_EMPTY) R.string.editor_no_selection else R.string.editor_unsupported,
            )

            is EditorResult.Failed -> toast(
                when (result.code) {
                    CODE_SELECTION_EMPTY -> R.string.editor_no_selection
                    CODE_CLIPBOARD -> R.string.editor_clipboard_unavailable
                    CODE_TOO_LONG -> R.string.editor_text_too_long
                    else -> R.string.editor_unsupported
                },
            )
        }
    }

    private fun toast(resId: Int) {
        Toast.makeText(keyboardView.context, resId, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val TAG = "ErciIme"
        // M39：精确拼音同音字可能超过30个，提高总容量保证同音单字/整词组优先完整展示，再给前缀词余量。
        const val MAX_CANDIDATES = 128
        const val T9_CYCLE_MS = 900L
        const val CODE_SELECTION_EMPTY = "E5003"
        const val CODE_CLIPBOARD = "E5004"
        const val CODE_TOO_LONG = "E5005"
    }
}
