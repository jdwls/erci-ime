package com.erci.ime.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.erci.ime.feedback.Haptics
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository

/** T9 左右功能列中的一个键（连续竖列，不是独立圆角键帽）。 */
data class T9SideItem(val label: String = "", val glyph: Glyph? = null, val desc: String)

/**
 * M17 九键两侧的连续功能列，对齐小米 T9 截图：左列常用标点竖排，右列退格/重输/0。
 * 整列共用一块圆角功能底，各键等分高度；每个格子独立点击、振动与无障碍描述，遵循当前主题。
 */
@SuppressLint("ViewConstructor")
class T9SideColumnView(
    context: Context,
    private val items: List<T9SideItem>,
    private val repeatOnHold: (T9SideItem) -> Boolean = { false },
    private val onItem: (T9SideItem) -> Unit,
) : LinearLayout(context) {
    private var palette: ThemePalette = ThemeRepository.current(context)
    private val density = resources.displayMetrics.density
    private val textViews = ArrayList<Pair<T9SideItem, TextView>>()
    private val glyphViews = ArrayList<Pair<T9SideItem, GlyphIconView>>()
    private val themeListener = ThemeRepository.Listener { next -> applyPalette(next) }

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.TRANSPARENT)
        for (item in items) {
            val cell = FrameLayout(context).apply {
                layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
                isClickable = true
                isFocusable = true
                contentDescription = item.desc
                setOnClickListener {
                    Haptics.tap(context)
                    onItem(item)
                }
            }
            if (repeatOnHold(item)) bindHoldToDelete(cell, item)
            if (item.glyph != null) {
                val icon = GlyphIconView(context, item.glyph, 24, palette.panelText)
                cell.addView(icon, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
                glyphViews += item to icon
            } else {
                val tv = TextView(context).apply {
                    text = item.label
                    // 列内格子多（如半屏手写右侧 5 个标点）时缩小单字符字号，避免上下行重叠。
                    setTextSize(
                        TypedValue.COMPLEX_UNIT_SP,
                        when {
                            item.label.length > 1 -> 14.5f
                            items.size >= 5 -> 15.5f
                            else -> 20f
                        },
                    )
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(palette.panelText)
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                }
                cell.addView(tv, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
                textViews += item to tv
            }
            addView(cell)
        }
        applyPalette(palette)
    }

    /** M32：九键/数字键盘右列删除格的长按连续删除，语义与26键删除键一致。 */
    private fun bindHoldToDelete(cell: FrameLayout, item: T9SideItem) {
        cell.isHapticFeedbackEnabled = false
        var holding = false
        val repeat = object : Runnable {
            override fun run() {
                if (!holding || cell.parent == null) return
                onItem(item)
                cell.postDelayed(this, REPEAT_MS)
            }
        }
        val start = Runnable {
            if (!cell.isPressed) return@Runnable
            holding = true
            Haptics.longPress(context)
            onItem(item)
            cell.postDelayed(repeat, REPEAT_MS)
        }
        cell.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    holding = false
                    view.removeCallbacks(repeat)
                    view.removeCallbacks(start)
                    view.postDelayed(start, android.view.ViewConfiguration.getLongPressTimeout().toLong())
                    true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    view.removeCallbacks(repeat)
                    view.removeCallbacks(start)
                    val wasHolding = holding
                    holding = false
                    view.isPressed = false
                    if (!wasHolding) view.performClick()
                    true
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    view.removeCallbacks(repeat)
                    view.removeCallbacks(start)
                    holding = false
                    view.isPressed = false
                    true
                }
                else -> true
            }
        }
        cell.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                holding = false
                v.removeCallbacks(repeat)
                v.removeCallbacks(start)
                v.isPressed = false
            }
        })
    }

    private companion object {
        const val REPEAT_MS = 70L
    }

    private fun applyPalette(next: ThemePalette) {
        palette = next
        background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(next.panelCard, next.panelCardBottom),
        ).apply {
            cornerRadius = dpF(15f)
            setStroke((density * 0.7f + 0.5f).toInt().coerceAtLeast(1), next.panelCardStroke)
        }
        for ((_, tv) in textViews) tv.setTextColor(next.panelText)
        for ((_, icon) in glyphViews) icon.setTint(next.panelText)
        for (i in 0 until childCount) {
            getChildAt(i).foreground = RippleDrawable(
                ColorStateList.valueOf(next.candidatePressed),
                ColorDrawable(Color.TRANSPARENT),
                null,
            )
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
