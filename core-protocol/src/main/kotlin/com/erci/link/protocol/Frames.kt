package com.erci.link.protocol

/**
 * 帧结构（ADR-02 §2.4.1）。
 *
 * `payload` 与 `ct` 恰有一个非 null；`nonce`/`sid`/`seq` 只在密文帧出现（`pair.confirm` 免 seq）。
 * 本类型只做承载，合法性由 [ProtocolCodec.decodeFrame] 逐条校验。
 */
@kotlinx.serialization.Serializable
data class Frame(
    /** 协议版本。 */
    val v: Int,
    /** 消息类型名（见 [MsgType]）。 */
    val type: String,
    /** 消息 id：26 字符 ULID。 */
    val id: String,
    /** Unix 毫秒时间戳。 */
    val ts: Long,
    /** 会话 id：32 位小写 hex；明文帧为 null。 */
    val sid: String? = null,
    /** 会话内单调递增序号；`pair.confirm` 可缺省。 */
    val seq: Long? = null,
    /** 12 字节 nonce 的 base64url（无 padding）。 */
    val nonce: String? = null,
    /** base64url(密文 || 16 字节 tag)。 */
    val ct: String? = null,
    /** 内层明文 payload（与 [ct] 互斥）。 */
    val payload: kotlinx.serialization.json.JsonObject? = null,
) {
    val isEncrypted: Boolean get() = ct != null

    /** 应答复用请求 id（幂等：重复 id 直接回缓存应答，ADR-02 §2.4.2 不变量 7）。 */
    fun replyWith(type: String, payloadJson: kotlinx.serialization.json.JsonObject, ts: Long, seq: Long?, nonce: String, ct: String): Frame =
        Frame(v = v, type = type, id = id, ts = ts, sid = sid, seq = seq, nonce = nonce, ct = ct, payload = null)
}

/** base64url（无 padding）编解码：帧里所有二进制字段统一走这里。 */
object B64 {
    private val encoder = java.util.Base64.getUrlEncoder().withoutPadding()
    private val decoder: java.util.Base64.Decoder = java.util.Base64.getUrlDecoder()

    fun encode(bytes: ByteArray): String = encoder.encodeToString(bytes)
    fun decode(text: String): ByteArray = decoder.decode(text)

    /** 严格校验：不允许 padding、非法字符时由 [decode] 抛 [IllegalArgumentException]。 */
    fun isValid(text: String): Boolean = try {
        decode(text)
        true
    } catch (_: IllegalArgumentException) {
        false
    }
}

/** 全局不可变：本模块所有时间判断都可注入，便于测试（生产用 [SystemClock]）。 */
fun interface ProtocolClock {
    fun nowMs(): Long
}

/** 生产时钟（系统墙钟）。 */
val SystemClock: ProtocolClock = ProtocolClock { System.currentTimeMillis() }

/** 固定时钟（测试用）。 */
class FixedClock(private var value: Long) : ProtocolClock {
    override fun nowMs(): Long = value
    fun set(value: Long) {
        this.value = value
    }

    fun advance(deltaMs: Long): Long {
        value += deltaMs
        return value
    }
}

/** 协议异常：带错误码，供调用方映射到 [ErrorBody] 或 UI 提示。 */
class ProtocolException(
    val code: Int,
    override val message: String = ErrorCodes.message(code),
    val payload: ErrorBody? = null,
    cause: Throwable? = null,
) : Exception(message, cause) {
    val errorBody: ErrorBody get() = payload ?: ErrorCodes.errorBody(code)
}
