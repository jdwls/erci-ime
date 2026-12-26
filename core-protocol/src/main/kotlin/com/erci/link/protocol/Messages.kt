package com.erci.link.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// ADR-02 §2.4.5 消息 schema。所有类型名/字段名与 ADR 一致；默认值按 ADR 标注。

@Serializable
enum class Platform {
    @SerialName("android") ANDROID,
    @SerialName("windows") WINDOWS,
    @SerialName("macos") MACOS,
    @SerialName("linux") LINUX,
    ;

    /** 线上字符串（与 @SerialName 一致）。 */
    val wire: String
        get() = when (this) {
            ANDROID -> "android"
            WINDOWS -> "windows"
            MACOS -> "macos"
            LINUX -> "linux"
        }

    companion object {
        fun fromWire(value: String?): Platform? = entries.firstOrNull { it.wire == value }
    }
}

@Serializable
enum class ClipKind {
    @SerialName("text") TEXT,
    @SerialName("file_ref") FILE_REF,
    @SerialName("image") IMAGE,
    ;

    val wire: String
        get() = when (this) {
            TEXT -> "text"
            FILE_REF -> "file_ref"
            IMAGE -> "image"
        }
}

@Serializable
enum class RevokeReason {
    @SerialName("user") USER,
    @SerialName("identity_changed") IDENTITY_CHANGED,
    @SerialName("compromised") COMPROMISED,
}

@Serializable
enum class CancelReason {
    @SerialName("user") USER,
    @SerialName("peer") PEER,
    @SerialName("timeout") TIMEOUT,
    @SerialName("disk_full") DISK_FULL,
    @SerialName("error") ERROR,
}

@Serializable
enum class Role {
    @SerialName("initiator") INITIATOR,
    @SerialName("listener") LISTENER,
    ;

    fun peer(): Role = if (this == INITIATOR) LISTENER else INITIATOR
}

@Serializable
enum class ProgressStatus {
    @SerialName("transferring") TRANSFERRING,
    @SerialName("verifying") VERIFYING,
    @SerialName("completed") COMPLETED,
    @SerialName("failed") FAILED,
}

/** `error` 消息体里的建议动作。 */
@Serializable
enum class ErrAction {
    @SerialName("none") NONE,
    @SerialName("retry") RETRY,
    @SerialName("reconnect") RECONNECT,
    @SerialName("re_pair") RE_PAIR,
    @SerialName("switch_channel") SWITCH_CHANNEL,
    @SerialName("clean_then_retry") CLEAN_THEN_RETRY,
}

/** `error` 消息体；`HelloAck.error` 复用同一结构。 */
@Serializable
data class ErrorBody(
    val code: Int,
    val name: String,
    /** ≤80 字符，来自 [ErrorCodes] 常量文案。 */
    val message: String,
    val retryable: Boolean,
    val action: ErrAction,
    val ref: String? = null,
)

// ---------------- 握手 ----------------

@Serializable
data class Hello(
    val deviceId: String,
    val name: String,
    val platform: Platform,
    val appVersion: String,
    val protocol: Int = Protocol.VERSION,
    /** SHA-256(staticPub)[0..<8] hex。 */
    val fingerprint: String,
    /** X25519 长期公钥，base64url。 */
    val staticPub: String,
    /** X25519 临时公钥，base64url。 */
    val ephPub: String,
    val role: Role,
    val caps: List<String> = Caps.DEFAULT,
)

@Serializable
data class HelloAck(
    val deviceId: String,
    val name: String,
    val platform: Platform,
    val appVersion: String,
    val protocol: Int = Protocol.VERSION,
    val fingerprint: String,
    val staticPub: String,
    val ephPub: String,
    /** 32 位小写 hex。 */
    val sessionId: String,
    val serverTs: Long,
    /** 长期 ECDH 挑战 nonce，base64url。 */
    val pairNonce: String,
    /** 会话密钥盐，32 字节 base64url（由监听方生成）。 */
    val sessionSalt: String,
    /** 对端 deviceId 是否已在信任列表且指纹一致（ADR §2.4.5：bool）。 */
    val trusted: Boolean = false,
    val role: Role,
    val caps: List<String> = Caps.DEFAULT,
    val error: ErrorBody? = null,
)

