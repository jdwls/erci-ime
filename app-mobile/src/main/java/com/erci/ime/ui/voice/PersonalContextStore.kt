package com.erci.ime.ui.voice

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class PersonalContextSignals(val pairCounts: Map<String, Int>, val pinyinCounts: Map<String, Int>)

/**
 * v0.1.69 计划内的个人自适应小统计（不是大语言模型）。
 * - 只学习用户真正上屏的中文候选：前词→当前词搭配次数、完整输入拼音→候选次数。
 * - 只存计数与最近时间，不存整句/聊天/剪贴板/密码；内容用独立Keystore AES-256-GCM密钥整库加密。
 * - 闪存硬预算4MB，记录数量与序列化密文双重限额；超限/陈旧按最近时间和低计数淘汰。
 * - RAM常驻只有小哈希表（典型几百条~几千条），保存失败只禁用新增，不回退明文。
 */
object PersonalContextStore {
    private const val TAG = "ErciPersonalCtx"
    private const val PREFS = "erci_personal_context"
    private const val FIELD = "payload_v1"
    private const val KEY_ALIAS = "erci.personal.context.v1"
    private const val AAD = "erci-personal-context-v1"
    private const val IV_BYTES = 12
    const val MAX_ENCRYPTED_BYTES = 4_000_000
    const val MAX_PAIRS = 5000
    const val MAX_PINYIN = 5000
    private const val DAY_MS = 24L * 60 * 60 * 1000

    private data class Rec(var count: Int, var last: Long)
    private data class Data(
        val pairs: HashMap<String, HashMap<String, Rec>> = HashMap(),
        val pinyin: HashMap<String, HashMap<String, Rec>> = HashMap(),
    )

    private var loaded = false
    private var data = Data()

    private var cachedKey: SecretKey? = null

