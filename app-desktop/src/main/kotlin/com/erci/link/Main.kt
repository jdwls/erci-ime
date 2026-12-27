package com.erci.link

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.erci.link.service.ControlClient
import com.erci.link.service.ControlServer
import com.erci.link.service.SingleInstanceGuard
import com.erci.link.ui.ErciLinkApp
import com.erci.link.ui.TrayController
import kotlin.system.exitProcess

/** 版本号：与 DOB-10 约定一致，App 版本 MAJOR.MINOR.PATCH。 */
const val APP_VERSION: String = "0.1.43"

/**
 * ErciLink 桌面端入口。
 *
 * - `--version`：打印版本后退出
 * - `--self-check` / `--headless`：不创建窗口，启动服务、确认监听成功、打印状态摘要后退出（CI/冒烟用）
 * - `--data-dir <path>`：重定向本机数据目录（默认 `%LOCALAPPDATA%\ErciLink`）
 * - `--autostart`：只驻托盘，不显示主窗口（开机自启用）
 * - 默认：单实例检查 → 显示主窗口（设备/剪贴板/文件/设置）；关窗隐藏到托盘，托盘菜单「退出」才结束进程
 */
fun main(args: Array<String>) {
    if (args.contains("--version")) {
        println("ErciLink $APP_VERSION")
        return
    }
    val dataIdx = args.indexOf("--data-dir")
    if (dataIdx >= 0 && args.size > dataIdx + 1) {
        System.setProperty("erci.dataDir", args[dataIdx + 1])
    }
    val headless = args.contains("--headless") || args.contains("--self-check")
    if (headless) System.setProperty("java.awt.headless", "true")

    AppPaths.ensureDirectories()
    Log.initToFile(AppPaths.logsDir.resolve("desktop.log"))
    val guard = SingleInstanceGuard(AppPaths.lockFile)
    if (!guard.acquire()) {
        // 已有实例：通过控制通道唤起主窗口，本进程退出
        val ok = ControlClient.activate()
        println(if (ok) "ErciLink 已在运行，已唤起现有窗口。" else "ErciLink 已在运行。")
        return
    }
    var exitCode = 0
    try {
        if (headless) {
            exitCode = runHeadless()
        } else {
            runGui(autostart = args.contains("--autostart"))
        }
    } catch (t: Throwable) {
        Log.error("启动失败（err=${t.javaClass.simpleName}）", t)
        System.err.println("ErciLink 启动失败：${t.message ?: t.javaClass.simpleName}")
        exitCode = 1
    } finally {
        guard.release()
    }
    if (exitCode != 0) exitProcess(exitCode)
}

private fun runHeadless(): Int {
    Log.initToConsole(true)
    val rt = buildRuntime()
    rt.start()
    val deadline = System.currentTimeMillis() + 15_000
    while (System.currentTimeMillis() < deadline && !rt.service.status.value.running &&
        rt.service.status.value.error == null && rt.lastStartError.value == null
    ) {
        Thread.sleep(100)
    }
    val s = rt.service.status.value
    val err = s.error ?: rt.lastStartError.value
    println(statusSummary(s.copy(error = err)))
    val ok = s.running && s.port > 0 && err == null
    rt.shutdown()
    return if (ok) 0 else 1
}

private fun runGui(autostart: Boolean = false) {
    val rt = buildRuntime()
    var control: Any? = null
    var tray: TrayController? = null
    application {
        val windowState = rememberWindowState(width = 1080.dp, height = 780.dp, position = WindowPosition(Alignment.Center))
        // visible=false 时 Compose 不组合窗口内容，但 application 级 LaunchedEffect 照常运行：服务与托盘可独立常驻
        val windowVisible = remember { mutableStateOf(!autostart) }
        val exiting = remember { mutableStateOf(false) }
        val showWindow: () -> Unit = {
            javax.swing.SwingUtilities.invokeLater { windowVisible.value = true }
        }
        val exitAll: () -> Unit = {
            if (!exiting.value) {
                exiting.value = true
                runCatching { tray?.dispose() }
                rt.shutdown()
                exitApplication()
            }
        }
        LaunchedEffect(Unit) {
            rt.start()
            rt.onActivate = { showWindow() }
            control = ControlServer.start { rt.onActivate?.invoke() }
            tray = TrayController(
                rt,
                onOpen = showWindow,
                onSettings = {
                    rt.requestTab("settings")
                    showWindow()
                },
                onExit = exitAll,
            ).also { it.install() }
        }
        Window(
            visible = windowVisible.value,
            onCloseRequest = {
                // 托盘可用时：关闭主窗=隐藏常驻；系统无托盘时才真正退出
                if (tray?.installed == true) windowVisible.value = false else exitAll()
            },
            title = "ErciLink 互联",
            state = windowState,
        ) {
            val win = window
            LaunchedEffect(windowVisible.value) {
                if (windowVisible.value) {
                    runCatching {
                        win.extendedState = win.extendedState and java.awt.Frame.ICONIFIED.inv()
                        win.toFront()
                        win.requestFocus()
                    }
                }
            }
            ErciLinkApp(rt)
        }
    }
    runCatching { tray?.dispose() }
    runCatching { (control as? io.ktor.server.engine.EmbeddedServer<*, *>)?.stop(300, 800) }
    rt.shutdown()
}
