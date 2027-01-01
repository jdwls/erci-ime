package com.erci.asr.tiny

import org.json.JSONArray
import org.json.JSONObject

/** UTF-8 JSON events emitted by tinyasr_session_push / finish. Keeping this pure makes framing testable on the JVM. */
data class TinyWord(val text: String, val join: Boolean = false)

sealed interface TinyEvent {
    data class Commit(val words: List<TinyWord>) : TinyEvent
    data class Replace(val words: List<TinyWord>) : TinyEvent
    data class Partial(val open: List<TinyWord>, val tail: List<TinyWord>) : TinyEvent
    data class Eou(val at: Double, val probability: Double) : TinyEvent
}

data class TinyLexiconContext(
    val title: String? = null,
    val description: String? = null,
    val caption: String? = null,
    val score: Float = 1.5f,
)

object TinyAsrProtocol {
    private const val MAX_EVENTS = 4096
    private const val MAX_WORDS_PER_EVENT = 8192

    fun parseUtf8(bytes: ByteArray): List<TinyEvent> {
        val root = JSONArray(String(bytes, Charsets.UTF_8))
        require(root.length() <= MAX_EVENTS) { "tinyasr_event_limit" }
        val result = ArrayList<TinyEvent>(root.length())
        for (i in 0 until root.length()) {
            val obj = root.optJSONObject(i) ?: continue
            when (obj.optString("type")) {
                "commit" -> result += TinyEvent.Commit(words(obj.optJSONArray("words")))
                "replace" -> result += TinyEvent.Replace(words(obj.optJSONArray("words")))
                "partial" -> result += TinyEvent.Partial(words(obj.optJSONArray("open")), words(obj.optJSONArray("tail")))
                "eou" -> result += TinyEvent.Eou(obj.optDouble("at", 0.0), obj.optDouble("p", 0.0))
            }
        }
        return result
    }

    private fun words(array: JSONArray?): List<TinyWord> {
        if (array == null) return emptyList()
        require(array.length() <= MAX_WORDS_PER_EVENT) { "tinyasr_word_limit" }
        val result = ArrayList<TinyWord>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val text = obj.optString("text", "")
            if (text.isNotEmpty()) result += TinyWord(text, obj.optBoolean("join", false))
        }
        return result
    }

    /** Official rule: a following word gets a space unless it carries join=true (Chinese characters/punctuation attach). */
    fun render(words: List<TinyWord>): String {
        val out = StringBuilder()
        for (word in words) {
            if (out.isNotEmpty() && !word.join) out.append(' ')
            out.append(word.text)
        }
        return out.toString().trim()
    }

    fun render(open: List<TinyWord>, tail: List<TinyWord>): String = render(open + tail)
}
