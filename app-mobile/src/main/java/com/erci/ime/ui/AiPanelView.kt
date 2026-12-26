package com.erci.ime.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.erci.engine.ai.AiClient
import com.erci.engine.ai.AiConfig
import com.erci.engine.ai.AiTextTarget
import com.erci.ime.ai.AiSettings
import com.erci.ime.feedback.Haptics
import com.erci.ime.ui.theme.GlassBackdropDrawable
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository

/** 界面只拿润色目标，不直接触碰 InputConnection。 */
sealed class AiUiCapture {
    data class Ready(val target: AiTextTarget) : AiUiCapture()
    data class Unavailable(val message: String) : AiUiCapture()
}

interface AiInputBridge {
    fun captureForAi(): AiUiCapture

    /** 成功返回 null；失败返回给用户看的原因。 */
    fun replaceForAi(target: AiTextTarget, replacement: String): String?
    fun openAiSettings()
}

/**
 * AI 润句抽屉：明确显示当前语言模型，读取当前选区/句子，用自定义 OpenAI 兼容模型生成结果。
 * 网络只在用户点开 AI 后发起；结果先预览，点“替换原句”才写入输入框。请求不阻塞主线程。
 */
class AiPanelView(
    context: Context,
    private val bridge: AiInputBridge,
    private val onClose: () -> Unit,
) : FrameLayout(context) {

    private val palette: ThemePalette = ThemeRepository.current(context)
    private val density = resources.displayMetrics.density
    private var target: AiTextTarget? = null
    private var generation = 0
    private var active = true

    private val modelBadge: TextView
    private val status: TextView
    private val source: TextView
    private val result: TextView
    private val polishButton: TextView
    private val copyButton: TextView
    private val replaceButton: TextView
    /** 仅保存模型成功返回的结果；输入框占位提示、进度和错误文本永远不能拿去替换原文。 */
    private var polishedResult: String? = null

    init {
        background = GlassBackdropDrawable(palette, 26f * density, opaque = true)
        setPadding(dp(16), dp(10), dp(16), dp(14))

        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(42)
        }
        val title = TextView(context).apply {
            text = "AI 润句"
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(palette.panelText)
        }
        header.addView(title)
        modelBadge = TextView(context).apply {
            textSize = 11f
            setTextColor(palette.accentText)
            setBackgroundColor(Color.TRANSPARENT)
            background = rounded(palette.accent, 20f)
            setPadding(dp(9), dp(4), dp(9), dp(4))
            maxLines = 1
            text = "模型  ${AiSettings.displayName(AiSettings.load(context))}"
            contentDescription = "当前语言模型"
        }
        header.addView(modelBadge, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(10)
            marginEnd = dp(8)
        })
        header.addView(action("模型设置", palette.panelCard, palette.panelText) {
            bridge.openAiSettings()
        }, LinearLayout.LayoutParams(dp(82), dp(36)))
        header.addView(action("收起", palette.panelCard, palette.panelText) {
            onClose()
        }, LinearLayout.LayoutParams(dp(56), dp(36)).apply { marginStart = dp(6) })
        column.addView(header)

        status = TextView(context).apply {
            textSize = 12f
            setTextColor(palette.panelSecondary)
            setPadding(0, dp(3), 0, dp(3))
            text = "正在读取当前选区或句子…"
        }
        column.addView(status)

        source = TextView(context).apply {
            textSize = 12f
            setTextColor(palette.panelSecondary)
            maxLines = 2
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = roundedStroke(palette.panelCard, palette.panelCardStroke, 12f)
            visibility = View.GONE
        }
        column.addView(source, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) })

        result = TextView(context).apply {
            textSize = 15f
            setTextColor(palette.panelText)
            gravity = Gravity.TOP or Gravity.START
            minHeight = dp(76)
            maxLines = 4
            setTextIsSelectable(true)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundedStroke(palette.panelCard, palette.panelCardStroke, 14f)
            hint = "润色结果会显示在这里"
            setTextColor(palette.panelSecondary)
            text = hint
        }
        column.addView(result, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(7) })

        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        polishButton = action("重新润色", palette.accent, palette.accentText) { beginPolish() }
        replaceButton = action("替换原句", palette.primaryButtonBg, palette.primaryButtonText) { applyResult() }
        copyButton = action("复制结果", palette.panelCard, palette.panelText) { copyResult() }
        // 初始只有占位提示，未收到模型成功结果前禁止复制和替换，避免把提示/错误当作润色文本。
        setActionEnabled(copyButton, false)
        setActionEnabled(replaceButton, false)
        actions.addView(polishButton, LinearLayout.LayoutParams(0, dp(40), 1f))
        actions.addView(copyButton, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(7) })
        actions.addView(replaceButton, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(7) })
        column.addView(actions, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        active = true
        post { captureAndMaybeRun() }
    }

    override fun onDetachedFromWindow() {
        active = false
        generation++
        super.onDetachedFromWindow()
    }

    private fun captureAndMaybeRun() {
        if (!active) return
        val config = AiSettings.load(context)
        modelBadge.text = "模型  ${AiSettings.displayName(config)}"
        when (val captured = bridge.captureForAi()) {
            is AiUiCapture.Ready -> {
                target = captured.target
                source.visibility = View.VISIBLE
                source.text = "原句  ${preview(captured.target.text)}"
                if (AiSettings.isConfigured(config)) beginPolish() else {
                    setStatus("请先点“模型设置”配置接口地址和模型名称；本机免密钥模型可留空密钥")
                }
            }
            is AiUiCapture.Unavailable -> {
                target = null
                source.visibility = View.GONE
                setStatus(captured.message)
            }
        }
    }

    private fun beginPolish() {
        val current = target
        if (current == null) {
            setStatus("当前没有可润色的文字，请把光标放在句子中或先选中一段文字")
            return
        }
        val config = AiSettings.load(context)
        if (!AiSettings.isConfigured(config)) {
            setStatus("尚未配置模型，请先点右上角“模型设置”")
            return
        }
        generation++
        val requestGeneration = generation
        polishedResult = null
        setActionEnabled(polishButton, false)
        setActionEnabled(copyButton, false)
        setActionEnabled(replaceButton, false)
        result.text = "正在请求模型…"
        result.setTextColor(palette.panelSecondary)
        setStatus("正在请 ${AiSettings.displayName(config)} 优化，原文只发送到你在设置中填写的接口")
        Thread({
            val outcome = AiClient.polish(config, current.text)
            post {
                if (!active || requestGeneration != generation) return@post
                setActionEnabled(polishButton, true)
                when (outcome) {
                    is AiClient.Outcome.Success -> {
                        polishedResult = outcome.text
                        result.text = outcome.text
                        result.setTextColor(palette.panelText)
                        setActionEnabled(copyButton, true)
                        setActionEnabled(replaceButton, outcome.text != current.text)
                        setStatus("已生成润色结果；确认后点“替换原句”，或复制结果")
                    }
                    is AiClient.Outcome.Failure -> {
                        polishedResult = null
                        result.text = "本次未生成结果"
                        result.setTextColor(palette.panelSecondary)
                        setActionEnabled(copyButton, false)
                        setActionEnabled(replaceButton, false)
                        setStatus(AiClient.message(outcome))
                    }
                }
            }
        }, "erci-ai-polish").apply { isDaemon = true; start() }
    }

    private fun setActionEnabled(button: TextView, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else 0.42f
    }

    private fun applyResult() {
        val current = target ?: return
        val polished = polishedResult ?: return
        if (polished == current.text) {
            setStatus("润色结果与原句相同，未改写输入框")
            return
        }
        val failure = bridge.replaceForAi(current, polished)
        if (failure == null) {
            Haptics.tap(context)
            onClose()
        } else {
            setStatus(failure)
        }
    }

    private fun copyResult() {
        val polished = polishedResult ?: return
        try {
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            clipboard?.setPrimaryClip(ClipData.newPlainText("AI 润色结果", polished))
            Haptics.tap(context)
            setStatus("已复制润色结果")
        } catch (_: Exception) {
            setStatus("复制失败，请长按结果文本手动复制")
        }
    }

    private fun setStatus(message: String) {
        status.text = message
        status.setTextColor(palette.panelSecondary)
    }

    private fun preview(text: String): String = if (text.length <= 86) text else text.take(85) + "…"

    private fun action(label: String, bg: Int, fg: Int, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(fg)
        background = rounded(bg, 16f)
        isClickable = true
        isFocusable = true
        setOnClickListener {
            Haptics.tap(context)
            onClick()
        }
    }

    private fun rounded(color: Int, radiusDp: Float): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusDp * density
        setColor(color)
    }

    private fun roundedStroke(fill: Int, stroke: Int, radiusDp: Float): GradientDrawable = rounded(fill, radiusDp).apply {
        setStroke(dp(1), stroke)
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}
