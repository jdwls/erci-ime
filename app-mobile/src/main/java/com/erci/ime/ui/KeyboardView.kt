package com.erci.ime.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.erci.ime.R
import com.erci.ime.feedback.Haptics
import com.erci.ime.handwriting.InkPoint
import com.erci.ime.panel.clipboard.ClipboardPanel
import com.erci.ime.panel.emoji.EmojiPanel
import com.erci.ime.ui.theme.GlassBackdropDrawable
import com.erci.ime.ui.theme.ThemeMode
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository

/**
 * 键盘主体（高 224dp；打开面板时由宿主扩到整高 276dp 并隐藏候选栏，面板淡入上移）。
 *
 * 26 键采用自定义圆角键帽：Q/W/E… 白键带右上数字角标，Shift 键在中文态显示“分词”，
 * 底部为 符号 / 123（直达数字页）/ 标点 / 宽空格（点按=空格，长按=语音）/ 中英 / 蓝色换行。
 * 9 键数字字母布局经候选栏键盘图标（或工具面板“键盘选择”）切换。
 *
 * M14 首页 26 键直接手写：不设独立模式。轻点键帽照常打字；按住后手指滑动超过阈值时，
 * 会自动取消键帽按压、把轨迹作为透明墨迹写在现有 26 键之上，停笔后候选显示在顶部候选栏。
 * 9 键与安全域不接管滑动，仍为纯按键。
 *
 * 输入法业务全部在 [InputController] 与宿主 Service：这里仅把按键/面板动作转成 [Listener] 回调。
 * 编辑工具以独立面板 [editToolbar] 呈现（讯飞风格大按钮布局）。
 */
class KeyboardView(context: Context) : FrameLayout(context) {

    enum class Mode { QWERTY26, T9 }

    interface Listener {
        fun onLetter(letter: Char)
        fun onT9Key(letters: String)
        fun onSpace()
        fun onBackspace()
        /** 删除键按住上滑：清空光标前的全部内容；默认退回单删以兼容其它实现。 */
        fun onDeleteAllBeforeCursor() { onBackspace() }
        fun onEnter()
        fun onModeSwitch(mode: Mode)
        fun onMoveCursor(delta: Int)

        /** 英文模式字母（保留大小写）直接上屏。 */
        fun onEnglishKey(letter: Char)

        /** 中文“分词”：提交首候选或原拼音；英文模式不走这里。 */
        fun onSegment()

        /** 中/英切换；参数 true 表示进入英文直输。 */
        fun onLanguageSwitch(english: Boolean)

        /** 标点/符号面板点选。 */
        fun onSymbol(text: String)

        /** 打开符号/工具/编辑等面板；安全域与模式判断由控制器负责。 */
        fun onOpenPanel(kind: PanelKind)

        /** 面板内搜索框/常用语输入框请求接管打字。 */
        fun onPanelTextTarget(target: PanelTextTarget)

        /** M17 九键右列“重输”：清空当前九键组词缓冲，不删除宿主里已经上屏的文字。 */
        fun onRestartInput()
    }

    var listener: Listener? = null
    var panelCommitListener: ((String) -> Unit)? = null
    var onPanelStateChanged: ((Boolean) -> Unit)? = null
    var onVoiceRequest: (() -> Unit)? = null
    var onVoiceHoldStart: (() -> Unit)? = null
    var onVoiceHoldEnd: (() -> Unit)? = null
    var onOpenSettings: (() -> Unit)? = null
    var onOpenAiRequested: (() -> Unit)? = null
    var onOpenAiSettings: (() -> Unit)? = null
    var onCollapseRequested: (() -> Unit)? = null
    var onQuickToolbarChanged: (() -> Unit)? = null
    var panelsAllowed: Boolean = true

    /** M13：英文 Shift 状态只影响候选与上屏的大小写，不改变词库小写检索键。 */
    val isEnglishUppercase: Boolean get() = english && mode == Mode.QWERTY26 && upperCase

    /** M14 手写状态输出给宿主候选栏：识别中/失败提示、候选列表、回到空闲。 */
    var onHandwritingStatus: ((String) -> Unit)? = null
    var onHandwritingCandidates: ((List<String>, (String) -> Unit) -> Unit)? = null
    var onHandwritingIdle: (() -> Unit)? = null
    var onKeyboardSizeChanged: (() -> Unit)? = null
    /** M24：全屏手写由输入法服务在同一输入法窗口内展开，不再另建需要系统授权的悬浮窗。 */
    var onFullscreenHandwritingRequested: (() -> Unit)? = null

    /** 首页 26 键直接手写的识别/墨迹控制器；不依赖任何“手写模式”开关。 */
    private val homeHandwriting: HomeHandwritingController = HomeHandwritingController(
        context,
        onCommit = { text -> panelCommitListener?.invoke(text) },
        onStatus = { text -> onHandwritingStatus?.invoke(text) },
        onCandidates = { words, pick -> onHandwritingCandidates?.invoke(words, pick) },
        onIdle = { onHandwritingIdle?.invoke() },
    )

    /** 编辑工具面板（讯飞风格大按钮）：安全域设置仍由控制器通过它下发。 */
    val editToolbar: EditPanelView = EditPanelView(context)

    var mode: Mode = Mode.QWERTY26
        private set

    var english: Boolean = false
        private set

    private var upperCase = false
    private var listening = false
    private var palette: ThemePalette = ThemeRepository.current(context)
    private val density = resources.displayMetrics.density

    private val keyColumn: LinearLayout
    private val panelHost: FrameLayout
    /** M19：键盘内尺寸调节层；存在时覆盖键区，选择档位立即回调宿主应用缩放。 */
    private var resizeOverlay: View? = null
    /** M19：26/9 键长按候选浮层（按主键定位，点击某变体才上屏）。 */
    private var keyPopupLayer: FrameLayout? = null
    /** M39：字母长按弹卡的变体单元格，手指滑动时实时命中并高亮，抬起即选。 */
    private var popupCells: List<Pair<TextView, String>> = emptyList()
    private var popupHighlight = -1
    private val keyViews = ArrayList<KeyView>()
    private val letterKeys = ArrayList<Pair<KeyView, Char>>()
    private val letterHints = HashMap<Char, String>()
    private var shiftKey: KeyView? = null
    private var commaKey: KeyView? = null
    private var periodKey: KeyView? = null
    private var spaceKey: KeyView? = null

