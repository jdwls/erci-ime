package com.erci.ime.ui

import android.annotation.SuppressLint
import android.content.Context
import com.erci.ime.feedback.Haptics
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.erci.ime.R
import com.erci.ime.ui.theme.GlassBackdropDrawable
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository

/** 功能面板上每个真实可用的动作。 */
enum class ToolAction {
    VOICE, EMOJI, KEYBOARD, CLIPBOARD, THEME, SYMBOLS, PHRASES, EDIT, AI, SETTINGS, COLLAPSE,
    HANDWRITING, TOOL_EDIT, KEYBOARD_SIZE,
}

/**
 * M9 柔光玻璃工具面板：一枚轻量标题胶囊、顶部两个圆形工具按钮，中间是 4 列圆形磨砂气泡，
 * 底部是居中的短胶囊分页指示（可点、可横向滑动）。
 *
 * 面板打开时铺满键盘区，并用不透明的同主题柔光玻璃底盖住下方键帽（半透明会让按键文字从工具文字后透出）；
 * 圆形气泡、标题胶囊和柔光仍以半透明高光叠在这张底板上，视觉上与收起态是同一块玻璃。
 * 第 1 页（M13）：语音键盘 / 手写键盘 / 表情 / 键盘选择 / 剪贴板 / 符号键盘 / 主题换肤 / 工具编辑；
 * 第 2 页：常用语 / 编辑工具 / AI 润句 / 设置 / 收起键盘 / 键盘选择。全部是已实现能力，不摆放无后端的占位入口。
 */
