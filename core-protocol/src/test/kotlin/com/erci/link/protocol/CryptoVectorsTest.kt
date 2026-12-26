package com.erci.link.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * 密码学原语的已知向量测试：RFC 7748 X25519、RFC 5869 HKDF-SHA256、NIST AES-128-GCM。
 * 这些是"换实现必然要过"的硬标准，向量值取自标准原文，不得改动。
 */
class CryptoVectorsTest {

    // ---------------- RFC 7748 §5.2：Alice/Bob 密钥交换 ----------------

    @Test
    fun `RFC 7748 X25519 公钥派生`() {
        val alicePriv = Fixtures.hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val bobPriv = Fixtures.hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")

        val alice = Identity.fromPrivate(alicePriv)
        val bob = Identity.fromPrivate(bobPriv)

        assertEquals(
            "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a",
            Hex.of(alice.pub),
        )
        assertEquals(
            "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f",
            Hex.of(bob.pub),
        )
        assertEquals(
            "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742",
            Hex.of(CryptoBox.dh(alicePriv, bob.pub)),
        )
    }

    // ---------------- RFC 5869 附录 A.1：HKDF-SHA256 ----------------

    @Test
    fun `RFC 5869 HKDF-SHA256 case 1`() {
        val ikm = Fixtures.hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b")
        val salt = Fixtures.hex("000102030405060708090a0b0c")
        val info = Fixtures.hex("f0f1f2f3f4f5f6f7f8f9")
        val okm = CryptoBox.hkdf(ikm, salt, info, 42)
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a" +
                "2d2d0a90cf1a5a4c5db02d56ecc4c5bf" +
                "34007208d5b887185865",
            Hex.of(okm),
        )
    }

    @Test
    fun `RFC 5869 HKDF-SHA256 case 3 空 salt`() {
        val ikm = Fixtures.hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b")
        val okm = CryptoBox.hkdf(ikm, null, ByteArray(0), 42)
        assertEquals(
            "8da4e775a563c18f715f802a063c5a31" +
                "b8a11f5c5ee1879ec3454e5f3c738d2d" +
                "9d201395faa4b61a96c8",
            Hex.of(okm),
        )
    }

    // ---------------- NIST SP 800-38D / GCM 测试向量（256 位密钥，ADR 规定 AES-256-GCM） ----------------

    @Test
    fun `AES-256-GCM 已知向量可解密`() {
        // GCM 规范附录 B 的 AES-256 用例（与 AES-128 用例同明文/AAD/IV、密钥扩为 32 字节）
        val key = Fixtures.hex("feffe9928665731c6d6a8f9467308308feffe9928665731c6d6a8f9467308308")
        val iv = Fixtures.hex("cafebabefacedbaddecaf888")
        val aad = Fixtures.hex("feedfacedeadbeeffeedfacedeadbeefabaddad2")
        val ciphertext =
            Fixtures.hex(
                "522dc1f099567d07f47f37a32a84427d643a8cdcbfe5c0c97598a2bd2555d1aa" +
                    "8cb08e48590dbb3da7b08b1056828838c5f61e6393ba7a0abcc9f662",
            )
        val tag = Fixtures.hex("76fc6ece0f4e1768cddf8853bb2d551b")
        val expectedPlain =
            Fixtures.hex(
                "d9313225f88406e5a55909c5aff5269a86a7a9531534f7da2e4c303d8a318a72" +
                    "1c3c0c95956809532fcf0e2449a6b525b16aedf5aa0de657ba637b39",
            )

        val box = CryptoBox(key)
        val plain = box.open(Sealed(iv, ciphertext + tag), aad)
        assertEquals(Hex.of(expectedPlain), Hex.of(plain))
    }

    @Test
    fun `AES-GCM 改一位密钥或 AAD 都必须失败`() {
        val key = Fixtures.hex("feffe9928665731c6d6a8f9467308308feffe9928665731c6d6a8f9467308308")
        val iv = Fixtures.hex("cafebabefacedbaddecaf888")
        val aad = Fixtures.hex("feedfacedeadbeeffeedfacedeadbeefabaddad2")
        val sealed =
            Sealed(
                iv,
                Fixtures.hex(
                    "522dc1f099567d07f47f37a32a84427d643a8cdcbfe5c0c97598a2bd2555d1aa" +
                        "8cb08e48590dbb3da7b08b1056828838c5f61e6393ba7a0abcc9f66276fc6ece" +
                        "0f4e1768cddf8853bb2d551b",
                ),
            )
        // 用错密钥
        assertThrows(ProtocolException::class.java) {
            CryptoBox(key.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }).open(sealed, aad)
        }
        // 用错 AAD
        assertThrows(ProtocolException::class.java) { CryptoBox(key).open(sealed, aad + byteArrayOf(0)) }
    }

    @Test
    fun `seal 与 open 往返且 nonce 每次不同`() {
        val box = CryptoBox(ByteArray(32) { 7 })
        val aad = "aad-固定".toByteArray()
        val plain = "跨端协议内核".toByteArray()

        val s1 = box.seal(plain, aad)
        val s2 = box.seal(plain, aad)
        assertNotEquals(Hex.of(s1.nonce), Hex.of(s2.nonce))
        assertEquals(CryptoBox.NONCE_LEN, s1.nonce.size)
        assertEquals(Hex.of(plain), Hex.of(box.open(s1, aad)))
    }

    @Test
    fun `指纹与 tokenId 的派生规则`() {
        assertEquals(16, CryptoBox.fingerprint(Fixtures.DESKTOP_STATIC.pub).length)
        assertEquals(16, CryptoBox.tokenId("123456").length)
    }
}
