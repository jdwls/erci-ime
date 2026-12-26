package com.erci.link.store

import com.erci.link.AppPaths
import com.erci.link.Log
import com.erci.link.platform.NativeKeyProtector
import com.erci.link.protocol.B64
import com.erci.link.protocol.CryptoBox
import com.erci.link.protocol.Protocol
import com.erci.link.protocol.Sealed
import com.erci.link.protocol.platform.KeyProtector
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 历史条目（剪贴板 200 条 / 传输元数据 100 条，本地加密存储，ADR §2.6.7）。 */
@Serializable
data class HistoryEntry(
    val kind: String,
    val at: Long,
    val origin: String? = null,
    val hash: String? = null,
    val size: Long = 0,
    val text: String? = null,
    val fileName: String? = null,
    val direction: String? = null,
    val status: String? = null,
    val peerId: String? = null,
) {
    companion object {
        const val CLIP = "clip"
        const val TRANSFER = "transfer"
    }
}

/**
 * 加密 JSONL 历史（AES-256-GCM，密钥经 [KeyProtector] 保护）。
 *
 * 每行一个 `{"n":nonce,"c":ciphertext}`，AAD 固定 `history|v1`；读写都只在本地，从不上线。
 */
class HistoryStore(
    private val path: Path = AppPaths.historyFile,
    keyPath: Path = AppPaths.historyKeyFile,
    private val protector: KeyProtector = NativeKeyProtector(),
) {

    @Serializable
    private data class Line(val n: String, val c: String)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Mutex()
    private val entries = ArrayList<HistoryEntry>()
    private val key: ByteArray

    init {
        key = loadOrCreateKey(keyPath)
        runCatching { load() }.onFailure {
            Log.warn("历史文件不可读，按空历史启动（err=${it.javaClass.simpleName}）")
            entries.clear()
        }
    }

    suspend fun append(entry: HistoryEntry) = lock.withLock {
        entries += entry
        trim()
        rewrite()
    }

    suspend fun clipboard(limit: Int = 50): List<HistoryEntry> = lock.withLock {
        entries.filter { it.kind == HistoryEntry.CLIP }.takeLast(limit).reversed()
    }

    suspend fun transfers(limit: Int = 50): List<HistoryEntry> = lock.withLock {
        entries.filter { it.kind == HistoryEntry.TRANSFER }.takeLast(limit).reversed()
    }

    suspend fun clear() = lock.withLock {
        entries.clear()
        Files.deleteIfExists(path)
    }

    private fun trim() {
        while (entries.count { it.kind == HistoryEntry.CLIP } > Protocol.CLIP_HISTORY_CAPACITY) {
            val index = entries.indexOfFirst { it.kind == HistoryEntry.CLIP }
            if (index < 0) break
            entries.removeAt(index)
        }
        var transferCount = entries.count { it.kind == HistoryEntry.TRANSFER }
        while (transferCount > TRANSFER_CAPACITY) {
            val index = entries.indexOfFirst { it.kind == HistoryEntry.TRANSFER }
            if (index < 0) break
            entries.removeAt(index)
            transferCount -= 1
        }
    }

    private fun load() {
        if (!Files.exists(path)) return
        Files.newBufferedReader(path, Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                if (line.isBlank()) return@forEach
                runCatching {
                    val sealed = json.decodeFromString<Line>(line)
                    val plain = CryptoBox(key).open(Sealed.fromB64(sealed.n, sealed.c), AAD)
                    entries += json.decodeFromString<HistoryEntry>(plain.decodeToString())
                }.onFailure { Log.warn("历史行跳过（err=${it.javaClass.simpleName}）") }
            }
        }
    }

    private fun rewrite() {
        Files.createDirectories(path.parent)
        val tmp = path.resolveSibling(path.fileName.toString() + ".tmp")
        Files.newBufferedWriter(tmp, Charsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)
            .use { writer ->
                val box = CryptoBox(key)
                entries.forEach { entry ->
                    val plain = json.encodeToString(entry).toByteArray(Charsets.UTF_8)
                    val sealed = box.seal(plain, AAD)
                    writer.write(json.encodeToString(Line(sealed.nonceB64, sealed.ciphertextB64)))
                    writer.newLine()
                }
            }
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun loadOrCreateKey(keyPath: Path): ByteArray {
        runCatching {
            if (Files.exists(keyPath)) {
                val raw = protector.unwrap(Files.readAllBytes(keyPath))
                if (raw.size == 32) return raw
            }
        }.onFailure { Log.warn("历史密钥不可读，重新生成（err=${it.javaClass.simpleName}）") }
        val fresh = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        Files.createDirectories(keyPath.parent)
        Files.write(keyPath, protector.wrap(fresh))
        return fresh
    }

    private companion object {
        const val TRANSFER_CAPACITY = 100
        val AAD = "history|v1".toByteArray(Charsets.UTF_8)
    }
}
