package com.erci.ime.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.erci.ime.R
import com.erci.ime.feedback.Haptics
import com.erci.ime.handwriting.HandwritingRecognizer
import com.erci.ime.handwriting.HandwritingStroke
import com.erci.ime.handwriting.InkPoint
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * M25 输入法自带窗口里的全屏手写：透明书写区 + 小米式底部停靠键盘。
 *
 * 参考截图保留的是“手写模式下的底栏”，不是把整块键盘键帽都悬浮铺开：上方整屏为书写区，
 * 底层宿主在轻度半透明灰幕下原样可见；只有底部不透明的工具条、标点/删除行与底排。
 * 工具条在有笔迹/候选时原位切换为候选/识别状态，右侧出现 × 清稿；无草稿时恢复图标。
 * 不在屏幕顶部或右侧堆叠常驻胶囊，不另开 WindowManager 窗口，也不申请系统悬浮窗权限。
 *
 * 识别与草稿约定沿用已验证的 M24 状态机：
 *  - 停笔短停后离线识别；单笔候选的短暂补笔窗口内继续写不会提前确认；
 *  - 候选上屏清墨；有候选时新起一笔先确认首候选；
 *  - 有墨迹时 ⌫ 逐笔撤回并重识别；无墨迹才删宿主前一字；
 *  - 候选行右侧 × 只清本次草稿；工具条「布局」/「收起」/「AI」沿用首页真实动作，
 *    左下对角内收箭头切回半屏手写，系统返回键恢复普通键盘。
 */
@SuppressLint("ViewConstructor")
class FullscreenHandwritingView(context: Context) : FrameLayout(context) {

    var onText: ((String) -> Unit)? = null
    var onBackspace: (() -> Unit)? = null
    var onSpace: (() -> Unit)? = null
    var onEnter: (() -> Unit)? = null
    var onDismiss: (() -> Unit)? = null
    var onHalfScreen: (() -> Unit)? = null
    var onOpenSymbols: (() -> Unit)? = null
    var onOpenNumbers: (() -> Unit)? = null
    var onSymbol: ((String) -> Unit)? = null
    /** 底栏工具：四宫格进常用工具；其余复用首页快捷工具真实入口。 */
    var onOpenTools: (() -> Unit)? = null
    var onToolbarAction: ((QuickToolbarAction) -> Unit)? = null
    /** 宽空格长按语音、中/英切换、蓝色主键：由宿主沿用原控制器/浮层，不在这里持有连接。 */
    var onVoiceHoldStart: (() -> Unit)? = null
    var onVoiceHoldEnd: (() -> Unit)? = null
    var onLanguage: (() -> Unit)? = null
    var onAction: (() -> Unit)? = null