@Serializable
data class PairRequest(
    val deviceId: String,
    val name: String,
    val platform: Platform,
    val appVersion: String,
    val staticPub: String,
    val fingerprint: String,
    /** SHA-256(token)[0..<16] hex。 */
    val tokenId: String,
    val ephPub: String,
    /** HMAC-SHA256(token, "req|"+pairNonce+deviceId+staticPub+ephPub)，base64url。 */
    val proof: String,
    /** 可选提示（6 位互联码场景传明文末位校验，二维码场景为 null）。 */
    val sasHint: String? = null,
)

@Serializable
data class PairConfirmPayload(
    val ok: Boolean,
    val pairId: String,
    val desktopDeviceId: String,
    val desktopStaticPub: String,
    val desktopFingerprint: String,
    val phoneDeviceId: String,
    val phoneStaticPub: String,
    val phoneFingerprint: String,
    /** 6 位 SAS 数字串。 */
    val sas: String,
    val serverTs: Long,
)

@Serializable
data class PairReject(
    val code: Int,
    val name: String,
    val message: String,
    val attemptsLeft: Int? = null,
)

@Serializable
data class DeviceRevoke(
    val deviceId: String,
    val reason: RevokeReason,
    val ts: Long,
)

// ---------------- 剪贴板 ----------------

@Serializable
data class ClipboardPush(
    val itemId: String,
    val kind: ClipKind,
    /** 来源端 deviceId。 */
    val origin: String,
    /** 内容 sha256 hex（文本为规范化 UTF-8 字节，文件引用为 end hash）。 */
    val hash: String,
    /** 字节数。 */
    val size: Long,
    /** kind=text 时的内容；`file_ref`/`image` 走 blob。 */
    val text: String? = null,
    /** kind=file_ref/image 的 blob 传输 id。 */
    val transferId: String? = null,
    val copiedAt: Long,
    /** 离线补发标记。 */
    val replay: Boolean = false,
)

@Serializable
data class ClipboardAck(
    val itemId: String,
    val applied: Boolean,
    val appliedAt: Long? = null,
    val code: Int? = null,
    val reason: String? = null,
)

@Serializable
data class ClipboardPull(
    val since: Long? = null,
    val limit: Int = Protocol.CLIP_PULL_LIMIT,
)

// ---------------- 文件 ----------------

@Serializable
data class FileEntry(
    val fileId: String,
    val name: String,
    /** 目录传输相对路径（无 `..`/绝对路径/盘符）。 */
    val relPath: String? = null,
    val size: Long,
    /** 整文件 sha256 hex。 */
    val sha256: String,
    val mime: String? = null,
)

@Serializable
data class FileOffer(
    val transferId: String,
    val files: List<FileEntry>,
    val totalSize: Long,
    val expiresAt: Long,
    /** 目录传输根名。 */
    val dirRoot: String? = null,
    val note: String? = null,
)

@Serializable
data class FileAccept(
    val transferId: String,
    val accepted: List<String>,
    /** 断点续传：fileId → 已收到的整块字节数。 */
    val offsets: Map<String, Long> = emptyMap(),
    val maxChunk: Int = Protocol.CHUNK_SIZE,
    val concurrency: Int = Protocol.MAX_CONCURRENCY,
    /** 全量拒收时的错误码。 */
    val code: Int? = null,
)

@Serializable
data class FileDigest(
    val fileId: String,
    val sha256: String,
)

@Serializable
data class FileFinish(
    val transferId: String,
    val files: List<FileDigest>,
)

@Serializable
data class FileProgress(
    val transferId: String,
    val fileId: String,
    val received: Long,
    val total: Long,
    val bps: Long,
    val etaSec: Int? = null,
    val status: ProgressStatus,
)

@Serializable
data class FileCancel(
    val transferId: String,
    val fileId: String? = null,
    val reason: CancelReason,
)

/** blob 上传应答：既用于 `TransportLink.blob` 返回值，也用于 `file.chunk` 帧载荷。 */
@Serializable
data class FileChunkAck(
    /** 服务端已收到的连续整块字节数。 */
    val received: Long,
    val duplicate: Boolean = false,
    val sha256Ok: Boolean = true,
    val transferId: String? = null,
    val fileId: String? = null,
    val code: Int? = null,
)

// ---------------- 心跳 / 其他 ----------------

@Serializable
data class Ping(val t1: Long)

@Serializable
data class Pong(val t1: Long, val t2: Long)

/** 会话建立后立即发出的会话就绪通知（携带本端初始序号）。 */
@Serializable
data class SessionReady(val peerSeq: Long = 0)
