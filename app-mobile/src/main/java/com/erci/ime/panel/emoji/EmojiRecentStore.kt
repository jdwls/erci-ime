package com.erci.ime.panel.emoji

import android.content.Context
import org.json.JSONArray
import org.json.JSONException

/**
 * 最近使用的 Emoji / 颜文字：SharedPreferences 落盘，最多 [MAX_RECENT] 条。
 *
 * 不用 `getStringSet`：Set 的迭代顺序不可靠，无法表达“最近优先”；
 * 这里用 JSON 数组保存有序列表，重复使用把条目提到最前，超限截断尾部。
 * 只记录表情字符串本身，不记录用户输入内容，不写日志。
 */
class EmojiRecentStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 内存副本：面板一次打开期间重复读取不反复解析 JSON。 */
    private var cached: List<String>? = null

    fun items(): List<String> {
        cached?.let { return it }
        val loaded = read()
        cached = loaded
        return loaded
    }

    /** 丢弃内存副本，下次 [items] 重新从 SharedPreferences 读取。 */
    fun reload() {
        cached = null
    }

    /**
     * 记录一次使用：条目移到最前，重复条目不会出现两次，总数不超过 [MAX_RECENT]。
     * 空白或超长条目直接忽略（面板数据本身最多几十个字符）。
     */
    fun record(item: String) {
        if (item.isEmpty() || item.length > MAX_ITEM_LENGTH) return
        val updated = merge(items(), item, MAX_RECENT)
        cached = updated
        prefs.edit().putString(KEY_ITEMS, toJson(updated)).apply()
    }

    fun clear() {
        cached = emptyList()
        prefs.edit().remove(KEY_ITEMS).apply()
    }

    private fun read(): List<String> {
        val raw = prefs.getString(KEY_ITEMS, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            val out = ArrayList<String>(minOf(array.length(), MAX_RECENT))
            for (index in 0 until array.length()) {
                val item = array.optString(index, "")
                if (item.isEmpty() || item.length > MAX_ITEM_LENGTH) continue
                if (out.contains(item)) continue
                out.add(item)
                if (out.size == MAX_RECENT) break
            }
            out
        } catch (e: JSONException) {
            // 落盘内容损坏时按空列表处理，不阻塞面板打开。
            emptyList()
        }
    }

    private fun toJson(items: List<String>): String = JSONArray().apply {
        for (item in items) put(item)
    }.toString()

    companion object {
        const val MAX_RECENT = 32

        private const val MAX_ITEM_LENGTH = 64
        private const val PREFS_NAME = "emoji_recent"
        private const val KEY_ITEMS = "items"

        /**
         * 纯排序逻辑，便于复用与单测：
         * 新条目置顶、旧条目去重、最多保留 [max] 条。
         */
        internal fun merge(current: List<String>, item: String, max: Int): List<String> {
            if (max <= 0) return emptyList()
            val out = ArrayList<String>(minOf(max, current.size + 1))
            if (item.isNotEmpty()) out.add(item)
            for (old in current) {
                if (old == item) continue
                if (out.size >= max) break
                out.add(old)
            }
            return out
        }
    }
}
