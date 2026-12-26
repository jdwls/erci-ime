package com.erci.link.protocol

import com.erci.link.protocol.platform.FileSink
import kotlinx.serialization.json.*

/** 内存版 FileSink：整文件按 fileId 保存在内存，供 ChunkAssembler 测试。 */
class InMemoryFileSink : FileSink {

    private val parts = HashMap<String, ByteArray>()
    private val full = HashMap<String, ByteArray>()
    val committed = HashMap<String, String>()
    val aborted = mutableListOf<String>()

    /** 预置已有 `.part` 内容（断点续传场景）。 */
    fun preload(fileId: String, bytes: ByteArray) {
        parts[fileId] = bytes.copyOf()
    }

    override suspend fun begin(entry: FileEntry): FileSink.Handle {
        val size = entry.size.toInt()
        val existing = parts[entry.fileId]
        val arr = ByteArray(size)
        if (existing != null) System.arraycopy(existing, 0, arr, 0, minOf(existing.size, size))
        parts[entry.fileId] = arr
        return FileSink.Handle(entry.fileId, entry)
    }

    override suspend fun append(h: FileSink.Handle, offset: Long, bytes: ByteArray) {
        val cur = parts.getOrPut(h.fileId) { ByteArray(h.entry.size.toInt()) }
        require(offset + bytes.size <= cur.size) { "越界写入 $offset+${bytes.size}/${cur.size}" }
        System.arraycopy(bytes, 0, cur, offset.toInt(), bytes.size)
    }

    override suspend fun commit(h: FileSink.Handle): String {
        val data = parts.remove(h.fileId) ?: ByteArray(0)
        full[h.fileId] = data
        val path = "/mem/${h.fileId}"
        committed[h.fileId] = path
        return path
    }

    override suspend fun abort(h: FileSink.Handle) {
        aborted += h.fileId
        parts.remove(h.fileId)
    }

    override suspend fun digest(h: FileSink.Handle): String? = parts[h.fileId]?.let { CryptoBox.sha256Hex(it) }

    fun fullBytes(fileId: String): ByteArray? = full[fileId]
}

/** 测试夹具：固定私钥、帧构造、JSON 构造。 */
object Fixtures {

    val DESKTOP_STATIC: Identity = Identity.fromPrivate(ByteArray(32) { (it + 1).toByte() })
    val DESKTOP_EPH: Identity = Identity.fromPrivate(ByteArray(32) { (it + 33).toByte() })
    val PHONE_STATIC: Identity = Identity.fromPrivate(ByteArray(32) { (it + 65).toByte() })
    val PHONE_EPH: Identity = Identity.fromPrivate(ByteArray(32) { (it + 97).toByte() })

    const val DESKTOP_ID = "0123456789abcdef0123456789abcdef"
    const val PHONE_ID = "fedcba9876543210fedcba9876543210"

    fun b64(b: ByteArray): String = B64.encode(b)

    fun b64Url(b: ByteArray): String = B64.encode(b)

    fun hex(s: String): ByteArray = Hex.parse(s)

    fun codec(key: ByteArray? = null): ProtocolCodec = ProtocolCodec(keyResolver = { key })

    /** 普通明文帧（不进入加密路径）。 */
    fun plainFrame(
        type: String,
        payload: JsonObject?,
        ts: Long = SystemClock.nowMs(),
        id: String = Ulid.newId(),
        sid: String? = null,
        seq: Long? = null,
    ): Frame = Frame(v = 1, type = type, id = id, ts = ts, sid = sid, seq = seq, payload = payload)

    /** 用 kSession 密封的密文帧。 */
    fun sealedFrame(
        codec: ProtocolCodec,
        key: ByteArray,
        payload: JsonObject,
        type: String = MsgType.CLIPBOARD_PUSH,
        ts: Long = SystemClock.nowMs(),
        id: String = Ulid.newId(),
        sid: String = "0123456789abcdef0123456789abcdef",
        seq: Long = 1,
    ): Frame = codec.seal(plainFrame(type, payload, ts, id, sid, seq), payload, key)

    fun helloJson(name: String = "测试设备"): JsonObject = JsonObject(
        mapOf(
            "deviceId" to JsonPrimitive(DESKTOP_ID),
            "name" to JsonPrimitive(name),
            "platform" to JsonPrimitive("windows"),
            "appVersion" to JsonPrimitive("1.0.0"),
            "protocol" to JsonPrimitive(1),
            "fingerprint" to JsonPrimitive(CryptoBox.fingerprint(DESKTOP_STATIC.pub)),
            "staticPub" to JsonPrimitive(b64Url(DESKTOP_STATIC.pub)),
            "ephPub" to JsonPrimitive(b64Url(DESKTOP_EPH.pub)),
            "role" to JsonPrimitive("initiator"),
            "caps" to JsonArray(listOf(JsonPrimitive("clip.text"), JsonPrimitive("file"))),
        ),
    )
}
