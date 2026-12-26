package com.erci.ime.voice

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.erci.ime.R
import com.erci.ime.feedback.Haptics
import com.erci.ime.ui.Glyph
import com.erci.ime.ui.GlyphIconView
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository
import kotlin.math.sin

/**
 * M15 语音识别面板（按用户提供的小米语音截图重做）：不再是小浮层卡片，而是覆盖整个输入法窗口的
 * 底部大面板：圆角上缘、灰色渐变底、顶部居中“松手结束”，下方“取消 / 翻译 / 搜索”三个大圆按钮与
 * 点状声波；中下部留给实时字幕或状态说明，底部还有一块浅色穹顶。
 *
 * 状态仍由 AsrService/VoiceController 驱动：聆听→实时字幕；松手→正在转文字（保留最后预览）；
 * 最终 onFinal 上屏并短暂显示“已转成文字”；权限/模型/下载/错误各有说明和相应按钮。
 * “取消”结束会话；“搜索”把当前已出现字幕交给系统浏览器搜索；“翻译”把当前字幕交给用户在设置中
 * 自配的 AI Chat Completions 模型翻译（中文为主→英文，否则→中文），再把译文上屏——两者都需要
 * 已有字幕，没有字幕时只提示“请先说话”，不编造结果。声波点只是装饰动画，不伪装成 PCM 幅度。
 */
@SuppressLint("ViewConstructor")
class VoiceOverlayView(context: Context) : FrameLayout(context) {

    enum class Mode { LISTENING, FINALIZING, PREPARING, LOADING, PERMISSION, ERROR, RECOGNIZED }
    private enum class ActionKind(val labelRes: Int, val glyph: Glyph) {
        CANCEL(R.string.voice_cancel, Glyph.VOICE_CANCEL),
        TRANSLATE(R.string.voice_translate, Glyph.TRANSLATE),
        SEARCH(R.string.voice_search, Glyph.SEARCH),
        GRANT(R.string.voice_grant, Glyph.LOCK),
        RETRY(R.string.voice_retry, Glyph.SPARK_CYCLE),
    }

    var onCancelRequested: (() -> Unit)? = null
    var onRetryRequested: (() -> Unit)? = null
    var onGrantRequested: (() -> Unit)? = null
    var onTranslateRequested: (() -> Unit)? = null
    var onSearchRequested: (() -> Unit)? = null

    private var palette: ThemePalette = ThemeRepository.current(context)
    private val density = resources.displayMetrics.density
    private val themeListener = ThemeRepository.Listener { next -> applyPalette(next) }

    private val titleView: TextView
    private val messageView: TextView
    private val actionsRow: LinearLayout
    private val progressBar: ProgressBar
    private val dots: VoiceDotWaveView
    private val dome: VoiceDomeView

    private var mode: Mode = Mode.LISTENING
    private var releaseToStop = false
    private var transcript: String? = null
    private var titleText: String = ""
    private var messageText: String? = null
    private var largeMessage = false
    private var activeActions: List<ActionKind> = emptyList()