    private var palette: ThemePalette = ThemeRepository.current(context)
    private val density = resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "erci-hw-fullscreen").apply { isDaemon = true }
    }
    private val keyViews = ArrayList<KeyView>()
    private val dockIcons = ArrayList<Pair<FrameLayout, GlyphIconView>>()
    private val punctuationChips = ArrayList<TextView>()
    private val dock = LinearLayout(context)
    private val dockToolbar = LinearLayout(context)
    private lateinit var punctuationHost: LinearLayout
    private lateinit var actionKey: KeyView
    private val candidateHost = FrameLayout(context)
    private val board = FullscreenInkBoard(context)
    private var actionIsSearch = false

    private var pending: List<String> = emptyList()
    private var pendingStrokeCount = 0
    private var pendingShownAt = 0L
    private var recognizing = false
    private var lastStatus: String? = null
    private var generation = 0
    private var released = false

    private val recognizeRunnable = Runnable { recognizeNow() }
    private val themeListener = ThemeRepository.Listener { next -> applyPalette(next) }

    init {
        setBackgroundColor(Color.TRANSPARENT)
        clipChildren = false

        // 书写板垫在最底层：整窗接收笔画，只在笔迹之外画一层很轻的灰幕；底部 Dock 自己铺实色。
        board.contentDescription = "透明全屏手写区域，直接在屏幕上书写"
        board.onBeforeStroke = { beforeStroke() }
        board.onStrokeFinished = { onStrokeFinished() }
        addView(board, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        dock.orientation = LinearLayout.VERTICAL
        dock.gravity = Gravity.BOTTOM
        dock.setPadding(0, dp(4), 0, dp(6))
        dock.contentDescription = "全屏手写底栏"

        // 第一行：空闲是参考图的五枚线性工具图标；有笔迹后原位切换为候选/识别状态，不另盖宿主。
        val toolbarHost = FrameLayout(context)
        dockToolbar.orientation = LinearLayout.HORIZONTAL
        dockToolbar.gravity = Gravity.CENTER_VERTICAL
        dockToolbar.setPadding(dp(12), 0, dp(14), 0)
        dockToolbar.addView(
            dockIcon(Glyph.GRID, context.getString(R.string.toolbar_open_tools)) { onOpenTools?.invoke() },
            LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.MATCH_PARENT),
        )
        dockToolbar.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        val tools = listOf(
            Triple(Glyph.CLIPBOARD, R.string.quick_clipboard, QuickToolbarAction.CLIPBOARD),
            Triple(Glyph.KEYPAD, R.string.quick_layout, QuickToolbarAction.LAYOUT),
            Triple(Glyph.SPARK_CYCLE, R.string.tools_ai, QuickToolbarAction.AI),
            Triple(Glyph.CHEVRON_DOWN, R.string.quick_collapse, QuickToolbarAction.COLLAPSE),
        )
        for ((glyph, desc, action) in tools) {
            dockToolbar.addView(
                dockIcon(glyph, context.getString(desc)) { onToolbarAction?.invoke(action) },
                LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.MATCH_PARENT),
            )
        }
        toolbarHost.addView(dockToolbar, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        candidateHost.setPadding(0, 0, 0, 0)
        candidateHost.visibility = View.GONE
        toolbarHost.addView(candidateHost, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        dock.addView(toolbarHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)))
        dock.addView(View(context), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))

        // 第二行：左内收箭头=切回半屏；中间是一枚白色标点条；右侧是独立退格键（参考图比例）。
        val punctuationRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), 0, dp(6), 0)
        }
        val half = key(glyph = Glyph.SHRINK_DIAGONAL, glyphSizeDp = 25, style = KeyStyle.FUNCTION, desc = "切回半屏手写")
        bind(half) { onHalfScreen?.invoke() }
        punctuationRow.addView(half, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 68f))

        punctuationHost = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for (symbol in listOf("，", "。", "?", "！", "@")) {
            val chip = TextView(context).apply {
                text = symbol
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                includeFontPadding = false
                isSingleLine = true
                contentDescription = symbol
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    Haptics.tap(context)
                    onSymbol?.invoke(symbol)
                }
            }
            punctuationChips += chip
            punctuationHost.addView(chip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        punctuationRow.addView(
            punctuationHost,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 251f).apply {
                marginStart = dp(6)
                marginEnd = dp(6)
            },
        )
        val back = key(glyph = Glyph.BACKSPACE, glyphSizeDp = 27, style = KeyStyle.FUNCTION, desc = "撤回最后一笔；没有笔迹时删除已上屏文字")
        bind(back) { handleBackspace() }
        punctuationRow.addView(back, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 68f))
        dock.addView(punctuationRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)))
        dock.addView(View(context), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)))

        // 第三行：符号 / 123 / 宽空格(MIC，长按语音) / 中英 / 蓝色主键，宽度按参考图实测比例。
        val bottomRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(7), 0, dp(7), 0)
        }
        fun bottomKey(key: KeyView, weight: Float) {
            bottomRow.addView(
                key,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight).apply {
                    if (bottomRow.childCount > 0) marginStart = dp(8)
                },
            )
        }
        val symbols = key(context.getString(R.string.key_symbols), KeyStyle.FUNCTION, primarySizeSp = 16f)
        bind(symbols) { onOpenSymbols?.invoke() }
        bottomKey(symbols, 64f)

        val numbers = key("123", KeyStyle.FUNCTION, primarySizeSp = 16f, desc = context.getString(R.string.key_numbers))
        bind(numbers) { onOpenNumbers?.invoke() }
        bottomKey(numbers, 51f)

        val space = key(glyph = Glyph.MIC, glyphSizeDp = 25, style = KeyStyle.LETTER, desc = context.getString(R.string.key_space_voice))
        bindVoiceSpace(space)
        bottomKey(space, 132f)

        val language = key("中", KeyStyle.FUNCTION, bottomHint = "英", primarySizeSp = 16f, desc = context.getString(R.string.key_language))
        bind(language) { onLanguage?.invoke() }
        bottomKey(language, 50f)

        actionKey = key(
            context.getString(R.string.key_newline),
            KeyStyle.ENTER,
            primarySizeSp = 16f,
            desc = context.getString(R.string.key_newline_desc),
        )
        bind(actionKey) { onAction?.invoke() }
        bottomKey(actionKey, 67f)
        dock.addView(bottomRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)))

        addView(dock, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        applyPalette(palette)
    }

    /** 当前编辑器声明“搜索”时，全屏底栏蓝键显示并执行搜索；其余保留既有换行语义。 */
    fun configureEditorAction(info: EditorInfo?) {
        actionIsSearch = ((info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION) == EditorInfo.IME_ACTION_SEARCH
        actionKey.setPrimary(
            context.getString(if (actionIsSearch) R.string.voice_search else R.string.key_newline),
            context.getString(if (actionIsSearch) R.string.voice_search else R.string.key_newline_desc),
        )
    }

    private fun dockIcon(glyph: Glyph, desc: String, action: () -> Unit): FrameLayout {
        val icon = GlyphIconView(context, glyph, 24, palette.hintText)
        val button = FrameLayout(context).apply {
            isClickable = true
            isFocusable = true
            contentDescription = desc
            background = RippleDrawable(ColorStateList.valueOf(palette.candidatePressed), null, null)
            addView(icon, LayoutParams(dp(24), dp(24), Gravity.CENTER))
            setOnClickListener {
                Haptics.tap(context)
                action()
            }
        }
        dockIcons += button to icon
        return button
    }

    /** 与首页/半屏手写一致：轻点空格，长按进入语音；松手或取消结束本轮（浮层由宿主置顶）。 */
    private fun bindVoiceSpace(space: KeyView) {
        bind(space) { onSpace?.invoke() }
        space.isHapticFeedbackEnabled = false
        var longActive = false
        val hold = Runnable {
            longActive = true
            Haptics.longPress(context)
            onVoiceHoldStart?.invoke()
        }
        space.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    longActive = false
                    view.isPressed = true
                    view.removeCallbacks(hold)
                    view.postDelayed(hold, ViewConfiguration.getLongPressTimeout().toLong())
                    true
                }
                MotionEvent.ACTION_UP -> {
                    view.removeCallbacks(hold)
                    view.isPressed = false
                    if (longActive) {
                        longActive = false
                        onVoiceHoldEnd?.invoke()
                    } else view.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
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
    }

    private fun key(
        primary: String = "",
        style: KeyStyle = KeyStyle.LETTER,
        glyph: Glyph? = null,
        glyphSizeDp: Int = 24,
        primarySizeSp: Float = 20f,
        bottomHint: String? = null,
        desc: String? = null,
    ): KeyView = KeyView(
        context,
        primary,
        style,
        glyph = glyph,
        bottomHint = bottomHint,
        primarySizeSp = primarySizeSp,
        glyphSizeDp = glyphSizeDp,
        desc = desc,
    ).also { keyViews += it }

    private fun bind(key: KeyView, action: () -> Unit) {
        key.setOnClickListener {
            Haptics.tap(context)
            action()
        }
    }

    // ------------------------------------------------------------ 识别状态机

    private fun beforeStroke(): Boolean {
        if (released) return false
        if (recognizing) {
            generation++
            recognizing = false
            mainHandler.removeCallbacks(recognizeRunnable)
            return true
        }
        if (pending.isNotEmpty()) {
            val recently = pendingStrokeCount <= 2 &&
                SystemClock.uptimeMillis() - pendingShownAt <= SINGLE_STROKE_CONTINUE_WINDOW_MS
            if (recently) {
                generation++
                pending = emptyList()
                pendingStrokeCount = 0
                pendingShownAt = 0L
                mainHandler.removeCallbacks(recognizeRunnable)
                publishStatus(context.getString(R.string.handwriting_thinking))
                return true
            }
            commitAndClear(pending.first())
        }
        return true
    }

    private fun onStrokeFinished() {
        if (released || board.isEmpty()) return
        mainHandler.removeCallbacks(recognizeRunnable)
        // 笔落即把底栏工具条切为识别/候选行并亮出右侧 ×，不等工作线程返回才反馈。
        publishStatus(context.getString(R.string.handwriting_thinking))
        mainHandler.postDelayed(recognizeRunnable, PAUSE_MS)
    }

    private fun recognizeNow() {
        if (released || board.isEmpty()) return
        val snapshot = board.snapshotStrokes()
        pending = emptyList()
        pendingStrokeCount = 0
        pendingShownAt = 0L
        recognizing = true
        val token = ++generation
        val recognizer = HandwritingRecognizer.get(context)
        publishStatus(context.getString(if (recognizer.isReady) R.string.handwriting_thinking else R.string.handwriting_home_loading))
        worker.execute {
            val result = try {
                // 多个同字模板会命中同一字：多取一些再按展示顺序去重，避免候选条出现重复项。
                recognizer.recognize(snapshot, MAX_CANDIDATES * 2).map { it.label }.distinct().take(MAX_CANDIDATES)
            } catch (_: Throwable) {
                emptyList()
            }
            mainHandler.post {
                if (released || token != generation) return@post
                recognizing = false
                if (result.isEmpty()) {
                    pending = emptyList()
                    publishStatus(context.getString(R.string.handwriting_empty))
                } else {
                    pending = result
                    pendingStrokeCount = snapshot.size
                    pendingShownAt = SystemClock.uptimeMillis()
                    lastStatus = null
                    renderCandidateHost()
                }
            }
        }
    }

    private fun commitAndClear(text: String) {
        clearDraft()
        if (text.isNotEmpty()) onText?.invoke(text)
    }

    /** 右侧 ×：丢弃本字尚未上屏的笔迹、候选与识别任务；不动宿主已上屏文字。 */
    private fun clearDraft() {
        mainHandler.removeCallbacks(recognizeRunnable)
        generation++
        recognizing = false
        pending = emptyList()
        pendingStrokeCount = 0
        pendingShownAt = 0L
        lastStatus = null
        board.clearInk()
        renderCandidateHost()
    }

    /**
     * 右侧 ⌫：有墨迹时撤回最后一笔；如果还有笔画就重识别剩余部分，否则回到空闲。
     * 只有完全没有草稿时才把删除交给宿主输入框。这样不会一边删宿主文字、一边留下待确认笔迹。
     */
    private fun handleBackspace() {
        val hadDraft = !board.isEmpty() || recognizing || pending.isNotEmpty()
        if (hadDraft) {
            mainHandler.removeCallbacks(recognizeRunnable)
            generation++
            recognizing = false
            pending = emptyList()
            pendingStrokeCount = 0
            pendingShownAt = 0L
            lastStatus = null
            board.removeLastStroke()
            if (board.isEmpty()) {
                renderCandidateHost()
            } else {
                publishStatus(context.getString(R.string.handwriting_thinking))
                recognizeNow()
            }
        } else {
            onBackspace?.invoke()
        }
    }

    private fun publishStatus(text: String) {
        lastStatus = text
        pending = emptyList()
        renderCandidateHost()
    }

    // ------------------------------------------------------------ 底栏候选 / 清稿入口

    /**
     * 工具条与候选共用底部第一行：空闲显示参考图的工具图标；墨迹/候选/提示存在时原位换成
     * 候选或识别反馈，并在最右出现 ×。这样没有额外悬浮胶囊遮住宿主，× 也只在有稿时出现。
     */
    private fun renderCandidateHost() {
        val host = candidateHost
        host.removeAllViews()
        val hasCandidates = pending.isNotEmpty()
        val hasDraft = hasCandidates || recognizing || !board.isEmpty()
        if (!hasDraft) {
            host.visibility = View.GONE
            dockToolbar.visibility = View.VISIBLE
            return
        }
        host.visibility = View.VISIBLE
        dockToolbar.visibility = View.GONE
        if (hasCandidates) {
            renderCandidates(host, pending)
        } else {
            host.addView(statusText(lastStatus ?: context.getString(R.string.handwriting_thinking)), LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER,
            ))
        }
        val clear = TextView(context).apply {
            text = "×"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTextColor(palette.candidateSecondary)
            gravity = Gravity.CENTER
            includeFontPadding = false
            contentDescription = "清除手写墨迹与候选"
            isClickable = true
            isFocusable = true
            setOnClickListener {
                Haptics.tap(context)
                clearDraft()
            }
        }
        host.addView(clear, LayoutParams(dp(44), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END or Gravity.CENTER_VERTICAL))
    }

    private fun statusText(label: String): TextView = TextView(context).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(palette.candidateSecondary)
        gravity = Gravity.CENTER
        includeFontPadding = false
        maxLines = 1
        setPadding(dp(12), 0, dp(44), 0)
    }

    private fun renderCandidates(host: FrameLayout, words: List<String>) {
        val scroller = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(4), 0)
        }
        words.forEachIndexed { index, word ->
            val chip = TextView(context).apply {
                text = word
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (index == 0) 22f else 19f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(palette.candidateText)
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
                setPadding(dp(13), 0, dp(13), 0)
                minimumWidth = dp(44)
                contentDescription = context.getString(R.string.handwriting_candidate_description, word, index + 1)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    Haptics.tap(context)
                    commitAndClear(word)
                }
            }
            row.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        scroller.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        host.addView(scroller, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            marginEnd = dp(44)
        })
    }

    // ------------------------------------------------------------ 主题/生命周期

    private fun applyPalette(next: ThemePalette) {
        palette = next
        // 书写区仍透出宿主；Dock 才铺主题实色。灰色标点条与键帽共用 Dock 的实色层次，避免字下透出重影。
        setBackgroundColor(Color.TRANSPARENT)
        dock.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(FullscreenDockPalette.background(next))
        }
        dockIcons.forEach { (button, icon) ->
            icon.setTint(next.hintText)
            button.background = RippleDrawable(ColorStateList.valueOf(next.candidatePressed), null, null)
        }
        punctuationHost.background = GradientDrawable().apply {
            cornerRadius = dpF(12f)
            setColor(FullscreenDockPalette.letterTop(next))
        }
        punctuationChips.forEach { it.setTextColor(next.keyText) }
        keyViews.forEach { it.applyDockPalette(next) }
        board.applyPalette(next)
        renderCandidateHost()
    }

    fun release() {
        if (released) return
        released = true
        mainHandler.removeCallbacks(recognizeRunnable)
        generation++
        pending = emptyList()
        board.clearInk()
        worker.shutdownNow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ThemeRepository.addListener(themeListener)
        applyPalette(ThemeRepository.current(context))
    }

    override fun onDetachedFromWindow() {
        release()
        ThemeRepository.removeListener(themeListener)
        super.onDetachedFromWindow()
    }

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density

    private companion object {
        const val PAUSE_MS = 650L
        const val SINGLE_STROKE_CONTINUE_WINDOW_MS = 1500L
        const val MAX_CANDIDATES = 10
    }
}

