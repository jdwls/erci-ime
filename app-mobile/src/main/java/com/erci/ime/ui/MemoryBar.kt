package com.erci.ime.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.erci.ime.memory.MemoryRecord
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository

/**
 * M19 顶部本地记忆条（与 CandidateBar 同高、互斥显示）。
 * 视觉：柔和圆角卡片 + 主题色“记忆”徽标；保存态只展示掩码，绝不明文展示手机号/密码；
 * 检索态把匹配记录做成可点胶囊，点选才填入。右侧圆形 × 收起，左侧圆形铅笔进入记忆管理。
 */
class MemoryBar(context: Context) : LinearLayout(context) {
    private var palette: ThemePalette = ThemeRepository.current(context)
    private val density = resources.displayMetrics.density
    private val row = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    var onDismiss: (() -> Unit)? = null
    var onEdit: (() -> Unit)? = null
    var onPick: ((MemoryRecord) -> Unit)? = null
    var onOverlayVisibility: ((Boolean) -> Unit)? = null
    private var records: List<MemoryRecord> = emptyList()
    private var savedMode = false

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this) onOverlayVisibility?.invoke(visibility == VISIBLE)
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        setPadding(dp(7), dp(6), dp(7), dp(6))
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        refreshPalette()
    }

    fun showSaved(record: MemoryRecord) { records = listOf(record); savedMode = true; rebuild() }
    fun showMatches(matches: List<MemoryRecord>) { records = matches; savedMode = false; rebuild() }

    private fun rebuild() {
        row.removeAllViews()
        // 左侧圆角铅笔按钮：进入本地记忆库（改名/删除/清空）。用与工具面板一致的自绘矢量，
        // 不用 U+270E 字体符号：部分 ROM 会把它渲染成带方形底的彩色表情，破坏圆形按钮。
        val editButton = FrameLayout(context).apply {
            background = rounded(palette.panelPressed, dpF(18f))
            isClickable = true
            isFocusable = true
            contentDescription = "管理本地记忆"
            setOnClickListener { onEdit?.invoke() }
            addView(GlyphIconView(context, Glyph.EDIT, 19, palette.panelSecondary),
                FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER))
        }
        row.addView(editButton, LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(7) })
        val badge = TextView(context).apply {
            text = if (savedMode) "已记" else "记忆"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
            // accent 是实色强调底，不能配给浅底文字专用的深色 accentText；
            // 浅色主题用白字，夜墨主题的亮蓝主色上改用深墨字，保证“已记/记忆”都能读清。
            setTextColor(if (palette.isDark) Color.rgb(16, 32, 51) else Color.WHITE)
            background = rounded(palette.accent, dpF(11f))
        }
        row.addView(badge, LayoutParams(LayoutParams.WRAP_CONTENT, dp(24)).apply { marginEnd = dp(7) })
        if (savedMode) {
            val r = records.first()
            row.addView(TextView(context).apply {
                text = r.label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(palette.panelSecondary)
                includeFontPadding = false
                maxLines = 1
            }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            row.addView(TextView(context).apply {
                text = mask(r)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(palette.panelText)
                includeFontPadding = false
                maxLines = 1
                setPadding(dp(8), 0, 0, 0)
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        } else {
            for (r in records.take(3)) {
                row.addView(TextView(context).apply {
                    text = r.label + "  " + mask(r)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    includeFontPadding = false
                    maxLines = 1
                    gravity = Gravity.CENTER
                    setTextColor(palette.accentText)
                    background = rounded(palette.panelPressed, dpF(15f))
                    setPadding(dp(11), 0, dp(11), 0)
                    isClickable = true
                    isFocusable = true
                    contentDescription = "使用本地记忆 " + r.label
                    setOnClickListener { onPick?.invoke(r) }
                }, LayoutParams(LayoutParams.WRAP_CONTENT, dp(34)).apply { marginEnd = dp(6) })
            }
            row.addView(View(context), LayoutParams(0, 1, 1f))
        }
        row.addView(iconButton("×", "关闭记忆提示") { visibility = GONE; onDismiss?.invoke() },
            LayoutParams(dp(36), dp(36)).apply { marginStart = dp(6) })
        refreshPalette()
        visibility = VISIBLE
    }

    private fun iconButton(textValue: String, description: String, onTap: () -> Unit): TextView = TextView(context).apply {
        text = textValue
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(palette.panelSecondary)
        gravity = Gravity.CENTER
        includeFontPadding = false
        background = rounded(palette.panelPressed, dpF(18f))
        isClickable = true
        isFocusable = true
        contentDescription = description
        setOnClickListener { onTap() }
    }

    private fun rounded(color: Int, radius: Float) = GradientDrawable().apply {
        cornerRadius = radius
        setColor(color)
    }

    private fun refreshPalette() {
        palette = ThemeRepository.current(context)
        background = rounded(palette.panelCard, dpF(16f)).apply {
            setStroke(dp(1), palette.panelCardStroke)
        }
    }

    private fun mask(r: MemoryRecord): String {
        val v = r.value
        return when (r.kind) {
            "password" -> "····"
            // M38：用户主动搜到的电话/座机/账号在回忆条展示完整值供确认点选；自动保存提示仍掩码。
            "phone", "landline", "account", "id" -> if (!savedMode) v else when (r.kind) {
                "phone", "landline" -> "····" + v.takeLast(4)
                "id" -> v.take(3) + "…" + v.takeLast(2)
                else -> if (v.length <= 4) "····" else v.take(2) + "…" + v.takeLast(2)
            }
            else -> if (v.length <= 4) "····" else v.take(2) + "…" + v.takeLast(2)
        }
    }

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density
}