    init {
        background = sheetBackground(palette)
        visibility = GONE
        dome = VoiceDomeView(context)
        addView(dome, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(0), dp(16), 0)
        }
        addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        titleView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setTextColor(palette.voiceText)
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 1
            isSingleLine = true
        }
        column.addView(titleView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)))

        actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
        }
        column.addView(actionsRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(88)))

        val middle = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        messageView = TextView(context).apply {
            setTextColor(palette.voiceText)
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.08f)
            setPadding(dp(10), 0, dp(10), 0)
        }
        middle.addView(messageView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(palette.accent)
            visibility = GONE
        }
        middle.addView(progressBar, LinearLayout.LayoutParams(dp(220), dp(4)).apply { topMargin = dp(14) })
        column.addView(middle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        // 底部留出点状声波的位置（声波作为一个覆盖层画在穹顶之上、导航区之上）。
        column.addView(View(context), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40)))

        dots = VoiceDotWaveView(context).apply { setPalette(palette) }
        addView(
            dots,
            LayoutParams(LayoutParams.MATCH_PARENT, dp(32), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(4)
            },
        )
    }

    // ------------------------------------------------------------ 主题

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ThemeRepository.addListener(themeListener)
        applyPalette(ThemeRepository.current())
    }

    override fun onDetachedFromWindow() {
        ThemeRepository.removeListener(themeListener)
        dots.stop()
        super.onDetachedFromWindow()
    }

    private fun applyPalette(next: ThemePalette) {
        palette = next
        background = sheetBackground(next)
        titleView.setTextColor(next.voiceText)
        messageView.setTextColor(next.voiceText)
        progressBar.progressTintList = ColorStateList.valueOf(next.accent)
        dome.setPalette(next)
        dots.setPalette(next)
        rebuildActions()
        refresh()
    }

    private fun sheetBackground(p: ThemePalette): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(p.panelBg, p.voiceCard),
    ).apply {
        shape = GradientDrawable.RECTANGLE
        val r = dpF(26f)
        cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
    }

    // ------------------------------------------------------------ 状态

    /** 新一轮语音开始前清掉上一轮字幕；不影响随后 showPreparing/showPermission 设置的标题。 */
    fun newSession() {
        transcript = null
    }

    fun currentTranscript(): String? = transcript?.takeIf { it.isNotBlank() }

    fun showListening(releaseToStop: Boolean = false) {
        this.releaseToStop = releaseToStop
        mode = Mode.LISTENING
        activeActions = listOf(ActionKind.CANCEL, ActionKind.TRANSLATE, ActionKind.SEARCH)
        progressBar.visibility = GONE
        dots.visibility = VISIBLE
        dots.start()
        rebuildActions()
        refresh()
        visibility = VISIBLE
    }

    fun showFinalizing(holdingReleased: Boolean = false) {
        mode = Mode.FINALIZING
        activeActions = listOf(ActionKind.CANCEL, ActionKind.TRANSLATE, ActionKind.SEARCH)
        progressBar.visibility = GONE
        dots.visibility = VISIBLE
        dots.stop()
        rebuildActions()
        refresh()
        visibility = VISIBLE
    }

    fun showPreparing() {
        present(Mode.PREPARING, context.getString(R.string.voice_preparing), context.getString(R.string.voice_preparing_hint), false, listOf(ActionKind.CANCEL), false)
    }

    fun showLoading(percent: Int?) {
        titleText = if (percent == null) {
            context.getString(R.string.voice_downloading) + "…"
        } else {
            context.getString(R.string.voice_downloading) + " ${percent.coerceIn(0, 100)}%"
        }
        messageText = context.getString(R.string.voice_downloading_hint)
        largeMessage = false
        mode = Mode.LOADING
        activeActions = listOf(ActionKind.CANCEL)
        progressBar.visibility = VISIBLE
        progressBar.isIndeterminate = percent == null
        if (percent != null) progressBar.progress = percent.coerceIn(0, 100)
        dots.visibility = GONE
        dots.stop()
        rebuildActions()
        refresh()
        visibility = VISIBLE
    }

    fun showPermission() {
        present(Mode.PERMISSION, context.getString(R.string.voice_permission_denied), context.getString(R.string.voice_permission_hint), false, listOf(ActionKind.CANCEL, ActionKind.GRANT), false)
    }

    fun showModelUnavailable() {
        present(Mode.ERROR, context.getString(R.string.voice_model_unavailable), context.getString(R.string.voice_model_hint), false, listOf(ActionKind.CANCEL, ActionKind.RETRY), false)
    }

    fun showError(messageRes: Int, hintRes: Int) {
        present(Mode.ERROR, context.getString(messageRes), context.getString(hintRes), false, listOf(ActionKind.CANCEL, ActionKind.RETRY), false)
    }

    /** 转写完成：最终文字已提交，短暂保留大面板展示结果；700ms 后 Service 自动收起。 */
    fun showRecognized() {
        mode = Mode.RECOGNIZED
        activeActions = emptyList()
        progressBar.visibility = GONE
        dots.visibility = GONE
        dots.stop()
        rebuildActions()
        refresh()
        visibility = VISIBLE
    }

    /** 异步识别预览：只更新已有句子的字幕；空预览不擦掉上一句；只允许在聆听/转写/结果态写入。 */
    fun setPartial(text: String?) {
        if (mode != Mode.LISTENING && mode != Mode.FINALIZING && mode != Mode.RECOGNIZED) return
        if (!text.isNullOrBlank()) transcript = text
        refresh()
    }

    fun hide() {
        visibility = GONE
        progressBar.visibility = GONE
        dots.stop()
    }

    private fun present(
        nextMode: Mode,
        title: String,
        message: String?,
        large: Boolean,
        actions: List<ActionKind>,
        showProgress: Boolean,
    ) {
        mode = nextMode
        titleText = title
        messageText = message
        largeMessage = large
        activeActions = actions
        progressBar.visibility = if (showProgress) VISIBLE else GONE
        dots.visibility = GONE
        dots.stop()
        rebuildActions()
        refresh()
        visibility = VISIBLE
    }

    private fun refresh() {
        when (mode) {
            Mode.LISTENING -> {
                titleView.text = context.getString(if (releaseToStop) R.string.voice_release_to_stop else R.string.voice_listening)
                val real = transcript?.takeIf { it.isNotBlank() }
                messageView.text = real.orEmpty()
                messageView.visibility = if (real != null) VISIBLE else GONE
                styleMessage(real != null)
            }
            Mode.FINALIZING -> {
                titleView.text = context.getString(R.string.voice_transcribing)
                val real = transcript?.takeIf { it.isNotBlank() }
                messageView.text = real ?: context.getString(R.string.voice_transcribing_hint)
                messageView.visibility = VISIBLE
                styleMessage(real != null)
            }
            Mode.RECOGNIZED -> {
                val real = transcript?.takeIf { it.isNotBlank() }
                titleView.text = context.getString(if (real != null) R.string.voice_recognized else R.string.voice_no_speech)
                messageView.text = real ?: context.getString(R.string.voice_error_hint)
                messageView.visibility = VISIBLE
                styleMessage(real != null)
            }
            else -> {
                titleView.text = titleText
                messageView.text = messageText.orEmpty()
                messageView.visibility = if (messageText.isNullOrEmpty()) GONE else VISIBLE
                styleMessage(largeMessage)
            }
        }
        titleView.setTextColor(palette.voiceText)
    }

    private fun styleMessage(large: Boolean) {
        messageView.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (large) 21f else 13.5f)
        messageView.setTypeface(Typeface.create(if (large) "sans-serif-medium" else "sans-serif", Typeface.NORMAL))
        messageView.setTextColor(if (large) palette.voiceText else palette.voiceHint)
    }

    // ------------------------------------------------------------ 圆形动作按钮

    private fun rebuildActions() {
        actionsRow.removeAllViews()
        if (activeActions.isEmpty()) {
            actionsRow.layoutParams = actionsRow.layoutParams.apply { height = 0 }
            return
        }
        actionsRow.layoutParams = actionsRow.layoutParams.apply { height = dp(88) }
        for ((index, kind) in activeActions.withIndex()) {
            val label = context.getString(kind.labelRes)
            val item = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                contentDescription = label
                isClickable = true
                isFocusable = true
                background = RippleDrawable(ColorStateList.valueOf(palette.candidatePressed), null, null)
                setOnClickListener {
                    Haptics.tap(context)
                    perform(kind)
                }
            }
            val bubble = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(palette.voiceCard)
                    setStroke(dp(1), palette.voiceStroke)
                }
            }
            bubble.addView(GlyphIconView(context, kind.glyph, 27, palette.voiceText), LayoutParams(dp(27), dp(27), Gravity.CENTER))
            item.addView(bubble, LinearLayout.LayoutParams(dp(56), dp(56)))
            item.addView(TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                setTextColor(palette.voiceText)
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(0, dp(6), 0, 0)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            actionsRow.addView(item, LinearLayout.LayoutParams(dp(86), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                if (index > 0) marginStart = dp(4)
            })
        }
    }

    private fun perform(kind: ActionKind) {
        when (kind) {
            ActionKind.CANCEL -> onCancelRequested?.invoke()
            ActionKind.TRANSLATE -> onTranslateRequested?.invoke()
            ActionKind.SEARCH -> onSearchRequested?.invoke()
            ActionKind.GRANT -> onGrantRequested?.invoke()
            ActionKind.RETRY -> onRetryRequested?.invoke()
        }
    }

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density

    // ------------------------------------------------------------ 背景穹顶 + 点状声波

    /** 底部浅色穹顶：只画柔和的椭圆渐变，不拦截触摸。 */
    private class VoiceDomeView(context: Context) : View(context) {
        private var palette: ThemePalette = ThemeRepository.current(context)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var shader: LinearGradient? = null

        init {
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            paint.style = Paint.Style.FILL
        }

        fun setPalette(next: ThemePalette) {
            palette = next
            rebuildShader(width.toFloat(), height.toFloat())
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            rebuildShader(w.toFloat(), h.toFloat())
        }

        /** 穹顶渐变只在一次尺寸/主题变化时建造，onDraw 仅复用，不每帧分配。 */
        private fun rebuildShader(w: Float, h: Float) {
            if (w <= 0f || h <= 0f) {
                shader = null
                paint.shader = null
                return
            }
            val top = h * 0.72f
            val c = palette.voiceCard
            shader = LinearGradient(
                0f, top, 0f, h * 1.04f,
                (c and 0x00FFFFFF) or 0xCC000000.toInt(),
                (c and 0x00FFFFFF),
                Shader.TileMode.CLAMP,
            )
            paint.shader = shader
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            if (paint.shader == null) rebuildShader(w, h)
            rect.set(-w * 0.2f, h * 0.72f, w * 1.2f, h * 1.5f)
            canvas.drawOval(rect, paint)
        }
    }

    /** 底部横向蓝色点阵，聆听时随相位轻微起伏；纯装饰，不代表真实麦克风幅度。 */
    private class VoiceDotWaveView(context: Context) : View(context) {
        private var palette: ThemePalette = ThemeRepository.current(context)
        private val density = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private var phase = 0f
        private var animator: android.animation.ValueAnimator? = null

        init {
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun setPalette(next: ThemePalette) {
            palette = next
            paint.color = next.accent
            invalidate()
        }

        fun start() {
            if (animator != null) return
            animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1800L
                repeatCount = android.animation.ValueAnimator.INFINITE
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener {
                    phase = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun stop() {
            animator?.cancel()
            animator = null
            phase = 0.25f
            invalidate()
        }

        override fun onDetachedFromWindow() {
            stop()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val count = 32
            val span = w * 0.68f
            val startX = (w - span) / 2f
            val step = span / (count - 1)
            val radius = 1.45f * density
            val centerY = h / 2f
            val amp = if (animator != null) 1.6f * density else 0.4f * density
            for (i in 0 until count) {
                val y = centerY + sin(phase * 2.0 * Math.PI + i * 0.55).toFloat() * amp
                canvas.drawCircle(startX + i * step, y, radius, paint)
            }
        }
    }
}