/**
 * 全屏手写板：铺满输入法自己的窗口并保存像素坐标笔画。除轻量半透明灰幕、墨迹与细描边外不画面板，
 * 底层宿主页面从灰幕下完整透出，墨迹对比更清楚；底部 Dock 在它上面另铺实色。
 * MOVE/UP 都做边界裁剪，UP 的末端坐标也加入轨迹，避免丢收笔。
 */
@SuppressLint("ViewConstructor")
private class FullscreenInkBoard(context: Context) : View(context) {

    var onBeforeStroke: (() -> Boolean)? = null
    var onStrokeFinished: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val strokes = ArrayList<MutableList<InkPoint>>()
    private val paths = ArrayList<Path>()
    private var activeStroke: MutableList<InkPoint>? = null
    private var activePath: Path? = null
    private var veilColor: Int = 0x1F000000
    private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    // 透明层会跨过白底、深色壁纸、彩色键帽：细白描边只包在墨迹外缘，保证笔画在任意底层上都可见，
    // 不给画布增加底色或模糊遮罩，底层文字仍保持原样清晰。
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7.4f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = 0xCCFFFFFF.toInt()
    }

    init {
        isClickable = true
        isFocusable = false
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun applyPalette(p: ThemePalette) {
        inkPaint.color = if (p.isDark) p.accentBright else p.accent
        // 参考图以约 12% 的轻灰幕压住宿主（白底约 248 → 218）；仍能读清底层内容并看见浮在其上的墨迹。
        veilColor = if (p.isDark) 0x3D000000 else 0x1F000000
        invalidate()
    }

    fun isEmpty(): Boolean = strokes.isEmpty()

    fun snapshotStrokes(): List<HandwritingStroke> = strokes.map { HandwritingStroke(it.toList()) }

    fun removeLastStroke(): Boolean {
        if (activeStroke != null || strokes.isEmpty()) return false
        strokes.removeAt(strokes.lastIndex)
        if (paths.isNotEmpty()) paths.removeAt(paths.lastIndex)
        invalidate()
        return true
    }

    fun clearInk() {
        strokes.clear()
        paths.clear()
        activeStroke = null
        activePath = null
        invalidate()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // 半透明轻灰幕让笔迹和候选在任何宿主背景上都清楚；它不是独立不透明页，宿主内容始终可见。
        canvas.drawColor(veilColor)
        if (paths.isEmpty()) return
        for (path in paths) canvas.drawPath(path, haloPaint)
        for (path in paths) canvas.drawPath(path, inkPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                if (onBeforeStroke?.invoke() == false) return true
                val x = event.x.coerceIn(0f, width.coerceAtLeast(1).toFloat())
                val y = event.y.coerceIn(0f, height.coerceAtLeast(1).toFloat())
                val list = ArrayList<InkPoint>()
                list.add(InkPoint(x, y))
                strokes.add(list)
                activeStroke = list
                val path = Path().apply { moveTo(x, y) }
                paths.add(path)
                activePath = path
                isPressed = true
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val list = activeStroke ?: return true
                val x = event.x.coerceIn(0f, width.coerceAtLeast(1).toFloat())
                val y = event.y.coerceIn(0f, height.coerceAtLeast(1).toFloat())
                val last = list.last()
                val dx = x - last.x
                val dy = y - last.y
                if (dx * dx + dy * dy >= 0.5f) {
                    list.add(InkPoint(x, y))
                    activePath?.lineTo(x, y)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val stroke = activeStroke
                val hadStroke = stroke != null
                if (stroke != null && event.actionMasked == MotionEvent.ACTION_UP) {
                    val x = event.x.coerceIn(0f, width.coerceAtLeast(1).toFloat())
                    val y = event.y.coerceIn(0f, height.coerceAtLeast(1).toFloat())
                    val last = stroke.last()
                    val dx = x - last.x
                    val dy = y - last.y
                    if (dx * dx + dy * dy >= 0.7f) {
                        stroke.add(InkPoint(x, y))
                        activePath?.lineTo(x, y)
                    }
                }
                activeStroke = null
                activePath = null
                isPressed = false
                invalidate()
                if (hadStroke) onStrokeFinished?.invoke()
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                return true
            }
        }
        return true
    }
}
