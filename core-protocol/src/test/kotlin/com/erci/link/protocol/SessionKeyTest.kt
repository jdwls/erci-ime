package com.erci.link.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test

/**
 * 4-DH 会话密钥：双端一致、角色敏感、salt/对端公钥敏感。
 * 密钥派生参数取自 ADR-02 §2.4.4，角色决定 DH 拼接顺序。
 */
class SessionKeyTest {

    private fun initiatorKey(salt: ByteArray = ByteArray(32) { 9 }): ByteArray =
        CryptoBox.sessionKey(
            Role.INITIATOR,
            Fixtures.DESKTOP_STATIC,
            Fixtures.DESKTOP_EPH,
            Fixtures.PHONE_STATIC.pub,
            Fixtures.PHONE_EPH.pub,
            salt,
        )

    private fun listenerKey(salt: ByteArray = ByteArray(32) { 9 }): ByteArray =
        CryptoBox.sessionKey(
            Role.LISTENER,
            Fixtures.PHONE_STATIC,
            Fixtures.PHONE_EPH,
            Fixtures.DESKTOP_STATIC.pub,
            Fixtures.DESKTOP_EPH.pub,
            salt,
        )

    @Test
    fun `双端 4-DH 派生一致`() {
        assertEquals(Hex.of(initiatorKey()), Hex.of(listenerKey()))
        assertEquals(32, initiatorKey().size)
    }

    @Test
    fun `角色敏感——交换角色得到不同密钥`() {
        val wrong = CryptoBox.sessionKey(
            Role.INITIATOR,
            Fixtures.PHONE_STATIC,
            Fixtures.PHONE_EPH,
            Fixtures.DESKTOP_STATIC.pub,
            Fixtures.DESKTOP_EPH.pub,
            ByteArray(32) { 9 },
        )
        assertNotEquals(Hex.of(initiatorKey()), Hex.of(wrong))
    }

    @Test
    fun `salt 敏感`() {
        assertNotEquals(Hex.of(initiatorKey()), Hex.of(initiatorKey(ByteArray(32) { 8 })))
    }

    @Test
    fun `对端公钥敏感`() {
        val otherPeer = Identity.fromPrivate(ByteArray(32) { 42 })
        val other = CryptoBox.sessionKey(
            Role.INITIATOR,
            Fixtures.DESKTOP_STATIC,
            Fixtures.DESKTOP_EPH,
            otherPeer.pub,
            Fixtures.PHONE_EPH.pub,
            ByteArray(32) { 9 },
        )
        assertNotEquals(Hex.of(initiatorKey()), Hex.of(other))
    }

    @Test
    fun `配对密钥 kPair 双端一致且与会话密钥不同`() {
        val token = "483920"
        val kDesktop = CryptoBox.pairKey(Fixtures.DESKTOP_STATIC, Fixtures.PHONE_STATIC.pub, token)
        val kPhone = CryptoBox.pairKey(Fixtures.PHONE_STATIC, Fixtures.DESKTOP_STATIC.pub, token)
        assertEquals(Hex.of(kDesktop), Hex.of(kPhone))

        val other = CryptoBox.pairKey(Fixtures.DESKTOP_STATIC, Fixtures.PHONE_STATIC.pub, "483921")
        assertNotEquals(Hex.of(kDesktop), Hex.of(other))
        assertNotEquals(Hex.of(initiatorKey()), Hex.of(kDesktop))
    }

    @Test
    fun `SAS 是 6 位十进制且双端一致`() {
        val key = CryptoBox.pairKey(Fixtures.DESKTOP_STATIC, Fixtures.PHONE_STATIC.pub, "000123")
        val sas = CryptoBox.sas(key)
        assertEquals(6, sas.length)
        assertEquals(sas, CryptoBox.sas(key))
        assert(sas.all { it in '0'..'9' })
    }
}
