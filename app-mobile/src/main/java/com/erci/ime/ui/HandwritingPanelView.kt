package com.erci.ime.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.erci.ime.R
import com.erci.ime.feedback.Haptics
import com.erci.ime.handwriting.HandwritingRecognizer
import com.erci.ime.handwriting.HandwritingStroke
import com.erci.ime.handwriting.InkPoint
import com.erci.ime.ui.theme.GlassBackdropDrawable
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * M17 手写键盘两形态（对齐用户提供的小米截图）：
 *
 * **半屏手写**（fullScreen=false，compact panel，高 224dp，顶部候选工具栏保留）：
 * 左边大块白色“自由书写”圆角手写板；右边竖列 ⌫ + `，。？！@`；底行 符号/123/宽空格(长按语音)/中英/蓝色换行。
 * 笔迹直接画在白板上，识别候选显示在顶部候选栏（“手写候选”），不挤占板面。
 *
 * **全屏手写**：M24 起由 [FullscreenHandwritingView] 作为当前输入法窗口的透明全屏布局实现；
 * 本类保留的 fullScreen=true 分支只是 M19 的历史窗内全宽字板，供内部构造兼容，不参与真实全屏入口。
 * 两条手写路径都复用同一离线识别状态机，并共享“⌫ 先撤最后一笔、× 清空草稿”语义。
 *
 * 识别复用 M16 优化后的离线 HandwritingRecognizer（3,000 常用字/3,350 模板/10 候选）；单笔候选 1.5s 内
 * 继续落笔保留旧笔画重识别整字；点候选提交并清墨；候选未选继续写完多笔则自动确认首候选开始新字。
 * 不联网、不记录笔迹文本。离开/返回键盘时释放回调与线程，不把晚到结果写进新输入框。
 */
