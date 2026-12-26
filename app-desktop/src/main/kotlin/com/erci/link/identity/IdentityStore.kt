package com.erci.link.identity

import com.erci.link.AppPaths
import com.erci.link.Log
import com.erci.link.platform.NativeKeyProtector
import com.erci.link.protocol.B64
import com.erci.link.protocol.CryptoBox
import com.erci.link.protocol.Hex
import com.erci.link.protocol.Identity
import com.erci.link.protocol.platform.KeyProtector
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 本机静态身份（ADR §2.5.7）：32 字节 X25519 私钥与 32 hex deviceId 一起落盘，
 * 私钥经 [KeyProtector]（Windows 上为 DPAPI）包裹；换机/被篡改时 [load] 直接失败并重新生成。
 */
class IdentityStore(
    private val protector: KeyProtector = NativeKeyProtector(),
    private val path: Path = AppPaths.identityFile,
) {

    @Serializable
    private data class Envelope(val v: Int = 1, val deviceId: String, val priv: String, val kdf: String)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    var identity: Identity
        private set
    var deviceId: String
        private set

    init {
        val loaded = runCatching { read() }.getOrElse {
            if (Files.exists(path)) Log.warn("身份文件不可用，重新生成（err=${it.javaClass.simpleName}）")
            null
        }
        if (loaded != null) {
            deviceId = loaded.first
            identity = loaded.second
        } else {
            deviceId = Hex.of(ByteArray(16).also { java.security.SecureRandom().nextBytes(it) })
            identity = CryptoBox.newIdentity()
            persist()
        }
        Log.info("身份就绪 id=${Log.device(deviceId)} kdf=${protectionName()}")
    }

    fun protectionName(): String = (protector as? NativeKeyProtector)?.kdf ?: "file"

    private fun read(): Pair<String, Identity> {
        val envelope = json.decodeFromString<Envelope>(Files.readString(path))
        require(envelope.deviceId.matches(DEVICE_ID_RE)) { "deviceId 非法" }
        val raw = protector.unwrap(B64.decode(envelope.priv))
        require(raw.size == 32) { "私钥长度非法" }
        return envelope.deviceId to CryptoBox.keyPairFromPrivate(raw)
    }

    private fun persist() {
        val wrapped = protector.wrap(identity.priv)
        val text = json.encodeToString(
            Envelope(deviceId = deviceId, priv = B64.encode(wrapped), kdf = protectionName()),
        )
        val tmp = path.resolveSibling(path.fileName.toString() + ".tmp")
        Files.createDirectories(path.parent)
        Files.writeString(tmp, text)
        Files.move(tmp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    private companion object {
        val DEVICE_ID_RE = Regex("^[0-9a-f]{32}$")
    }
}
