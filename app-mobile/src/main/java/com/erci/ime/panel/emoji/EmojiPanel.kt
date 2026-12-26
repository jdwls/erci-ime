package com.erci.ime.panel.emoji

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.erci.ime.feedback.Haptics
import com.erci.ime.ui.theme.GlassBackdropDrawable
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository
import kotlin.math.max
import kotlin.math.min

/**
 * 表情面板（M2，经典 View 实现，不依赖 Compose / RecyclerView）。
 *
 * 结构：
 * - 顶栏：「表情」标题 + 「关闭」按钮（≥44dp）；
 * - 最近使用：有记录时显示，横向滚动，最多 [MAX_RECENT_CHIPS] 个；
 * - 分类标签：横向滚动，当前分类白底高亮；
 * - 主体：纵向 ScrollView 内按行排布。Emoji 为等宽网格（320dp 7 列、360dp 8 列，
 *   每格 ≥40dp），颜文字为两列或单列、12sp、最多两行，避免长颜文字被截断。
 *
 * 点击条目：先写入最近使用，再通过 [onPick] 交给宿主上屏；面板保持打开以便连续输入。
 * 空态（无最近记录 / 空分类）不显示占位内容。
 *
 * 配色（M5）：面板底/卡片/主次文字/按下态/选中分类胶囊全部来自 ThemeRepository 当前 palette，
 * 切主题时重新着色并重建当前网格（布局几何与尺寸不变，选中分类与最近记录保持不变）。
 */
