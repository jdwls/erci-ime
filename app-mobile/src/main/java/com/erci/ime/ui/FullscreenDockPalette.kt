package com.erci.ime.ui

import com.erci.ime.ui.theme.ThemePalette

/**
 * M25 全屏手写底部停靠区的配色。
 *
 * 参考图里的书写区是透明/半透明画布，只有底部键盘停靠区铺实色：浅色主题用中性浅灰底、
 * 白键和略深的功能键；夜墨主题保留深色层次。只服务全屏手写 Dock，不改普通键盘与其它面板。
 */
internal object FullscreenDockPalette {

    fun background(p: ThemePalette): Int {
        if (p.isDark) return opaque(p.keyboardBg)
        // 以主题 keyboardBg 明度派生中性灰：纸墨得到接近 #E5E5E7，青瓷保留轻微青绿倾向。
        return scale(desaturate(opaque(p.keyboardBg), 0.80f), 0.97f)
    }

    fun letterTop(p: ThemePalette): Int =
        if (p.isDark) over(background(p), p.key) else 0xFFFFFFFF.toInt()

    fun letterBottom(p: ThemePalette): Int =
        if (p.isDark) over(background(p), p.keyBottom) else 0xFFF8F9FB.toInt()

    fun functionTop(p: ThemePalette): Int =
        if (p.isDark) over(background(p), p.functionKey) else scale(desaturate(background(p), 0.35f), 0.90f)

    fun functionBottom(p: ThemePalette): Int =
        if (p.isDark) over(background(p), p.functionBottom) else scale(desaturate(background(p), 0.35f), 0.87f)

    private fun opaque(color: Int): Int = color or 0xFF000000.toInt()

    private fun over(base: Int, tint: Int): Int {
        val alpha = ((tint ushr 24) and 0xFF) / 255f
        val r = ((base ushr 16 and 0xFF) * (1f - alpha) + (tint ushr 16 and 0xFF) * alpha).toInt()
        val g = ((base ushr 8 and 0xFF) * (1f - alpha) + (tint ushr 8 and 0xFF) * alpha).toInt()
        val b = ((base and 0xFF) * (1f - alpha) + (tint and 0xFF) * alpha).toInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun desaturate(color: Int, amount: Float): Int {
        val r = color ushr 16 and 0xFF
        val g = color ushr 8 and 0xFF
        val b = color and 0xFF
        val gray = (r + g + b) / 3f
        val nr = (r * (1f - amount) + gray * amount).toInt().coerceIn(0, 255)
        val ng = (g * (1f - amount) + gray * amount).toInt().coerceIn(0, 255)
        val nb = (b * (1f - amount) + gray * amount).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
    }

    private fun scale(color: Int, factor: Float): Int {
        val r = ((color ushr 16 and 0xFF) * factor).toInt().coerceIn(0, 255)
        val g = ((color ushr 8 and 0xFF) * factor).toInt().coerceIn(0, 255)
        val b = ((color and 0xFF) * factor).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}
