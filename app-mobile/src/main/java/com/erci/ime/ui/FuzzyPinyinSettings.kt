package com.erci.ime.ui

import android.content.Context
import com.erci.engine.PinyinTypoCorrector

/** M36 模糊拼音偏好：按规则 ID 持久化；未写入过的新规则默认开启，保持旧版纠错能力。 */
object FuzzyPinyinSettings {
    private const val PREFS = "erci_fuzzy_pinyin_v1"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun isEnabled(context: Context, ruleId: String): Boolean = prefs(context).getBoolean(ruleId, true)

    @Synchronized
    fun setEnabled(context: Context, ruleId: String, enabled: Boolean) {
        prefs(context).edit().putBoolean(ruleId, enabled).apply()
    }

    /** 仅包含当前启用的合法规则 ID；纠错缓存键含该集合，切换开关立即影响下一次查询。 */
    @Synchronized
    fun enabledIds(context: Context): Set<String> =
        PinyinTypoCorrector.FUZZY_RULES.map { it.id }.filter { prefs(context).getBoolean(it, true) }.toSet()

    @Synchronized
    fun reset(context: Context) {
        prefs(context).edit().clear().apply()
    }
}
