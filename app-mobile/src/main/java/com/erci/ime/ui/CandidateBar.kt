package com.erci.ime.ui

import android.content.Context
import com.erci.ime.feedback.Haptics
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.erci.ime.R
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository

/**
 * M6 顶部 52dp：空闲时是工具条（左四宫格、右侧剪贴板 / 键盘切换 / 主题循环 / 收起），
 * 输入时是“拼音预编辑 + 大号候选行”。M8 起预编辑用强调色中黑体，首个候选为带细描边与轻投影的
 * 渐变胶囊、文字取强调色，其余候选用中等字重承托主次；右端下箭头滚动看更多。
 *
 * 所有动作只通过回调抛给宿主（[ErciImeService] / [InputController]），这里不持有 InputConnection。
 * 配色随主题实时刷新；安全域由宿主调用 [setRestricted] 禁用工具面板与剪贴板入口。
 */
class CandidateBar(context: Context) : FrameLayout(context) {

    var onToolsClick: (() -> Unit)? = null
    /** M13：首页快捷工具由 HomeToolbarPrefs 决定，变化后由宿主调用 [refreshQuickActions] 重绘。 */
    var onQuickAction: ((QuickToolbarAction) -> Unit)? = null
    /** M19：手写状态下右侧 ×：丢弃本次手写草稿/候选，不动已上屏文字。 */
    var onHandwritingDismiss: (() -> Unit)? = null
    /** M39：候选栏右端 × 点击清空正在组词/拼写的缓冲，不删除宿主已上屏正文。 */
    var onClearComposing: (() -> Unit)? = null
    private lateinit var endCap: FrameLayout
    private var endCapGlyph: GlyphIconView? = null
    private var endCapClear: TextView? = null

    private var palette: ThemePalette = ThemeRepository.current(context)
    private val density = resources.displayMetrics.density

    private val toolbar: LinearLayout
    private val toolsButton: FrameLayout
    private val quickHost: LinearLayout
    private val quickButtons = LinkedHashMap<QuickToolbarAction, FrameLayout>()

    private val composingArea: LinearLayout
    private val preeditView: TextView
    private val scroller: HorizontalScrollView
    private val row: LinearLayout

    private var preedit: String? = null
    /** 面板内文本捕获模式的提示（如“常用语 · 回车完成”）；非空时候选栏常驻显示该提示。 */
    private var captureLabel: String? = null
    private var lastWords: List<String> = emptyList()
    private var lastOnPick: (String) -> Unit = {}
    /** M14 首页直接手写：识别中/失败的提示，或候选列表；非空时优先于拼音/英文候选显示。 */
    private var handwritingStatus: String? = null
    private var handwritingWords: List<String> = emptyList()
    private var handwritingOnPick: ((String) -> Unit)? = null
    private var restricted = false
    private var listening = false
    private var frameRow: FrameLayout.LayoutParams

    private val themeListener = ThemeRepository.Listener { next -> applyPalette(next) }

