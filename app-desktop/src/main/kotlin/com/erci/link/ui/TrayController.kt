package com.erci.link.ui

import com.erci.link.AppRuntime
import com.erci.link.Log
import java.awt.CheckboxMenuItem
import java.awt.Color
import java.awt.Font
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.ItemEvent
import java.awt.image.BufferedImage

/**
 * 托盘常驻（ADR-02 §2.2.3 / M4 契约 §3.2-4）：打开主窗 / 设置 / 暂停同步 / 退出。
 *
 * 只负责系统托盘的图标与菜单，不碰协议；所有动作都回调到运行时或窗口层。
 * 系统不支持托盘或安装失败时 [installed] 为 false，窗口层据此退化为「关窗即退出」。
 */
class TrayController(
    private val rt: AppRuntime,
    private val onOpen: () -> Unit,
    private val onSettings: () -> Unit,
    private val onExit: () -> Unit,
) {
    private var trayIcon: TrayIcon? = null

    val installed: Boolean get() = trayIcon != null

    fun install(): Boolean = runCatching {
        if (!SystemTray.isSupported()) {
            Log.warn("托盘不可用（系统不支持）")
            return false
        }
        val menu = PopupMenu()
        val open = MenuItem("打开主窗").apply { addActionListener { onOpen() } }
        val settings = MenuItem("设置").apply { addActionListener { onSettings() } }
        val pause = CheckboxMenuItem("暂停同步", rt.settings.value.paused).apply {
            addItemListener { e ->
                if (e.stateChange == ItemEvent.ITEM_STATE_CHANGED) {
                    runCatching { rt.setPaused(state) }.onFailure {
                        Log.warn("托盘切换暂停失败（err=${it.javaClass.simpleName}）")
                    }
                }
            }
        }
        val exit = MenuItem("退出").apply { addActionListener { onExit() } }
        menu.add(open)
        menu.add(settings)
        menu.add(pause)
        menu.addSeparator()
        menu.add(exit)

        val icon = TrayIcon(brandIcon(), "ErciLink 互联", menu).apply {
            isImageAutoSize = true
            // 双击（Windows 托盘默认动作）等同于「打开主窗」
            addActionListener { onOpen() }
        }
        SystemTray.getSystemTray().add(icon)
        trayIcon = icon
        Log.info("托盘已就绪")
        true
    }.getOrElse {
        Log.warn("托盘不可用（err=${it.javaClass.simpleName}）")
        false
    }

    fun dispose() {
        val icon = trayIcon ?: return
        trayIcon = null
        runCatching { SystemTray.getSystemTray().remove(icon) }
    }

    /** 品牌蓝圆角方块 + 白色 E，避免依赖外部图片文件或中文系统字体。 */
    private fun brandIcon(): BufferedImage {
        val size = 32
        val img = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.color = Color(0x2F, 0x6B, 0xFF)
            g.fillRoundRect(0, 0, size, size, 15, 15)
            g.color = Color.WHITE
            g.font = Font(Font.SANS_SERIF, Font.BOLD, 20)
            val fm = g.fontMetrics
            val tx = (size - fm.stringWidth("E")) / 2
            val ty = (size - fm.height) / 2 + fm.ascent
            g.drawString("E", tx, ty)
        } finally {
            g.dispose()
        }
        return img
    }
}