    @Synchronized
    private fun key(): SecretKey {
        cachedKey?.let { return it }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val resolved = (store.getKey(KEY_ALIAS, null) as? SecretKey) ?: run {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build())
            generator.generateKey()
        }
        cachedKey = resolved
        return resolved
    }

    private fun readPrefs(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(FIELD, null)

    @Synchronized
    private fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        val blob = readPrefs(context) ?: return
        runCatching {
            val raw = Base64.decode(blob, Base64.NO_WRAP)
            require(raw.size > IV_BYTES && raw.size <= MAX_ENCRYPTED_BYTES)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw.copyOfRange(0, IV_BYTES)))
            cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
            val payload = cipher.doFinal(raw.copyOfRange(IV_BYTES, raw.size)).toString(Charsets.UTF_8)
            val json = JSONObject(payload)
            require(json.optInt("v", 0) == 1)
            val now = System.currentTimeMillis()
            loadRecords(json.optJSONArray("pairs"), data.pairs, MAX_PAIRS, now)
            loadRecords(json.optJSONArray("pinyin"), data.pinyin, MAX_PINYIN, now)
            Log.i(TAG, "personal context loaded pairs=${data.pairs.values.sumOf { it.size }} pinyin=${data.pinyin.values.sumOf { it.size }}")
        }.onFailure {
            data = Data()
            Log.w(TAG, "personal context unavailable (${it.javaClass.simpleName}); not falling back to plaintext")
        }
    }

    private fun loadRecords(array: JSONArray?, target: HashMap<String, HashMap<String, Rec>>, maxGroups: Int, now: Long) {
        if (array == null) return
        var groups = 0
        for (i in 0 until array.length()) {
            val row = array.optJSONArray(i) ?: continue
            val outer = row.optString(0); val inner = row.optString(1); val count = row.optInt(2, 0); val last = row.optLong(3, 0L)
            if (outer.isEmpty() || inner.isEmpty() || count <= 0 || last <= 0) continue
            val age = now - last
            if (age > 90L * DAY_MS) continue
            val decayed = if (age > 30L * DAY_MS) maxOf(1, count / 2) else count.coerceAtMost(9999)
            val bucket = target.getOrPut(outer) { HashMap() }
            if (bucket.isEmpty()) groups++
            if (groups > maxGroups) { target.remove(outer); groups--; continue }
            bucket[inner] = Rec(decayed, last)
        }
    }

    /** 只返回与当前前词/当前拼音有关的小图，供候选排序追加有界奖励；不返回原始整库。 */
    @Synchronized
    fun signals(context: Context, previousWord: String?, pinyin: String): PersonalContextSignals {
        ensureLoaded(context)
        val pairs = if (previousWord.isNullOrEmpty()) emptyMap() else data.pairs[previousWord]?.mapValues { it.value.count } ?: emptyMap()
        val typed = if (pinyin.length in 1..32 && pinyin.all { it in 'a'..'z' }) data.pinyin[pinyin]?.mapValues { it.value.count } ?: emptyMap() else emptyMap()
        return PersonalContextSignals(pairs, typed)
    }

    /** 一次“人工接受候选”更新对应搭配与拼音偏好；前词为空或拼音为空时只更新存在的部分。 */
    @Synchronized
    fun learn(context: Context, previousWord: String?, pinyin: String?, word: String) {
        if (!validHanWord(word)) return
        ensureLoaded(context)
        val now = System.currentTimeMillis()
        var changed = false
        if (!previousWord.isNullOrBlank() && validHanWord(previousWord)) {
            val rec = data.pairs.getOrPut(previousWord) { HashMap() }.getOrPut(word) { Rec(0, now) }
            rec.count = (rec.count + 1).coerceAtMost(9999); rec.last = now; changed = true
        }
        if (pinyin != null && pinyin.length in 1..32 && pinyin.all { it in 'a'..'z' }) {
            val rec = data.pinyin.getOrPut(pinyin) { HashMap() }.getOrPut(word) { Rec(0, now) }
            rec.count = (rec.count + 1).coerceAtMost(9999); rec.last = now; changed = true
        }
        if (changed) saveLocked(context)
    }

    private fun validHanWord(word: String): Boolean =
        word.length in 1..16 && word.all { it in '\u3400'..'\u9fff' || it in '\uf900'..'\ufaff' || it == '\u3007' }

    private fun flatten(map: HashMap<String, HashMap<String, Rec>>): MutableList<Triple<String, String, Rec>> {
        val rows = ArrayList<Triple<String, String, Rec>>()
        for ((outer, bucket) in map) for ((inner, rec) in bucket) rows += Triple(outer, inner, rec)
        return rows
    }

    private fun encodeLocked(): String {
        val pairs = JSONArray(); val typed = JSONArray()
        for ((a, b, rec) in flatten(data.pairs)) pairs.put(JSONArray().put(a).put(b).put(rec.count).put(rec.last))
        for ((a, b, rec) in flatten(data.pinyin)) typed.put(JSONArray().put(a).put(b).put(rec.count).put(rec.last))
        return JSONObject().put("v", 1).put("pairs", pairs).put("pinyin", typed).toString()
    }

    private fun pruneLocked(target: HashMap<String, HashMap<String, Rec>>, maxGroups: Int, maxEntries: Int? = null, fraction: Double = 0.15) {
        if (target.size > maxGroups) {
            val victims = target.entries.sortedWith(compareBy<MutableMap.MutableEntry<String, HashMap<String, Rec>>> { e ->
                e.value.values.maxOfOrNull { it.last } ?: 0L
            }.thenBy { e -> e.value.values.sumOf { it.count } }).take(maxOf(1, (target.size * fraction).toInt()))
            victims.forEach { target.remove(it.key) }
        }
        if (maxEntries != null && target.values.sumOf { it.size } > maxEntries) {
            val flat = flatten(target).sortedWith(compareBy<Triple<String, String, Rec>> { it.third.count }.thenBy { it.third.last })
            val remove = maxOf(1, (flat.size * fraction).toInt())
            for (i in 0 until remove) target[flat[i].first]?.remove(flat[i].second)
        }
    }

    /** 加密后Base64超过4MB或条目超上限时淘汰旧/低频；始终不落明文。 */
    private fun saveLocked(context: Context) {
        while (true) {
            pruneLocked(data.pairs, MAX_PAIRS); pruneLocked(data.pinyin, MAX_PINYIN)
            val plain = encodeLocked().toByteArray(Charsets.UTF_8)
            val encrypted = runCatching {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key())
                cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
                cipher.iv + cipher.doFinal(plain)
            }.onFailure { plain.fill(0); Log.w(TAG, "encrypt failed ${it.javaClass.simpleName}"); return }.getOrNull() ?: return
            plain.fill(0)
            val blob = Base64.encodeToString(encrypted, Base64.NO_WRAP)
            if (blob.length <= MAX_ENCRYPTED_BYTES) {
                // apply立即更新进程内缓存并异步落盘；只有小统计，不阻塞按键上屏。
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(FIELD, blob).apply()
                return
            }
            val before = data.pairs.values.sumOf { it.size } + data.pinyin.values.sumOf { it.size }
            pruneLocked(data.pairs, MAX_PAIRS, fraction = 0.20); pruneLocked(data.pinyin, MAX_PINYIN, fraction = 0.20)
            val after = data.pairs.values.sumOf { it.size } + data.pinyin.values.sumOf { it.size }
            if (after >= before) { data.pairs.clear(); data.pinyin.clear(); Log.w(TAG, "context store could not fit 4MB budget; cleared learned stats") }
        }
    }

    @Synchronized
    fun clear(context: Context) {
        data = Data(); loaded = true
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(FIELD).apply()
    }

}