@SuppressLint("ViewConstructor")
class HandwritingPanelView(
    context: Context,
    private val fullScreen: Boolean,
    private val onText: (String) -> Unit,
    private val onSpace: () -> Unit,
    private val onBackspace: () -> Unit,
    private val onEnter: () -> Unit,
    private val onOpenSymbols: () -> Unit,
    private val onOpenNumbers: () -> Unit,
    private val onSymbol: (String) -> Unit,
    private val onLanguage: () -> Unit,
    private val onVoiceHoldStart: () -> Unit,
    private val onVoiceHoldEnd: () -> Unit,
    private val onToggleSize: () -> Unit,
    private val externalStatus: ((String) -> Unit)? = null,
    private val externalCandidates: ((List<String>, (String) -> Unit) -> Unit)? = null,
    private val externalIdle: (() -> Unit)? = null,
) : FrameLayout(context) {

    private var palette: ThemePalette = ThemeRepository.current(context)
    private val density = resources.displayMetrics.density
    private val glass = GlassBackdropDrawable(palette, 26f * density, opaque = true)
    private val keyViews = ArrayList<KeyView>()
    private val canvas: HandwritingCanvasView
    private var candidateHost: FrameLayout? = null
    private var stripBuilt = false
    private var lastStatus: String? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "erci-hw-keyboard").apply { isDaemon = true }
    }
    private var pending: List<String> = emptyList()
    /** M31：识别成功的草稿已自动隐藏；续写单笔或撤回时用这份坐标恢复，不丢字。 */
    private var recognizedDraft: List<HandwritingStroke> = emptyList()
    private var pendingStrokeCount = 0
    private var pendingShownAt = 0L
    private var recognizing = false
    private var generation = 0
    private var released = false
    private val recognizeRunnable = Runnable { recognizeNow() }
    private val themeListener = ThemeRepository.Listener { next -> applyPalette(next) }

    init {
        background = glass
        setPadding(dp(5), dp(4), dp(5), dp(5))
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        addView(column, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        if (fullScreen) {
            // 全屏态第一行：[半屏切换] [候选/标点条] [⌫]
            val strip = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val toggle = KeyView(context, context.getString(R.string.handwriting_half_switch), KeyStyle.FUNCTION, primarySizeSp = 13f, desc = context.getString(R.string.handwriting_half_switch))
            click(toggle) { onToggleSize() }
            keyViews += toggle
            strip.addView(toggle, LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.MATCH_PARENT))

            val host = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dpF(12f)
                    setColor(palette.panelCard)
                    setStroke(dp(1), palette.panelCardStroke)
                }
            }
            candidateHost = host
            strip.addView(host, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = dp(4); marginEnd = dp(4)
            })

            val clear = KeyView(context, "×", KeyStyle.FUNCTION, primarySizeSp = 23f, desc = "清除手写笔迹与候选")
            click(clear) { clearAll() }
            keyViews += clear
            strip.addView(clear, LinearLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.MATCH_PARENT).apply { marginEnd = dp(4) })
            val back = KeyView(context, style = KeyStyle.FUNCTION, glyph = Glyph.BACKSPACE, glyphSizeDp = 22, desc = context.getString(R.string.key_backspace))
            click(back) { handleBackspace() }
            keyViews += back
            strip.addView(back, LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.MATCH_PARENT))
            column.addView(strip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)))
            column.addView(View(context), LinearLayout.LayoutParams(1, dp(4)))
            canvas = buildCanvas()
            column.addView(canvas, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            column.addView(View(context), LinearLayout.LayoutParams(1, dp(4)))
        } else {
            val body = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            canvas = buildCanvas()
            body.addView(canvas, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            val right = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(dp(52), ViewGroup.LayoutParams.MATCH_PARENT).apply { marginStart = dp(5) }
            }
            val back = KeyView(context, style = KeyStyle.FUNCTION, glyph = Glyph.BACKSPACE, glyphSizeDp = 23, desc = context.getString(R.string.key_backspace))
            click(back) { handleBackspace() }
            keyViews += back
            right.addView(back, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)))
            val puncts = listOf("，", "。", "?", "！", "@")
            val punctColumn = T9SideColumnView(
                context,
                puncts.map { T9SideItem(label = it, desc = it) },
            ) { item -> onSymbol(item.label) }
            right.addView(punctColumn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(4) })
            body.addView(right)
            column.addView(body)
            column.addView(View(context), LinearLayout.LayoutParams(1, dp(4)))
        }

        column.addView(buildBottomRow(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        applyPalette(palette)
        if (fullScreen) renderInternalIdle()
    }

    private fun buildCanvas(): HandwritingCanvasView = HandwritingCanvasView(context, fullScreen).apply {
        contentDescription = context.getString(R.string.handwriting_limited)
        onBeforeStroke = { beforeStroke() }
        onStrokeFinished = { onStrokeFinished() }
    }

    private fun click(key: KeyView, action: () -> Unit) {
        key.setOnClickListener {
            Haptics.tap(context)
            action()
        }
    }

    private fun buildBottomRow(): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun add(key: KeyView, weight: Float) {
            key.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight).apply {
                if (row.childCount > 0) marginStart = dp(4)
            }
            keyViews += key
            row.addView(key)
        }
        val symbols = KeyView(context, context.getString(R.string.key_symbols), KeyStyle.FUNCTION, primarySizeSp = 14f)
        click(symbols) { onOpenSymbols() }
        add(symbols, 1.15f)
        val digits = KeyView(context, "123", KeyStyle.FUNCTION, primarySizeSp = 15f, desc = context.getString(R.string.key_numbers))
        digits.setOnClickListener {
            Haptics.longPress(context)
            onOpenNumbers()
        }
        add(digits, 0.9f)
        val space = KeyView(context, style = KeyStyle.LETTER, glyph = Glyph.MIC, glyphSizeDp = 24, desc = context.getString(R.string.key_space_voice))
        bindVoiceSpace(space)
        add(space, 2.65f)
        val lang = KeyView(context, "中/英", KeyStyle.FUNCTION, primarySizeSp = 14f, desc = context.getString(R.string.key_language))
        click(lang) { onLanguage() }
        add(lang, 1.08f)
        val newline = KeyView(context, context.getString(R.string.key_newline), KeyStyle.ENTER, primarySizeSp = 16f, desc = context.getString(R.string.key_newline_desc))
        click(newline) { onEnter() }
        add(newline, 1.25f)
        return row
    }

    /** 与 26 键一致的宽空格手势：轻点空格，长按进入语音；松手结束；取消立即收起。 */
    private fun bindVoiceSpace(space: KeyView) {
        click(space) { onSpace() }
        space.isHapticFeedbackEnabled = false
        var longActive = false
        val hold = Runnable {
            longActive = true
            Haptics.longPress(context)
            onVoiceHoldStart()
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
                        onVoiceHoldEnd()
                    } else view.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.removeCallbacks(hold)
                    view.isPressed = false
                    if (longActive) {
                        longActive = false
                        onVoiceHoldEnd()
                    }
                    true
                }
                else -> true
            }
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
            val recentlySingle = pendingStrokeCount <= 1 &&
                SystemClock.uptimeMillis() - pendingShownAt <= SINGLE_STROKE_CONTINUE_WINDOW_MS
            if (recentlySingle) {
                restoreRecognizedDraft()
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
        if (released || canvas.isEmpty()) return
        mainHandler.removeCallbacks(recognizeRunnable)
        mainHandler.postDelayed(recognizeRunnable, PAUSE_MS)
    }

    private fun recognizeNow() {
        if (released || canvas.isEmpty()) return
        val snapshot = canvas.snapshotStrokes()
        pending = emptyList()
        pendingStrokeCount = 0
        pendingShownAt = 0L
        recognizing = true
        val token = ++generation
        val recognizer = HandwritingRecognizer.get(context)
        publishStatus(context.getString(if (recognizer.isReady) R.string.handwriting_thinking else R.string.handwriting_home_loading))
        worker.execute {
            val result = try {
                // 多个同字模板可能命中同一个字：多取一些再去重截断，避免候选条显示重复项。
                recognizer.recognize(snapshot, MAX_CANDIDATES * 2).map { it.label }.distinct().take(MAX_CANDIDATES)
            } catch (_: Throwable) {
                emptyList()
            }
            mainHandler.post {
                if (released || token != generation) return@post
                recognizing = false
                if (result.isEmpty()) {
                    pending = emptyList()
                    lastStatus = context.getString(R.string.handwriting_empty)
                    publishStatus(lastStatus!!)
                } else {
                    pending = result
                    pendingStrokeCount = snapshot.size
                    pendingShownAt = SystemClock.uptimeMillis()
                    // M31：一识别成功就清掉可见笔迹，保留候选可供点选；续写/撤回需要时恢复隐藏草稿。
                    recognizedDraft = snapshot
                    canvas.clearInk()
                    publishCandidates(result)
                }
            }
        }
    }

    private fun commitAndClear(text: String) {
        clearState()
        if (text.isNotEmpty()) onText(text)
    }

    /**
     * M21：右侧 ⌫ 先处理手写草稿——有笔画时撤回最后一笔并重识别剩余部分，
     * 没笔画时才删除宿主输入框的前一个字。顶部候选栏右端的 × 仍由 [clearAll] 清空全部草稿。
     */
    private fun handleBackspace() {
        val hadDraft = !canvas.isEmpty() || recognizing || pending.isNotEmpty()
        if (!hadDraft) {
            onBackspace()
            return
        }
        mainHandler.removeCallbacks(recognizeRunnable)
        generation++
        recognizing = false
        pending = emptyList()
        pendingStrokeCount = 0
        pendingShownAt = 0L
        lastStatus = null
        if (canvas.isEmpty() && recognizedDraft.isNotEmpty()) {
            canvas.restoreStrokes(recognizedDraft)
            recognizedDraft = emptyList()
        }
        canvas.removeLastStroke()
        if (canvas.isEmpty()) {
            publishIdle()
        } else {
            publishStatus(context.getString(R.string.handwriting_thinking))
            recognizeNow()
        }
    }

    /** 右侧 ×：丢弃本次尚未上屏的手写墨迹、待确认候选与识别计时；不动宿主已上屏文字。 */
    fun clearAll() {
        clearState()
        lastStatus = null
    }

    private fun clearState() {
        mainHandler.removeCallbacks(recognizeRunnable)
        generation++
        recognizing = false
        pending = emptyList()
        pendingStrokeCount = 0
        pendingShownAt = 0L
        recognizedDraft = emptyList()
        canvas.clearInk()
        publishIdle()
    }

    private fun restoreRecognizedDraft() {
        if (recognizedDraft.isEmpty() || !canvas.isEmpty()) return
        canvas.restoreStrokes(recognizedDraft)
        recognizedDraft = emptyList()
    }

    private fun publishStatus(text: String) {
        lastStatus = text
        if (fullScreen) renderInternalStatus(text)
        else externalStatus?.invoke(text)
    }

    private fun publishCandidates(words: List<String>) {
        lastStatus = null
        if (fullScreen) renderInternalCandidates(words)
        else externalCandidates?.invoke(words) { label -> commitAndClear(label) }
    }

    private fun publishIdle() {
        lastStatus = null
        if (fullScreen) renderInternalIdle()
        else externalIdle?.invoke()
    }

    // ------------------------------------------------------------ 全屏态的内部候选/标点条

    private fun renderInternalIdle() {
        val host = candidateHost ?: return
        host.removeAllViews()
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        for (label in listOf("，", "。", "？", "！", "@")) {
            val cell = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setTextColor(palette.panelText)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                includeFontPadding = false
                isClickable = true
                isFocusable = true
                contentDescription = label
                setOnClickListener {
                    Haptics.tap(context)
                    onSymbol(label)
                }
            }
            row.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        host.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun renderInternalStatus(text: String) {
        val host = candidateHost ?: return
        host.removeAllViews()
        host.addView(TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(palette.panelSecondary)
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 1
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun renderInternalCandidates(words: List<String>) {
        val host = candidateHost ?: return
        host.removeAllViews()
        val scroller = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
        }
        words.forEachIndexed { index, word ->
            val chip = TextView(context).apply {
                text = word
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (index == 0) 19f else 17f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(if (index == 0) palette.candidateText else palette.panelText)
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
                setPadding(dp(12), 0, dp(12), 0)
                minimumWidth = dp(36)
                contentDescription = context.getString(R.string.handwriting_candidate_description, word, index + 1)
                isClickable = true
                isFocusable = true
                if (index == 0) background = GradientDrawable().apply {
                    cornerRadius = dpF(14f); setColor(palette.voiceCard); setStroke(dp(1), palette.candidateItemStroke)
                }
                setOnClickListener {
                    Haptics.tap(context)
                    commitAndClear(word)
                }
            }
            row.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        scroller.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        host.addView(scroller, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    // ------------------------------------------------------------ 主题/生命周期

    private fun applyPalette(next: ThemePalette) {
        palette = next
        glass.update(next)
        keyViews.forEach { it.applyPalette(next) }
        canvas.applyPalette(next)
        candidateHost?.background = GradientDrawable().apply {
            cornerRadius = dpF(12f)
            setColor(next.panelCard)
            setStroke(dp(1), next.panelCardStroke)
        }
        if (fullScreen) {
            when {
                pending.isNotEmpty() -> renderInternalCandidates(pending)
                lastStatus != null -> renderInternalStatus(lastStatus!!)
                else -> renderInternalIdle()
            }
        }
    }

    fun release() {
        if (released) return
        released = true
        mainHandler.removeCallbacks(recognizeRunnable)
        generation++
        pending = emptyList()
        canvas.releaseInk()
        worker.shutdownNow()
        if (fullScreen) {
            candidateHost?.removeAllViews()
        } else {
            externalIdle?.invoke()
        }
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
 * 手写板画布：半屏为白色圆角“自由书写”板，全屏为整块输入区大字板；只接收落在板内的笔迹。
 * 归一化/识别都在 HandwritingRecognizer 中完成；此处保留原始坐标笔画并负责墨水渲染。
 */
@SuppressLint("ViewConstructor")
private class HandwritingCanvasView(context: Context, private val fullScreen: Boolean) : View(context) {
    var onBeforeStroke: (() -> Boolean)? = null
    var onStrokeFinished: (() -> Unit)? = null

    private var palette: ThemePalette = ThemeRepository.current(context)
    private val density = resources.displayMetrics.density
    private val strokes = ArrayList<HandwritingStroke>()
    private val paths = ArrayList<Path>()
    private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.4f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val padPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val placeholderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val padRect = RectF()
    private var activeStroke: MutableList<InkPoint>? = null
    private var activePath: Path? = null

    fun applyPalette(next: ThemePalette) {
        palette = next
        inkPaint.color = next.accent
        padPaint.color = if (fullScreen) Color.TRANSPARENT else next.key
        borderPaint.color = next.keyStroke
        borderPaint.strokeWidth = Math.max(1f, density)
        placeholderPaint.color = next.panelSecondary
        placeholderPaint.alpha = 160
        invalidate()
    }

    fun isEmpty(): Boolean = strokes.isEmpty()

    fun snapshotStrokes(): List<HandwritingStroke> = strokes.map { HandwritingStroke(it.points.toList()) }

    fun removeLastStroke(): Boolean {
        if (activeStroke != null || strokes.isEmpty()) return false
        strokes.removeAt(strokes.lastIndex)
        if (paths.isNotEmpty()) paths.removeAt(paths.lastIndex)
        invalidate()
        return true
    }

    fun clearInk() {
        activeStroke = null
        activePath = null
        strokes.clear()
        paths.clear()
        invalidate()
    }

    /** M31：把已识别但自动清除的草稿恢复为可继续追加/撤回的真实笔迹。 */
    fun restoreStrokes(snapshot: List<HandwritingStroke>) {
        clearInk()
        for (stroke in snapshot) {
            val pts = stroke.points.toList()
            strokes.add(HandwritingStroke(pts))
            val path = Path()
            if (pts.isNotEmpty()) {
                path.moveTo(pts[0].x, pts[0].y)
                for (i in 1 until pts.size) path.lineTo(pts[i].x, pts[i].y)
            }
            paths.add(path)
        }
        invalidate()
    }

    fun releaseInk() {
        clearInk()
        onBeforeStroke = null
        onStrokeFinished = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        padRect.set(0f, 0f, w, h)
        val radius = 16f * density
        if (!fullScreen) {
            canvas.drawRoundRect(padRect, radius, radius, padPaint)
            canvas.drawRoundRect(padRect, radius, radius, borderPaint)
        }
        if (strokes.isEmpty() && activeStroke == null) {
            placeholderPaint.textSize = 12.5f * density
            val placeholder = context.getString(if (fullScreen) R.string.handwriting_full_placeholder else R.string.handwriting_free_write)
            val baseline = h - 11f * density
            canvas.drawText(placeholder, 13f * density, baseline, placeholderPaint)
        }
        for (path in paths) canvas.drawPath(path, inkPaint)
        activePath?.let { canvas.drawPath(it, inkPaint) }
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (onBeforeStroke?.invoke() == false) return true
                val stroke = ArrayList<InkPoint>()
                stroke.add(InkPoint(event.x, event.y))
                strokes.add(HandwritingStroke(stroke))
                activeStroke = stroke
                val path = Path().apply { moveTo(event.x, event.y) }
                paths.add(path)
                activePath = path
                isPressed = true
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val stroke = activeStroke ?: return true
                val last = stroke.lastOrNull()
                if (last != null) {
                    val dx = event.x - last.x
                    val dy = event.y - last.y
                    if (dx * dx + dy * dy >= 0.7f) {
                        val p = InkPoint(event.x, event.y)
                        stroke.add(p)
                        activePath?.lineTo(p.x, p.y)
                        invalidate()
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val stroke = activeStroke
                val hadStroke = stroke != null
                // M17：补收 ACTION_UP 的末尾坐标。抬起点常是笔画末端，只处理 MOVE 会把最后一截
                // （快速一竖/一横的收笔）丢掉，导致“十”写成偏下的十字被误认成本/木。
                if (hadStroke && event.actionMasked == MotionEvent.ACTION_UP) {
                    val last = stroke!!.lastOrNull()
                    if (last != null) {
                        val dx = event.x - last.x
                        val dy = event.y - last.y
                        if (dx * dx + dy * dy >= 0.7f) {
                            val p = InkPoint(event.x, event.y)
                            stroke.add(p)
                            activePath?.lineTo(p.x, p.y)
                        }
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

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density
}
