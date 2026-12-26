package com.erci.link

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** 本地设置（ADR §2.2 / §2.6）。字段全部是「本机偏好」，不参与同步。 */
@Serializable
data class AppSettings(
    val clipboardSync: Boolean = true,
    val paused: Boolean = false,
    val allowDiscovery: Boolean = true,
    val autostart: Boolean = false,
    val historyEnabled: Boolean = true,
    val downloadDir: String? = null,
    val deviceName: String? = null,
    val globalShortcut: Boolean = true,
)

/** 设置的原子落盘（临时文件 + ATOMIC_MOVE），读写都不抛给调用方。 */
class SettingsStore(private val path: Path = AppPaths.settingsFile) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun load(): AppSettings {
        if (!Files.exists(path)) return AppSettings()
        return runCatching { json.decodeFromString<AppSettings>(Files.readString(path)) }
            .getOrElse {
                Log.warn("settings.json 解析失败，回退默认值（err=${it.javaClass.simpleName}）")
                AppSettings()
            }
    }

    fun save(settings: AppSettings) {
        runCatching {
            Files.createDirectories(path.parent)
            val tmp = path.resolveSibling(path.fileName.toString() + ".tmp")
            Files.writeString(tmp, json.encodeToString(settings))
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }.onFailure { Log.warn("settings.json 写入失败（err=${it.javaClass.simpleName}）") }
    }
}
