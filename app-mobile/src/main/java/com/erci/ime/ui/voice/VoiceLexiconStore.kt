package com.erci.ime.ui.voice

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.erci.engine.VoiceLexiconEntry
import com.erci.engine.VoiceLexiconCorrector
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 语音词典本地库：整份内容用 Android Keystore 不可导出 AES-256-GCM 密钥加密后存应用私有 SharedPreferences。
 * 不联网、不导出明文；损坏/密钥失效时返回空并保留标记，绝不退回明文。修改用 commit 同步确认保存成功。
 */
object VoiceLexiconStore {
    private const val PREFS = "erci_voice_lexicon"
    private const val FIELD = "payload_v1"
    private const val KEY_ALIAS = "erci.voice.lexicon.v1"
    private const val AAD = "erci-voice-lexicon-v1"
    private const val IV_BYTES = 12
    const val MAX_ENTRIES = 10_000

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build())
        return generator.generateKey()
    }

    fun load(context: Context): List<VoiceLexiconEntry> = runCatching {
        val blob = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(FIELD, null) ?: return emptyList()
        val raw = Base64.decode(blob, Base64.NO_WRAP)
        if (raw.size <= IV_BYTES) return emptyList()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw.copyOfRange(0, IV_BYTES)))
        cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
        val text = cipher.doFinal(raw.copyOfRange(IV_BYTES, raw.size)).toString(Charsets.UTF_8)
        val array = JSONArray(text)
        val result = ArrayList<VoiceLexiconEntry>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            val aliases = obj.optJSONArray("aliases") ?: JSONArray()
            val list = ArrayList<String>(aliases.length())
            for (j in 0 until aliases.length()) aliases.optString(j).takeIf { it.isNotBlank() }?.let { list += it }
            result += VoiceLexiconEntry(
                id = obj.optString("id"),
                canonical = obj.optString("canonical"),
                aliases = list,
                reading = obj.optString("reading").takeIf { it.isNotBlank() },
                category = obj.optString("category", "other"),
                weight = obj.optInt("weight", 3).coerceIn(1, 5),
                autoHomophone = obj.optBoolean("autoHomophone", false),
                enabled = obj.optBoolean("enabled", true),
                lastUsedAt = obj.optLong("lastUsedAt", 0L),
            )
        }
        result.filter { it.id.isNotBlank() && it.canonical.isNotBlank() }.take(MAX_ENTRIES)
    }.getOrDefault(emptyList())

    fun save(context: Context, entries: List<VoiceLexiconEntry>): Boolean = runCatching {
        require(entries.size <= MAX_ENTRIES) { "voice_lexicon_limit" }
        val array = JSONArray()
        for (entry in entries) {
            array.put(JSONObject().apply {
                put("id", entry.id)
                put("canonical", entry.canonical)
                put("aliases", JSONArray(entry.aliases))
                put("reading", entry.reading.orEmpty())
                put("category", entry.category)
                put("weight", entry.weight.coerceIn(1, 5))
                put("autoHomophone", entry.autoHomophone)
                put("enabled", entry.enabled)
                put("lastUsedAt", entry.lastUsedAt)
            })
        }
        val plain = array.toString().toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
        val encrypted = cipher.doFinal(plain)
        plain.fill(0)
        val blob = Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(FIELD, blob).commit()
    }.getOrDefault(false)

    fun upsert(context: Context, entry: VoiceLexiconEntry): Boolean {
        val current = load(context).toMutableList()
        val index = current.indexOfFirst { it.id == entry.id }
        if (index >= 0) current[index] = entry else if (current.size < MAX_ENTRIES) current += entry else return false
        return save(context, current)
    }

    fun delete(context: Context, id: String): Boolean = save(context, load(context).filterNot { it.id == id })

    /**
     * 小预算上下文：只发送当前最需要的词，不把整本词典灌入解码。置顶/最近使用优先，title最高优先最多3项。
     * 参数都是本机词典原文，只驻留:asr进程RAM；不写日志、不写明文文件。
     */
    fun contextFor(context: Context, latestStableText: String = ""): Triple<String, String, String> {
        val enabled = load(context).filter { it.enabled && it.canonical.isNotBlank() }.sortedWith(
            compareByDescending<VoiceLexiconEntry> { it.weight }.thenByDescending { it.lastUsedAt },
        )
        val caption = latestStableText.trim().filter { !it.isISOControl() }.takeLast(256)
        if (enabled.isEmpty()) return Triple("", "", caption)
        val title = enabled.take(3).joinToString(" ") { it.canonical }.take(64)
        val rest = enabled.filter { it.weight >= 3 }.drop(3)
        val description = buildString {
            for (entry in rest) {
                val add = entry.canonical + if (itHasText(this)) " " else ""
                if (length + add.length > 512) break
                append(add)
            }
        }
        return Triple(title, description, caption)
    }

    private fun itHasText(text: CharSequence): Boolean = text.isNotEmpty()

    /** 新识别稳定文本附在caption末尾；最终正确写法来自corrector，声学原文只作上下文提示。 */
    fun correctFinal(context: Context, raw: String): String {
        if (raw.isBlank()) return raw
        val entries = load(context)
        if (entries.isEmpty()) return raw
        return VoiceLexiconCorrector(entries).correctFinal(raw).text
    }
}