@SuppressLint("ViewConstructor")
class ToolsPanelView(
    context: Context,
    private val onAction: (ToolAction) -> Unit,
    private val onClose: () -> Unit,
    private val onSettings: () -> Unit,
) : FrameLayout(context) {

    private data class TileRefs(
        val tile: LinearLayout,
        val bubble: FrameLayout,
        val icon: GlyphIconView,
        val label: TextView,
    )

    private var palette: ThemePalette = ThemeRepository.current(context)
    private val density = resources.displayMetrics.density
    private val glass = GlassBackdropDrawable(palette, 26f * density, opaque = true)
    private val tileViews = ArrayList<TileRefs>()
    private val dotButtons = ArrayList<FrameLayout>()
    private val headerIcons = ArrayList<GlyphIconView>()
    private val backButton: FrameLayout
    private val settingsButton: FrameLayout
    private val titlePill: LinearLayout
    private val titleIcon: GlyphIconView
    private val titleText: TextView
    private val pageContainer: FrameLayout
    private val pageViews = ArrayList<View>()
    private var currentPage = 0
    private var downX = 0f
    private var downY = 0f

    private val themeListener = ThemeRepository.Listener { next -> applyPalette(next) }

    private val pages: List<List<Triple<ToolAction, Glyph, Int>>> = listOf(
        listOf(
            Triple(ToolAction.VOICE, Glyph.MIC, R.string.tools_voice),
            Triple(ToolAction.HANDWRITING, Glyph.HANDWRITE, R.string.tools_handwriting),
            Triple(ToolAction.EMOJI, Glyph.EMOJI, R.string.tools_emoji),
            Triple(ToolAction.KEYBOARD, Glyph.KEYPAD, R.string.tools_keyboard_select),
            Triple(ToolAction.CLIPBOARD, Glyph.CLIPBOARD, R.string.tools_clipboard),
            Triple(ToolAction.SYMBOLS, Glyph.SYMBOLS, R.string.tools_symbols),
            Triple(ToolAction.THEME, Glyph.THEME, R.string.tools_theme),
            Triple(ToolAction.TOOL_EDIT, Glyph.SLIDERS, R.string.tools_tool_edit),
        ),
        listOf(
            Triple(ToolAction.PHRASES, Glyph.PHRASES, R.string.tools_phrases),
            Triple(ToolAction.EDIT, Glyph.EDIT, R.string.tools_edit),
            Triple(ToolAction.AI, Glyph.SPARK_CYCLE, R.string.tools_ai),
            Triple(ToolAction.SETTINGS, Glyph.SETTINGS, R.string.tools_settings),
            Triple(ToolAction.COLLAPSE, Glyph.CHEVRON_DOWN, R.string.tools_collapse),
            Triple(ToolAction.KEYBOARD, Glyph.KEYPAD, R.string.tools_keyboard_select),
            Triple(ToolAction.KEYBOARD_SIZE, Glyph.SLIDERS, R.string.tools_keyboard_size),
        ),
    )

    init {
        background = glass
        setPadding(dp(16), 0, dp(16), 0)

        // ---------------------------------------------------------- 顶部：圆形工具按钮 + 轻量标题胶囊
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        addView(header, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58), Gravity.TOP))
        backButton = headerButton(Glyph.CHEVRON_LEFT, R.string.tools_back) { onClose() }
        header.addView(backButton)
        header.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))

        titleIcon = GlyphIconView(context, Glyph.GRID, 15, palette.accent)
        titleText = TextView(context).apply {
            text = context.getString(R.string.tools_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = 0.075f
            includeFontPadding = false
            maxLines = 1
            setTextColor(palette.panelText)
        }
        titlePill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(18), 0)
            clipToOutline = false
            addView(titleIcon, LinearLayout.LayoutParams(dp(15), dp(15)))
            addView(titleText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            })
            contentDescription = context.getString(R.string.tools_title)
        }
        header.addView(titlePill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)))
        header.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))

        settingsButton = headerButton(Glyph.SETTINGS, R.string.tools_settings) { onSettings() }
        header.addView(settingsButton)

        // ---------------------------------------------------------- 圆形气泡页
        pageContainer = FrameLayout(context).apply { clipChildren = false }
        addView(
            pageContainer,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                topMargin = dp(58)
                bottomMargin = dp(30)
            },
        )
        for (page in pages) pageViews += buildPage(page)

        // ---------------------------------------------------------- 分页指示：当前页为短胶囊，其余为小圆点
        val dots = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        addView(dots, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(4)
        })
        for (i in pages.indices) {
            val dot = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
                contentDescription = context.getString(R.string.tools_page_description, i + 1)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    Haptics.tap(context)
                    showPage(i)
                }
            }
            dot.addView(View(context), LayoutParams(dp(6), dp(6), Gravity.CENTER))
            dots.addView(dot)
            dotButtons += dot
        }

        showPage(0)
        applyPalette(palette)
    }

    private fun buildPage(items: List<Triple<ToolAction, Glyph, Int>>): View {
        val page = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
        }
        val rowHeight = dp(80)
        val rowGap = dp(8)
        var index = 0
        while (index < items.size) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowHeight)
                clipChildren = false
            }
            for (col in 0 until 4) {
                val item = items.getOrNull(index++)
                if (item == null) {
                    row.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
                } else {
                    val label = TextView(context).apply {
                        text = context.getString(item.third)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        gravity = Gravity.CENTER
                        includeFontPadding = false
                        maxLines = 1
                        setTextColor(palette.panelText)
                    }
                    val icon = GlyphIconView(context, item.second, 26, palette.panelText)
                    val bubble = FrameLayout(context).apply {
                        // 气泡只是视觉层，点击交给下面的整格 tile；无障碍描述也只读一次。
                        isClickable = false
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    bubble.addView(icon, LayoutParams(dp(26), dp(26), Gravity.CENTER))
                    val tile = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER_HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(0, rowHeight, 1f).apply {
                            if (col > 0) marginStart = dp(8)
                        }
                        isClickable = true
                        isFocusable = true
                        contentDescription = context.getString(item.third)
                        setOnClickListener {
                            Haptics.tap(context)
                            onAction(item.first)
                        }
                    }
                    tile.addView(bubble, LinearLayout.LayoutParams(dp(54), dp(54)))
                    tile.addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(6)
                    })
                    tileViews += TileRefs(tile, bubble, icon, label)
                    row.addView(tile)
                }
            }
            page.addView(row)
            if (index < items.size) {
                page.addView(View(context), LinearLayout.LayoutParams(1, rowGap))
            }
        }
        return page
    }

    private fun headerButton(glyph: Glyph, desc: Int, onClick: () -> Unit): FrameLayout {
        val button = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            contentDescription = context.getString(desc)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                Haptics.tap(context)
                onClick()
            }
        }
        val icon = GlyphIconView(context, glyph, 24, palette.panelSecondary)
        button.addView(icon, LayoutParams(dp(24), dp(24), Gravity.CENTER))
        headerIcons += icon
        return button
    }

    private fun showPage(index: Int) {
        currentPage = ((index % pages.size) + pages.size) % pages.size
        pageContainer.removeAllViews()
        pageContainer.addView(pageViews[currentPage], LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        for (i in dotButtons.indices) paintDot(i, i == currentPage, palette)
    }

    private fun paintDot(index: Int, active: Boolean, next: ThemePalette) {
        val dot = dotButtons[index].getChildAt(0)
        dot.layoutParams = FrameLayout.LayoutParams(if (active) dp(18) else dp(6), dp(6), Gravity.CENTER)
        dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (active) next.accent else (next.panelSecondary and 0x00FFFFFF) or 0x66000000)
        }
        dot.requestLayout()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
            }
            MotionEvent.ACTION_UP -> {
                val dx = ev.rawX - downX
                val dy = ev.rawY - downY
                if (kotlin.math.abs(dx) > dp(36) && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.4f) {
                    Haptics.tap(context)
                    showPage(if (dx < 0) currentPage + 1 else currentPage - 1)
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun applyPalette(next: ThemePalette) {
        palette = next
        glass.update(next)
        headerIcons.forEach { it.setTint(next.panelSecondary) }
        titleIcon.setTint(next.accent)
        titleText.setTextColor(next.panelText)
        titlePill.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(next.panelCard, next.panelCardBottom),
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(18f)
            setStroke((density * 0.7f + 0.5f).toInt().coerceAtLeast(1), next.panelCardStroke)
        }
        headerButtonBackground(backButton, next)
        headerButtonBackground(settingsButton, next)
        tileViews.forEach { refs ->
            // 气泡是磨砂玻璃上的一枚中性半透明圆片：上缘略亮、下缘更透，一点柔和高光即可。
            refs.bubble.background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(next.panelCard, next.panelCardBottom),
            ).apply {
                shape = GradientDrawable.OVAL
                setStroke((density * 0.7f + 0.5f).toInt().coerceAtLeast(1), next.panelCardStroke)
            }
            refs.bubble.elevation = 0f
            refs.icon.setTint(next.panelText)
            refs.label.setTextColor(next.panelText)
            // 涟漪只作圆角触控区反馈，叠在气泡之上；无重投影、无彩色描边。
            val mask = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(22f)
                setColor(Color.WHITE)
            }
            refs.tile.foreground = RippleDrawable(ColorStateList.valueOf(next.panelPressed), null, mask)
            refs.tile.background = null
        }
        for (i in dotButtons.indices) paintDot(i, i == currentPage, next)
    }

    private fun headerButtonBackground(button: FrameLayout, next: ThemePalette) {
        val face = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(next.panelCard, next.panelCardBottom),
        ).apply {
            shape = GradientDrawable.OVAL
            setStroke((density * 0.7f + 0.5f).toInt().coerceAtLeast(1), next.panelCardStroke)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }
        button.background = RippleDrawable(ColorStateList.valueOf(next.panelPressed), face, mask)
        button.elevation = 0f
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
