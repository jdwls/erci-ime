package com.erci.ime.ui.link

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 账号密码长期保存：AES-256-GCM 密文放应用私有 SharedPreferences，密钥由 Android Keystore 持有且不可导出。
 * 不保存明文密码；卸载、清除应用数据或更换设备密钥后密文失效，需要重新输入一次。
 */
object AccountSecretStore {
    private const val PREFS = "erci_account_link"
    private const val KEY_ALIAS = "erci.account.credentials.v1"
    private const val FIELD = "protected_credentials_v1"
    private const val LEGACY_ACCOUNT = "account"
    private const val AAD = "erci-account-credentials-v1"
    private const val IV_BYTES = 12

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

    /** 保存成功返回 true；仅当 Keystore 加解密可用且原子落盘成功后才移除旧版明文账号。 */
    fun save(context: Context, account: String, password: String): Boolean = runCatching {
        val plain = JSONObject().put("account", account).put("password", password).toString().toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
        val encrypted = cipher.doFinal(plain)
        val blob = Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(FIELD, blob).remove(LEGACY_ACCOUNT).commit()
        plain.fill(0)
        saved
    }.getOrDefault(false)

    /** 解密失败（密钥丢失/密文被篡改/旧数据格式）返回 null，不崩溃也不退回明文猜测。 */
    fun load(context: Context): Pair<String, String>? = runCatching {
        val blob = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(FIELD, null) ?: return null
        val raw = Base64.decode(blob, Base64.NO_WRAP)
        if (raw.size <= IV_BYTES) return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw.copyOfRange(0, IV_BYTES)))
        cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
        val plain = cipher.doFinal(raw.copyOfRange(IV_BYTES, raw.size)).toString(Charsets.UTF_8)
        val obj = JSONObject(plain)
        val account = obj.getString("account")
        val password = obj.getString("password")
        if (account.isBlank() || password.isEmpty()) null else account to password
    }.getOrNull()

    /** 仅用于旧版本明文账号迁移回填；成功保存后旧字段会被删除。 */
    fun legacyAccount(context: Context): String = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(LEGACY_ACCOUNT, "").orEmpty()
}