    init {
        // 整块磨砂薄板由宿主根部绘制，候选栏、工具条与键盘都只叠上去，不各铺一层底色。
        setBackgroundColor(Color.TRANSPARENT)

        // ---------------------------------------------------------- 空闲工具条
        toolbar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(4), 0)
        }
        toolsButton = iconButton(Glyph.GRID, R.string.toolbar_open_tools) { onToolsClick?.invoke() }
        val spacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        quickHost = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        toolbar.addView(toolsButton)
        toolbar.addView(spacer)
        toolbar.addView(quickHost)
        refreshQuickActions()
        addView(toolbar, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // ---------------------------------------------------------- 输入态：预编辑 + 候选
        composingArea = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        preeditView = TextView(context).apply {
            // M39：按用户截图恢复“上方小号灰色拼音、下方大号候选”，两排各自横向滑动。
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = 0f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), 0, dp(12), 0)
            includeFontPadding = false
            isSingleLine = true
            visibility = View.GONE
        }
        val preeditScroller = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = false
            overScrollMode = OVER_SCROLL_NEVER
            addView(preeditView, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
            visibility = View.GONE
        }
        scroller = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = false
            overScrollMode = OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), 0, dp(8), 0)
        }
        endCap = FrameLayout(context).apply {
            isClickable = true
            contentDescription = context.getString(R.string.candidate_more)
            background = RippleDrawable(ColorStateList.valueOf(palette.candidatePressed), null, null)
            setOnClickListener {
                Haptics.tap(context)
                if (handwritingStatus != null || handwritingWords.isNotEmpty()) {
                    onHandwritingDismiss?.invoke()
                } else if ((preedit != null && captureLabel == null) || lastWords.isNotEmpty()) {
                    onClearComposing?.invoke()
                } else {
                    scroller.smoothScrollTo(row.width, 0)
                }
            }
        }
        val moreGlyph = GlyphIconView(context, Glyph.CHEVRON_DOWN, 20, palette.candidateSecondary).apply {
            layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        }
        endCapGlyph = moreGlyph
        endCap.addView(moreGlyph)
        endCapClear = TextView(context).apply {
            text = "×"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 24f)
            setTextColor(palette.candidateSecondary)
            gravity = Gravity.CENTER
            includeFontPadding = false
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER)
        }
        endCap.addView(endCapClear)
        frameRow = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        scroller.addView(row, frameRow)
        composingArea.addView(preeditScroller, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(18)))
        val bottomLine = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(scroller, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                marginEnd = dp(40)
            })
            addView(endCap, FrameLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END))
        }
        composingArea.addView(bottomLine)
        addView(composingArea, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        applyPalette(palette)
    }

    /** 设置预编辑串（拼音/原始输入）；null 或空串隐藏。 */
    fun setPreedit(text: String?) {
        preedit = text?.takeIf { it.isNotEmpty() }
        updateChrome()
    }

    /** 面板内文本捕获：常驻提示并继续展示拼音候选；传 null 退出捕获态。 */
    fun setCaptureLabel(label: String?) {
        captureLabel = label
        updateChrome()
    }

    /** 设置拼音/英文候选；手写态存在时只缓存，待手写结束后再恢复显示。 */
    fun setCandidates(words: List<String>, animate: Boolean = true, onPick: (String) -> Unit) {
        lastWords = words.toList()
        lastOnPick = onPick
        if (handwritingStatus == null && handwritingWords.isEmpty()) {
            renderWords(lastWords, lastOnPick, animate)
        }
        updateChrome()
    }

    /** 首页手写识别中/未识别提示：占据候选栏预编辑行，暂时收起工具栏。 */
    fun setHandwritingStatus(text: String) {
        handwritingStatus = text
        handwritingWords = emptyList()
        handwritingOnPick = null
        row.removeAllViews()
        updateChrome()
    }

    /** 首页手写候选：沿用普通候选胶囊，点击即提交并清墨迹；预编辑提示“手写候选”。 */
    fun showHandwritingCandidates(words: List<String>, onPick: (String) -> Unit) {
        handwritingStatus = null
        handwritingWords = words.toList()
        handwritingOnPick = onPick
        renderWords(handwritingWords, onPick, animate = true)
        updateChrome()
    }

    /** 手写结束/被按键接管：清掉手写候选并恢复原来的拼音/英文状态。 */
    fun clearHandwriting() {
        if (handwritingStatus == null && handwritingWords.isEmpty()) return
        handwritingStatus = null
        handwritingWords = emptyList()
        handwritingOnPick = null
        if (lastWords.isNotEmpty()) {
            renderWords(lastWords, lastOnPick, animate = false)
        } else {
            row.removeAllViews()
        }
        updateChrome()
    }

    /** 只负责把一组词画成候选胶囊；不改变拼音/英文/手写的归属状态。 */
    private fun renderWords(words: List<String>, onPick: (String) -> Unit, animate: Boolean) {
        row.removeAllViews()
        // M37：所有普通/联想候选统一字号，与同一行的输入串一致，不再单候选突然变大。
        val size = 18f
        words.forEachIndexed { index, word ->
            val selected = index == 0
            val tv = TextView(context).apply {
                text = word
                setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                setTextColor(palette.candidateText)
                gravity = Gravity.CENTER
                maxLines = 1
                includeFontPadding = false
                contentDescription = context.getString(R.string.candidate_description, word, index + 1)
                setPadding(dp(16), 0, dp(16), 0)
                minimumWidth = dp(48)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(32),
                ).apply { marginEnd = dp(4); gravity = Gravity.CENTER_VERTICAL }
                val base: GradientDrawable = if (selected) {
                    GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(palette.candidateItem, palette.candidateItemBottom),
                    ).apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dpF(18f)
                        // 选中候选是一枚中性半透明胶囊，不用蓝色描边抢走输入内容。
                        setStroke((density * 0.7f + 0.5f).toInt().coerceAtLeast(1), palette.candidateItemStroke)
                    }
                } else {
                    GradientDrawable().apply {
                        cornerRadius = dpF(18f)
                        setColor(Color.TRANSPARENT)
                    }
                }
                background = RippleDrawable(ColorStateList.valueOf(palette.candidatePressed), base, null)
                elevation = 0f
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    Haptics.tap(context)
                    onPick(word)
                }
            }
            row.addView(tv)
            if (animate) {
                // M7 候选入场：从略低、略小处淡入，依次错开 18ms，最多错开 6 项，避免长列表等待。
                tv.alpha = 0f
                tv.translationY = dpF(6f)
                tv.scaleX = 0.92f
                tv.scaleY = 0.92f
                tv.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setStartDelay(minOf(index, 6) * 18L)
                    .setDuration(180L)
                    .setInterpolator(DecelerateInterpolator(1.6f))
                    .start()
            }
        }
        scroller.post { scroller.scrollTo(0, 0) }
    }

    /** 是否聆听中；宽空格由 KeyboardView 负责显示麦克风状态，这里保留状态供工具条无障碍描述使用。 */
    fun setListening(listening: Boolean) {
        this.listening = listening
    }

    /** 安全域：禁掉会读取用户数据的工具面板与剪贴板入口。 */
    fun setRestricted(restricted: Boolean) {
        this.restricted = restricted
        updateChrome()
    }

    private fun updateChrome() {
        val capture = captureLabel
        val handStatus = handwritingStatus
        val handWords = handwritingWords
        val hasHandwriting = handStatus != null || handWords.isNotEmpty()
        val hasPreedit = preedit != null && captureLabel == null
        // 用户补充：联想词右侧也应是 ×；点按收起联想，不删除已上屏的词。
        val showClear = hasHandwriting || hasPreedit || lastWords.isNotEmpty()
        endCapClear?.visibility = if (showClear) View.VISIBLE else View.GONE
        endCapGlyph?.visibility = if (showClear) View.GONE else View.VISIBLE
        endCapClear?.setTextColor(palette.candidateSecondary)
        endCap.contentDescription = if (hasHandwriting) "清除手写笔迹与候选" else if (hasPreedit) "清空当前输入" else context.getString(R.string.candidate_more)
        val hasNormalWords = lastWords.isNotEmpty()
        val composing = capture != null || preedit != null || hasNormalWords || hasHandwriting
        composingArea.visibility = if (composing) View.VISIBLE else View.GONE
        toolbar.visibility = if (composing) View.GONE else View.VISIBLE
        val p = preedit
        preeditView.text = when {
            handStatus != null -> handStatus
            handWords.isNotEmpty() -> context.getString(R.string.handwriting_home_candidates)
            capture != null && p != null -> "$capture    $p"
            capture != null -> capture
            else -> p ?: ""
        }
        val showPreedit = hasHandwriting || capture != null || p != null
        preeditView.visibility = if (showPreedit) View.VISIBLE else View.GONE
        (preeditView.parent as? View)?.visibility = if (showPreedit) View.VISIBLE else View.GONE
        (preeditView.parent as? View)?.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, if (showPreedit) dp(18) else dp(0))
        preeditView.setTextColor(palette.candidateSecondary)
        if (handWords.isNotEmpty() || (!hasHandwriting && hasNormalWords)) {
            scroller.visibility = View.VISIBLE
        } else {
            scroller.visibility = if (showPreedit) View.VISIBLE else View.GONE
        }
        setIconEnabled(toolsButton, !restricted)
        quickButtons.forEach { (action, button) ->
            setIconEnabled(button, !restricted || action.allowedInSecure)
        }
    }

    /** 隐藏了某一项时仍保留其隐藏状态；重新载入配置后立即反映到首页。 */
    fun refreshQuickActions() {
        quickHost.removeAllViews()
        quickButtons.clear()
        for (action in HomeToolbarPrefs.load(context)) {
            val button = quickIconButton(action)
            quickButtons[action] = button
            quickHost.addView(button)
        }
        if (themeInitialised) applyPalette(ThemeRepository.current(context))
    }

    private var themeInitialised = false

    private fun setIconEnabled(button: FrameLayout, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else 0.35f
        val icon = button.getChildAt(0) as? GlyphIconView
        icon?.setTint(if (enabled) palette.candidateSecondary else palette.panelSecondary)
    }

    private fun iconButton(glyph: Glyph, desc: Int, onClick: () -> Unit): FrameLayout {
        val button = iconButtonShell()
        button.contentDescription = context.getString(desc)
        button.setOnClickListener {
            if (it.isEnabled) {
                Haptics.tap(context)
                onClick()
            }
        }
        button.addView(GlyphIconView(context, glyph, 24, palette.candidateSecondary), LayoutParams(dp(24), dp(24), Gravity.CENTER))
        return button
    }

    private fun quickIconButton(action: QuickToolbarAction): FrameLayout {
        val button = iconButtonShell()
        button.contentDescription = context.getString(R.string.quick_action_description, context.getString(action.labelRes))
        button.setOnClickListener {
            if (it.isEnabled) {
                Haptics.tap(context)
                onQuickAction?.invoke(action)
            }
        }
        button.addView(GlyphIconView(context, action.glyph, 24, palette.candidateSecondary), LayoutParams(dp(24), dp(24), Gravity.CENTER))
        return button
    }

    private fun iconButtonShell(): FrameLayout = FrameLayout(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(44), dp(48))
        isClickable = true
        isFocusable = true
        background = RippleDrawable(ColorStateList.valueOf(palette.candidatePressed), null, null)
    }

    private val QuickToolbarAction.allowedInSecure: Boolean
        get() = this == QuickToolbarAction.LAYOUT ||
            this == QuickToolbarAction.THEME ||
            this == QuickToolbarAction.COLLAPSE ||
            this == QuickToolbarAction.SYMBOLS

    private fun applyPalette(next: ThemePalette) {
        palette = next
        themeInitialised = true
        setBackgroundColor(Color.TRANSPARENT)
        toolbar.setBackgroundColor(Color.TRANSPARENT)
        composingArea.setBackgroundColor(Color.TRANSPARENT)
        preeditView.setTextColor(next.candidateSecondary)
        val busy = restricted
        (toolsButton.getChildAt(0) as? GlyphIconView)?.setTint(if (busy) next.panelSecondary else next.candidateSecondary)
        toolsButton.alpha = if (busy) 0.35f else 1f
        toolsButton.isEnabled = !busy
        quickButtons.forEach { (action, button) ->
            val allowed = !busy || action.allowedInSecure
            (button.getChildAt(0) as? GlyphIconView)?.setTint(if (allowed) next.candidateSecondary else next.panelSecondary)
            button.alpha = if (allowed) 1f else 0.35f
            button.isEnabled = allowed
        }
        // 重新套用当前那一组候选的颜色（手写候选优先；不重播入场动画、不改变状态归属）。
        if (handwritingWords.isNotEmpty()) {
            renderWords(handwritingWords, handwritingOnPick ?: {}, animate = false)
        } else if (lastWords.isNotEmpty()) {
            renderWords(lastWords, lastOnPick, animate = false)
        }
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

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density
}
