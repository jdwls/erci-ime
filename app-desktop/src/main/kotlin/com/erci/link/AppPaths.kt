package com.erci.link

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * 应用数据目录（ADR §2.5.7 / §2.6.4）。
 *
 * Windows 落在 `%LOCALAPPDATA%\ErciLink`；其它平台退化为 `$XDG_DATA_HOME/ErciLink` 或 `~/.local/share/ErciLink`。
 * 通过系统属性 `erci.dataDir` 或环境变量 `ERCI_DATA_DIR` 可整体重定向（测试与 `--headless` 自检用）。
 */
object AppPaths {
    val root: Path = resolveRoot()

    val identityFile: Path get() = root.resolve("identity.bin")
    val trustFile: Path get() = root.resolve("trust.json")
    val historyFile: Path get() = root.resolve("history.jsonl")
    val settingsFile: Path get() = root.resolve("settings.json")
    val lockFile: Path get() = root.resolve(".lock")
    val logsDir: Path get() = root.resolve("logs")
    val transfersDir: Path get() = root.resolve("transfers")
    val historyKeyFile: Path get() = root.resolve("history.key")

    /** 桌面端临时目录（ADR §2.7.12：`%TEMP%\erci-tmp\<transferId>`）。 */
    val tmpRoot: Path get() = Paths.get(System.getProperty("java.io.tmpdir"), "erci-tmp")

    /** 默认下载目录 `%USERPROFILE%\Downloads\ErciLink`。 */
    val defaultDownloadDir: Path
        get() = Paths.get(System.getProperty("user.home"), "Downloads", "ErciLink")

    fun ensureDirectories() {
        Files.createDirectories(root)
        Files.createDirectories(logsDir)
        Files.createDirectories(transfersDir)
        Files.createDirectories(tmpRoot)
    }

    private fun resolveRoot(): Path {
        val override = System.getProperty("erci.dataDir") ?: System.getenv("ERCI_DATA_DIR")
        if (!override.isNullOrBlank()) return Paths.get(override).toAbsolutePath().normalize()

        val os = System.getProperty("os.name", "").lowercase()
        return when {
            os.contains("win") -> {
                val local = System.getenv("LOCALAPPDATA")
                if (!local.isNullOrBlank()) Paths.get(local, "ErciLink")
                else Paths.get(System.getProperty("user.home"), ".erci-link")
            }
            os.contains("mac") -> Paths.get(System.getProperty("user.home"), "Library", "Application Support", "ErciLink")
            else -> {
                val xdg = System.getenv("XDG_DATA_HOME")
                if (!xdg.isNullOrBlank()) Paths.get(xdg, "ErciLink")
                else Paths.get(System.getProperty("user.home"), ".local", "share", "ErciLink")
            }
        }.toAbsolutePath().normalize()
    }
}
