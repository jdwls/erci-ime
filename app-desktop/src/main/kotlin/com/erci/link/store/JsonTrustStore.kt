package com.erci.link.store

import com.erci.link.AppPaths
import com.erci.link.Log
import com.erci.link.platform.NativeKeyProtector
import com.erci.link.protocol.B64
import com.erci.link.protocol.Platform
import com.erci.link.protocol.PeerStatus
import com.erci.link.protocol.Protocol
import com.erci.link.protocol.TrustStore
import com.erci.link.protocol.TrustedPeer
import com.erci.link.protocol.platform.KeyProtector
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 信任库（ADR §2.5.7）：最多 8 台，超出淘汰最久未见者；整份 JSON 先经 [KeyProtector] 包裹再落盘。
 *
 * 文件仍是 `trust.json`，内容形如 `{"v":1,"kdf":"dpapi","data":"<base64(密文或明文 JSON)>"}`。
 */
class JsonTrustStore(
    private val path: Path = AppPaths.trustFile,
    private val protector: KeyProtector = NativeKeyProtector(),
) : TrustStore {

    @Serializable
    private data class Envelope(val v: Int = 1, val kdf: String = "file", val data: String)

    @Serializable
    private data class Bag(val peers: List<TrustedPeer> = emptyList())

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }
    private val lock = Mutex()
    private val peers = ConcurrentHashMap<String, TrustedPeer>()

    init {
        runCatching { reload() }.onFailure {
            Log.warn("trust.json 读取失败，按空库启动（err=${it.javaClass.simpleName}）")
        }
    }

    override suspend fun all(): List<TrustedPeer> = peers.values.sortedByDescending { it.lastSeenAt }

    override suspend fun find(deviceId: String): TrustedPeer? = peers[deviceId]

    override suspend fun put(peer: TrustedPeer): TrustedPeer = lock.withLock {
        peers[peer.deviceId] = peer
        evictIfNeeded(keep = peer.deviceId)
        persist()
        peer
    }

    override suspend fun remove(deviceId: String) = lock.withLock {
        val removed = peers.remove(deviceId)
        if (removed != null) persist()
    }

    override suspend fun markSeen(deviceId: String, at: Long) = lock.withLock {
        val peer = peers[deviceId] ?: return@withLock
        peers[deviceId] = peer.copy(lastSeenAt = at)
        persist()
    }

    private fun evictIfNeeded(keep: String) {
        while (peers.size > Protocol.MAX_TRUSTED_PEERS) {
            val victim = peers.values
                .filter { it.deviceId != keep }
                .minByOrNull { it.lastSeenAt } ?: return
            peers.remove(victim.deviceId)
            Log.info("信任库超限，淘汰 id=${Log.device(victim.deviceId)}")
        }
    }

    private fun reload() {
        if (!Files.exists(path)) return
        val envelope = json.decodeFromString<Envelope>(Files.readString(path))
        val raw = runCatching { protector.unwrap(B64.decode(envelope.data)) }
            .getOrElse {
                // 之前可能是明文写入（KDF 退化），按明文再试
                B64.decode(envelope.data)
            }
        val bag = json.decodeFromString<Bag>(raw.decodeToString())
        peers.clear()
        bag.peers.forEach { peers[it.deviceId] = it }
        Log.info("信任库载入 ${peers.size} 台")
    }

    private suspend fun persist() {
        val bag = Bag(peers.values.sortedByDescending { it.lastSeenAt })
        val plain = json.encodeToString(bag).toByteArray(Charsets.UTF_8)
        val wrapped = protector.wrap(plain)
        val kdf = (protector as? NativeKeyProtector)?.kdf ?: "file"
        val text = json.encodeToString(Envelope(kdf = kdf, data = B64.encode(wrapped)))
        Files.createDirectories(path.parent)
        val tmp = path.resolveSibling(path.fileName.toString() + ".tmp")
        Files.writeString(tmp, text)
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /** 供 UI/自检：当前库中可信任设备数（不落日志细节）。 */
    fun size(): Int = peers.size

    companion object {
        fun platformOf(name: String): Platform = when {
            name.contains("win", true) -> Platform.WINDOWS
            name.contains("mac", true) -> Platform.MACOS
            name.contains("android", true) -> Platform.ANDROID
            else -> Platform.LINUX
        }

        fun statusOf(peer: TrustedPeer): PeerStatus = peer.status
    }
}
