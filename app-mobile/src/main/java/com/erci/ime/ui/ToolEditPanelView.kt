package com.erci.ime.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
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

/**
 * M14 工具编辑（学习小米式“首页工具栏编辑”）：直接在当前键盘上加减，不再使用列表式设置页。
 *
 *  - 顶部模拟首页工具栏：最左四宫格固定不动；当前已显示的快捷工具各带一个红色“−”徽标，
 *    点它立即从首页移除；最右对勾结束并回到首页。
 *  - 下方工具宫格：未显示的工具带蓝色“+”徽标，点它加入首页；已显示的工具变灰且无加号，
 *    不可重复添加。最多显示 [QuickToolbarAction.MAX_VISIBLE] 个。加入顺序即首页显示顺序。
 *  - 每次加减即写入 [HomeToolbarPrefs] 并回调 [onChanged]，结束（对勾/返回键）不会丢改动。
 *  - 全部是本应用真实可用的工具；不存在只摆样子的占位图标。M13 的“手写模式”入口已移除，
 *    因为手写现在直接叠在首页 26 键上，无需工具栏开关。
 */
@SuppressLint("ViewConstructor")
class ToolEditPanelView(
    context: Context,
    private val onChanged: () -> Unit,
    private val onClose: () -> Unit,
) : FrameLayout(context) {

    private var palette: ThemePalette = ThemeRepository.current(context)
    private val density = resources.displayMetrics.density
    private val glass = GlassBackdropDrawable(palette, 26f * density, opaque = true)
    private val enabled: MutableList<QuickToolbarAction> = HomeToolbarPrefs.load(context).toMutableList()
    private val activeHost = LinearLayout(context)
    private val grid = LinearLayout(context)
    private var checkIcon: GlyphIconView? = null
    private var fixedIcon: GlyphIconView? = null

    private val themeListener = ThemeRepository.Listener { next -> applyPalette(next) }

    init {
        background = glass
        setPadding(dp(4), dp(1), dp(4), dp(6))
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        addView(column, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // ---------------------------------------------------------- 顶部：仿首页工具栏（固定四宫格 + 可减的快捷图标 + 对勾）
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(2), 0)
        }
        val fixed = FrameLayout(context).apply {
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        fixedIcon = GlyphIconView(context, Glyph.GRID, 24, palette.candidateSecondary)
        fixed.addView(fixedIcon, LayoutParams(dp(24), dp(24), Gravity.CENTER))
        topBar.addView(fixed, LinearLayout.LayoutParams(dp(38), dp(46)))
        topBar.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        activeHost.orientation = LinearLayout.HORIZONTAL
        activeHost.gravity = Gravity.CENTER_VERTICAL
        topBar.addView(activeHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(46)))
        val check = FrameLayout(context).apply {
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.tool_edit_done)
            background = RippleDrawable(ColorStateList.valueOf(palette.candidatePressed), null, null)
            setOnClickListener {
                Haptics.tap(context)
                onClose()
            }
        }
        checkIcon = GlyphIconView(context, Glyph.CHECK, 25, palette.accentText)
        check.addView(checkIcon, LayoutParams(dp(25), dp(25), Gravity.CENTER))
        topBar.addView(check, LinearLayout.LayoutParams(dp(38), dp(46)))
        column.addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)))

        // ---------------------------------------------------------- 下方：工具宫格（4 列 × 3 行）
        grid.orientation = LinearLayout.VERTICAL
        grid.setPadding(dp(4), dp(1), dp(4), 0)
        column.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        rebuild()
        applyPalette(palette)
    }

    private fun rebuild() {
        activeHost.removeAllViews()
        for (action in enabled) {
            activeHost.addView(buildActiveButton(action), LinearLayout.LayoutParams(dp(38), dp(46)))
        }
        grid.removeAllViews()
        val actions = QuickToolbarAction.entries
        var index = 0
        while (index < actions.size) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            for (col in 0 until 4) {
                val action = actions.getOrNull(index++)
                if (action == null) {
                    row.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
                } else {
                    row.addView(buildGridTile(action), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
                }
            }
            grid.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    /** 顶部已启用的快捷工具：图标 + 右上角红色减号；点按即移除。 */
    private fun buildActiveButton(action: QuickToolbarAction): FrameLayout {
        val label = context.getString(action.labelRes)
        return FrameLayout(context).apply {
            contentDescription = context.getString(R.string.tool_edit_remove_action, label)
            isClickable = true
            isFocusable = true
            background = RippleDrawable(ColorStateList.valueOf(palette.candidatePressed), null, null)
            addView(GlyphIconView(context, action.glyph, 24, palette.candidateSecondary), LayoutParams(dp(24), dp(24), Gravity.CENTER))
            val badge = badge("−", Color.rgb(0xE5, 0x48, 0x4D), Color.WHITE, 15f)
            addView(badge, LayoutParams(dp(17), dp(17), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(2)
                marginEnd = dp(1)
            })
            setOnClickListener {
                if (enabled.remove(action)) {
                    Haptics.tap(context)
                    persist()
                }
            }
            // M39：编辑态顶部工具可左右拖动排序；不拖动的普通点按仍是移除（保留红色−含义）。
            isHapticFeedbackEnabled = false
            var dragging = false
            var downRaw = 0f
            var currentIndex = -1
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        downRaw = event.rawX
                        dragging = false
                        currentIndex = enabled.indexOf(action)
                        true
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        if (currentIndex < 0) return@setOnTouchListener true
                        if (!dragging && kotlin.math.abs(event.rawX - downRaw) > dp(7)) {
                            dragging = true
                            Haptics.longPress(context)
                            view.scaleX = 1.12f; view.scaleY = 1.12f; view.elevation = dp(8).toFloat(); view.alpha = 0.9f
                        }
                        if (dragging) {
                            val loc = IntArray(2); activeHost.getLocationInWindow(loc)
                            val target = ((event.rawX - loc[0]) / dp(38).toFloat()).toInt().coerceIn(0, enabled.lastIndex)
                            if (target != currentIndex && action in enabled) {
                                enabled.removeAt(currentIndex)
                                enabled.add(target, action)
                                activeHost.removeView(view)
                                activeHost.addView(view, target, LinearLayout.LayoutParams(dp(38), dp(46)))
                                currentIndex = target
                                Haptics.tap(context)
                            }
                        }
                        true
                    }
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                        view.scaleX = 1f; view.scaleY = 1f; view.elevation = 0f; view.alpha = 1f
                        if (dragging) {
                            dragging = false
                            persist()
                        } else if (event.actionMasked == android.view.MotionEvent.ACTION_UP) {
                            view.performClick()
                        }
                        true
                    }
                    else -> true
                }
            }
        }
    }

    /** 宫格工具：已启用→置灰、无加号、不可重复添加；未启用→蓝加号，点按加入。 */
    private fun buildGridTile(action: QuickToolbarAction): LinearLayout {
        val label = context.getString(action.labelRes)
        val active = enabled.contains(action)
        val atLimit = enabled.size >= QuickToolbarAction.MAX_VISIBLE
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            if (active) {
                alpha = 0.36f
            } else if (atLimit) {
                alpha = 0.7f
            }
            val bubble = FrameLayout(context).apply {
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                background = if (active) null else GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(palette.panelCard, palette.panelCardBottom),
                ).apply {
                    shape = GradientDrawable.OVAL
                    setStroke((density * 0.7f + 0.5f).toInt().coerceAtLeast(1), palette.panelCardStroke)
                }
            }
            bubble.addView(GlyphIconView(context, action.glyph, 25, if (active) palette.panelSecondary else palette.panelText), LayoutParams(dp(25), dp(25), Gravity.CENTER))
            if (!active) {
                bubble.addView(
                    badge("+", palette.accent, if (palette.isDark) Color.rgb(0x0B, 0x1B, 0x2A) else Color.WHITE, 15f),
                    LayoutParams(dp(17), dp(17), Gravity.TOP or Gravity.END).apply {
                        topMargin = dp(1)
                        marginEnd = dp(1)
                    },
                )
            }
            addView(bubble, LinearLayout.LayoutParams(dp(46), dp(46)))
            addView(TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                setTextColor(if (active) palette.panelSecondary else palette.panelText)
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
                setPadding(0, dp(4), 0, 0)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            contentDescription = context.getString(if (active) R.string.tool_edit_active_tool else R.string.tool_edit_add_action, label)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (active) return@setOnClickListener
                if (enabled.size >= QuickToolbarAction.MAX_VISIBLE) {
                    Toast.makeText(context, R.string.tool_edit_limit, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                Haptics.tap(context)
                enabled.add(action)
                persist()
            }
        }
    }

    private fun badge(text: String, bgColor: Int, fgColor: Int, sizeSp: Float): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTypeface(Typeface.DEFAULT_BOLD)
        gravity = Gravity.CENTER
        includeFontPadding = false
        setTextColor(fgColor)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(bgColor)
        }
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun persist() {
        HomeToolbarPrefs.save(context, enabled)
        onChanged()
        rebuild()
    }

    private fun applyPalette(next: ThemePalette) {
        palette = next
        glass.update(next)
        fixedIcon?.setTint(next.candidateSecondary)
        checkIcon?.setTint(next.accentText)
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

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
}
