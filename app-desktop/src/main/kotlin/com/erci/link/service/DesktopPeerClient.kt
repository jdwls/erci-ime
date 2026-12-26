package com.erci.link.service

import com.erci.link.Log
import com.erci.link.net.KtorTransportFactory
import com.erci.link.protocol.B64
import com.erci.link.protocol.CryptoBox
import com.erci.link.protocol.ErrorCodes
import com.erci.link.protocol.Handshake
import com.erci.link.protocol.HelloAck
import com.erci.link.protocol.Identity
import com.erci.link.protocol.LocalProfile
import com.erci.link.protocol.MsgType
import com.erci.link.protocol.PairReject
import com.erci.link.protocol.PairRequest
import com.erci.link.protocol.PeerAddr
import com.erci.link.protocol.PeerClient
import com.erci.link.protocol.PeerStatus
import com.erci.link.protocol.Protocol
import com.erci.link.protocol.ProtocolException
import com.erci.link.protocol.Role
import com.erci.link.protocol.SessionReady
import com.erci.link.protocol.SystemClock
import com.erci.link.protocol.TransportLink
import com.erci.link.protocol.TrustStore
import com.erci.link.protocol.TrustedPeer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 发起方（ADR §2.4.8 / §2.5.4）：`hello → hello.ack →（trusted：直接派生会话密钥；未信任：带 token 配对）
 * → session.ready → [DesktopSession]`。
 */
