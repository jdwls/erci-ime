package com.erci.link.account

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Android 账号通道的本地加密历史：整份 JSON 用账号派生密钥 AES-256-GCM 加密，原子替换落盘。 */
class AccountLinkHistory(private val path: java.nio.file.Path, key: ByteArray) {
    @Serializable data class Record(val direction: String, val kind: String, val name: String, val text: String, val bytes: Long, val at: Long)
    private val key = key.copyOf(32)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Synchronized fun append(record: Record) {
        val list = load().toMutableList(); list.add(record)
        save(list.takeLast(MAX_RECORDS))
    }

    /** 删除一条匹配记录并重新解密/加密落盘；历史不可读或记录不存在时返回 false，不伪造成功。 */
    @Synchronized fun delete(record: Record): Boolean {
        val list = load().toMutableList()
        if (!list.remove(record)) return false
        if (list.isEmpty()) clear() else save(list)
        return true
    }

    private fun save(records: List<Record>) {
        val trimmed = records.takeLast(MAX_RECORDS)
        val nonce = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(this.key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD("erci-account-history-v1".toByteArray(Charsets.UTF_8))
        val encrypted = cipher.doFinal(json.encodeToString(trimmed).toByteArray(Charsets.UTF_8))
        val out = nonce + encrypted
        Files.createDirectories(path.parent)
        val tmp = path.resolveSibling(path.fileName.toString() + ".tmp")
        Files.write(tmp, out)
        try { Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) }
        catch (_: Exception) { Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING) }
    }

    @Synchronized fun load(): List<Record> {
        if (!Files.isRegularFile(path)) return emptyList()
        return runCatching {
            val raw = Files.readAllBytes(path); require(raw.size in 13..MAX_FILE_BYTES)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, raw.copyOfRange(0, 12)))
            cipher.updateAAD("erci-account-history-v1".toByteArray(Charsets.UTF_8))
            json.decodeFromString<List<Record>>(cipher.doFinal(raw.copyOfRange(12, raw.size)).toString(Charsets.UTF_8))
        }.getOrElse { emptyList() }
    }

    @Synchronized fun clear() { runCatching { Files.deleteIfExists(path) }; runCatching { Files.deleteIfExists(path.resolveSibling(path.fileName.toString() + ".tmp")) } }

    private companion object { const val MAX_RECORDS = 100; const val MAX_FILE_BYTES = 8 * 1024 * 1024 }
}
