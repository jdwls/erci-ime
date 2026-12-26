package com.erci.ime.ui.theme

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 主题的唯一数据源（进程级单例，持有 Application context）。
 *
 * - 持久化：SharedPreferences `erci_theme` 里的单键 `theme`，取值 system|paper|night|celadon，默认 system。
 * - 生效规则：[ThemeMode.SYSTEM] 跟随系统深浅（浅→纸墨，深→夜墨）；纸墨/夜墨/青瓷为强制选择。
 * - 通知：只有“生效的 palette 变了”才回调 [Listener]；所有回调都在主线程（调用方均为 UI 线程）。
 * - 系统深浅变化：Service / 各 View 的 onConfigurationChanged 里调用 [refreshSystem] 重算。
 * - 设置页通过同一个 SharedPreferences 写入时会触发 [prefListener]，作为同进程内的一条补充通路。
 *
 * View 侧约定：onAttachedToWindow 注册 listener 并立刻同步一次；onDetachedFromWindow 注销，避免泄漏。
 */
object ThemeRepository {

    /** SharedPreferences 文件名与主题键（稳定，不随版本改名）。 */
    const val PREFS_NAME = "erci_theme"
    const val KEY_THEME = "theme"
    const val DEFAULT_MODE_KEY = "system"

    fun interface Listener {
        fun onThemeChanged(palette: ThemePalette)
    }

    @Volatile
    private var initialized = false
    private lateinit var appContext: Context
    private lateinit var prefs: SharedPreferences

    @Volatile
    private var mode: ThemeMode = ThemeMode.SYSTEM

    @Volatile
    private var systemDark: Boolean = false

    @Volatile
    private var palette: ThemePalette = ThemePalette.Paper

    private val listeners = CopyOnWriteArraySet<Listener>()

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
        if (key == KEY_THEME) {
            val stored = ThemeMode.fromKey(sp.getString(KEY_THEME, null))
            if (stored != mode) {
                mode = stored
                recomputeAndNotify()
            }
        }
    }

    /** 幂等初始化；必须尽早调用（各 View 构造、Service.onCreate、SettingsActivity.onCreate）。 */
    @Synchronized
    fun ensure(context: Context) {
        if (initialized) return
        val app = context.applicationContext
        appContext = app
        val sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp
        systemDark = isNight(sp, app.resources.configuration)
        mode = ThemeMode.fromKey(sp.getString(KEY_THEME, null))
        palette = resolve(mode, systemDark)
        sp.registerOnSharedPreferenceChangeListener(prefListener)
        initialized = true
    }

    /** 当前生效的 palette（纯 JVM 侧可直接读；首次使用请先 ensure）。 */
    fun current(): ThemePalette = palette

    /** 便捷入口：确保已按该 context 初始化后返回当前 palette。 */
    fun current(context: Context): ThemePalette {
        ensure(context)
        return palette
    }

    /** 当前持久化的模式（单选状态以它为准）。 */
    fun mode(): ThemeMode {
        checkInitialized()
        return mode
    }

    /**
     * 保存并立即生效。写入 `theme` 键；同值重复选择不写盘，也不触发通知。
     * @return true 表示模式确实变化并被保存。
     */
    fun setMode(newMode: ThemeMode): Boolean {
        checkInitialized()
        if (newMode == mode) return false
        mode = newMode
        prefs.edit().putString(KEY_THEME, newMode.key).apply()
        recomputeAndNotify()
        return true
    }

    /**
     * 系统深浅可能变化时调用（onConfigurationChanged 传入新配置）。
     * 只有当前模式为“跟随系统”时生效 palette 才会变。
     */
    fun refreshSystem(config: Configuration) {
        checkInitialized()
        val dark = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        if (dark == systemDark) return
        systemDark = dark
        recomputeAndNotify()
    }

    /** 便捷重载：从 App 的当前资源配置读取深浅。 */
    fun refreshSystem() {
        checkInitialized()
        refreshSystem(appContext.resources.configuration)
    }

    fun addListener(listener: Listener) {
        checkInitialized()
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    /** 解析规则：system 才看系统深浅；其余三个强制模式不受系统影响。 */
    fun resolve(mode: ThemeMode, systemDark: Boolean): ThemePalette = when (mode) {
        ThemeMode.SYSTEM -> if (systemDark) ThemePalette.Night else ThemePalette.Paper
        ThemeMode.PAPER -> ThemePalette.Paper
        ThemeMode.NIGHT -> ThemePalette.Night
        ThemeMode.CELADON -> ThemePalette.Celadon
    }

    private fun recomputeAndNotify() {
        val next = resolve(mode, systemDark)
        if (next == palette) return
        palette = next
        for (listener in listeners) listener.onThemeChanged(next)
    }

    private fun checkInitialized() {
        check(initialized) { "ThemeRepository.ensure(context) must be called first" }
    }

    private fun isNight(prefs: SharedPreferences, config: Configuration): Boolean {
        @Suppress("UNUSED_VARIABLE")
        val unused = prefs // 仅为保持参数语义清晰；深浅只取决于系统配置。
        return (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }
}
