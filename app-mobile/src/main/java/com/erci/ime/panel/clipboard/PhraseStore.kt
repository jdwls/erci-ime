package com.erci.ime.panel.clipboard

import android.content.Context

/**
 * 常用语本地存储（明文 SharedPreferences）：可与剪贴板同层安全域隔离——
 * 面板入口在密码框被禁用，短语只由用户在本面板手动新增/删除。
 */
class PhraseStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs by lazy { appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    fun load(): List<String> {
        val raw = prefs?.getString(KEY_PHRASES, null) ?: return DEFAULT_PHRASES
        if (raw.isEmpty()) return emptyList()
        return raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_PHRASES)
    }

    /** 新增一条常用语（去首尾空白、压成单行、去重）；超出上限或为空返回 false。 */
    fun add(text: String): Boolean {
        val clean = normalize(text)
        if (clean.isEmpty() || clean.length > MAX_LENGTH) return false
        val current = load().toMutableList()
        if (current.contains(clean)) return false
        if (current.size >= MAX_PHRASES) return false
        current.add(0, clean)
        save(current)
        return true
    }

    fun remove(text: String): Boolean {
        val current = load().toMutableList()
        if (!current.remove(text)) return false
        save(current)
        return true
    }

    private fun save(list: List<String>) {
        // 空列表要显式写空串，否则下次会把“未初始化”误读成默认短语。
        prefs?.edit()?.putString(KEY_PHRASES, list.joinToString("\n"))?.apply()
    }

    private fun normalize(text: String): String =
        text.replace('\n', ' ').replace('\r', ' ').trim().replace(Regex("\\s+"), " ")

    companion object {
        const val MAX_PHRASES = 30
        const val MAX_LENGTH = 80
        private const val PREFS_NAME = "erci_phrases"
        private const val KEY_PHRASES = "phrases_v1"
        val DEFAULT_PHRASES = listOf(
            "你好，很高兴认识你。",
            "好的，没问题。",
            "请稍等一下，我马上处理。",
            "谢谢你的帮助！",
            "不客气，应该的。",
            "明天见，祝你愉快！",
        )
    }
}
