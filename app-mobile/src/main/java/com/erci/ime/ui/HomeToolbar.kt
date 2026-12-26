package com.erci.ime.ui

import android.content.Context
import com.erci.ime.R

/**
 * M14 首页快捷工具：候选栏空闲态（未组词）时，固定在左侧的四宫格之后展示。
 * 四宫格始终保留，保证任何配置下都能重新进入“常用工具 → 工具编辑”。
 *
 * 工具集合对齐小米式“首页工具栏”：除了打开面板的入口，也可以把编辑工具、AI 润句、
 * 常用语等直接放到候选栏；手势手写已内置在首页 26 键，不再占一个需要切换的模式图标。
 */
enum class QuickToolbarAction(
    val key: String,
    val labelRes: Int,
    val glyph: Glyph,
) {
    CLIPBOARD("clipboard", R.string.quick_clipboard, Glyph.CLIPBOARD),
    LAYOUT("layout", R.string.quick_layout, Glyph.KEYPAD),
    THEME("theme", R.string.quick_theme, Glyph.THEME),
    VOICE("voice", R.string.quick_voice, Glyph.MIC),
    EMOJI("emoji", R.string.tools_emoji, Glyph.EMOJI),
    SYMBOLS("symbols", R.string.quick_symbols, Glyph.SYMBOLS),
    PHRASES("phrases", R.string.tools_phrases, Glyph.PHRASES),
    EDIT("edit", R.string.tools_edit, Glyph.EDIT),
    AI("ai", R.string.tools_ai, Glyph.SPARK_CYCLE),
    TOOL_EDIT("tool_edit", R.string.tools_tool_edit, Glyph.SLIDERS),
    SETTINGS("settings", R.string.quick_settings, Glyph.SETTINGS),
    COLLAPSE("collapse", R.string.quick_collapse, Glyph.CHEVRON_DOWN);

    companion object {
        /** 固定在最左的四宫格不计入上限；其余图标 44dp 一枚，6 枚可容纳在 320dp 宽屏幕内。 */
        const val MAX_VISIBLE = 6

        fun fromKey(key: String): QuickToolbarAction? = entries.firstOrNull { it.key == key }
    }
}

/**
 * 首页快捷工具的持久化集合。只保存当前显示的项（顺序即添加顺序）；M13 旧配置里的
 * `handwriting` 键在读取时被忽略，其余有效项保留。空集合合法：只剩固定四宫格与编辑对勾。
 */
object HomeToolbarPrefs {
    const val PREFS_NAME = "erci_home_toolbar"
    const val KEY_ORDER = "quick_order_v1"

    val DEFAULT: List<QuickToolbarAction> = listOf(
        QuickToolbarAction.CLIPBOARD,
        QuickToolbarAction.LAYOUT,
        QuickToolbarAction.THEME,
        QuickToolbarAction.COLLAPSE,
    )

    fun load(context: Context): List<QuickToolbarAction> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ORDER, null)
        if (raw == null) return DEFAULT
        val seen = LinkedHashSet<QuickToolbarAction>()
        for (key in raw.split(',')) {
            if (seen.size >= QuickToolbarAction.MAX_VISIBLE) break
            QuickToolbarAction.fromKey(key)?.let { seen.add(it) }
        }
        return seen.toList()
    }

    fun save(context: Context, actions: List<QuickToolbarAction>) {
        val clean = LinkedHashSet<QuickToolbarAction>()
        for (action in actions) {
            if (clean.size >= QuickToolbarAction.MAX_VISIBLE) break
            clean.add(action)
        }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ORDER, clean.joinToString(",") { it.key })
            .apply()
    }

    fun reset(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_ORDER)
            .apply()
    }
}
