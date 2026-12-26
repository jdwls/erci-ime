package com.erci.link.protocol

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** 内存信任库（仅测试）。 */
class FakeTrustStore : TrustStore {
    val peers = HashMap<String, TrustedPeer>()

    override suspend fun all(): List<TrustedPeer> = peers.values.toList()

    override suspend fun find(deviceId: String): TrustedPeer? = peers[deviceId]

    override suspend fun put(peer: TrustedPeer): TrustedPeer {
        peers[peer.deviceId] = peer
        return peer
    }

    override suspend fun remove(deviceId: String) {
        peers.remove(deviceId)
    }

    override suspend fun markSeen(deviceId: String, at: Long) {
        peers[deviceId]?.let { peers[deviceId] = it.copy(lastSeenAt = at) }
    }
}

/**
 * 握手与配对门卫（ADR-02 §2.5.4/§2.5.5）：hello 校验、信任判定、一次性 token、失败冷却、NR-04 三阶段 pin。
 */
class HandshakeTest {

    private val profile = LocalProfile(Fixtures.DESKTOP_ID, "桌面", Platform.WINDOWS, "1.0.0")
    private val phoneProfile = LocalProfile(Fixtures.PHONE_ID, "手机", Platform.ANDROID, "1.0.0")

    private fun hello(role: Role = Role.INITIATOR, identity: Identity = Fixtures.DESKTOP_STATIC) =
        Handshake.hello(profile, identity, Fixtures.DESKTOP_EPH, role)

    private fun phoneHello() = Handshake.hello(phoneProfile, Fixtures.PHONE_STATIC, Fixtures.PHONE_EPH, Role.INITIATOR)

    private fun pin(peer: Hello, status: PeerStatus = PeerStatus.TRUSTED) = TrustedPeer(
        deviceId = peer.deviceId,
        name = peer.name,
        platform = peer.platform,
        staticPub = peer.staticPub,
        fingerprint = peer.fingerprint,
        pairId = "0123456789abcdef0123456789abcdef",
        pairedAt = 1L,
        lastSeenAt = 2L,
        status = status,
    )

    // ---------------- hello 校验 ----------------

    @Test
    fun `hello 版本与角色校验`() {
        val badVersion = hello().copy(protocol = 99)
        val e = assertThrows(ProtocolException::class.java) { Handshake.validateHello(badVersion, Role.INITIATOR) }
        assertEquals(ErrorCodes.E_VERSION_UNSUPPORTED, e.code)

        val badRole = hello(role = Role.LISTENER)
        assertEquals(
            ErrorCodes.E_CODEC,
            assertThrows(ProtocolException::class.java) { Handshake.validateHello(badRole, Role.INITIATOR) }.code,
        )
    }

    @Test
    fun `hello 指纹必须与 staticPub 一致`() {
        val bad = hello().copy(fingerprint = "0000000000000000")
        assertEquals(
            ErrorCodes.E_CODEC,
            assertThrows(ProtocolException::class.java) { Handshake.validateHello(bad, Role.INITIATOR) }.code,
        )
    }

    @Test
    fun `hello-ack 回显会话常量且 trusted 取信任判定`() {
        val ids = Handshake.newSessionIds()
        val ack = Handshake.helloAck(phoneProfile, Fixtures.PHONE_STATIC, Fixtures.PHONE_EPH, ids, hello(), trusted = true)
        assertEquals(ids.sessionId, ack.sessionId)
        assertEquals(Fixtures.b64(ids.sessionSalt), ack.sessionSalt)
        assertEquals(Fixtures.b64(ids.pairNonce), ack.pairNonce)
        assertEquals(Role.LISTENER, ack.role)
        assertTrue(ack.trusted)
        assertFalse(Handshake.helloAck(phoneProfile, Fixtures.PHONE_STATIC, Fixtures.PHONE_EPH, ids, hello(), trusted = false).trusted)
    }

    @Test
    fun `caps 取交集`() {
        assertEquals(listOf("clip.text"), Handshake.capsIntersection(listOf("clip.text", "file"), listOf("clip.text", "folder")))
    }

    // ---------------- 信任判定 ----------------

    @Test
    fun `无记录即不信任`() {
        val d = runBlocking { Handshake.evaluateTrust(phoneHello(), FakeTrustStore()) }
        assertFalse(d.trusted)
        assertNull(d.pin)
    }

    @Test
    fun `已信任且公钥一致才 trusted_confirmPending 一律 false`() {
        val store = FakeTrustStore()
        val peer = phoneHello()
        runBlocking { store.put(pin(peer)) }
        assertTrue(runBlocking { Handshake.evaluateTrust(peer, store) }.trusted)

        runBlocking { store.put(pin(peer, PeerStatus.CONFIRM_PENDING)) }
        assertFalse(runBlocking { Handshake.evaluateTrust(peer, store) }.trusted)
    }

    @Test
    fun `身份变化公钥不一致 E2001`() {
        val store = FakeTrustStore()
        val peer = phoneHello()
        runBlocking { store.put(pin(peer)) }
        val impostor = peer.copy(
            staticPub = Fixtures.b64(Fixtures.DESKTOP_STATIC.pub),
            fingerprint = CryptoBox.fingerprint(Fixtures.DESKTOP_STATIC.pub),
        )
        val e = assertThrows(ProtocolException::class.java) { runBlocking { Handshake.evaluateTrust(impostor, store) } }
        assertEquals(ErrCode.E2001, e.code)
    }

