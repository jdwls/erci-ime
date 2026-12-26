package com.erci.ime.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.erci.ime.R
import com.erci.ime.feedback.Haptics
import com.erci.ime.ui.theme.GlassBackdropDrawable
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository

/** 键盘选择面板里的四个选项。STROKE 仅展示为不可用，不伪造笔画识别结果。 */
enum class KeyboardOption { QWERTY26, T9, HANDWRITING_HALF, HANDWRITING_FULL, STROKE }

/**
 * M15 键盘选择（对照用户提供的小米截图）：整块圆角底部面板，顶部左返回、居中标题“键盘选择”，
 * 下方一排大圆形气泡——26键拼音 / 9键拼音 / 半屏手写 / 全屏手写 / 笔画键盘。当前键盘用蓝色描边和蓝色标签标记。
 *
 * 真实可选：26 键拼音、9 键拼音、半屏手写、全屏手写；笔画键盘没有对应的笔画识别数据/引擎，
 * 只以低对比不可用项呈现，点击明确提示“暂未支持”，不返回任何虚假候选。首页 26 键直接手写
 * 仍在主键盘上，不因本面板改回模式。
 */
@SuppressLint("ViewConstructor")
class KeyboardPickerView(
    context: Context,
    private val currentMode: KeyboardView.Mode,
    private val onPick: (KeyboardOption) -> Unit,
    private val onBack: () -> Unit,
) : FrameLayout(context) {

    private data class OptionRefs(val option: KeyboardOption, val bubble: FrameLayout, val icon: GlyphIconView, val label: TextView)

    private var palette: ThemePalette = ThemeRepository.current(context)
    private val density = resources.displayMetrics.density
    private val glass = GlassBackdropDrawable(palette, 26f * density, opaque = true)
    private val optionRefs = ArrayList<OptionRefs>()
    private var titleView: TextView? = null
    private var backIcon: GlyphIconView? = null

    private val themeListener = ThemeRepository.Listener { next -> applyPalette(next) }

    private val options = listOf(
        Triple(KeyboardOption.QWERTY26, Glyph.KEYPAD, R.string.keyboard_option_26),
        Triple(KeyboardOption.T9, Glyph.NINE_DOTS, R.string.keyboard_option_9),
        Triple(KeyboardOption.HANDWRITING_HALF, Glyph.HANDWRITE, R.string.keyboard_option_handwriting_half),
        Triple(KeyboardOption.HANDWRITING_FULL, Glyph.HANDWRITE, R.string.keyboard_option_handwriting_full),
        Triple(KeyboardOption.STROKE, Glyph.STROKE, R.string.keyboard_option_stroke),
    )

    init {
        background = glass
        setPadding(dp(6), dp(3), dp(6), dp(8))
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        addView(column, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // 顶栏：左返回箭头；标题用 FrameLayout 完整居中，不受左按钮宽度影响。
        val topBar = FrameLayout(context)
        val back = FrameLayout(context).apply {
            contentDescription = context.getString(R.string.tools_back)
            isClickable = true
            isFocusable = true
            background = RippleDrawable(ColorStateList.valueOf(palette.panelPressed), null, null)
            setOnClickListener {
                Haptics.tap(context)
                onBack()
            }
        }
        backIcon = GlyphIconView(context, Glyph.CHEVRON_LEFT, 24, palette.panelSecondary)
        back.addView(backIcon, LayoutParams(dp(24), dp(24), Gravity.CENTER))
        topBar.addView(back, LayoutParams(dp(42), dp(42), Gravity.START or Gravity.CENTER_VERTICAL))
        titleView = TextView(context).apply {
            text = context.getString(R.string.keyboard_picker_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.panelText)
            includeFontPadding = false
            gravity = Gravity.CENTER
            letterSpacing = 0.045f
        }
        topBar.addView(titleView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        column.addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)))

        // 四个圆形气泡：与小米截图同序（26/9/手写/笔画），下方大片留白保持底部面板感。
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(0, dp(8), 0, 0)
        }
        val selected = selectedOption()
        for ((option, glyph, labelRes) in options) {
            val bubble = FrameLayout(context).apply {
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val icon = GlyphIconView(context, glyph, 27, if (option == selected) palette.accentText else palette.panelText)
            bubble.addView(icon, LayoutParams(dp(27), dp(27), Gravity.CENTER))
            val label = TextView(context).apply {
                text = context.getString(labelRes)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                includeFontPadding = false
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(0, dp(7), 0, 0)
            }
            val item = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                contentDescription = context.getString(labelRes) + if (option == selected) "，" + context.getString(R.string.keyboard_option_selected) else ""
                isClickable = true
                isFocusable = true
                alpha = if (option == KeyboardOption.STROKE) 0.38f else 1f
                setOnClickListener { picked(option) }
            }
            item.addView(bubble, LinearLayout.LayoutParams(dp(56), dp(56)))
            item.addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            optionRefs += OptionRefs(option, bubble, icon, label)
            row.addView(item, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        column.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(104)))
        column.addView(View(context), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        applyPalette(palette)
    }

    private fun picked(option: KeyboardOption) {
        if (option == KeyboardOption.STROKE) {
            Toast.makeText(context, R.string.keyboard_stroke_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        Haptics.tap(context)
        onPick(option)
    }

    private fun applyPalette(next: ThemePalette) {
        palette = next
        glass.update(next)
        titleView?.setTextColor(next.panelText)
        backIcon?.setTint(next.panelSecondary)
        val selected = selectedOption()
        for (refs in optionRefs) {
            val isSelected = refs.option == selected && refs.option != KeyboardOption.STROKE
            refs.icon.setTint(if (isSelected) next.accentText else next.panelText)
            refs.label.setTextColor(if (isSelected) next.accentText else next.panelSecondary)
            refs.label.setTypeface(Typeface.create("sans-serif-medium", if (isSelected) Typeface.BOLD else Typeface.NORMAL))
            refs.bubble.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                if (isSelected) {
                    setColor(next.voiceCard)
                    setStroke(dp(3), next.accent)
                } else if (next.isDark) {
                    setColor(next.panelCard)
                    setStroke(dp(1), next.panelCardStroke)
                } else {
                    setColor(next.voiceCard)
                    setStroke(dp(1), next.panelCardStroke)
                }
            }
        }
    }

    private fun selectedOption(): KeyboardOption = when (currentMode) {
        KeyboardView.Mode.QWERTY26 -> KeyboardOption.QWERTY26
        KeyboardView.Mode.T9 -> KeyboardOption.T9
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
}
