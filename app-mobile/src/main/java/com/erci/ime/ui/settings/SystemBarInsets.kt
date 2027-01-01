package com.erci.ime.ui.settings

import android.os.Build
import android.view.View
import android.view.WindowInsets

/**
 * Android 15+ 的 targetSdk 35 强制 edge-to-edge：给承载页面内容的根 View 增加状态栏、挖孔与导航栏安全区。
 * 只调整内容 padding，不遮住窗口渐变背景；所有独立 Activity 与共享设置页必须走此入口，避免漏页重叠。
 */
internal fun View.applySystemBarInsets() {
    setOnApplyWindowInsetsListener { view, insets ->
        if (Build.VERSION.SDK_INT >= 30) {
            val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
        } else {
            @Suppress("DEPRECATION")
            val legacyTop = maxOf(insets.systemWindowInsetTop, if (Build.VERSION.SDK_INT >= 28) insets.displayCutout?.safeInsetTop ?: 0 else 0)
            @Suppress("DEPRECATION")
            view.setPadding(insets.systemWindowInsetLeft, legacyTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
        }
        insets
    }
    requestApplyInsets()
}
