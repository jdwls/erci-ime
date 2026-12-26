package com.erci.ime.memory

import android.content.Context
import android.os.Build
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

/** 一条本地记忆。value 只在内存使用/显式上屏；磁盘上整库 AES-GCM 加密，不写日志、不上传。 */
data class MemoryRecord(
    val id: String,
    val kind: String,
    val label: String,
    val value: String,
    val updatedAt: Long = System.currentTimeMillis(),
)

/**
 * M18 本地机密记忆库：手机号/电话/身份证/账号/密码全部以一份密文保存在私有 SharedPreferences。
 * 密钥在 Android Keystore 内生成、不可导出；allowBackup=false。Keystore 不可用时 fail-closed，不降级明文。
 */
class MemoryVault(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    @Synchronized
    fun load(): List<MemoryRecord> {
        val blob = prefs.getString(KEY_BLOB, null) ?: return emptyList()
        return try {
            val json = JSONObject(decrypt(blob)).optJSONArray("items") ?: JSONArray()
            val out = ArrayList<MemoryRecord>(json.length())
            for (i in 0 until json.length()) {
                val o = json.getJSONObject(i)
                out += MemoryRecord(o.getString("id"), o.getString("kind"), o.getString("label"), o.getString("value"), o.optLong("at"))
            }
            out
        } catch (e: Exception) {
            Log.w(TAG, "vault unreadable (${e.javaClass.simpleName})")
            emptyList()
        }
    }

    @Synchronized
    fun saveAll(records: List<MemoryRecord>): Boolean = try {
        val items = JSONArray()
        for (r in records) items.put(JSONObject().put("id", r.id).put("kind", r.kind).put("label", r.label).put("value", r.value).put("at", r.updatedAt))
        prefs.edit().putString(KEY_BLOB, encrypt(JSONObject().put("items", items).toString())).commit()
    } catch (e: Exception) {
        Log.w(TAG, "vault save failed (${e.javaClass.simpleName})")
        false
    }

    /** 同类同值去重；limit 防止自动采集无限增长（超出移除最旧的非密码，再移除最旧）。 */
    @Synchronized
    fun upsert(kind: String, label: String, value: String, reuseId: String? = null): MemoryRecord? {
        if (value.isEmpty()) return null
        val list = load().toMutableList()
        val existing = list.firstOrNull { it.kind == kind && it.value == value }
        val rec = existing ?: list.firstOrNull { it.id == reuseId }
        val next = if (rec != null) rec.copy(kind = kind, label = if (label.isNotBlank()) label else rec.label, value = value, updatedAt = System.currentTimeMillis())
        else MemoryRecord(java.util.UUID.randomUUID().toString(), kind, label, value)
        list.removeAll { it.id == next.id || (it.kind == kind && it.value == value) }
        list += next
        while (list.size > MAX_RECORDS) {
            val idx = list.indexOfFirst { it.kind != "password" }.takeIf { it >= 0 } ?: 0
            list.removeAt(idx)
        }
        return if (saveAll(list)) next else null
    }

    @Synchronized fun rename(id: String, label: String): Boolean {
        val list = load().toMutableList()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return false
        list[idx] = list[idx].copy(label = label.take(40).ifBlank { list[idx].label })
        return saveAll(list)
    }

    @Synchronized fun delete(id: String): Boolean = saveAll(load().filterNot { it.id == id })

    @Synchronized fun clear(): Boolean = prefs.edit().remove(KEY_BLOB).commit()

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build()
        gen.init(spec)
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP)
    }

    private fun decrypt(blob: String): String {
        val parts = blob.split(":", limit = 2)
        if (parts.size != 2) throw IllegalArgumentException("bad blob")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
        return String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
    }

    companion object {
        private const val TAG = "ErciMemory"
        private const val PREF = "erci_memory_vault_v1"
        private const val KEY_BLOB = "vault_blob"
        private const val ALIAS = "erci.memory.vault.aes.v1"
        private const val MAX_RECORDS = 200
        fun kindName(kind: String): String = when (kind) {
            "phone" -> "手机号"; "landline" -> "固定电话"; "id" -> "身份证"; "account" -> "账号"; "password" -> "密码"; else -> "信息"
        }
    }
}
