package com.erci.link.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * `pair.confirm` 唯一例外路径（ADR-02 §2.4.4 ADF-05）：用 kPair 加密、免 seq、sid 取 hello.ack。
 */
class PairConfirmTest {

    private val token = "7c9f1e2a"
    private val kPair = CryptoBox.pairKey(Fixtures.PHONE_STATIC, Fixtures.DESKTOP_STATIC.pub, token)

    private fun payload(): PairConfirmPayload = PairConfirmPayload(
        ok = true,
        pairId = "0123456789abcdef0123456789abcdef",
        desktopDeviceId = Fixtures.DESKTOP_ID,
        desktopStaticPub = Fixtures.b64(Fixtures.DESKTOP_STATIC.pub),
        desktopFingerprint = CryptoBox.fingerprint(Fixtures.DESKTOP_STATIC.pub),
        phoneDeviceId = Fixtures.PHONE_ID,
        phoneStaticPub = Fixtures.b64(Fixtures.PHONE_STATIC.pub),
        phoneFingerprint = CryptoBox.fingerprint(Fixtures.PHONE_STATIC.pub),
        sas = CryptoBox.sas(CryptoBox.pairKey(Fixtures.PHONE_STATIC, Fixtures.DESKTOP_STATIC.pub, token)),
        serverTs = SystemClock.nowMs(),
    )

    @Test
    fun `pair-confirm 走 kPair 而非会话密钥`() {
        val ids = Handshake.newSessionIds()
        val frame = Handshake.pairConfirmFrame(ids, kPair, payload())
        assertEquals(MsgType.PAIR_CONFIRM, frame.type)
        assertEquals(ids.sessionId, frame.sid)
        assertNull(frame.seq)
        assertNotNull(frame.ct)
        assertNull(frame.payload)

        val codec = ProtocolCodec(keyResolver = { if (it == MsgType.PAIR_CONFIRM) kPair else ByteArray(32) })
        val decoded = codec.decodeFrame(codec.encodeFrame(frame), null)
        val read = codec.decodePayload(MsgType.PAIR_CONFIRM, codec.open(decoded, kPair), PairConfirmPayload::class)
        // serverTs 由真实时钟生成，逐字段比对（时间戳本身已由 codec 不变量 6 校验）
        assertEquals(payload().copy(serverTs = read.serverTs), read)

        // 用会话密钥解不开 → E2004
        assertThrows(ProtocolException::class.java) {
            CryptoBox(ByteArray(32)).open(Sealed.fromB64(decoded.nonce!!, decoded.ct!!), codec.aadOf(decoded))
        }
    }

    @Test
    fun `readPairConfirm 校验双侧指纹与 SAS`() {
        val ids = Handshake.newSessionIds()
        val frame = Handshake.pairConfirmFrame(ids, kPair, payload())
        val ok = Handshake.readPairConfirm(
            frame,
            kPair,
            selfDeviceId = Fixtures.PHONE_ID,
            selfStaticPubB64 = Fixtures.b64(Fixtures.PHONE_STATIC.pub),
            expectedDesktopDeviceId = Fixtures.DESKTOP_ID,
            expectedDesktopStaticPubB64 = Fixtures.b64(Fixtures.DESKTOP_STATIC.pub),
        )
        assertEquals(payload().copy(serverTs = ok.serverTs), ok)

        val badSas = payload().copy(sas = "000000")
        assertThrows(ProtocolException::class.java) {
            Handshake.readPairConfirm(
                Handshake.pairConfirmFrame(ids, kPair, badSas),
                kPair,
                Fixtures.PHONE_ID,
                Fixtures.b64(Fixtures.PHONE_STATIC.pub),
                Fixtures.DESKTOP_ID,
                Fixtures.b64(Fixtures.DESKTOP_STATIC.pub),
            )
        }
        // ok=false 视为配对失败（E2004，不落 pin）
        assertThrows(ProtocolException::class.java) {
            Handshake.readPairConfirm(
                Handshake.pairConfirmFrame(ids, kPair, payload().copy(ok = false)),
                kPair,
                Fixtures.PHONE_ID,
                Fixtures.b64(Fixtures.PHONE_STATIC.pub),
                Fixtures.DESKTOP_ID,
                Fixtures.b64(Fixtures.DESKTOP_STATIC.pub),
            )
        }
    }

    @Test
    fun `非 kPair 密钥解出的 confirm 被拒`() {
        val ids = Handshake.newSessionIds()
        val frame = Handshake.pairConfirmFrame(ids, kPair, payload())
        val wrong = CryptoBox.pairKey(Fixtures.PHONE_STATIC, Fixtures.DESKTOP_STATIC.pub, "518273")
        assertThrows(ProtocolException::class.java) {
            Handshake.readPairConfirm(
                frame,
                wrong,
                Fixtures.PHONE_ID,
                Fixtures.b64(Fixtures.PHONE_STATIC.pub),
                Fixtures.DESKTOP_ID,
                Fixtures.b64(Fixtures.DESKTOP_STATIC.pub),
            )
        }
    }
}
