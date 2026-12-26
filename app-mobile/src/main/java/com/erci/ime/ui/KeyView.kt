package com.erci.ime.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository

/** 键帽风格：白键（字母/标点/空格）、雾面功能键、强调色主操作键。 */
enum class KeyStyle { LETTER, FUNCTION, ENTER }

/**
 * 单个柔光玻璃键帽：主文字 + 可选右上角小提示 + 可选底部小提示 + 可选矢量图标。
 *
 * M9 起键面是叠在整块磨砂薄板上的半透明中性渐变与极淡的上缘高光，不再用重描边、
 * 高反差渐变与投影塑形；功能键只比字母键轻一点，主操作键保留唯一的鲜亮蓝/青。
 * 按下仍由圆角 bounded Ripple + 轻缩回弹反馈；色调随主题刷新，不持有业务状态。
 */
class KeyView(
    context: Context,
    primary: String = "",
    private val style: KeyStyle = KeyStyle.LETTER,
    val glyph: Glyph? = null,
    hint: String? = null,
    bottomHint: String? = null,
    primarySizeSp: Float = 20f,
    private val glyphSizeDp: Int = 24,
    desc: String? = null,
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private var palette: ThemePalette = ThemeRepository.current(context)
    private var listening = false
    private var pressedVisual = false
    private val mediumFace: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val primaryView = TextView(context).apply {
        text = primary
        setTextSize(TypedValue.COMPLEX_UNIT_SP, primarySizeSp)
        setTypeface(if (style == KeyStyle.ENTER) Typeface.DEFAULT_BOLD else mediumFace)
        gravity = Gravity.CENTER
        includeFontPadding = false
        maxLines = 1
        letterSpacing = if (style == KeyStyle.ENTER) 0.015f else 0f
    }
    private val hintView = TextView(context).apply {
        text = hint ?: ""
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        setTypeface(mediumFace)
        gravity = Gravity.TOP or Gravity.END
        includeFontPadding = false
        maxLines = 1
        visibility = if (hint == null) GONE else VISIBLE
    }
    private val bottomHintView = TextView(context).apply {
        text = bottomHint ?: ""
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
        setTypeface(mediumFace)
        gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        includeFontPadding = false
        maxLines = 1
        visibility = if (bottomHint == null) GONE else VISIBLE
    }
    private val icon: GlyphIconView? = glyph?.let { GlyphIconView(context, it, glyphSizeDp, palette.hintText) }

    init {
        isClickable = true
        isFocusable = true
        if (desc != null) contentDescription = desc else if (primary.isNotEmpty()) contentDescription = primary
        if (glyph == null) {
            addView(primaryView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                gravity = Gravity.CENTER
            })
        }
        if (hint != null) {
            addView(hintView, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = dp(6)
                marginEnd = dp(7)
            })
        }
        if (bottomHint != null) {
            addView(bottomHintView, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(5)
            })
        }
        icon?.let {
            addView(it, LayoutParams(dp(glyphSizeDp), dp(glyphSizeDp), Gravity.CENTER))
        }
        applyPalette(palette)
    }

    /** 切换字母大小写或标点全半角时更新键面文字。 */
    fun setPrimary(text: String, description: String = text) {
        primaryView.text = text
        contentDescription = description
    }

    /** 宽空格自管触摸长按；松手未触发语音时仍走标准点击，保留无障碍点击语义。 */
    override fun performClick(): Boolean = super.performClick()

    /** 宽空格上的麦克风：聆听时用 accent 色标出当前正在收音。 */
    fun setListening(active: Boolean) {
        listening = active
        refreshIconTint()
    }

    fun applyPalette(next: ThemePalette) {
        palette = next
        val topColor = when (style) {
            KeyStyle.FUNCTION -> next.functionKey
            KeyStyle.ENTER -> next.enterBg
            KeyStyle.LETTER -> next.key
        }
        val bottomColor = when (style) {
            KeyStyle.FUNCTION -> next.functionBottom
            KeyStyle.ENTER -> next.enterBottom
            KeyStyle.LETTER -> next.keyBottom
        }
        val strokeColor = when (style) {
            KeyStyle.FUNCTION -> next.functionStroke
            // 主操作键是一整块实色，不描一圈更亮的边。
            KeyStyle.ENTER -> next.enterBg
            KeyStyle.LETTER -> next.keyStroke
        }
        val pressedColor = when (style) {
            KeyStyle.FUNCTION -> next.functionPressed
            KeyStyle.ENTER -> next.enterPressed
            KeyStyle.LETTER -> next.keyPressed
        }
        val normal = surface(topColor, bottomColor, strokeColor)
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(CORNER_RADIUS_DP)
            // 遮罩只取形状，不取透明色；即使下缘色带 alpha，涟漪仍覆盖整个圆角键面。
            setColor(0xFFFFFFFF.toInt())
        }
        background = RippleDrawable(ColorStateList.valueOf(pressedColor), normal, mask)
        // 投影是旧 “瓷感” 厚重轮廓的来源之一：玻璃键帽只靠透叠和极细高光分层。
        elevation = 0f
        primaryView.setTextColor(if (style == KeyStyle.ENTER) next.enterText else next.keyText)
        hintView.setTextColor(next.hintText)
        bottomHintView.setTextColor(if (style == KeyStyle.FUNCTION) next.keyText else next.hintText)
        refreshIconTint()
    }

    /**
     * 透明悬浮手写层专用：按键自带高对比半透明胶囊底，不依赖整块键盘底板才可读。
     * 普通首页/半屏键盘仍用 [applyPalette]，其键帽透明度与层次保持不变。
     */
    fun applyFloatingPalette(next: ThemePalette) {
        palette = next
        val isEnter = style == KeyStyle.ENTER
        val base = if (isEnter) next.enterBg else next.voiceCard
        // 胶囊本身不透明，避免底层键盘/正文从字下透出形成重影；透明的是胶囊之外的书写画布。
        val topColor = withAlpha(base, 0xFF)
        val bottomColor = withAlpha(if (isEnter) next.enterBottom else next.voiceCard, 0xFF)
        val strokeColor = if (isEnter) next.enterBg else if (next.isDark) 0x55FFFFFF else 0x22000000
        val pressedColor = when (style) {
            KeyStyle.FUNCTION -> next.functionPressed
            KeyStyle.ENTER -> next.enterPressed
            KeyStyle.LETTER -> next.keyPressed
        }
        val normal = surface(topColor, bottomColor, strokeColor)
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(CORNER_RADIUS_DP)
            setColor(0xFFFFFFFF.toInt())
        }
        background = RippleDrawable(ColorStateList.valueOf(pressedColor), normal, mask)
        elevation = 0f
        primaryView.setTextColor(if (isEnter) next.enterText else next.keyText)
        hintView.setTextColor(next.candidateText)
        bottomHintView.setTextColor(if (style == KeyStyle.FUNCTION) next.keyText else next.candidateText)
        refreshIconTint()
    }

    /**
     * M25 全屏手写的底部停靠区：白键 / 中性灰功能键 / 主题蓝主键，按参考图的实色键帽排布。
     * 普通的首页、半屏键盘仍走 [applyPalette]，悬浮胶囊仍走 [applyFloatingPalette]。
     */
    fun applyDockPalette(next: ThemePalette) {
        palette = next
        val topColor = when (style) {
            KeyStyle.FUNCTION -> FullscreenDockPalette.functionTop(next)
            KeyStyle.ENTER -> next.enterBg
            KeyStyle.LETTER -> FullscreenDockPalette.letterTop(next)
        }
        val bottomColor = when (style) {
            KeyStyle.FUNCTION -> FullscreenDockPalette.functionBottom(next)
            KeyStyle.ENTER -> next.enterBottom
            KeyStyle.LETTER -> FullscreenDockPalette.letterBottom(next)
        }
        val strokeColor = when (style) {
            KeyStyle.FUNCTION -> topColor
            KeyStyle.ENTER -> next.enterBg
            KeyStyle.LETTER -> if (next.isDark) next.keyStroke else topColor
        }
        val pressedColor = when (style) {
            KeyStyle.FUNCTION -> next.functionPressed
            KeyStyle.ENTER -> next.enterPressed
            KeyStyle.LETTER -> next.keyPressed
        }
        val normal = surface(topColor, bottomColor, strokeColor)
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(CORNER_RADIUS_DP)
            setColor(0xFFFFFFFF.toInt())
        }
        background = RippleDrawable(ColorStateList.valueOf(pressedColor), normal, mask)
        elevation = 0f
        primaryView.setTextColor(if (style == KeyStyle.ENTER) next.enterText else next.keyText)
        hintView.setTextColor(next.hintText)
        bottomHintView.setTextColor(next.hintText)
        refreshIconTint()
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha and 0xFF) shl 24)

    private fun surface(top: Int, bottom: Int, stroke: Int): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(top, bottom),
    ).apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dpF(CORNER_RADIUS_DP)
        // 极细高光（约 0.7dp）：只沿键缘轻轻留一道光，绝不形成描边盒。
        setStroke((density * 0.65f + 0.5f).toInt().coerceAtLeast(1), stroke)
    }

    private fun refreshIconTint() {
        val iconView = icon ?: return
        val color = when {
            iconView.glyph == Glyph.MIC && listening -> palette.accent
            style == KeyStyle.ENTER -> palette.enterText
            style == KeyStyle.FUNCTION -> palette.keyText
            else -> palette.hintText
        }
        iconView.setTint(color)
    }

    /**
     * M7 按压反馈：KeyView 自身随 pressed 状态轻缩（70ms，快速跟手），松手回弹到 1.0（180ms 轻微回弹）。
     * Ripple 仍由背景提供；只在 pressed 真正翻转时启动，长按不会反复抖动，点击/长按回调不受影响。
     */
    override fun drawableStateChanged() {
        super.drawableStateChanged()
        val pressed = isPressed
        if (pressed == pressedVisual) return
        pressedVisual = pressed
        animate().cancel()
        if (pressed) {
            animate()
                .scaleX(0.93f)
                .scaleY(0.93f)
                .setDuration(70L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } else {
            animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(180L)
                .setInterpolator(OvershootInterpolator(2.2f))
                .start()
        }
    }

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density

    private companion object {
        const val CORNER_RADIUS_DP = 12f
    }
}