    // ---------------- 一次性 token 与失败冷却 ----------------

    private fun pairRequest(token: PairToken, pairNonce: ByteArray): PairRequest {
        val staticPub = Fixtures.PHONE_STATIC.pub
        val ephPub = Fixtures.PHONE_EPH.pub
        return PairRequest(
            deviceId = Fixtures.PHONE_ID,
            name = "手机",
            platform = Platform.ANDROID,
            appVersion = "1.0.0",
            staticPub = Fixtures.b64(staticPub),
            fingerprint = CryptoBox.fingerprint(staticPub),
            tokenId = token.id,
            ephPub = Fixtures.b64(ephPub),
            proof = Fixtures.b64(CryptoBox.proof(token.value, pairNonce, Fixtures.PHONE_ID, staticPub, ephPub)),
        )
    }

    @Test
    fun `二维码 token 有效期内一次成功并被消耗`() {
        val clock = FixedClock(1_700_000_000_000)
        val gate = PairGate(clock)
        val token = gate.issueQr()
        val nonce = ByteArray(32) { 3 }
        val first = gate.check(pairRequest(token, nonce), "192.168.1.5", Fixtures.DESKTOP_STATIC, nonce)
        assertTrue(first is PairCheck.Accepted)
        // 已消耗：再请求同 tokenId 变成 E2003
        val second = gate.check(pairRequest(token, nonce), "192.168.1.5", Fixtures.DESKTOP_STATIC, nonce)
        assertEquals(ErrCode.E2003, (second as PairCheck.Rejected).code)
        assertNull(gate.current())
    }

    @Test
    fun `token 超时 E2002`() {
        val clock = FixedClock(1_700_000_000_000)
        val gate = PairGate(clock)
        val token = gate.issueQr()
        clock.advance(Protocol.PAIR_TOKEN_TTL_MS + 1)
        val check = gate.check(pairRequest(token, ByteArray(32)), "10.0.0.2", Fixtures.DESKTOP_STATIC, ByteArray(32))
        assertEquals(ErrCode.E2002, (check as PairCheck.Rejected).code)
    }

    @Test
    fun `错误 proof 连续五次触发冷却 E2007`() {
        val clock = FixedClock(1_700_000_000_000)
        val gate = PairGate(clock)
        val token = gate.issueQr()
        val nonce = ByteArray(32) { 1 }
        val bad = pairRequest(token, nonce).copy(proof = Fixtures.b64(ByteArray(32)))
        repeat(5) {
            val r = gate.check(bad, "10.0.0.9", Fixtures.DESKTOP_STATIC, nonce) as PairCheck.Rejected
            assertEquals(ErrCode.E2003, r.code)
        }
        val cool = gate.check(pairRequest(token, nonce), "10.0.0.9", Fixtures.DESKTOP_STATIC, nonce) as PairCheck.Rejected
        assertEquals(ErrCode.E2007, cool.code)
        assertNotNull(gate.current())
    }

    @Test
    fun `sasHint 不一致即 E2003`() {
        val clock = FixedClock(1_700_000_000_000)
        val gate = PairGate(clock)
        val token = gate.issueCode()
        val nonce = ByteArray(32) { 2 }
        val req = pairRequest(token, nonce).copy(sasHint = "000000")
        assertEquals(ErrCode.E2003, (gate.check(req, "10.0.0.4", Fixtures.DESKTOP_STATIC, nonce) as PairCheck.Rejected).code)
    }

    // ---------------- NR-04 三阶段 pin ----------------

    @Test
    fun `confirmPending 十秒内可提交为 trusted`() {
        val clock = FixedClock(1_700_000_000_000)
        val tracker = PairPinTracker(clock)
        val peer = phoneHello()
        val staged = tracker.stage(pin(peer, PeerStatus.CONFIRM_PENDING))
        assertEquals(PeerStatus.CONFIRM_PENDING, staged.status)
        assertTrue(tracker.isPending(staged.pairId))

        clock.advance(9_000)
        val committed = tracker.commit(staged.pairId)!!
        assertEquals(PeerStatus.TRUSTED, committed.status)
        assertFalse(tracker.isPending(staged.pairId))
    }

    @Test
    fun `超时提交返回 null`() {
        val clock = FixedClock(1_700_000_000_000)
        val tracker = PairPinTracker(clock)
        val peer = phoneHello()
        val staged = tracker.stage(pin(peer, PeerStatus.CONFIRM_PENDING))

        clock.advance(10_001)
        assertNull(tracker.commit(staged.pairId))
    }

    @Test
    fun `四DH会话密钥双端一致`() {
        val ids = Handshake.newSessionIds()
        val kDesktop = Handshake.deriveSessionKey(
            Role.LISTENER,
            Fixtures.DESKTOP_STATIC,
            Fixtures.DESKTOP_EPH,
            Fixtures.b64(Fixtures.PHONE_STATIC.pub),
            Fixtures.b64(Fixtures.PHONE_EPH.pub),
            Fixtures.b64(ids.sessionSalt),
        )
        val kPhone = Handshake.deriveSessionKey(
            Role.INITIATOR,
            Fixtures.PHONE_STATIC,
            Fixtures.PHONE_EPH,
            Fixtures.b64(Fixtures.DESKTOP_STATIC.pub),
            Fixtures.b64(Fixtures.DESKTOP_EPH.pub),
            Fixtures.b64(ids.sessionSalt),
        )
        assertEquals(Hex.of(kDesktop), Hex.of(kPhone))
    }
}
