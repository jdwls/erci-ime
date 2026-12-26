package com.erci.link.service

import com.erci.link.Log
import com.erci.link.net.KtorTransportFactory
import com.erci.link.protocol.B64
import com.erci.link.protocol.CryptoBox
import com.erci.link.protocol.ErrorCodes
import com.erci.link.protocol.Handshake
import com.erci.link.protocol.Hello
import com.erci.link.protocol.HelloAck
import com.erci.link.protocol.Identity
import com.erci.link.protocol.LocalProfile
import com.erci.link.protocol.MsgType
import com.erci.link.protocol.PairCheck
import com.erci.link.protocol.PairConfirmPayload
import com.erci.link.protocol.PairDecision
import com.erci.link.protocol.PairGate
import com.erci.link.protocol.PairPinTracker
import com.erci.link.protocol.PairReject
import com.erci.link.protocol.PairRequest
import com.erci.link.protocol.PeerServer
import com.erci.link.protocol.PeerStatus
import com.erci.link.protocol.Protocol
import com.erci.link.protocol.ProtocolException
import com.erci.link.protocol.Role
import com.erci.link.protocol.SessionReady
import com.erci.link.protocol.TransportLink
import com.erci.link.protocol.TrustStore
import com.erci.link.protocol.TrustedPeer
import java.io.Closeable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 桌面端配对确认回调：`(请求, 应显示的 6 位 SAS) -> 决策`。 */
typealias PairApproval = suspend (PairRequest, String) -> PairDecision

/**
 * 监听方（ADR §2.4.8 / §2.5.4）：`hello → hello.ack →（已信任：直接建会话 / 未信任：pair.request → 用户确认 SAS →
 * pair.confirm）→ session.ready → [DesktopSession]`。
 *
 * 只做编排：构造/校验/派生全部走 [Handshake]，加密与分帧走 [com.erci.link.protocol.ProtocolCodec]。
 */
