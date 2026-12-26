package com.erci.link.protocol

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.random.Random

/**
 * 信封编解码（ADR-02 §2.9.3 / §2.9.4）。
 *
 * 负责：帧的字节预算、结构合法性、7 类明文白名单、密文/明文互斥、AAD 规范串、
 * payload 与 JSON 对象的互转；以及可选的 [ReplayGuard] 准入（序号/时间/幂等）。
 *
 * 不做：加解密（[seal]/[open] 是显式调用）、IO、平台策略。
 *
 * @param json 严格模式 JSON（未知字段报错、默认值显式写出）。
 * @param clock 时间源（测试可注入）。
 * @param keyResolver 按消息类型给出当前可用 AEAD 密钥；返回 null 表示该类型无密钥（触发 E1006）。
 * @param acceptedVersions 本端可接受的协议版本集合（收到其他版本 → E1001）。
 */
class ProtocolCodec(
    private val json: Json = DEFAULT_JSON,
    private val clock: ProtocolClock = SystemClock,
    private val keyResolver: (String) -> ByteArray? = { null },
    private val acceptedVersions: Set<Int> = Protocol.ACCEPTED_VERSIONS,
) {

    /** 收发时钟偏移（毫秒）；`hello/hello.ack` 交换后由会话层设置。 */
    var clockOffsetMs: Long = 0

    // ---------------- 帧 ----------------

    /** 序列化帧；结构/预算/长度任一不合法都抛 [ProtocolException]。 */
    fun encodeFrame(f: Frame): String {
        // 校验顺序按 ADR 错误码语义：版本(1001) → 类型(1002) → 体积(1003) → 结构(1004/1007) → 预算(3001)
        if (f.v !in acceptedVersions) throw ProtocolException(ErrorCodes.E_VERSION_UNSUPPORTED)
        if (f.type !in MsgType.ALL) throw ProtocolException(ErrorCodes.E_UNKNOWN_TYPE)
        val text = json.encodeToString(Frame.serializer(), f)
        if (utf8Size(text) > Protocol.MAX_WS_FRAME) throw ProtocolException(ErrorCodes.E_FRAME_TOO_LARGE)
        validateStructure(f)
        checkNonceSyntax(f)
        val payload = f.payload
        if (payload != null) checkPayloadBudget(f.type, payload)
        return text
    }

    /**
     * 解析帧并逐条校验不变量 1/2/3/5/6/8（不变量 4/7 交给 [guard]）。
     *
     * @param guard 传入即启用序号单调、nonce 去重、id 幂等；重复 id 抛 [DuplicateFrameException]。
     */
    fun decodeFrame(text: CharSequence, guard: ReplayGuard? = null): Frame {
        val raw = text.toString()
        if (utf8Size(raw) > Protocol.MAX_WS_FRAME) throw ProtocolException(ErrorCodes.E_FRAME_TOO_LARGE)
        val obj = try {
            json.parseToJsonElement(raw).jsonObject
        } catch (_: Exception) {
            throw ProtocolException(ErrorCodes.E_CODEC, "帧不是合法 JSON 对象")
        }
        val frame = try {
            json.decodeFromJsonElement(Frame.serializer(), obj)
        } catch (_: Exception) {
            throw ProtocolException(ErrorCodes.E_CODEC, "信封字段缺失或类型不符")
        }
        if (frame.v !in acceptedVersions) throw ProtocolException(ErrorCodes.E_VERSION_UNSUPPORTED)
        if (frame.type !in MsgType.ALL) throw ProtocolException(ErrorCodes.E_UNKNOWN_TYPE)
        validateStructure(frame)
        checkNonceSyntax(frame)
        if (frame.sid != null && !HEX32.matches(frame.sid)) {
            throw ProtocolException(ErrorCodes.E_CODEC, "sid 必须为 32 位小写 hex")
        }
        // 不变量 6：非引导帧必须在时间窗内（ping/pong 也在窗内；引导帧豁免）
        if (frame.type !in Protocol.BOOTSTRAP_TYPES) checkTimestamp(frame.ts)
        // 不变量 8：密文帧必须有可用密钥
        if (frame.ct != null && keyResolver(frame.type) == null) {
            throw ProtocolException(ErrorCodes.E_NOT_SECURED)
        }
        if (guard != null) guard.admit(frame)
        return frame
    }

    /** AAD 规范串：`v|type|id|ts|sid|seq`，缺省字段为空串（逐字节一致）。 */
    fun aadOf(f: Frame): ByteArray =
        (f.v.toString() + "|" + f.type + "|" + f.id + "|" + f.ts + "|" + (f.sid ?: "") + "|" + (f.seq?.toString() ?: ""))
            .toByteArray(Charsets.UTF_8)

    /** 加密帧：用给定密钥封装 payloadJSON，返回仅含 `nonce`/`ct` 的帧。 */
    fun seal(frame: Frame, payloadJson: JsonObject, key: ByteArray): Frame {
        // 明文 JSON 只有这里可见：预算（E3001）必须在加密前拦下
        checkPayloadBudget(frame.type, payloadJson)
        val bare = frame.copy(payload = null, nonce = null, ct = null)
        val aad = aadOf(bare)
        val plain = json.encodeToString(JsonObject.serializer(), payloadJson).toByteArray(Charsets.UTF_8)
        val sealed = CryptoBox(key).seal(plain, aad)
        return bare.copy(nonce = sealed.nonceB64, ct = sealed.ciphertextB64)
    }

    /** 解密帧并把明文解析为 payload JSON 对象；AAD 不匹配/篡改 → E2004。 */
    fun open(frame: Frame, key: ByteArray): JsonObject {
        val nonce = frame.nonce ?: throw ProtocolException(ErrorCodes.E_CODEC, "密文帧缺 nonce")
        val ct = frame.ct ?: throw ProtocolException(ErrorCodes.E_CODEC, "明文帧不能解密")
        val sealed = Sealed.fromB64(nonce, ct)
        val plain = CryptoBox(key).open(sealed, aadOf(frame))
        return try {
            json.parseToJsonElement(String(plain, Charsets.UTF_8)).jsonObject
        } catch (_: Exception) {
            throw ProtocolException(ErrorCodes.E_CODEC, "payload 不是 JSON 对象")
        }
    }

    // ---------------- payload ----------------

    /** 把强类型 payload 序列化为信封内层 JSON 对象。 */
    fun encodeEnvelope(type: String, payload: Any): JsonObject {
        val serializer = serializerFor(type)
        if (payload is ClipboardPush) validateClipboardPush(payload)
        @Suppress("UNCHECKED_CAST")
        val jsonElement = json.encodeToJsonElement(serializer as KSerializer<Any>, payload)
        return (jsonElement as? JsonObject)
            ?: throw ProtocolException(ErrorCodes.E_CODEC, "$type 的 payload 必须是 JSON 对象")
    }

    /** 把信封内层 JSON 反序列化为强类型 payload。 */
    fun <T : Any> decodePayload(type: String, obj: JsonObject, kClass: kotlin.reflect.KClass<T>): T {
        val serializer = serializersByType[type]
            ?: throw ProtocolException(ErrorCodes.E_UNKNOWN_TYPE)
        @Suppress("UNCHECKED_CAST")
        return try {
            json.decodeFromJsonElement(serializer, obj) as T
        } catch (e: Exception) {
            throw ProtocolException(ErrorCodes.E_CODEC, "$type 载荷解析失败: ${e.message}")
        }.also { if (it is ClipboardPush) validateClipboardPush(it) }
    }

    /** payload 实例对应的消息类型名（[ErrorBody] → `error`）。 */
    fun typeOf(payload: Any): String =
        typesByClass[payload::class] ?: throw ProtocolException(ErrorCodes.E_UNKNOWN_TYPE, "未知 payload 类型 ${payload::class.simpleName}")

    fun serializerFor(type: String): KSerializer<*> =
        serializersByType[type] ?: throw ProtocolException(ErrorCodes.E_UNKNOWN_TYPE, "未知消息类型 $type")

    // ---------------- 内部校验 ----------------

    /** 不变量 1/2/3：payload 与 ct 互斥、明文白名单一致性、密文必备字段。 */
    private fun validateStructure(f: Frame) {
        if (f.payload == null && f.ct == null) throw ProtocolException(ErrorCodes.E_CODEC, "payload 与 ct 必须恰有一个")
        if (f.payload != null && f.ct != null) throw ProtocolException(ErrorCodes.E_CODEC, "payload 与 ct 不能同时出现")
        val isPlaintextType = f.type in Protocol.PLAINTEXT_TYPES
        if (isPlaintextType && f.ct != null) throw ProtocolException(ErrorCodes.E_PLAINTEXT_FORBIDDEN)
        if (!isPlaintextType && f.payload != null) throw ProtocolException(ErrorCodes.E_PLAINTEXT_FORBIDDEN)
        if (f.ct != null) {
            if (f.nonce == null || f.sid == null) throw ProtocolException(ErrorCodes.E_CODEC, "密文帧缺 nonce/sid")
            if (f.seq == null && f.type !in Protocol.SEQ_EXEMPT_TYPES) {
                throw ProtocolException(ErrorCodes.E_CODEC, "密文帧缺 seq（仅 ${Protocol.SEQ_EXEMPT_TYPES} 豁免）")
            }
        }
        if (f.payload != null && (f.nonce != null || f.seq != null)) {
            throw ProtocolException(ErrorCodes.E_CODEC, "明文帧不得携带 nonce/seq")
        }
    }

    private fun checkNonceSyntax(f: Frame) {
        val nonce = f.nonce ?: return
        val bytes = try {
            B64.decode(nonce)
        } catch (_: IllegalArgumentException) {
            throw ProtocolException(ErrorCodes.E_CODEC, "nonce 不是合法 base64url")
        }
        if (bytes.size != CryptoBox.NONCE_LEN) throw ProtocolException(ErrorCodes.E_CODEC, "nonce 必须为 12 字节")
    }

    private fun checkTimestamp(ts: Long) {
        // 不变量 6：|ts - (now + offset)| ≤ 30000
        val now = clock.nowMs() + clockOffsetMs
        if (kotlin.math.abs(ts - now) > Protocol.TS_WINDOW_MS) {
            throw ProtocolException(ErrorCodes.E_REPLAY_OR_SKEW)
        }
    }

    private fun checkPayloadBudget(type: String, payload: JsonObject) {
        val bytes = utf8Size(json.encodeToString(JsonObject.serializer(), payload))
        if (bytes > Protocol.CLIP_JSON_MAX) {
            throw ProtocolException(ErrorCodes.E_CLIP_TOO_LARGE, "payload JSON 超过 ${Protocol.CLIP_JSON_MAX} 字节")
        }
        // 内联文本内容按原始 UTF-8 字节计（不按 JSON 转义后的长度）
        val text = (payload["text"] as? JsonPrimitive)?.contentOrNull
        if (text != null && utf8Size(text) > Protocol.CLIP_INLINE_MAX) {
            throw ProtocolException(ErrorCodes.E_CLIP_TOO_LARGE, "内联文本超过 ${Protocol.CLIP_INLINE_MAX} 字节")
        }
    }

    private fun validateClipboardPush(p: ClipboardPush) {
        if (p.text == null && p.transferId == null) {
            throw ProtocolException(ErrorCodes.E_CODEC, "clipboard.push 必须带 text 或 transferId")
        }
    }

    private fun utf8Size(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    companion object {
        /** 严格 JSON：未知字段报错、默认值显式输出、单行无空格。 */
        val DEFAULT_JSON: Json = Json {
            ignoreUnknownKeys = false
            encodeDefaults = true
            prettyPrint = false
        }

        // 以下常量引用 [Protocol]（唯一真源），保留 ADR §2.9.2 的访问路径
        val PLAINTEXT_TYPES: Set<String> get() = Protocol.PLAINTEXT_TYPES
        val SEQ_EXEMPT_TYPES: Set<String> get() = Protocol.SEQ_EXEMPT_TYPES
        val BOOTSTRAP_TYPES: Set<String> get() = Protocol.BOOTSTRAP_TYPES
        val PARSABLE_VERSIONS: Set<Int> get() = Protocol.PARSABLE_VERSIONS
        val ACCEPTED_VERSIONS: Set<Int> get() = Protocol.ACCEPTED_VERSIONS
        const val MAX_WS_FRAME: Int = Protocol.MAX_WS_FRAME
        const val CLIP_INLINE_MAX: Int = Protocol.CLIP_INLINE_MAX
        const val CLIP_JSON_MAX: Int = Protocol.CLIP_JSON_MAX
        val TCP_PORT_RANGE: IntRange get() = Protocol.TCP_PORT_RANGE
        const val UDP_BROADCAST_PORT: Int = Protocol.UDP_BROADCAST_PORT
        const val PROTOCOL_VERSION: Int = Protocol.VERSION

        private val HEX32 = Regex("^[0-9a-f]{32}$")

        private val serializersByType: Map<String, KSerializer<*>> = mapOf(
            MsgType.HELLO to Hello.serializer(),
            MsgType.HELLO_ACK to HelloAck.serializer(),
            MsgType.PAIR_REQUEST to PairRequest.serializer(),
            MsgType.PAIR_CONFIRM to PairConfirmPayload.serializer(),
            MsgType.PAIR_REJECT to PairReject.serializer(),
            MsgType.DEVICE_REVOKE to DeviceRevoke.serializer(),
            MsgType.CLIPBOARD_PUSH to ClipboardPush.serializer(),
            MsgType.CLIPBOARD_ACK to ClipboardAck.serializer(),
            MsgType.CLIPBOARD_PULL to ClipboardPull.serializer(),
            MsgType.FILE_OFFER to FileOffer.serializer(),
            MsgType.FILE_ACCEPT to FileAccept.serializer(),
            MsgType.FILE_CHUNK to FileChunkAck.serializer(),
            MsgType.FILE_CHUNK_ACK to FileChunkAck.serializer(),
            MsgType.FILE_PROGRESS to FileProgress.serializer(),
            MsgType.FILE_FINISH to FileFinish.serializer(),
            MsgType.FILE_CANCEL to FileCancel.serializer(),
            MsgType.PING to Ping.serializer(),
            MsgType.PONG to Pong.serializer(),
            MsgType.ERROR to ErrorBody.serializer(),
            MsgType.SESSION_READY to SessionReady.serializer(),
        )

        private val typesByClass: Map<kotlin.reflect.KClass<*>, String> = mapOf(
            Hello::class to MsgType.HELLO,
            HelloAck::class to MsgType.HELLO_ACK,
            PairRequest::class to MsgType.PAIR_REQUEST,
            PairConfirmPayload::class to MsgType.PAIR_CONFIRM,
            PairReject::class to MsgType.PAIR_REJECT,
            DeviceRevoke::class to MsgType.DEVICE_REVOKE,
            ClipboardPush::class to MsgType.CLIPBOARD_PUSH,
            ClipboardAck::class to MsgType.CLIPBOARD_ACK,
            ClipboardPull::class to MsgType.CLIPBOARD_PULL,
            FileOffer::class to MsgType.FILE_OFFER,
            FileAccept::class to MsgType.FILE_ACCEPT,
            FileChunkAck::class to MsgType.FILE_CHUNK_ACK,
            FileProgress::class to MsgType.FILE_PROGRESS,
            FileFinish::class to MsgType.FILE_FINISH,
            FileCancel::class to MsgType.FILE_CANCEL,
            Ping::class to MsgType.PING,
            Pong::class to MsgType.PONG,
            ErrorBody::class to MsgType.ERROR,
            SessionReady::class to MsgType.SESSION_READY,
        )
    }
}

/** 幂等命中：同一会话 300s 内重复 id 抛此异常并携带缓存应答。 */
class DuplicateFrameException(val id: String, val cachedReply: JsonObject?) :
    Exception("重复消息 id=$id")

/** ULID（26 字符，Crockford base32）：48bit 毫秒 + 80bit 随机。 */
object Ulid {
    private const val ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"

    fun newId(clock: ProtocolClock = SystemClock): String {
        var ts = clock.nowMs()
        val time = StringBuilder(10)
        for (i in 0 until 10) {
            time.append(ALPHABET[(ts and 0x1fL).toInt()])
            ts = ts ushr 5
        }
        time.reverse()
        val rnd = ByteArray(16).also { Random.nextBytes(it) }
        val tail = StringBuilder(16)
        for (i in 0 until 16) tail.append(ALPHABET[rnd[i].toInt() and 0x1f])
        return time.toString() + tail
    }
}

/**
 * 入站帧准入器（ADR-02 §2.4.2 不变量 4 与 7、§2.5.5 重放防护）。
 *
 * 一个会话的**一个方向**一个实例：维护序号水位、nonce 去重表、id 幂等表。
 * 重复 id 抛 [DuplicateFrameException]（携带缓存应答），序号回退/nonce 复用抛 E2005。
 */
class ReplayGuard(
    private val clock: ProtocolClock = SystemClock,
    private val idCapacity: Int = Protocol.ID_CACHE_CAPACITY,
    private val idWindowMs: Long = Protocol.ID_CACHE_WINDOW_MS,
    private val nonceCapacity: Int = Protocol.NONCE_CACHE_CAPACITY,
    private val nonceTtlMs: Long = Protocol.NONCE_CACHE_TTL_MS,
) {
    private class IdEntry(val at: Long, val reply: JsonObject?)

    private val ids = LinkedHashMap<String, IdEntry>()
    private val nonces = LinkedHashMap<String, Long>()
    private var seqWatermark: Long = 0
    private var sessionId: String? = null

    /** 新会话：清空全部状态；`hello.ack` 的 `pairNonce` 等引导帧不入表。 */
    fun reset(sid: String? = null, initialPeerSeq: Long = 0) {
        ids.clear()
        nonces.clear()
        seqWatermark = initialPeerSeq
        sessionId = sid
    }

    val peerSeq: Long get() = seqWatermark

    /** 准入一帧；返回时已记录 id/nonce/序号。违规则抛异常且不写状态。 */
    fun admit(f: Frame) {
        val now = clock.nowMs()
        purge(now)
        // 7) 幂等优先于序号/nonce（重传帧序号必然重复，不能因此判 E2005）
        ids[f.id]?.let { throw DuplicateFrameException(f.id, it.reply) }
        // 4) 序号单调
        val seq = f.seq
        if (seq != null) {
            if (seq < 1) throw ProtocolException(ErrorCodes.E_REPLAY_OR_SKEW, "序号必须从 1 开始")
            if (seq <= seqWatermark) throw ProtocolException(ErrorCodes.E_REPLAY_OR_SKEW, "序号回退")
        }
        // nonce 不复用（AEAD 每次新随机）
        val nonce = f.nonce
        if (nonce != null && nonces.containsKey(nonce)) {
            throw ProtocolException(ErrorCodes.E_AEAD_FAILED, "nonce 复用")
        }
        if (f.sid != null) {
            if (sessionId == null) sessionId = f.sid
            else if (sessionId != f.sid) throw ProtocolException(ErrorCodes.E_SESSION_UNKNOWN, "sid 与当前会话不符")
        }
        // 全部通过才落状态
        ids[f.id] = IdEntry(now, null)
        if (f.id !in ids.keys) return // 理论不可达，防御性
        if (nonce != null) nonces[nonce] = now
        if (seq != null) seqWatermark = seq
        trim()
    }

    /** 记录某帧的应答，供幂等重放返回（ADR-02 §2.4.2 不变量 7）。 */
    fun rememberReply(id: String, reply: JsonObject) {
        val entry = ids[id] ?: return
        ids[id] = IdEntry(entry.at, reply)
    }

    fun cachedReply(id: String): JsonObject? = ids[id]?.reply

    private fun purge(now: Long) {
        while (ids.isNotEmpty()) {
            val head = ids.entries.iterator().next()
            if (now - head.value.at > idWindowMs) ids.remove(head.key) else break
        }
        while (nonces.isNotEmpty()) {
            val head = nonces.entries.iterator().next()
            if (now - head.value > nonceTtlMs) nonces.remove(head.key) else break
        }
    }

    private fun trim() {
        while (ids.size > idCapacity) ids.remove(ids.keys.iterator().next())
        while (nonces.size > nonceCapacity) nonces.remove(nonces.keys.iterator().next())
    }
}
