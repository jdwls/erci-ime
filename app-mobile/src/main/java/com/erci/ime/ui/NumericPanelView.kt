package com.erci.ime.ui

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.erci.ime.R
import com.erci.ime.feedback.Haptics
import com.erci.ime.ui.theme.GlassBackdropDrawable
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository

/**
 * M17 数字键盘（对齐用户提供的小米数字键盘截图，同时保留本应用“蓝色主键=换行”的既定语义）：
 *
 *   左列 + - * / ｜ 中间 3×3 数字 ｜ 右列 ⌫ / . / @
 *   底排：符号 / 返回 / 0 / 空格 / 蓝色换行
 *
 * 由 123 进入时宿主保留顶部候选工具栏（compact panel，高 224dp），不再有额外标题栏；
 * 可直接连续输入数字、小数、@ 与四则运算符；返回回原字母/九键布局，⌫ 删除一位。
 * 右侧蓝色主键按 M12 用户要求保持“换行”，不擅自改回搜索。全键盘不透明，跟随三主题。
 */
@SuppressLint("ViewConstructor")
class NumericPanelView(
    context: Context,
    private val onInput: (String) -> Unit,
    private val onBackspace: () -> Unit,
    private val onOpenSymbols: () -> Unit,
    private val onClose: () -> Unit,
    private val onEnter: () -> Unit,
) : FrameLayout(context) {

    private var palette: ThemePalette = ThemeRepository.current(context)
    private val density = resources.displayMetrics.density
    private val glass = GlassBackdropDrawable(palette, 26f * density, opaque = true)
    private val keyViews = ArrayList<KeyView>()
    private val themeListener = ThemeRepository.Listener { next -> applyPalette(next) }

    init {
        background = glass
        setPadding(dp(6), dp(4), dp(6), dp(6))
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        addView(column, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // ---------------------------------------------------------- 上三行：运算符列 + 数字九宫格 + 右功能列
        val topBody = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val ops = T9SideColumnView(
            context,
            listOf("+", "-", "*", "/").map { T9SideItem(label = it, desc = it) },
        ) { item -> Haptics.tap(context); onInput(item.label) }
        topBody.addView(ops, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.86f))

        val digitsGrid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val rows = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"))
        rows.forEachIndexed { rowIndex, labels ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            labels.forEachIndexed { col, label ->
                val key = KeyView(context, label, KeyStyle.LETTER, primarySizeSp = 24f, desc = label)
                click(key) { onInput(label) }
                key.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (col > 0) marginStart = dp(4)
                }
                keyViews += key
                row.addView(key)
            }
            digitsGrid.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                if (rowIndex > 0) topMargin = dp(4)
            })
        }
        topBody.addView(
            digitsGrid,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 3f).apply { marginStart = dp(4) },
        )

        val right = T9SideColumnView(
            context,
            listOf(
                T9SideItem(glyph = Glyph.BACKSPACE, desc = context.getString(R.string.numeric_backspace)),
                T9SideItem(label = ".", desc = "."),
                T9SideItem(label = "@", desc = "@"),
            ),
            repeatOnHold = { it.glyph == Glyph.BACKSPACE },
        ) { item ->
            when {
                item.glyph == Glyph.BACKSPACE -> onBackspace()
                item.label.isNotEmpty() -> onInput(item.label)
            }
        }
        topBody.addView(
            right,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.86f).apply { marginStart = dp(4) },
        )
        column.addView(topBody)

        column.addView(View(context), LinearLayout.LayoutParams(1, dp(4)))

        // ---------------------------------------------------------- 底排：符号 / 返回 / 0 / 空格 / 蓝色换行
        val bottom = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun addBottom(label: String, weight: Float, style: KeyStyle, size: Float, action: () -> Unit, desc: String = label) {
            val key = KeyView(context, label, style, primarySizeSp = size, desc = desc)
            click(key, action)
            key.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight).apply {
                if (bottom.childCount > 0) marginStart = dp(4)
            }
            keyViews += key
            bottom.addView(key)
        }
        addBottom(context.getString(R.string.numeric_symbols), 1.0f, KeyStyle.FUNCTION, 14f, onOpenSymbols, context.getString(R.string.numeric_symbols))
        addBottom(context.getString(R.string.numeric_return), 1.0f, KeyStyle.FUNCTION, 14f, onClose, context.getString(R.string.numeric_back))
        addBottom("0", 1.15f, KeyStyle.LETTER, 25f, { onInput("0") })
        addBottom(context.getString(R.string.numeric_space), 2.25f, KeyStyle.FUNCTION, 15f, { onInput(" ") }, context.getString(R.string.numeric_space))
        addBottom(context.getString(R.string.key_newline), 2.15f, KeyStyle.ENTER, 15f, onEnter, context.getString(R.string.key_newline_desc))
        column.addView(bottom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        applyPalette(palette)
    }

    private fun click(key: KeyView, action: () -> Unit) {
        key.setOnClickListener {
            Haptics.tap(context)
            action()
        }
    }

    private fun applyPalette(next: ThemePalette) {
        palette = next
        glass.update(next)
        keyViews.forEach { it.applyPalette(next) }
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
