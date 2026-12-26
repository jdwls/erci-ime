package com.erci.ime.ui

import android.content.Context

/** M18 键盘尺寸：持久化整体高度比例（85/100/115/125%），输入法下次显示/回到前台即应用。 */
object KeyboardSizeStore {
    private const val PREF = "erci_keyboard_size_v1"
    private const val KEY = "percent"
    val OPTIONS = listOf(85, 100, 115, 125)

    fun percent(context: Context): Int =
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getInt(KEY, 100).coerceIn(85, 125)

    fun set(context: Context, value: Int) {
        val v = value.coerceIn(85, 125)
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putInt(KEY, v).apply()
    }
}
