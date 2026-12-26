package com.erci.link.protocol

import java.io.Closeable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** 配对决策：`PeerServer` 回调的返回值（ADR-02 §2.9.2）。 */
sealed interface PairDecision {
    /** 通过：生成 pin 并回 `pair.confirm`；`pairId` 由实现方持久化。 */
    data class Accept(val pairId: String) : PairDecision

    /** 拒绝：`code` 取 E2002/E2003/E2006/E2007 之一。 */
    data class Reject(val code: Int) : PairDecision
}

/** 连接态（与 ADR-02 §2.8.2 状态机一一对应）。 */
enum class ConnState { IDLE, DISCOVERING, DIALING, HANDSHAKING, PAIRING, SECURING, ONLINE, DEGRADED, RECONNECTING, SUSPENDED }

/** 剪贴板载体（平台层类型，不走 JSON；线上由 [ClipboardPush] 承载）。 */
data class ClipPayload(
    val kind: ClipKind,
    val text: String? = null,
    val entries: List<FileEntry> = emptyList(),
    /** kind=image（首版 E3003，预留）。 */
    val imageBytes: ByteArray? = null,
)

/** 已建立的会话（ADR-02 §2.9.2）。 */
interface Session {
    val peerId: String

    val state: StateFlow<ConnState>

    /** 幂等 RPC：发一帧并等应答；超时返回 null（调用方按幂等重试）。 */
    suspend fun request(type: String, payload: Any, timeoutMs: Long): Frame?

    /** 单向通知：不复等应答；返回即表示已写入传输层。 */
    suspend fun notify(type: String, payload: Any)

    /** 入站帧流（已解密校验；订阅者自行过滤类型）。 */
    fun inbound(): Flow<Frame>

    /** 上传一次文件传输（发送方视角）。 */
    suspend fun upload(offer: FileOffer, accept: FileAccept, progress: (FileProgress) -> Unit)
}

/** 监听方（被拨号方）。 */
interface PeerServer {
    /**
     * @param bindPort 监听端口（`Protocol.TCP_PORT_RANGE` 内）
     * @param trust 信任存储
     * @param onPairRequest 首次配对决策（UI 确认 / 自动拒绝）
     * @param onSession 会话建立后回调（EOF 前置位为 online）
     */
    suspend fun start(
        bindPort: Int,
        identity: Identity,
        trust: TrustStore,
        onPairRequest: suspend (PairRequest) -> PairDecision,
        onSession: suspend (Session) -> Unit,
    ): Closeable
}