class DesktopPeerServer(
    private val factory: KtorTransportFactory,
    private val local: LocalProfile,
    private val gate: PairGate,
    private val pins: PairPinTracker,
    private val scope: CoroutineScope,
    private val onListening: (Int) -> Unit = {},
) : PeerServer {

    /** 配对确认（UI 弹窗）。为空时按「无人值守」处理：一律拒绝。 */
    var approval: PairApproval? = null

    /** 会话建立回调（Typed：上传时需要 pathResolver）。 */
    var onDesktopSession: (suspend (DesktopSession) -> Unit)? = null

    /** 每次配对失败/成功的状态供 UI 观察。 */
    @Volatile
    var lastPairingError: String? = null

    override suspend fun start(
        bindPort: Int,
        identity: Identity,
        trust: TrustStore,
        onPairRequest: suspend (PairRequest) -> PairDecision,
        onSession: suspend (com.erci.link.protocol.Session) -> Unit,
    ): Closeable = listen(bindPort, identity, trust, { req, _ -> onPairRequest(req) }, { onSession(it) })

    suspend fun listen(
        bindPort: Int,
        identity: Identity,
        trust: TrustStore,
        approval: PairApproval,
        onSession: suspend (DesktopSession) -> Unit,
    ): Closeable {
        this.approval = approval
        this.onDesktopSession = onSession
        return factory.listen(bindPort) { link ->
            scope.launch { serve(link, identity, trust, onPairRequest = approval, onSession = onSession) }
        }.also { onListening(bindPort) }
    }

    private suspend fun serve(
        link: TransportLink,
        identity: Identity,
        trust: TrustStore,
        onPairRequest: PairApproval,
        onSession: suspend (DesktopSession) -> Unit,
    ) {
        val sourceIp = factory.remoteIpOf(link) ?: "unknown"
        val wire = Wire(link, local)
        wire.startPump(scope)
        var session: DesktopSession? = null
        try {
            val eph = CryptoBox.newEphemeral()
            val ids = Handshake.newSessionIds()
            val hello = handshakeHello(wire)
            val readyDone = handshakeTrust(wire, trust, hello, eph, ids, identity, onPairRequest, sourceIp)
            wire.sessionKey ?: throw ProtocolException(ErrorCodes.E_NOT_SECURED)
            // 配对路径已在 confirmPairing 里完成 session.ready 交换（要先拿到它才能 commit pin），
            // 只有已信任直连路径才在这里补做交换；否则会重复等一个永远不会来的 session.ready。
            if (!readyDone) {
                wire.guard.reset(ids.sessionId, 0)
                val ready = awaitReady(wire) ?: throw ProtocolException(ErrorCodes.E_NOT_SECURED)
                wire.guard.reset(ids.sessionId, ready.peerSeq)
                val sessionWireReady = SessionReady(wire.seqOut)
                wire.sendSealed(MsgType.SESSION_READY, sessionWireReady)
            }
            session = DesktopSession(wire, hello.deviceId, scope).also { it.start() }
            marksSeen(trust, hello.deviceId)
            Log.info("会话建立 peer=${hello.deviceId.take(8)} sid=${ids.sessionId.take(8)} src=$sourceIp")
            onSession(session)
            session.awaitClosed()
        } catch (e: ProtocolException) {
            Log.warn("入站握手失败 code=${e.code} src=$sourceIp")
            runCatching { wire.sendError(e.code) }
        } catch (t: Throwable) {
            Log.warn("入站连接异常（err=${t.javaClass.simpleName}）src=$sourceIp")
        } finally {
            session?.markClosed()
            runCatching { wire.close() }
        }
    }

    private suspend fun handshakeHello(wire: Wire): Hello {
        val frame = withTimeoutOrNull(Protocol.HELLO_TIMEOUT_MS) {
            wire.awaitFrame(Protocol.HELLO_TIMEOUT_MS) { it.type == MsgType.HELLO }
        } ?: throw ProtocolException(ErrorCodes.E_SESSION_UNKNOWN, "hello 超时")
        val hello = wire.decode(MsgType.HELLO, frame, Hello::class)
        Handshake.validateHello(hello, expectedPeerRole = Role.INITIATOR)
        return hello
    }

    private suspend fun handshakeTrust(
        wire: Wire,
        trust: TrustStore,
        hello: Hello,
        eph: Identity,
        ids: com.erci.link.protocol.SessionIds,
        identity: Identity,
        onPairRequest: PairApproval,
        sourceIp: String,
    ): Boolean {
        val decision = Handshake.evaluateTrust(hello, trust)
        val ack: HelloAck = Handshake.helloAck(local, identity, eph, ids, hello, decision.trusted)
        wire.sid = ids.sessionId
        wire.sendPlain(MsgType.HELLO_ACK, ack)

        if (decision.trusted) {
            wire.sessionKey = Handshake.deriveSessionKey(
                Role.LISTENER, identity, eph,
                hello.staticPub, hello.ephPub, B64.encode(ids.sessionSalt),
            )
            return false
        }

        val reqFrame = withTimeoutOrNull(Protocol.PAIR_TIMEOUT_MS) {
            wire.awaitFrame(Protocol.PAIR_TIMEOUT_MS) { it.type == MsgType.PAIR_REQUEST }
        } ?: throw ProtocolException(ErrorCodes.E_SESSION_UNKNOWN, "pair.request 超时")
        val req = wire.decode(MsgType.PAIR_REQUEST, reqFrame, PairRequest::class)
        when (val check = gate.check(req, sourceIp, identity, ids.pairNonce)) {
            is PairCheck.Rejected -> {
                lastPairingError = ErrorCodes.name(check.code)
                wire.sendPlain(MsgType.PAIR_REJECT, PairReject(check.code, ErrorCodes.name(check.code), ErrorCodes.message(check.code), check.attemptsLeft))
                throw ProtocolException(check.code)
            }
            is PairCheck.Accepted -> confirmPairing(wire, trust, req, check, ids, identity, eph, onPairRequest)
        }
        return true
    }

    private suspend fun confirmPairing(
        wire: Wire,
        trust: TrustStore,
        req: PairRequest,
        check: PairCheck.Accepted,
        ids: com.erci.link.protocol.SessionIds,
        identity: Identity,
        eph: Identity,
        onPairRequest: PairApproval,
    ) {
        val peerPub = runCatching { B64.decode(req.staticPub) }.getOrNull()
            ?: throw ProtocolException(ErrorCodes.E_CODEC, "staticPub 非法")
        val kPair = CryptoBox.pairKey(identity, peerPub, check.token.value)
        val sas = CryptoBox.sas(kPair)
        val decision = onPairRequest(req, sas)
        val pairId = when (decision) {
            is PairDecision.Accept -> decision.pairId
            is PairDecision.Reject -> {
                wire.sendPlain(
                    MsgType.PAIR_REJECT,
                    PairReject(decision.code, ErrorCodes.name(decision.code), ErrorCodes.message(decision.code), check.attemptsLeft),
                )
                throw ProtocolException(decision.code)
            }
        }
        wire.kPair = kPair
        val payload = PairConfirmPayload(
            ok = true,
            pairId = pairId,
            desktopDeviceId = local.deviceId,
            desktopStaticPub = B64.encode(identity.pub),
            desktopFingerprint = CryptoBox.fingerprint(identity.pub),
            phoneDeviceId = req.deviceId,
            phoneStaticPub = req.staticPub,
            phoneFingerprint = req.fingerprint,
            sas = sas,
            serverTs = wire.nowTs(),
        )
        wire.sendFrame(Handshake.pairConfirmFrame(ids, kPair, payload))

        val pin = TrustedPeer(
            deviceId = req.deviceId,
            name = req.name,
            platform = req.platform,
            staticPub = req.staticPub,
            fingerprint = req.fingerprint,
            pairId = pairId,
            pairedAt = wire.nowTs(),
            lastSeenAt = wire.nowTs(),
            status = PeerStatus.CONFIRM_PENDING,
        )
        trust.put(pins.stage(pin))
        wire.sessionKey = Handshake.deriveSessionKey(
            Role.LISTENER, identity, eph, req.staticPub, req.ephPub, B64.encode(ids.sessionSalt),
        )
        wire.guard.reset(ids.sessionId, 0)
        val ready = awaitReady(wire) ?: run {
            pins.rollback(pairId)?.let { trust.remove(it.deviceId) }
            throw ProtocolException(ErrorCodes.E_NOT_SECURED, "配对后未收到 session.ready")
        }
        val committed = pins.commit(pairId) ?: run {
            trust.remove(req.deviceId)
            throw ProtocolException(ErrorCodes.E_PAIR_TOKEN_EXPIRED, "配对确认超时")
        }
        trust.put(committed)
        wire.guard.reset(ids.sessionId, ready.peerSeq)
        wire.sendSealed(MsgType.SESSION_READY, SessionReady(wire.seqOut))
        lastPairingError = null
        Log.info("配对成功 peer=${req.deviceId.take(8)} pair=${pairId.take(8)}")
    }

    private suspend fun awaitReady(wire: Wire): SessionReady? {
        val frame = withTimeoutOrNull(Protocol.PAIR_TIMEOUT_MS) {
            wire.awaitFrame(Protocol.PAIR_TIMEOUT_MS) { it.type == MsgType.SESSION_READY }
        } ?: return null
        val opened = wire.openSealed(frame) ?: return null
        runCatching { wire.decode(MsgType.SESSION_READY, opened, SessionReady::class) }.getOrNull()?.let { return it }
        return null
    }

    private suspend fun marksSeen(trust: TrustStore, deviceId: String) {
        runCatching { trust.markSeen(deviceId, System.currentTimeMillis()) }
    }
}