    private var clipboardPanel: ClipboardPanel? = null
    private var emojiPanel: EmojiPanel? = null
    private var currentPanel: PanelKind? = null

    /** 混合触摸判定：DOWN 先照常给键帽；移动超过阈值后才转入 [homeHandwriting]。 */
    private var hybridWatch = false
    private var hybridCapturing = false
    private var hybridDownX = 0f
    private var hybridDownY = 0f
    private val hybridPoints = ArrayList<InkPoint>()
    // M31：普通点按常有 8–12dp 手指抖动；旧 10dp 太容易把字母点击截成手写。
    // 18dp 仍是明确的滑动笔势，点按/滑错字母键不触发，真正在键盘上书写不受影响。
    private val hybridSlopPx: Float = maxOf(
        ViewConfiguration.get(context).scaledTouchSlop.toFloat() * 1.5f,
        dpFloat(18f),
    )

    private val themeListener = ThemeRepository.Listener { next -> applyPalette(next) }

    val isPanelOpen: Boolean get() = currentPanel != null
    val currentPanelKind: PanelKind? get() = currentPanel

    init {
        // M9：钥匙区不自己铺底色，磨砂薄板、柔光和高光只在输入法根部画一遍，
        // 半透明键帽、候选胶囊和工具气泡都叠在同一张玻璃上。
        setBackgroundColor(Color.TRANSPARENT)
        editToolbar.onClose = { closePanel() }
        keyColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(5), dp(5), dp(5), dp(5))
            setBackgroundColor(Color.TRANSPARENT)
        }
        addView(keyColumn, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // 透明墨迹层：夹在键帽与面板宿主之间，不接收触摸、不挡按键。
        addView(homeHandwriting.overlay, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        panelHost = FrameLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            visibility = GONE
            // 面板铺满键盘区；空白处也必须吃掉触摸，避免点击漏到下层键盘误上屏字符。
            isClickable = true
        }
        addView(panelHost, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        rebuild()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ThemeRepository.addListener(themeListener)
        applyPalette(ThemeRepository.current(context))
    }

    override fun onDetachedFromWindow() {
        ThemeRepository.removeListener(themeListener)
        super.onDetachedFromWindow()
    }

    private companion object {
        const val HOLD_REPEAT_MS = 70L
    }

    private fun applyPalette(next: ThemePalette) {
        palette = next
        setBackgroundColor(Color.TRANSPARENT)
        keyColumn.setBackgroundColor(Color.TRANSPARENT)
        panelHost.setBackgroundColor(Color.TRANSPARENT)
        keyViews.forEach { it.applyPalette(next) }
    }

    // ------------------------------------------------------------ 键盘重建

    private fun rebuild() {
        dismissKeyPopup()
        // 布局/语言/字号变化后旧笔画坐标不再可靠；先丢弃未提交的手写状态。
        homeHandwriting.cancelAll()
        keyViews.clear()
        letterKeys.clear()
        letterHints.clear()
        shiftKey = null
        commaKey = null
        periodKey = null
        spaceKey = null
        keyColumn.removeAllViews()
        if (mode == Mode.QWERTY26) buildQwerty() else buildT9()
        keyViews.forEach { it.applyPalette(palette) }
        spaceKey?.setListening(listening)
    }

    private fun newRow(weight: Float = 1f): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, weight)
    }

    private fun addGapRow() {
        keyColumn.addView(View(context), LinearLayout.LayoutParams(1, dp(4)))
    }

    private fun addKey(row: LinearLayout, key: KeyView, weight: Float) {
        key.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight).apply {
            if (row.childCount > 0) marginStart = dp(3)
        }
        row.addView(key)
        keyViews += key
    }

    private fun click(key: KeyView, action: () -> Unit) {
        key.setOnClickListener {
            Haptics.tap(context)
            action()
        }
    }

    /**
     * M32 删除键：轻点删一个，按住超过系统长按时长后先删一个，再按固定节拍连续删直到松手/取消/离开窗口。
     * 长按后抬起不再补发一次普通点击；重复作用于拼音缓冲时先逐字清空，再连续删除宿主光标前正文。
     */
    private fun bindHoldBackspace(key: KeyView, action: () -> Unit) {
        key.setOnClickListener { Haptics.tap(context); action() }
        key.isHapticFeedbackEnabled = false
        var holding = false
        var slidUp = false
        var downY = 0f
        val repeat = object : Runnable {
            override fun run() {
                if (!holding || key.parent == null) return
                action()
                key.postDelayed(this, HOLD_REPEAT_MS)
            }
        }
        val start = Runnable {
            if (!key.isPressed) return@Runnable
            holding = true
            Haptics.longPress(context)
            action()
            key.postDelayed(repeat, HOLD_REPEAT_MS)
        }
        key.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    holding = false
                    slidUp = false
                    downY = event.y
                    view.removeCallbacks(repeat)
                    view.removeCallbacks(start)
                    view.postDelayed(start, ViewConfiguration.getLongPressTimeout().toLong())
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    // 长按已进入连续删后，再明显向上滑：立即清空光标前所有内容，停止剩余重复删除。
                    if (holding && !slidUp && downY - event.y > dp(28)) {
                        slidUp = true
                        holding = false
                        view.removeCallbacks(repeat)
                        Haptics.longPress(context)
                        listener?.onDeleteAllBeforeCursor()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    view.removeCallbacks(repeat)
                    view.removeCallbacks(start)
                    val wasHolding = holding
                    holding = false
                    view.isPressed = false
                    if (!wasHolding && !slidUp) view.performClick()
                    slidUp = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.removeCallbacks(repeat)
                    view.removeCallbacks(start)
                    holding = false
                    slidUp = false
                    view.isPressed = false
                    true
                }
                else -> true
            }
        }
        key.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                holding = false
                v.removeCallbacks(repeat)
                v.removeCallbacks(start)
                v.isPressed = false
            }
        })
    }

    /**
     * M13：26 键字母长按输入键面右上角的相关数字/符号（与提示一致）。
     * 使用标准 OnLongClick 并在返回 true 后吃掉 click，避免长按后再误上屏一个字母；
     * 数字/符号仍经 InputController.onSymbol 走现有缓冲落盘与安全域逻辑。
     */
    private fun applyLetterPopupPick(ch: Char, hint: String, picked: String) {
        when {
            picked == hint -> listener?.onSymbol(hint)
            english -> listener?.onEnglishKey(picked[0])
            picked[0].isUpperCase() -> {
                toggleLanguage()
                listener?.onEnglishKey(picked[0])
            }
            else -> listener?.onLetter(ch)
        }
    }

    private fun bindLetter(key: KeyView, ch: Char, hint: String?) {
        click(key) { handleLetter(ch) }
        if (hint == null) return
        letterHints[ch] = hint
        key.contentDescription = context.getString(R.string.key_letter_long_press, ch.toString(), hint)
        // M39：长按出现“大写/角标/小写”后不抬手，继续滑动到目标格实时高亮，松开即选择。
        key.isHapticFeedbackEnabled = false
        var choicesOpen = false
        val open = Runnable {
            if (!key.isPressed) return@Runnable
            choicesOpen = true
            suppressHybridForLongPress()
            Haptics.longPress(context)
            showKeyPopup(key, listOf(ch.uppercaseChar().toString(), hint, ch.toString()), 1) { picked -> applyLetterPopupPick(ch, hint, picked) }
        }
        key.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true; choicesOpen = false; view.removeCallbacks(open)
                    view.postDelayed(open, ViewConfiguration.getLongPressTimeout().toLong()); true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (choicesOpen) updatePopupDrag(event.rawX, event.rawY)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    view.removeCallbacks(open); view.isPressed = false
                    if (choicesOpen) {
                        choicesOpen = false
                        val picked = popupValueAt(event.rawX, event.rawY)
                        dismissKeyPopup()
                        if (picked != null) { Haptics.tap(context); applyLetterPopupPick(ch, hint, picked) }
                    } else {
                        view.performClick()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.removeCallbacks(open); view.isPressed = false
                    if (choicesOpen) { choicesOpen = false; dismissKeyPopup() }
                    true
                }
                else -> true
            }
        }
    }

    private fun popupIndexAt(rawX: Float, rawY: Float): Int {
        if (popupCells.isEmpty()) return -1
        val loc = IntArray(2)
        for ((index, pair) in popupCells.withIndex()) {
            pair.first.getLocationInWindow(loc)
            val cell = pair.first
            if (rawX >= loc[0] - dp(2) && rawX <= loc[0] + cell.width + dp(2) &&
                rawY >= loc[1] - dp(18) && rawY <= loc[1] + cell.height + dp(18)) return index
        }
        return -1
    }

    private fun popupValueAt(rawX: Float, rawY: Float): String? = popupIndexAt(rawX, rawY).let { if (it >= 0) popupCells[it].second else null }

    private fun paintPopupCell(cell: TextView, selected: Boolean) {
        cell.setTextColor(if (selected) palette.accentText else palette.panelText)
        cell.background = if (selected) GradientDrawable().apply { cornerRadius = dpFloat(14f); setColor(palette.accent) } else null
    }

    private fun updatePopupDrag(rawX: Float, rawY: Float) {
        val next = popupIndexAt(rawX, rawY)
        if (next < 0 || next == popupHighlight) return
        popupCells.getOrNull(popupHighlight)?.first?.let { paintPopupCell(it, false) }
        popupHighlight = next
        popupCells.getOrNull(next)?.first?.let { paintPopupCell(it, true); Haptics.tap(context) }
    }

    /**
     * 宽空格：轻点仍提交空格/候选；按住达到系统长按时长后开启语音，松开（或手势取消/视图被移除）
     * 立即回调停止。语音期间不触发 click，不因移动手指误送上一个空格。
     */
    private fun bindVoiceSpace(space: KeyView) {
        click(space) { listener?.onSpace() }
        space.isHapticFeedbackEnabled = false
        var longActive = false
        val hold = Runnable {
            longActive = true
            // 语音面板打开会临时去掉根 padding，同一次按住手势的相对坐标会变化；
            // 在此之前就退出混合手写监视，避免把布局位移误收成一条手写墨迹。
            suppressHybridForLongPress()
            Haptics.longPress(context)
            onVoiceHoldStart?.invoke()
        }
        space.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    longActive = false
                    view.isPressed = true
                    view.removeCallbacks(hold)
                    view.postDelayed(hold, android.view.ViewConfiguration.getLongPressTimeout().toLong())
                    true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    view.removeCallbacks(hold)
                    view.isPressed = false
                    if (longActive) {
                        longActive = false
                        onVoiceHoldEnd?.invoke()
                    } else {
                        view.performClick()
                    }
                    true
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    view.removeCallbacks(hold)
                    view.isPressed = false
                    if (longActive) {
                        longActive = false
                        onVoiceHoldEnd?.invoke()
                    }
                    true
                }
                else -> true
            }
        }
        space.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit

            override fun onViewDetachedFromWindow(v: View) {
                v.removeCallbacks(hold)
                v.isPressed = false
                if (longActive) {
                    longActive = false
                    onVoiceHoldEnd?.invoke()
                }
            }
        })
    }

    private fun buildQwerty() {
        // 第 1 行：q..p，右上角数字角标 1..0。
        val row1 = newRow()
        "qwertyuiop".forEachIndexed { i, ch ->
            val hint = ('1' + i).toString()
            val key = KeyView(context, ch.toString(), KeyStyle.LETTER, hint = hint)
            bindLetter(key, ch, hint)
            letterKeys += key to ch
            addKey(row1, key, 1f)
        }
        keyColumn.addView(row1)
        addGapRow()

        // 第 2 行：a..l，居中缩进半个键宽。
        val row2 = newRow().apply {
            setPadding(dp(18), 0, dp(18), 0)
        }
        val hints2 = listOf("~", "!", "@", "#", "$", "%", "&", "*", "?")
        "asdfghjkl".forEachIndexed { i, ch ->
            val key = KeyView(context, ch.toString(), KeyStyle.LETTER, hint = hints2[i])
            bindLetter(key, ch, hints2[i])
            letterKeys += key to ch
            addKey(row2, key, 1f)
        }
        keyColumn.addView(row2)
        addGapRow()

        // 第 3 行：分词/大小写 + z..m + 退格。
        val row3 = newRow()
        val shift = KeyView(
            context,
            if (english) (if (upperCase) "小写" else "大写") else context.getString(R.string.key_segment),
            KeyStyle.FUNCTION,
            primarySizeSp = 14f,
            desc = if (english) null else context.getString(R.string.key_segment_desc),
        )
        click(shift) { onShiftClicked() }
        shiftKey = shift
        addKey(row3, shift, 1.5f)
        val hints3 = listOf("(", ")", "-", "_", ":", ";", "/")
        "zxcvbnm".forEachIndexed { i, ch ->
            val label = if (english && upperCase) ch.uppercaseChar().toString() else ch.toString()
            val key = KeyView(context, label, KeyStyle.LETTER, hint = hints3[i])
            bindLetter(key, ch, hints3[i])
            letterKeys += key to ch
            addKey(row3, key, 1f)
        }
        val backspace = KeyView(context, style = KeyStyle.FUNCTION, glyph = Glyph.BACKSPACE, glyphSizeDp = 25, desc = context.getString(R.string.key_backspace))
        bindHoldBackspace(backspace) { dispatchBackspace() }
        addKey(row3, backspace, 1.5f)
        keyColumn.addView(row3)
        addGapRow()

        // 第 4 行：符号、123（数字页）、标点、宽空格（长按语音）、中/英、换行。
        val row4 = newRow()
        val symbols = KeyView(context, context.getString(R.string.key_symbols), KeyStyle.FUNCTION, primarySizeSp = 14f)
        click(symbols) { listener?.onOpenPanel(PanelKind.SYMBOLS) }
        addKey(row4, symbols, 1.2f)

        val digits = KeyView(context, "123", KeyStyle.FUNCTION, primarySizeSp = 15f, desc = context.getString(R.string.key_numbers))
        digits.setOnClickListener {
            // 数字页是与字母键盘不同的模式，用更饱满的确认触感反馈这一次切换。
            Haptics.longPress(context)
            listener?.onOpenPanel(PanelKind.NUMBERS)
        }
        addKey(row4, digits, 0.9f)

        val comma = KeyView(context, if (english) "," else "，", KeyStyle.LETTER, primarySizeSp = 21f)
        click(comma) { listener?.onSymbol(if (english) "," else "，") }
        commaKey = comma
        addKey(row4, comma, 0.9f)

        val space = KeyView(
            context,
            style = KeyStyle.LETTER,
            glyph = Glyph.MIC,
            glyphSizeDp = 25,
            desc = context.getString(R.string.key_space_voice),
        )
        bindVoiceSpace(space)
        spaceKey = space
        addKey(row4, space, 2.6f)

        val period = KeyView(context, if (english) "." else "。", KeyStyle.LETTER, primarySizeSp = 21f)
        click(period) { listener?.onSymbol(if (english) "." else "。") }
        periodKey = period
        addKey(row4, period, 0.9f)

        val lang = KeyView(context, "中/英", KeyStyle.FUNCTION, primarySizeSp = 14f, desc = context.getString(R.string.key_language))
        click(lang) { toggleLanguage() }
        addKey(row4, lang, 1.1f)

        val newline = KeyView(
            context,
            context.getString(R.string.key_newline),
            KeyStyle.ENTER,
            primarySizeSp = 16f,
            desc = context.getString(R.string.key_newline_desc),
        )
        click(newline) { listener?.onEnter() }
        addKey(row4, newline, 1.25f)
        keyColumn.addView(row4)
    }

    private fun buildT9() {
        // M17 九键（对齐用户提供的小米 T9 截图）：
        // 左列 ，。？！ 标点；中间 3×3（键右上角小数字 1..9，键面 @#/ABC…WXYZ）；右列 ⌫/重输/0；
        // 底行 符号 / 123 / 宽空格(长按语音) / 中英 / 蓝色换行。顶部候选栏由宿主保留。
        val topBody = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 3f)
        }
        val punct = T9SideColumnView(
            context,
            listOf("，", "。", "?", "！").map { T9SideItem(label = it, desc = it) },
        ) { item -> listener?.onSymbol(item.label) }
        topBody.addView(punct, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.82f))

        val center = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val groups = listOf(
            "1" to ("@#" to ""), "2" to ("ABC" to "abc"), "3" to ("DEF" to "def"),
            "4" to ("GHI" to "ghi"), "5" to ("JKL" to "jkl"), "6" to ("MNO" to "mno"),
            "7" to ("PQRS" to "pqrs"), "8" to ("TUV" to "tuv"), "9" to ("WXYZ" to "wxyz"),
        )
        for (r in 0 until 3) {
            val row = newRow()
            row.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                if (r > 0) topMargin = dp(4)
            }
            for (c in 0 until 3) {
                val (digit, face) = groups[r * 3 + c]
                val (caption, letters) = face
                val key = KeyView(
                    context,
                    primary = caption,
                    style = KeyStyle.LETTER,
                    hint = digit,
                    primarySizeSp = if (caption.length >= 3) 18f else 19f,
                    desc = if (letters.isEmpty()) "$digit @#" else "$digit $caption",
                )
                click(key) {
                    if (letters.isEmpty()) listener?.onOpenPanel(PanelKind.SYMBOLS) else listener?.onT9Key(letters)
                }
                // M19 九键长按也弹出变体卡：数字 + 本键各字母；点哪个输入哪个，轻点仍为整组。
                key.setOnLongClickListener {
                    suppressHybridForLongPress()
                    Haptics.longPress(context)
                    val variants = if (letters.isEmpty()) listOf("@#", digit) else letters.map { it.uppercaseChar().toString() } + digit
                    showKeyPopup(key, variants, if (letters.isEmpty()) 1 else variants.lastIndex) { picked ->
                        when {
                            picked == "@#" -> listener?.onOpenPanel(PanelKind.SYMBOLS)
                            picked == digit -> listener?.onSymbol(digit)
                            else -> listener?.onT9Key(picked.lowercase())
                        }
                    }
                    true
                }
                addKey(row, key, 1f)
            }
            center.addView(row)
        }
        topBody.addView(
            center,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 3f).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            },
        )

        val funcs = T9SideColumnView(
            context,
            listOf(
                T9SideItem(glyph = Glyph.BACKSPACE, desc = context.getString(R.string.key_backspace)),
                T9SideItem(label = context.getString(R.string.t9_restart), desc = context.getString(R.string.t9_restart)),
                T9SideItem(label = "0", desc = "0"),
            ),
            repeatOnHold = { it.glyph == Glyph.BACKSPACE },
        ) { item ->
            when {
                item.glyph == Glyph.BACKSPACE -> dispatchBackspace()
                item.label == context.getString(R.string.t9_restart) -> listener?.onRestartInput()
                item.label.isNotEmpty() -> listener?.onSymbol(item.label)
            }
        }
        topBody.addView(funcs, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.82f))
        keyColumn.addView(topBody)
        addGapRow()

        val row4 = newRow()
        val symbols = KeyView(context, context.getString(R.string.key_symbols), KeyStyle.FUNCTION, primarySizeSp = 14f)
        click(symbols) { listener?.onOpenPanel(PanelKind.SYMBOLS) }
        addKey(row4, symbols, 1.2f)
        val digits = KeyView(context, "123", KeyStyle.FUNCTION, primarySizeSp = 15f, desc = context.getString(R.string.key_numbers))
        digits.setOnClickListener {
            Haptics.longPress(context)
            listener?.onOpenPanel(PanelKind.NUMBERS)
        }
        addKey(row4, digits, 0.9f)
        val space = KeyView(
            context,
            style = KeyStyle.LETTER,
            glyph = Glyph.MIC,
            glyphSizeDp = 25,
            desc = context.getString(R.string.key_space_voice),
        )
        bindVoiceSpace(space)
        spaceKey = space
        addKey(row4, space, 2.6f)
        val lang = KeyView(context, "中/英", KeyStyle.FUNCTION, primarySizeSp = 14f, desc = context.getString(R.string.key_language))
        click(lang) { toggleLanguage() }
        addKey(row4, lang, 1.1f)
        val newline = KeyView(
            context,
            context.getString(R.string.key_newline),
            KeyStyle.ENTER,
            primarySizeSp = 16f,
            desc = context.getString(R.string.key_newline_desc),
        )
        click(newline) { listener?.onEnter() }
        addKey(row4, newline, 1.25f)
        keyColumn.addView(row4)
    }

    // ------------------------------------------------------------ 键位动作

    /** 手写草稿优先：有待确认墨迹时先按笔撤回；空闲时才是普通删字（含已上屏的文本）。 */
    private fun dispatchBackspace() {
        if (!homeHandwriting.undoLastDraftStroke()) listener?.onBackspace()
    }

    private fun handleLetter(lower: Char) {
        if (english && mode == Mode.QWERTY26) {
            listener?.onEnglishKey(if (upperCase) lower.uppercaseChar() else lower)
        } else {
            listener?.onLetter(lower)
        }
    }

    private fun onShiftClicked() {
        if (english && mode == Mode.QWERTY26) {
            upperCase = !upperCase
            for ((key, ch) in letterKeys) {
                val text = if (upperCase) ch.uppercaseChar().toString() else ch.toString()
                val hint = letterHints[ch]
                key.setPrimary(
                    text,
                    if (hint != null) context.getString(R.string.key_letter_long_press, text, hint) else text,
                )
            }
            shiftKey?.setPrimary(if (upperCase) "小写" else "大写", if (upperCase) "切换为小写" else "切换为大写")
        } else {
            listener?.onSegment()
        }
    }

    /** M25：全屏手写的“中/英”键退出后调用；复用首页真实语言状态与重建逻辑。 */
    fun toggleLanguage() {
        val target = !english
        if (target && mode == Mode.T9) {
            mode = Mode.QWERTY26
            english = true
            upperCase = false
            listener?.onLanguageSwitch(true)
            listener?.onModeSwitch(mode)
            rebuild()
            return
        }
        english = target
        upperCase = false
        listener?.onLanguageSwitch(english)
        rebuild()
    }

    /** M15 键盘选择面板的真实选项分派；不在面板里的“手写键盘”仍是非持久化的一次工具视图。 */
    private fun chooseKeyboardOption(option: KeyboardOption) {
        when (option) {
            KeyboardOption.QWERTY26 -> {
                closePanel()
                selectLayout(Mode.QWERTY26)
            }
            KeyboardOption.T9 -> {
                closePanel()
                selectLayout(Mode.T9)
            }
            KeyboardOption.HANDWRITING_HALF -> {
                if (!panelsAllowed) return
                // M17：半屏手写保留顶部候选工具栏与紧凑键盘体（小米 27094）。
                openPanel(PanelKind.HANDWRITING_HALF)
            }
            KeyboardOption.HANDWRITING_FULL -> {
                if (!panelsAllowed) return
                // M24：关闭选择面板后由同一个 InputMethodService 展开自身窗口；不进任何系统授权页。
                closePanel()
                onFullscreenHandwritingRequested?.invoke()
            }
            KeyboardOption.STROKE -> Unit // 面板已给出不可用提示，不产生任何虚假输入
        }
    }

    /** 从面板明确选择“26键拼音 / 9键拼音”：同时回到中文状态，避免选了拼音却仍是英文直输。 */
    private fun selectLayout(target: Mode) {
        val returningFromEnglish = english
        mode = target
        upperCase = false
        if (returningFromEnglish) {
            english = false
            listener?.onLanguageSwitch(false)
        }
        listener?.onModeSwitch(mode)
        rebuild()
    }

    /** 兼容旧入口/工具的 26 键与 9 键互切（键盘选择面板已改为 [selectLayout] 明确选择）。 */
    fun toggleLayout() {
        val next = if (mode == Mode.QWERTY26) Mode.T9 else Mode.QWERTY26
        if (next == Mode.T9 && english) {
            english = false
            listener?.onLanguageSwitch(false)
        }
        mode = next
        upperCase = false
        listener?.onModeSwitch(mode)
        rebuild()
    }

    /** 语音状态：宽空格上的麦克风点亮为 accent，便于确认正在聆听。 */
    fun setListening(active: Boolean) {
        listening = active
        spaceKey?.setListening(active)
    }

    /** 候选栏循环箭头 / 工具面板主题：按 纸墨→夜墨→青瓷→纸墨 切换并持久化。 */
    fun cycleTheme() {
        val next = when (ThemeRepository.current(context).id) {
            ThemeMode.PAPER -> ThemeMode.NIGHT
            ThemeMode.NIGHT -> ThemeMode.CELADON
            ThemeMode.CELADON -> ThemeMode.PAPER
            ThemeMode.SYSTEM -> ThemeMode.PAPER
        }
        ThemeRepository.setMode(next)
    }

    // ------------------------------------------------------------ 首页 26 键直接手写

    /**
     * M14 混合触摸分发：
     *  - 按下先交给正常键帽（保留 ripple、长按空格语音、长按字母角标）；
     *  - 滑动超过 10dp/touchSlop 时给键帽发 ACTION_CANCEL，改用同一串轨迹开始手写；
     *  - 未超过阈值的抬起是普通键点击，但若已有手写候选则先自动确认首候选再让键生效；
     *  - 9 键、安全域与面板打开状态不截留触摸，仍完全走原按键逻辑。
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (!hybridEnabled()) {
            hybridWatch = false
            hybridCapturing = false
            hybridPoints.clear()
            return super.dispatchTouchEvent(ev)
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                hybridWatch = true
                hybridCapturing = false
                hybridDownX = ev.x
                hybridDownY = ev.y
                hybridPoints.clear()
                hybridPoints.add(InkPoint(ev.x, ev.y))
                super.dispatchTouchEvent(ev)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!hybridWatch) return super.dispatchTouchEvent(ev)
                if (!hybridCapturing) {
                    hybridPoints.add(InkPoint(ev.x, ev.y))
                    val dist = kotlin.math.hypot(
                        (ev.x - hybridDownX).toDouble(),
                        (ev.y - hybridDownY).toDouble(),
                    ).toFloat()
                    if (dist > hybridSlopPx) {
                        hybridCapturing = true
                        val cancel = MotionEvent.obtain(ev)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                        homeHandwriting.beginNewStroke(hybridPoints.toList())
                        hybridPoints.clear()
                    }
                } else {
                    homeHandwriting.appendPoint(ev.x, ev.y)
                }
                // 即使按在键缝里没有子 View 接收，也要让窗口继续把后续 move/up 送进来。
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!hybridWatch) return super.dispatchTouchEvent(ev)
                hybridWatch = false
                if (hybridCapturing) {
                    hybridCapturing = false
                    homeHandwriting.appendPoint(ev.x, ev.y)
                    homeHandwriting.endStroke()
                    hybridPoints.clear()
                    return true
                }
                hybridPoints.clear()
                homeHandwriting.beforeNormalKeyTap()
                super.dispatchTouchEvent(ev)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (!hybridWatch) return super.dispatchTouchEvent(ev)
                hybridWatch = false
                hybridPoints.clear()
                val wasCapturing = hybridCapturing
                hybridCapturing = false
                if (wasCapturing) homeHandwriting.endStroke()
                super.dispatchTouchEvent(ev)
                return true
            }
            else -> return super.dispatchTouchEvent(ev)
        }
    }

    private fun hybridEnabled(): Boolean =
        mode == Mode.QWERTY26 && panelsAllowed && currentPanel == null

    /** 长按已被空格语音或字母角标消费：本次手势不再转入手写；后续普通点击不变。 */
    private fun suppressHybridForLongPress() {
        hybridWatch = false
        hybridCapturing = false
        hybridPoints.clear()
        homeHandwriting.endStroke()
    }

    fun cancelHomeHandwriting() {
        hybridWatch = false
        hybridCapturing = false
        hybridPoints.clear()
        homeHandwriting.cancelAll()
    }

    fun release() {
        cancelHomeHandwriting()
        homeHandwriting.release()
    }

    // ------------------------------------------------------------ 面板

    /**
     * 打开面板。安全域下只允许纯符号/数字面板（不读取数据）；成功返回 true。
     * 已打开同一面板时等价于关闭（返回 true）。M13 新增独立手写与工具编辑面板。
     */
    fun openPanel(kind: PanelKind): Boolean {
        if (kind != PanelKind.SYMBOLS && kind != PanelKind.NUMBERS && kind != PanelKind.KEYBOARD_PICKER && !panelsAllowed) return false
        if (currentPanel == kind) {
            closePanel()
            return true
        }
        // 打开任何面板/键盘本身切换前，丢掉尚未提交的手写墨迹（不让它残留在键帽背景里）。
        cancelHomeHandwriting()
        releaseCurrent()
        val view: View = when (kind) {
            PanelKind.EMOJI -> {
                val panel = emojiPanel ?: EmojiPanel(
                    context,
                    onPick = { item -> panelCommitListener?.invoke(item) },
                    onClose = { closePanel() },
                ).also { emojiPanel = it }
                panel.refresh()
                panel
            }
            PanelKind.CLIPBOARD -> {
                val panel = clipboardPanel ?: ClipboardPanel(
                    context,
                    onPick = { text ->
                        panelCommitListener?.invoke(text)
                        closePanel()
                    },
                    onClose = { closePanel() },
                    onCaptureRequested = { target -> listener?.onPanelTextTarget(target) },
                ).also { clipboardPanel = it }
                panel.importSystemClipboard(readClipboardText())
                panel.refresh()
                panel.selectTab(0)
                panel
            }
            PanelKind.KEYBOARD_PICKER -> KeyboardPickerView(
                context,
                currentMode = mode,
                onPick = { option -> chooseKeyboardOption(option) },
                onBack = { closePanel() },
            )
            PanelKind.SYMBOLS -> SymbolPanelView(
                context,
                onSymbol = { symbol -> listener?.onSymbol(symbol) },
                onClose = { closePanel() },
            )
            PanelKind.NUMBERS -> NumericPanelView(
                context,
                onInput = { symbol -> listener?.onSymbol(symbol) },
                onBackspace = { listener?.onBackspace() },
                onOpenSymbols = { openPanel(PanelKind.SYMBOLS) },
                onClose = { closePanel() },
                onEnter = { listener?.onEnter() },
            )
            PanelKind.HANDWRITING_HALF -> buildHandwritingPanel(fullScreen = false)
            PanelKind.HANDWRITING_FULL -> buildHandwritingPanel(fullScreen = true)
            PanelKind.TOOL_EDIT -> ToolEditPanelView(
                context,
                onChanged = { onQuickToolbarChanged?.invoke() },
                onClose = { closePanel() },
            )
            PanelKind.TOOLS -> ToolsPanelView(
                context,
                onAction = { action -> handleToolAction(action) },
                onClose = { closePanel() },
                onSettings = {
                    closePanel()
                    onOpenSettings?.invoke()
                },
            )
            PanelKind.EDIT -> editToolbar
        }
        currentPanel = kind
        panelHost.removeAllViews()
        panelHost.addView(view, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        panelHost.visibility = VISIBLE
        // M7 面板入场：轻微上移 + 淡入；新面板复用同一宿主，切换时同样温柔过渡。
        view.alpha = 0f
        view.translationY = 14f * resources.displayMetrics.density
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(190L)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
            .start()
        // 每次切面板都通知：数字/手写的 compact 布局与其他全屏面板需要在宿主切换候选栏与键盘高度。
        onPanelStateChanged?.invoke(true)
        return true
    }

    /** M19：长按键弹出变体卡（26 键：大写/提示符/小写；9 键：数字 + 该键字母）。 */
    private fun showKeyPopup(anchor: View, variants: List<String>, highlight: Int, onPick: (String) -> Unit) {
        dismissKeyPopup()
        val layer = FrameLayout(context).apply {
            isClickable = true
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { dismissKeyPopup() }
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = GradientDrawable().apply {
                cornerRadius = dpFloat(19f)
                // M21：主题的 panelCard 带透明度，变体卡叠在键帽上会透出下面的数字/字母造成重影；
                // 与不透明键盘底先合成实色，长按选项才能清楚读出。
                setColor(solidOver(palette.panelCard, palette.keyboardBg))
                setStroke(dp(1), palette.keyStroke)
            }
            elevation = dpFloat(12f)
        }
        popupHighlight = highlight
        val cells = ArrayList<Pair<TextView, String>>(variants.size)
        for ((index, value) in variants.withIndex()) {
            val cell = TextView(context).apply {
                text = value
                gravity = Gravity.CENTER
                includeFontPadding = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 25f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                isClickable = true
                isFocusable = true
                contentDescription = "选择 $value"
                setOnClickListener {
                    Haptics.tap(context)
                    dismissKeyPopup()
                    onPick(value)
                }
            }
            paintPopupCell(cell, index == highlight)
            card.addView(cell, LinearLayout.LayoutParams(dp(50), dp(54)).apply { if (index > 0) marginStart = dp(4) })
            cells += cell to value
        }
        popupCells = cells
        val anchorLoc = IntArray(2)
        val selfLoc = IntArray(2)
        anchor.getLocationInWindow(anchorLoc)
        getLocationInWindow(selfLoc)
        val anchorX = anchorLoc[0] - selfLoc[0]
        val anchorY = anchorLoc[1] - selfLoc[1]
        val cardWidth = dp(12 + variants.size * 50 + (variants.size - 1) * 4)
        val x = (anchorX + (anchor.width - cardWidth) / 2).coerceIn(dp(4), maxOf(dp(4), width - cardWidth - dp(4)))
        val y = maxOf(dp(4), anchorY - dp(68))
        layer.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = x
            topMargin = y
        })
        keyPopupLayer = layer
        addView(layer, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        bringChildToFront(layer)
    }

    private fun dismissKeyPopup() {
        keyPopupLayer?.let { popup -> (popup.parent as? ViewGroup)?.removeView(popup) }
        keyPopupLayer = null
        popupCells = emptyList()
        popupHighlight = -1
    }

    /** M19：手写候选栏右侧 × 的统一落点；只清除当前手写草稿，不删除宿主已上屏正文。 */
    fun dismissHandwriting() {
        cancelHomeHandwriting()
        (panelHost.getChildAt(0) as? HandwritingPanelView)?.clearAll()
        if (currentPanel == PanelKind.HANDWRITING_HALF) onHandwritingIdle?.invoke()
    }

    /** M19：键盘内尺寸调节卡（替代软件设置页入口）：点档立即应用并保存，完成关闭。 */
    private fun showKeyboardResizeOverlay() {
        resizeOverlay?.let { (it.parent as? ViewGroup)?.removeView(it) }
        val labels = listOf(R.string.settings_size_small, R.string.settings_size_normal, R.string.settings_size_large, R.string.settings_size_huge)
        val layer = FrameLayout(context).apply {
            isClickable = true
            setBackgroundColor(Color.argb(236, Color.red(palette.panelBg), Color.green(palette.panelBg), Color.blue(palette.panelBg)))
            setOnClickListener { /* 吃掉背后按键 */ }
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dpFloat(20f)
                setColor(palette.panelCard)
                setStroke(dp(1), palette.keyStroke)
            }
        }
        card.addView(TextView(context).apply {
            text = "键盘尺寸"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.panelText)
            gravity = Gravity.CENTER
        })
        card.addView(TextView(context).apply {
            text = "点选后立即生效；也可以回到工具面板再次调节"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(palette.panelSecondary)
            gravity = Gravity.CENTER
            setPadding(0, dp(3), 0, dp(10))
        })
        val buttons = ArrayList<TextView>()
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        fun render() {
            val active = KeyboardSizeStore.percent(context)
            KeyboardSizeStore.OPTIONS.forEachIndexed { index, value ->
                val selected = value == active
                val chip = TextView(context).apply {
                    text = context.getString(labels[index])
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    includeFontPadding = false
                    gravity = Gravity.CENTER
                    isClickable = true
                    isFocusable = true
                    // M20：选中态是实心主题蓝，必须用白字；palette.accentText 在此主题为深色，会导致低对比。
                    setTextColor(if (selected) Color.WHITE else palette.panelText)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = dpFloat(12f)
                        setColor(if (selected) palette.accent else palette.panelPressed)
                    }
                    setOnClickListener {
                        Haptics.tap(context)
                        KeyboardSizeStore.set(context, value)
                        onKeyboardSizeChanged?.invoke()
                        render()
                    }
                }
                buttons += chip
                row.addView(chip, LinearLayout.LayoutParams(0, dp(44), 1f).apply { if (index > 0) marginStart = dp(5) })
            }
        }
        render()
        card.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val done = TextView(context).apply {
            text = "完成"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            includeFontPadding = false
            // M20：实心强调色按钮用白字，避免“完成”与底色同色系不可读。
            setTextColor(Color.WHITE)
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dpFloat(12f); setColor(palette.accent) }
            isClickable = true
            isFocusable = true
            setOnClickListener { (layer.parent as? ViewGroup)?.removeView(layer); resizeOverlay = null }
        }
        card.addView(done, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply { topMargin = dp(12) })
        layer.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply { marginStart = dp(16); marginEnd = dp(16) })
        resizeOverlay = layer
        addView(layer, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        bringChildToFront(layer)
    }

    private fun handleToolAction(action: ToolAction) {
        when (action) {
            ToolAction.VOICE -> {
                closePanel()
                onVoiceRequest?.invoke()
            }
            ToolAction.EMOJI -> openPanel(PanelKind.EMOJI)
            ToolAction.KEYBOARD -> openPanel(PanelKind.KEYBOARD_PICKER)
            ToolAction.CLIPBOARD -> openPanel(PanelKind.CLIPBOARD)
            ToolAction.THEME -> {
                closePanel()
                cycleTheme()
            }
            ToolAction.SYMBOLS -> openPanel(PanelKind.SYMBOLS)
            ToolAction.PHRASES -> {
                if (openPanel(PanelKind.CLIPBOARD)) clipboardPanel?.selectTab(1)
            }
            ToolAction.KEYBOARD_SIZE -> {
                closePanel()
                showKeyboardResizeOverlay()
            }
            ToolAction.EDIT -> openPanel(PanelKind.EDIT)
            ToolAction.HANDWRITING -> openPanel(PanelKind.HANDWRITING_HALF)
            ToolAction.TOOL_EDIT -> openPanel(PanelKind.TOOL_EDIT)
            ToolAction.AI -> {
                closePanel()
                onOpenAiRequested?.invoke()
            }
            ToolAction.SETTINGS -> {
                closePanel()
                onOpenSettings?.invoke()
            }
            ToolAction.COLLAPSE -> {
                closePanel()
                onCollapseRequested?.invoke()
            }
        }
    }

    /**
     * M17：手写键盘（半屏/全屏）视图；半屏的候选/状态复用顶部候选栏。
     * M21：选择全屏时服务会立即关闭此入口并改为 [FullscreenHandwritingView] 系统悬浮层，全屏内部候选条分支仅留作兼容。
     */
    private fun buildHandwritingPanel(fullScreen: Boolean): HandwritingPanelView {
        return HandwritingPanelView(
            context,
            fullScreen = fullScreen,
            onText = { text -> panelCommitListener?.invoke(text) },
            onSpace = { listener?.onSpace() },
            onBackspace = { listener?.onBackspace() },
            onEnter = { listener?.onEnter() },
            onOpenSymbols = { openPanel(PanelKind.SYMBOLS) },
            onOpenNumbers = { openPanel(PanelKind.NUMBERS) },
            onSymbol = { symbol -> listener?.onSymbol(symbol) },
            onLanguage = {
                closePanel()
                toggleLanguage()
            },
            onVoiceHoldStart = { onVoiceHoldStart?.invoke() },
            onVoiceHoldEnd = { onVoiceHoldEnd?.invoke() },
            onToggleSize = {
                val target = if (fullScreen) PanelKind.HANDWRITING_HALF else PanelKind.HANDWRITING_FULL
                openPanel(target)
            },
            externalStatus = if (fullScreen) null else ({ text: String -> onHandwritingStatus?.invoke(text) }),
            externalCandidates = if (fullScreen) null else ({ words: List<String>, pick: (String) -> Unit -> onHandwritingCandidates?.invoke(words, pick) }),
            externalIdle = if (fullScreen) null else ({ onHandwritingIdle?.invoke() }),
        )
    }

    private fun releaseCurrent() {
        val kind = currentPanel ?: return
        if (kind == PanelKind.EDIT) (editToolbar.parent as? ViewGroup)?.removeView(editToolbar)
        panelHost.removeAllViews()
        currentPanel = null
        panelHost.visibility = GONE
    }

    /** 关闭当前面板并回到键盘；没有打开面板时返回 false（返回键交还系统）。 */
    fun closePanel(): Boolean {
        if (currentPanel == null) return false
        releaseCurrent()
        onPanelStateChanged?.invoke(false)
        return true
    }

    fun handleBackKey(): Boolean = closePanel()

    /** 面板内文本捕获完成：带回剪贴板面板并停在原来的页签（0 剪贴板搜索 / 1 常用语）。 */
    fun reopenClipboardTab(tabIndex: Int) {
        val panel = clipboardPanel
        if (currentPanel == PanelKind.CLIPBOARD && panel != null) {
            panel.selectTab(tabIndex)
        } else if (openPanel(PanelKind.CLIPBOARD)) {
            clipboardPanel?.selectTab(tabIndex)
        }
    }

    private fun readClipboardText(): String? = runCatching {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return@runCatching null
        if (!cm.hasPrimaryClip()) return@runCatching null
        val clip = cm.primaryClip ?: return@runCatching null
        if (clip.itemCount == 0) return@runCatching null
        clip.getItemAt(0).coerceToText(context)?.toString()
    }.getOrNull()

    /** 把带透明度的前景色合成到不透明底色上，得到用于浮层的实色。 */
    private fun solidOver(foreground: Int, background: Int): Int {
        val a = Color.alpha(foreground) / 255f
        fun blend(fg: Int, bg: Int): Int = (fg * a + bg * (1f - a) + 0.5f).toInt().coerceIn(0, 255)
        return Color.rgb(
            blend(Color.red(foreground), Color.red(background)),
            blend(Color.green(foreground), Color.green(background)),
            blend(Color.blue(foreground), Color.blue(background)),
        )
    }

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpFloat(v: Float): Float = v * density
}