class DesktopPeerClient(
    private val factory: KtorTransportFactory,
    private val local: LocalProfile,
    private val scope: CoroutineScope,
    /** 配对成功后写入对端 pin（重连时 `hello` 才能被判为 trusted）。 */
    private val trust: TrustStore? = null,
) : PeerClient {

    /** 连接级资源随会话关闭释放，客户端本身无共享句柄。 */
    override suspend fun close() = Unit

    /** 已信任设备重连。 */
    override suspend fun connect(peer: PeerAddr, identity: Identity): com.erci.link.protocol.Session =
        establish(peer, identity, token = null)

    /** 首次配对：`token` 是二维码正文里的凭据或用户输入的 6 位互联码。 */
    suspend fun pair(peer: PeerAddr, identity: Identity, token: String): DesktopSession =
        establish(peer, identity, token)

    private suspend fun establish(peer: PeerAddr, identity: Identity, token: String?): DesktopSession {
        val link: TransportLink = factory.connect(peer.host, peer.port)
        val wire = Wire(link, local)
        wire.startPump(scope)
        try {
            val eph = CryptoBox.newEphemeral()
            wire.sendPlain(MsgType.HELLO, Handshake.hello(local, identity, eph, Role.INITIATOR))

            val ackFrame = await(Protocol.HELLO_TIMEOUT_MS, wire, MsgType.HELLO_ACK)
            val ack = wire.decode(MsgType.HELLO_ACK, ackFrame, HelloAck::class)
            validateAck(ack)
            wire.clockOffsetMs = ack.serverTs - SystemClock.nowMs()
            wire.sid = ack.sessionId

            if (ack.trusted) {
                secure(wire, ack, identity, eph)
            } else {
                if (token == null) throw ProtocolException(ErrorCodes.E_UNTRUSTED_PEER, "设备未配对，需要配对凭据")
                pairFlow(wire, ack, identity, eph, token)
                secure(wire, ack, identity, eph)
            }

            val session = DesktopSession(wire, ack.deviceId, scope).also { it.start() }
            Log.info("拨号成功 peer=${ack.deviceId.take(8)} sid=${ack.sessionId.take(8)}")
            return session
        } catch (t: Throwable) {
            runCatching { wire.close() }
            throw t
        }
    }

    /** `hello.ack` 结构校验（core 只校验 hello；ack 的字段对端不可信）。 */
    private fun validateAck(ack: HelloAck) {
        if (ack.role != Role.LISTENER) throw ProtocolException(ErrorCodes.E_VERSION_UNSUPPORTED, "对端角色不符")
        if (ack.protocol != Protocol.VERSION) throw ProtocolException(ErrorCodes.E_VERSION_UNSUPPORTED, "协议版本不符")
        if (ack.deviceId.isBlank()) throw ProtocolException(ErrorCodes.E_VERSION_UNSUPPORTED, "deviceId 为空")
        val sid = ack.sessionId
        if (sid.length != 32 || sid.any { it !in '0'..'9' && it !in 'a'..'f' }) {
            throw ProtocolException(ErrorCodes.E_SESSION_UNKNOWN, "sessionId 非法")
        }
        listOf(ack.staticPub, ack.ephPub).forEach { pub ->
            val raw = runCatching { B64.decode(pub) }.getOrNull()
            if (raw == null || raw.size != 32) throw ProtocolException(ErrorCodes.E_VERSION_UNSUPPORTED, "公钥非法")
        }
        if (!ack.trusted) {
            val nonce = runCatching { B64.decode(ack.pairNonce) }.getOrNull()
            val salt = runCatching { B64.decode(ack.sessionSalt) }.getOrNull()
            if (nonce == null || nonce.size != 32 || salt == null || salt.size != 32) {
                throw ProtocolException(ErrorCodes.E_SESSION_UNKNOWN, "配对参数非法")
            }
        }
    }

    private suspend fun pairFlow(
        wire: Wire,
        ack: HelloAck,
        identity: Identity,
        eph: Identity,
        token: String,
    ) {
        val peerPub = B64.decode(ack.staticPub)
        val kPair = CryptoBox.pairKey(identity, peerPub, token)
        val pairNonce = B64.decode(ack.pairNonce)
        val proof = CryptoBox.proof(token, pairNonce, local.deviceId, identity.pub, eph.pub)
        val request = PairRequest(
            deviceId = local.deviceId,
            name = local.name,
            platform = local.platform,
            appVersion = local.appVersion,
            staticPub = B64.encode(identity.pub),
            fingerprint = CryptoBox.fingerprint(identity.pub),
            tokenId = CryptoBox.tokenId(token),
            ephPub = B64.encode(eph.pub),
            proof = B64.encode(proof),
            sasHint = null,
        )
        wire.kPair = kPair
        wire.sendPlain(MsgType.PAIR_REQUEST, request)
        val confirmFrame = await(Protocol.PAIR_TIMEOUT_MS, wire, MsgType.PAIR_CONFIRM)
        val confirm = Handshake.readPairConfirm(
            frame = confirmFrame,
            kPair = kPair,
            selfDeviceId = local.deviceId,
            selfStaticPubB64 = B64.encode(identity.pub),
            expectedDesktopDeviceId = ack.deviceId,
            expectedDesktopStaticPubB64 = ack.staticPub,
        )
        trust?.put(
            TrustedPeer(
                deviceId = ack.deviceId,
                name = ack.name,
                platform = ack.platform,
                staticPub = ack.staticPub,
                fingerprint = ack.fingerprint,
                pairId = confirm.pairId,
                pairedAt = SystemClock.nowMs(),
                lastSeenAt = SystemClock.nowMs(),
                status = PeerStatus.TRUSTED,
            ),
        )
        Log.info("配对确认 peer=${ack.deviceId.take(8)}")
    }

    private suspend fun secure(wire: Wire, ack: HelloAck, identity: Identity, eph: Identity) {
        wire.sessionKey = Handshake.deriveSessionKey(
            Role.INITIATOR, identity, eph,
            ack.staticPub, ack.ephPub, ack.sessionSalt,
        )
        wire.guard.reset(ack.sessionId, 0)
        wire.sendSealed(MsgType.SESSION_READY, SessionReady(wire.seqOut))
        val readyFrame = await(Protocol.PAIR_TIMEOUT_MS, wire, MsgType.SESSION_READY)
        val opened = wire.openSealed(readyFrame) ?: throw ProtocolException(ErrorCodes.E_AEAD_FAILED)
        val ready = wire.decode(MsgType.SESSION_READY, opened, SessionReady::class)
        wire.guard.reset(ack.sessionId, ready.peerSeq)
    }

    private suspend fun await(timeoutMs: Long, wire: Wire, type: String): com.erci.link.protocol.Frame {
        val frame = withTimeoutOrNull(timeoutMs) {
            wire.awaitFrame(timeoutMs) { it.type == type || it.type == MsgType.ERROR }
        } ?: throw ProtocolException(ErrorCodes.E_SESSION_UNKNOWN, "$type 超时")
        if (frame.type == MsgType.ERROR) {
            val body = runCatching { wire.decode(MsgType.ERROR, frame, com.erci.link.protocol.ErrorBody::class) }.getOrNull()
            throw ProtocolException(body?.code ?: ErrorCodes.E_INTERNAL)
        }
        return frame
    }
}