class EmojiPanel(
    context: Context,
    private val onPick: (String) -> Unit,
    private val onClose: () -> Unit,
) : LinearLayout(context) {

    private val recentStore = EmojiRecentStore(context)
    private val categories: List<EmojiCategory> = EmojiData.categories()
    private var currentCategory: EmojiCategory = categories[0]

    private val recentRow: LinearLayout = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private val recentScroll: HorizontalScrollView = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        isFillViewport = false
        overScrollMode = OVER_SCROLL_NEVER
        addView(recentRow, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }

    private val tabsRow: LinearLayout = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private val tabViews: MutableList<TextView> = ArrayList(categories.size)

    private val bodyScroll: ScrollView = ScrollView(context).apply {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
    }

    private val gridHost: LinearLayout = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(0, 0, 0, dp(2))
    }

    /** 上次排布所用的宽度与分类，避免布局回调里重复重建。 */
    private var builtWidth = -1
    private var builtCategoryId: String? = null

    private var palette: ThemePalette = ThemeRepository.current(context)
    // M9：不透明柔光玻璃底板，与剪贴板/工具面板统一；表情胶囊与分类页签叠在同一张玻璃上。
    private val glass = GlassBackdropDrawable(palette, 26f * resources.displayMetrics.density, opaque = true)

    private val themeListener = ThemeRepository.Listener { next -> applyPalette(next) }

    init {
        orientation = VERTICAL
        background = glass
        setPadding(dp(8), dp(2), dp(8), dp(6))
        layoutParams = ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT)

        addView(buildHeader(), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(recentScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val tabsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = false
            overScrollMode = OVER_SCROLL_NEVER
            addView(tabsRow, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        addView(tabsScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        buildTabs()

        bodyScroll.addView(gridHost, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(bodyScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        bodyScroll.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val width = right - left
            if (width > 0 && width != builtWidth) rebuildGrid(width)
        }
        refresh()
    }

    // ------------------------------------------------------------ 主题

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ThemeRepository.addListener(themeListener)
        applyPalette(ThemeRepository.current())
    }

    override fun onDetachedFromWindow() {
        ThemeRepository.removeListener(themeListener)
        super.onDetachedFromWindow()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ThemeRepository.refreshSystem(newConfig)
    }

    private fun applyPalette(next: ThemePalette) {
        palette = next
        glass.update(next)
        // 标题、关闭按钮、标签在 buildHeader/buildTabs 创建时着色；这里重建标签样式与全部子视图颜色。
        recolorCreatedViews()
        updateTabStyles()
        bindRecent(recentStore.items())
        builtCategoryId = null
        rebuildGrid(0)
    }

    /** 顶栏标题/关闭按钮与分类标签是创建时一次性着色的，主题变化后逐项改色。 */
    private fun recolorCreatedViews() {
        headerTitle?.setTextColor(palette.panelText)
        headerClose?.setTextColor(palette.panelSecondary)
        headerClose?.background = contentBackground()
    }

    private var headerTitle: TextView? = null
    private var headerClose: TextView? = null

    /** 重新读取最近使用并重建当前分类网格；宿主在面板重新显示前可调用。 */
    fun refresh() {
        recentStore.reload()
        bindRecent(recentStore.items())
        builtCategoryId = null
        rebuildGrid(0)
    }

    private fun buildHeader(): View {
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
        }
        val title = TextView(context).apply {
            text = TITLE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(palette.panelText)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
        }
        headerTitle = title
        header.addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        val close = TextView(context).apply {
            text = CLOSE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(palette.panelSecondary)
            gravity = Gravity.CENTER
            minWidth = dp(44)
            minHeight = dp(44)
            setPadding(dp(8), 0, dp(8), 0)
            background = contentBackground()
            isClickable = true
            isFocusable = true
            contentDescription = "关闭表情面板"
            setOnClickListener {
                Haptics.tap(context)
                onClose()
            }
        }
        headerClose = close
        header.addView(close, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        return header
    }

    private fun buildTabs() {
        for (index in categories.indices) {
            val category = categories[index]
            val tab = TextView(context).apply {
                text = category.name
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(6), dp(12), dp(6))
                minimumHeight = dp(44)
                minimumWidth = dp(56)
                isClickable = true
                isFocusable = true
                contentDescription = category.name
                setOnClickListener {
                    Haptics.tap(context)
                    selectCategory(index)
                }
            }
            val params = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                rightMargin = dp(6)
            }
            tabsRow.addView(tab, params)
            tabViews.add(tab)
        }
        updateTabStyles()
    }

    private fun selectCategory(index: Int) {
        if (index !in categories.indices) return
        val next = categories[index]
        if (next.id == currentCategory.id) return
        currentCategory = next
        builtCategoryId = null
        updateTabStyles()
        rebuildGrid(0)
        bodyScroll.scrollTo(0, 0)
    }

    private fun updateTabStyles() {
        for (index in tabViews.indices) {
            val selected = categories[index].id == currentCategory.id
            val tab = tabViews[index]
            // 选中：tabSelectedBg 胶囊底 + tabSelectedText（纸墨白底朱砂 5.16、夜墨深底亮朱砂 4.85、青瓷 6.82）。
            tab.setTextColor(if (selected) palette.tabSelectedText else palette.panelSecondary)
            tab.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            tab.background = if (selected) selectedTabBackground() else null
            tab.isSelected = selected
        }
    }

    private fun bindRecent(items: List<String>) {
        recentRow.removeAllViews()
        if (items.isEmpty()) {
            recentScroll.visibility = GONE
            return
        }
        recentScroll.visibility = VISIBLE

        val label = TextView(context).apply {
            text = RECENT
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(palette.panelSecondary)
            gravity = Gravity.CENTER
            setPadding(dp(4), 0, dp(6), 0)
            minimumHeight = dp(44)
        }
        recentRow.addView(label, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

        val limit = min(items.size, MAX_RECENT_CHIPS)
        for (index in 0 until limit) {
            addRecentChip(items[index])
        }
    }

    private fun addRecentChip(item: String) {
        val kaomoji = EmojiData.isKaomoji(item)
        val chip = TextView(context).apply {
            text = item
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (kaomoji) 12f else 20f)
            setTextColor(palette.panelText)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            minimumHeight = dp(44)
            minimumWidth = dp(40)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = contentBackground()
            isClickable = true
            isFocusable = true
            contentDescription = item
            setOnClickListener { Haptics.tap(context); pick(item) }
        }
        if (kaomoji) chip.maxWidth = dp(150)
        val params = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            rightMargin = dp(4)
        }
        recentRow.addView(chip, params)
    }

    /**
     * @param laidOutWidth 布局回调传入的宽度；0 表示由当前视图/屏幕宽度推算。
     */
    private fun rebuildGrid(laidOutWidth: Int) {
        val available = when {
            laidOutWidth > 0 -> laidOutWidth
            gridHost.width > 0 -> gridHost.width
            bodyScroll.width > 0 -> bodyScroll.width
            else -> resources.displayMetrics.widthPixels - paddingLeft - paddingRight
        }
        if (available <= 0) return
        if (available == builtWidth && builtCategoryId == currentCategory.id) return

        builtWidth = available
        builtCategoryId = currentCategory.id
        gridHost.removeAllViews()

        val items = currentCategory.items
        if (items.isEmpty()) return
        if (currentCategory.id == EmojiData.KAOMOJI_ID) {
            buildKaomojiRows(items, available)
        } else {
            buildEmojiRows(items, available)
        }
    }

    private fun buildEmojiRows(items: List<String>, available: Int) {
        val gap = dp(3)
        val minCell = max(dp(40), (sp(26f) * 1.1f).toInt())
        val columns = min(
            MAX_COLUMNS,
            max(MIN_COLUMNS, (available + gap) / (minCell + gap)),
        )
        val rows = (items.size + columns - 1) / columns

        for (rowIndex in 0 until rows) {
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                minimumHeight = dp(44)
            }
            val rowParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = gap
            }
            for (column in 0 until columns) {
                val itemIndex = rowIndex * columns + column
                if (itemIndex >= items.size) {
                    // 占位只撑宽度：高度给 1px 即可（行高由 minHeight 44dp 与同排单元格决定）。
                    row.addView(View(context), weightedParams(dp(1), 1f, if (column == columns - 1) 0 else gap))
                    continue
                }
                val item = items[itemIndex]
                val cell = TextView(context).apply {
                    text = item
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
                    setTextColor(palette.panelText)
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    minimumHeight = dp(44)
                    setPadding(dp(1), dp(2), dp(1), dp(2))
                    background = contentBackground()
                    isClickable = true
                    isFocusable = true
                    contentDescription = item
                    setOnClickListener { Haptics.tap(context); pick(item) }
                }
                // 横向权重只吃宽度；高度必须是 WRAP_CONTENT（或具体值），给 0 会被量成零高而整格不可见。
                row.addView(cell, weightedParams(WRAP_CONTENT, 1f, if (column == columns - 1) 0 else gap))
            }
            gridHost.addView(row, rowParams)
        }
    }

    private fun buildKaomojiRows(items: List<String>, available: Int) {
        val gap = dp(3)
        val columns = if (available >= dp(240)) 2 else 1
        val rows = (items.size + columns - 1) / columns

        for (rowIndex in 0 until rows) {
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                minimumHeight = dp(44)
            }
            val rowParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = gap
            }
            for (column in 0 until columns) {
                val itemIndex = rowIndex * columns + column
                if (itemIndex >= items.size) {
                    row.addView(View(context), weightedParams(dp(1), 1f, if (column == columns - 1) 0 else gap))
                    continue
                }
                val item = items[itemIndex]
                val cell = TextView(context).apply {
                    text = item
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(palette.panelText)
                    gravity = Gravity.CENTER
                    maxLines = 2
                    includeFontPadding = false
                    minimumHeight = dp(44)
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                    background = contentBackground()
                    isClickable = true
                    isFocusable = true
                    contentDescription = item
                    setOnClickListener { Haptics.tap(context); pick(item) }
                }
                row.addView(cell, weightedParams(WRAP_CONTENT, 1f, if (column == columns - 1) 0 else gap))
            }
            gridHost.addView(row, rowParams)
        }
    }

    private fun weightedParams(height: Int, weight: Float, marginEnd: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, height, weight).apply {
            this.marginEnd = marginEnd
        }

    private fun pick(item: String) {
        recentStore.record(item)
        bindRecent(recentStore.items())
        onPick(item)
    }

    /** 内容卡片（表情格/颜文字/最近chip/关闭按钮）：panelCard 底 + panelPressed 水波。 */
    private fun contentBackground(): RippleDrawable = RippleDrawable(
        ColorStateList.valueOf(palette.panelPressed),
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(palette.panelCard)
            cornerRadius = dpF(6f)
        },
        null,
    )

    /** 选中分类的胶囊底（静态，不带水波）：浅色白胶囊、夜墨用 #1B1F21 保证 accent 对比度。 */
    private fun selectedTabBackground(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(palette.tabSelectedBg)
        cornerRadius = dpF(6f)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun dpF(value: Float): Float = value * resources.displayMetrics.density

    private fun sp(value: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP,
        value,
        resources.displayMetrics,
    )

    companion object {
        private const val MATCH_PARENT = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP_CONTENT = ViewGroup.LayoutParams.WRAP_CONTENT

        private const val MAX_COLUMNS = 8
        private const val MIN_COLUMNS = 4
        private const val MAX_RECENT_CHIPS = 12

        private const val TITLE = "表情"
        private const val CLOSE = "关闭"
        private const val RECENT = "最近"
    }
}
