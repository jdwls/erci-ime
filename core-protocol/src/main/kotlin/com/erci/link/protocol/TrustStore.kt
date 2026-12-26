package com.erci.link.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 受信任设备状态（`confirmPending` 只存在于配对 10s 窗口内）。 */
@Serializable
enum class PeerStatus {
    @SerialName("trusted") TRUSTED,
    @SerialName("confirm_pending") CONFIRM_PENDING,
    @SerialName("revoked") REVOKED,
}

/**
 * 一台已配对设备（ADR-02 §2.5.7）。`HelloAck.trusted` 会下发该列表（不含私钥）。
 *
 * `staticPub` 与 `fingerprint` 绑定：每次握手都要用 `Hello.fingerprint` 与本地记录比对，
 * 不一致即 E2001（身份变更，必须重新配对）。
 */
@Serializable
data class TrustedPeer(
    val deviceId: String,
    val name: String,
    val platform: Platform,
    /** base64url X25519 长期公钥。 */
    val staticPub: String,
    /** SHA-256(staticPub)[0..8] hex。 */
    val fingerprint: String,
    val pairId: String,
    val pairedAt: Long,
    val lastSeenAt: Long,
    val status: PeerStatus = PeerStatus.TRUSTED,
)

/**
 * 信任存储接口（ADR-02 §2.9.1：只定义接口，无实现）。
 *
 * 平台实现要求：最多 [Protocol.MAX_TRUSTED_PEERS] 台，超出淘汰 `lastSeenAt` 最老者；
 * 写入前必须经 `KeyProtector` 绑定保护；`put` 成功后才允许该设备进入 `trusted`。
 */
interface TrustStore {

    suspend fun all(): List<TrustedPeer>

    suspend fun find(deviceId: String): TrustedPeer?

    /** 新增/覆盖；满 8 台时淘汰最久未用者。 */
    suspend fun put(peer: TrustedPeer): TrustedPeer

    suspend fun remove(deviceId: String)

    suspend fun markSeen(deviceId: String, at: Long)

    /** 身份绑定校验：已信任且公钥一致（公钥变即 E2001）。 */
    suspend fun verifyIdentity(deviceId: String, staticPub: ByteArray): Boolean {
        val peer = find(deviceId) ?: return false
        if (peer.status != PeerStatus.TRUSTED) return false
        val pub = try {
            B64.decode(peer.staticPub)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return pub.contentEquals(staticPub)
    }
}
