package com.erci.link.platform

import com.erci.link.Log
import com.erci.link.protocol.ClipKind
import com.erci.link.protocol.ClipPayload
import com.erci.link.protocol.CryptoBox
import com.erci.link.protocol.FileEntry
import com.erci.link.protocol.Hex
import com.erci.link.protocol.Protocol
import com.erci.link.protocol.platform.ClipboardBridge
import java.awt.Toolkit
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** 回环守卫环（ADR §2.6.3 第 2 条）：128 条 / 5s，只按 `hash` 命中判定。 */
class ClipGuard(
    private val capacity: Int = Protocol.CLIP_GUARD_CAPACITY,
    private val ttlMs: Long = Protocol.CLIP_GUARD_TTL_MS,
) {
    private class Entry(val origin: String, val at: Long)

    private val map = LinkedHashMap<String, Entry>()

    @Synchronized
    fun mark(origin: String, hash: String, ttl: Long = ttlMs) {
        val now = System.currentTimeMillis()
        map.remove(hash)
        map[hash] = Entry(origin, now + ttl)
        while (map.size > capacity) {
            val first = map.entries.iterator().next()
            map.remove(first.key)
        }
    }

    @Synchronized
    fun hit(hash: String): Boolean {
        val now = System.currentTimeMillis()
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value.at <= now) {
                it.remove()
                continue
            }
            if (e.key == hash) return true
        }
        return false
    }

    @Synchronized
    fun size(): Int = map.size
}

/**
 * 桌面剪贴板桥（ADR §2.6.1）：AWT 轮询 200ms，文本与文件列表两种类型；图片按 `E3003` 声明不支持。
 *
 * 写入系统剪贴板时顺手记一个「自写指纹」，保证轮询哪怕早于 `ClipboardSync.markGuard` 也不会把
 * 自己刚写进去的内容当成用户复制而推出去。
 */
class DesktopClipboardBridge(
    private val scope: CoroutineScope,
    private val pollMs: Long = 200,
) : ClipboardBridge {

    private val clipboard: Clipboard? = runCatching { Toolkit.getDefaultToolkit().systemClipboard }
        .onFailure { Log.warn("剪贴板不可用（err=${it.javaClass.simpleName}）") }
        .getOrNull()

    private val guard = ClipGuard()
    private val selfWrites = ClipGuard(capacity = 16, ttlMs = Protocol.CLIP_GUARD_TTL_MS)
    private val _changes = MutableSharedFlow<ClipPayload>(extraBufferCapacity = 16)
    private val fileHashes = LinkedHashMap<String, Pair<Long, String>>()

    private var lastHash: String? = null
    private var job: Job? = null

    override val changes: Flow<ClipPayload> = _changes.asSharedFlow()

    fun start() {
        if (job != null || clipboard == null) return
        job = scope.launch(Dispatchers.IO) {
            while (isActive && clipboard != null) {
                runCatching { pollOnce() }.onFailure {
                    Log.warn("剪贴板轮询失败（err=${it.javaClass.simpleName}）")
                }
                delay(pollMs)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    override fun read(): ClipPayload? {
        val cb = clipboard ?: return null
        val text = runCatching { cb.getData(DataFlavor.stringFlavor) as? String }.getOrNull()
        if (text != null) return ClipPayload(ClipKind.TEXT, text = text)
        val files = runCatching {
            (cb.getData(DataFlavor.javaFileListFlavor) as? List<*>)?.mapNotNull { it as? File }
        }.getOrNull() ?: return null
        if (files.isEmpty()) return null
        return ClipPayload(ClipKind.FILE_REF, entries = files.mapNotNull { toEntry(it) })
    }

    override fun write(payload: ClipPayload) {
        val cb = clipboard ?: throw IllegalStateException("剪贴板不可用")
        when (payload.kind) {
            ClipKind.TEXT -> {
                val text = payload.text ?: return
                val hash = CryptoBox.sha256Hex(text.toByteArray(StandardCharsets.UTF_8))
                selfWrites.mark("self", hash)
                lastHash = hash
                runCatching { cb.setContents(StringSelection(text), null) }
                    .onFailure { Log.warn("写剪贴板失败（err=${it.javaClass.simpleName}）") }
            }
            else -> throw IllegalArgumentException("不支持的剪贴板类型 ${payload.kind.wire}")
        }
    }

    override fun markGuard(origin: String, hash: String, ttlMs: Long) {
        guard.mark(origin, hash, ttlMs)
    }

    override fun isGuardHit(origin: String, hash: String): Boolean = guard.hit(hash)

    override fun supportedKinds(): Set<ClipKind> = setOf(ClipKind.TEXT, ClipKind.FILE_REF)

    private suspend fun pollOnce() {
        val cb = clipboard ?: return
        val text = runCatching { cb.getData(DataFlavor.stringFlavor) as? String }.getOrNull()
        if (text != null) {
            val hash = CryptoBox.sha256Hex(text.toByteArray(StandardCharsets.UTF_8))
            if (hash == lastHash) return
            lastHash = hash
            if (guard.hit(hash) || selfWrites.hit(hash)) return
            _changes.emit(ClipPayload(ClipKind.TEXT, text = text))
            return
        }
        val files = runCatching {
            (cb.getData(DataFlavor.javaFileListFlavor) as? List<*>)?.mapNotNull { it as? File }
        }.getOrNull() ?: return
        if (files.isEmpty()) return
        val signature = files.joinToString("|") { it.absolutePath + ":" + it.length() + ":" + it.lastModified() }
        val sigHash = CryptoBox.sha256Hex(signature.toByteArray(StandardCharsets.UTF_8))
        if (sigHash == lastHash) return
        lastHash = sigHash
        val entries = files.mapNotNull { toEntry(it) }
        if (entries.isEmpty()) return
        _changes.emit(ClipPayload(ClipKind.FILE_REF, entries = entries))
    }

    private fun toEntry(file: File): FileEntry? {
        if (!file.isFile) return null
        val size = file.length()
        if (size <= 0 || size > Protocol.MAX_FILE_SIZE) return null
        val key = file.absolutePath
        val cached = fileHashes[key]
        val sha = if (cached != null && cached.first == file.lastModified()) {
            cached.second
        } else {
            val digest = runCatching { sha256File(file) }.getOrElse {
                Log.warn("文件摘要失败（err=${it.javaClass.simpleName}）")
                return null
            }
            if (fileHashes.size > 32) fileHashes.clear()
            fileHashes[key] = file.lastModified() to digest
            digest
        }
        return FileEntry(
            fileId = CryptoBox.sha256Hex((key + "|" + size + "|" + sha).toByteArray(StandardCharsets.UTF_8)).take(26),
            name = file.name,
            size = size,
            sha256 = sha,
        )
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return Hex.of(digest.digest())
    }
}
