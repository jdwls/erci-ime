package com.erci.ime.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.erci.ime.R
import com.erci.ime.feedback.Haptics
import com.erci.ime.ui.theme.GlassBackdropDrawable
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository

/**
 * M6 符号面板：覆盖整块键盘区域（不盖候选栏）。左侧为分类（常用 / 中文 / 英文 / 数学 / 特殊）
 * 与锁定、返回，右侧为 6×4 大符号网格。点按符号经 [onSymbol] 交给控制器提交；未锁定时提交后
 * 自动返回键盘，锁定后连续输入，返回键或返回按钮退出。布局、文字颜色与选中态全部跟随主题。
 * M13：数字输入迁到独立的 [NumericPanelView]；符号面板保留五类共 120 个符号，新增数学与特殊符号。
 */
class SymbolPanelView(
    context: Context,
    private val onSymbol: (String) -> Unit,
    private val onClose: () -> Unit,
    initialTab: Int = 0,
) : FrameLayout(context) {

    private var palette: ThemePalette = ThemeRepository.current(context)
    private val density = resources.displayMetrics.density
    // M9：符号面板同样铺不透明柔光玻璃；侧栏/符号键帽以半透明色叠在玻璃上。
    private val glass = GlassBackdropDrawable(palette, 26f * density, opaque = true)

    private val root: LinearLayout
    private val tabButtons = ArrayList<TextView>()
    private val lockButton: FrameLayout
    private val lockIcon: GlyphIconView
    private val backButton: FrameLayout
    private val grid: LinearLayout
    private val cells = ArrayList<TextView>()
    private var selectedTab = 0
    private var locked = false

    private val themeListener = ThemeRepository.Listener { next -> applyPalette(next) }

    private val categories = listOf(
        "常用" to listOf(
            "？", "！", "，", "。", "、", "：", "；", "“", "”", "‘", "’", "（",
            "）", "【", "】", "《", "》", "…", "—", "·", "～", "／", "＼", "｜",
        ),
        "中文" to listOf(
            "，", "。", "？", "！", "、", "；", "：", "“", "”", "‘", "’", "（",
            "）", "《", "》", "〈", "〉", "【", "】", "〔", "〕", "…", "—", "·",
        ),
        "英文" to listOf(
            ",", ".", "?", "!", "'", "\"", "@", "#", "$", "%", "&", "*",
            "(", ")", "-", "_", "=", "+", "/", "\\", "[", "]", "{", "}",
        ),
        "数学" to listOf(
            "＋", "－", "×", "÷", "＝", "≠", "≈", "≤", "≥", "±", "∝", "∞",
            "√", "∑", "∏", "∫", "∂", "π", "°", "′", "″", "‰", "％", "∠",
        ),
        "特殊" to listOf(
            "©", "®", "™", "§", "№", "℃", "℉", "¥", "￥", "€", "£", "•",
            "※", "★", "☆", "○", "●", "□", "■", "◇", "◆", "→", "←", "↑",
        ),
    )

    init {
        selectedTab = initialTab.coerceIn(categories.indices)
        background = glass
        root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        addView(root, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // ---------------------------------------------------------- 左侧分类栏
        val rail = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(dp(52), ViewGroup.LayoutParams.MATCH_PARENT)
            setPadding(0, 0, dp(4), 0)
        }
        categories.forEachIndexed { index, pair ->
            val tv = TextView(context).apply {
                text = pair.first
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER
                includeFontPadding = false
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(R.string.symbol_category, pair.first)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                    topMargin = if (index == 0) 0 else dp(4)
                }
                setOnClickListener {
                    Haptics.tap(context)
                    selectTab(index)
                }
            }
            tabButtons += tv
            rail.addView(tv)
        }
        val gap = View(context).apply { layoutParams = LinearLayout.LayoutParams(1, dp(6)) }
        rail.addView(gap)
        lockButton = railButton(Glyph.UNLOCK, R.string.symbol_unlock) { toggleLock() }
        lockIcon = lockButton.getChildAt(0) as GlyphIconView
        rail.addView(lockButton)
        backButton = railButton(Glyph.CHEVRON_LEFT, R.string.symbol_back) { onClose() }
        rail.addView(backButton)
        root.addView(rail)

        // ---------------------------------------------------------- 右侧 6×4 网格（每类 24 个）
        grid = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }
        root.addView(grid)
        buildGrid()
        applyPalette(palette)
    }

    private fun buildGrid() {
        grid.removeAllViews()
        cells.clear()
        val items = categories[selectedTab].second
        for (r in 0 until 6) {
            val rowLayout = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            for (col in 0 until 4) {
                val index = r * 4 + col
                val tv = TextView(context).apply {
                    text = items.getOrElse(index) { "" }
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    isClickable = text.isNotEmpty()
                    isFocusable = text.isNotEmpty()
                    contentDescription = context.getString(R.string.symbol_description, text)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                    setOnClickListener {
                        Haptics.tap(context)
                        commit(text.toString())
                    }
                }
                cells += tv
                rowLayout.addView(tv)
            }
            grid.addView(rowLayout)
        }
    }

    private fun commit(symbol: String) {
        if (symbol.isEmpty()) return
        onSymbol(symbol)
        if (!locked) onClose()
    }

    private fun selectTab(index: Int) {
        if (selectedTab == index) return
        selectedTab = index
        buildGrid()
        applyPalette(palette)
    }

    private fun toggleLock() {
        locked = !locked
        lockIcon.glyph
        applyPalette(palette)
    }

    private fun railButton(glyph: Glyph, desc: Int, onClick: () -> Unit): FrameLayout {
        val button = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply {
                topMargin = dp(3)
            }
            contentDescription = context.getString(desc)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                Haptics.tap(context)
                onClick()
            }
        }
        button.addView(GlyphIconView(context, glyph, 22, palette.panelSecondary), LayoutParams(dp(22), dp(22), Gravity.CENTER))
        return button
    }

    private fun railBackground(selected: Boolean): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dpF(8f)
        setColor(if (selected) palette.functionPressed else palette.functionKey)
    }

    private fun applyPalette(next: ThemePalette) {
        palette = next
        glass.update(next)
        root.setBackgroundColor(Color.TRANSPARENT)
        tabButtons.forEachIndexed { i, tv ->
            tv.setTextColor(next.keyText)
            tv.background = RippleDrawable(
                ColorStateList.valueOf(next.functionPressed),
                railBackground(i == selectedTab),
                null,
            )
        }
        lockButton.background = RippleDrawable(ColorStateList.valueOf(next.functionPressed), railBackground(false), null)
        backButton.background = RippleDrawable(ColorStateList.valueOf(next.functionPressed), railBackground(false), null)
        val lIcon = lockButton.getChildAt(0) as GlyphIconView
        lIcon.setTint(next.panelSecondary)
        setLockGlyph(lIcon, locked)
        lockButton.contentDescription = context.getString(if (locked) R.string.symbol_unlock else R.string.symbol_lock)
        (backButton.getChildAt(0) as? GlyphIconView)?.setTint(next.panelSecondary)
        grid.background = GradientDrawable().apply {
            cornerRadius = dpF(12f)
            setColor(next.key)
        }
        cells.forEach { tv ->
            tv.setTextColor(next.keyText)
            tv.background = RippleDrawable(ColorStateList.valueOf(next.candidatePressed), null, null)
        }
    }

    private fun setLockGlyph(icon: GlyphIconView, isLocked: Boolean) {
        val glyph = if (isLocked) Glyph.LOCK else Glyph.UNLOCK
        if (icon.glyph != glyph) {
            icon.visibility = View.GONE
            val parent = icon.parent as? FrameLayout
            parent?.removeView(icon)
            val replacement = GlyphIconView(context, glyph, 22, palette.panelSecondary)
            parent?.addView(replacement, LayoutParams(dp(22), dp(22), Gravity.CENTER))
        }
    }

    val isLocked: Boolean get() = locked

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
