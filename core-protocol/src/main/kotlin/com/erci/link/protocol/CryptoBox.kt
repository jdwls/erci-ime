package com.erci.link.protocol

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/** 裸密钥对（X25519，32 字节私钥/公钥；本模块从不做任何持久化）。 */
class Identity(val priv: ByteArray, val pub: ByteArray) {
    /** SHA-256(pub) 前 8 字节 hex（与线上 `fingerprint` 一致）。 */
    val fingerprint: String get() = CryptoBox.fingerprint(pub)

    override fun equals(other: Any?): Boolean =
        other is Identity && priv.contentEquals(other.priv) && pub.contentEquals(other.pub)

    override fun hashCode(): Int = 31 * priv.contentHashCode() + pub.contentHashCode()

    /** 不打印私钥。 */
    override fun toString(): String = "Identity(priv=<redacted>, pub=${hex(pub)})"

    companion object {
        fun hex(bytes: ByteArray): String = Hex.of(bytes)

        /** 由 32 字节私钥恢复身份（持久化恢复/测试用）。 */
        fun fromPrivate(priv: ByteArray): Identity {
            val k = X25519PrivateKeyParameters(priv, 0)
            return Identity(k.encoded, k.generatePublicKey().encoded)
        }
    }
}

/** 小写 hex 工具（帧内 fingerprint/tokenId/sha256 都用它）。 */
object Hex {
    fun of(bytes: ByteArray): String = bytes.joinToString("") { b ->
        val v = b.toInt() and 0xff
        (if (v < 16) "0" else "") + Integer.toHexString(v)
    }

    fun parse(text: String): ByteArray {
        require(text.length % 2 == 0) { "hex 长度必须为偶数" }
        return ByteArray(text.length / 2) { i -> ((text[2 * i].digitToInt(16) shl 4) or text[2 * i + 1].digitToInt(16)).toByte() }
    }
}

/** AEAD 密文：12 字节 nonce + base64url(ct||tag)。 */
class Sealed(val nonce: ByteArray, val ciphertext: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is Sealed && nonce.contentEquals(other.nonce) && ciphertext.contentEquals(other.ciphertext)

    override fun hashCode(): Int = 31 * nonce.contentHashCode() + ciphertext.contentHashCode()

    val nonceB64: String get() = B64.encode(nonce)
    val ciphertextB64: String get() = B64.encode(ciphertext)

    companion object {
        fun fromB64(nonceB64: String, ctB64: String): Sealed = Sealed(B64.decode(nonceB64), B64.decode(ctB64))
    }
}

/**
 * 加密内核（ADR-02 §2.5.2 / §2.5.3 / §2.5.4）。
 *
 * 只做纯计算：X25519 4-DH、HKDF-SHA256 派生、AES-256-GCM 封装/解封、kPair、SAS、指纹。
 * 私钥只存在于内存（[Identity]），持久化由平台的 `KeyProtector` 负责。
 *
 * @param key 本实例使用的 AEAD 密钥（kSession 或 kPair）；实例无状态、线程安全。
 */
class CryptoBox(private val key: ByteArray) {

    init {
        require(key.size == 32) { "AEAD 密钥必须为 32 字节（AES-256）" }
    }

    /** 加密：每次生成随机 12 字节 nonce，返回 ct||tag（16 字节 tag）。 */
    fun seal(plain: ByteArray, aad: ByteArray): Sealed {
        val nonce = ByteArray(NONCE_LEN).also { RNG.nextBytes(it) }
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec(), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(aad)
        val out = cipher.doFinal(plain)
        return Sealed(nonce, out)
    }

    /** 解密：nonce/长度/tag 任一不合法都收敛为 E2004（不泄露具体原因）。 */
    fun open(sealed: Sealed, aad: ByteArray): ByteArray {
        if (sealed.nonce.size != NONCE_LEN || sealed.ciphertext.size < TAG_LEN) {
            throw ProtocolException(ErrorCodes.E_AEAD_FAILED)
        }
        return try {
            val cipher = Cipher.getInstance(AES_GCM)
            cipher.init(Cipher.DECRYPT_MODE, keySpec(), GCMParameterSpec(TAG_BITS, sealed.nonce))
            cipher.updateAAD(aad)
            cipher.doFinal(sealed.ciphertext)
        } catch (e: java.security.GeneralSecurityException) {
            throw ProtocolException(ErrorCodes.E_AEAD_FAILED, cause = e)
        }
    }

    private fun keySpec() = javax.crypto.spec.SecretKeySpec(key, "AES")

    companion object {
        const val NONCE_LEN = 12
        const val TAG_LEN = 16
        const val TAG_BITS = 128
        const val KEY_LEN = 32
        private const val AES_GCM = "AES/GCM/NoPadding"
        private val RNG = SecureRandom()

        /** 会话密钥派生信息串。 */
        const val INFO_SESSION = "erci/session/v1"
        /** 配对密钥派生信息串。 */
        const val INFO_PAIR = "erci/pair/v1"
        /** SAS 派生信息串。 */
        const val INFO_SAS = "erci/pair/sas/v1"

        /** 生成长期身份密钥对。 */
        fun newIdentity(): Identity = newEphemeral()

        /** 生成临时密钥对。 */
        fun newEphemeral(): Identity {
            val priv = X25519PrivateKeyParameters(RNG)
            return Identity(priv.encoded, priv.generatePublicKey().encoded)
        }

        /** 由 32 字节私钥恢复密钥对（测试/持久化恢复用）。 */
        fun keyPairFromPrivate(priv: ByteArray): Identity = Identity.fromPrivate(priv)

        /** 单次 X25519；输出全零（低阶点）直接拒绝。 */
        fun dh(priv: ByteArray, peerPub: ByteArray): ByteArray {
            require(priv.size == 32 && peerPub.size == 32) { "X25519 密钥必须为 32 字节" }
            val out = ByteArray(32)
            X25519PrivateKeyParameters(priv, 0).generateSecret(X25519PublicKeyParameters(peerPub, 0), out, 0)
            if (out.all { it.toInt() == 0 }) throw ProtocolException(ErrorCodes.E_IDENTITY_MISMATCH, "全零共享密钥已拒绝")
            return out
        }

        /**
         * 4-DH 会话密钥（ADR-02 §2.5.2）。
         *
         * ikm = DH1||DH2||DH3||DH4（各 32 字节），顺序由 [role] 决定：
         * initiator: eph×peerEph, static×peerEph, eph×peerStatic, static×peerStatic
         * listener : eph×peerEph, eph×peerStatic, static×peerEph, static×peerStatic
         */
        fun sessionKey(
            role: Role,
            myStatic: Identity,
            myEph: Identity,
            peerStaticPub: ByteArray,
            peerEphPub: ByteArray,
            salt: ByteArray,
        ): ByteArray {
            val dh1 = dh(myEph.priv, peerEphPub)
            val dh2: ByteArray
            val dh3: ByteArray
            if (role == Role.INITIATOR) {
                dh2 = dh(myStatic.priv, peerEphPub)
                dh3 = dh(myEph.priv, peerStaticPub)
            } else {
                dh2 = dh(myEph.priv, peerStaticPub)
                dh3 = dh(myStatic.priv, peerEphPub)
            }
            val dh4 = dh(myStatic.priv, peerStaticPub)
            val ikm = concat(dh1, dh2, dh3, dh4)
            return hkdf(ikm, salt, INFO_SESSION.toByteArray(), 32)
        }

        /** kPair = HKDF(ECDH(static, peerStatic), salt=SHA-256(token), info="erci/pair/v1")。 */
        fun pairKey(myStatic: Identity, peerStaticPub: ByteArray, token: String): ByteArray {
            val ecdh = dh(myStatic.priv, peerStaticPub)
            return hkdf(ecdh, sha256(token.toByteArray(Charsets.UTF_8)), INFO_PAIR.toByteArray(), 32)
        }

        /** SAS：6 位十进制，由 BE(HKDF(kPair,info="erci/pair/sas/v1",L=4)) mod 10^6 左补零。 */
        fun sas(pairKey: ByteArray): String {
            val raw = hkdf(pairKey, null, INFO_SAS.toByteArray(), 4)
            var v = 0L
            for (b in raw) v = (v shl 8) or (b.toLong() and 0xff)
            return (v % 1_000_000).toString().padStart(Protocol.SAS_LENGTH, '0')
        }

        /** 指纹 = SHA-256(staticPub) 前 8 字节 hex。 */
        fun fingerprint(staticPub: ByteArray): String = sha256(staticPub).copyOf(8).let(Hex::of)

        /** tokenId = SHA-256(token) 前 8 字节 hex（16 字符；ADR §2.5.4「16 字符」的落法）。 */
        fun tokenId(token: String): String = sha256(token.toByteArray(Charsets.UTF_8)).copyOf(8).let(Hex::of)

        /**
         * 配对证明：HMAC-SHA256(key=UTF-8(token), msg="req|"+pairNonce+"|"+deviceId+"|"+staticPub+"|"+ephPub)。
         * 公钥按 base64url 字符串参与拼接（与 `PairRequest` 字段序列一致）。
         */
        fun proof(
            token: String,
            pairNonce: ByteArray,
            deviceId: String,
            staticPub: ByteArray,
            ephPub: ByteArray,
        ): ByteArray {
            val msg = "req|" + B64.encode(pairNonce) + "|" + deviceId + "|" + B64.encode(staticPub) + "|" + B64.encode(ephPub)
            return hmacSha256(token.toByteArray(Charsets.UTF_8), msg.toByteArray(Charsets.UTF_8))
        }

        /** 恒定时间比较（proof/sha 校验用）。 */
        fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean =
            MessageDigest.isEqual(a, b)

        fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

        fun sha256Hex(bytes: ByteArray): String = Hex.of(sha256(bytes))

        fun hmacSha256(key: ByteArray, msg: ByteArray): ByteArray {
            val mac = HMac(SHA256Digest())
            mac.init(KeyParameter(key))
            mac.update(msg, 0, msg.size)
            val out = ByteArray(mac.macSize)
            mac.doFinal(out, 0)
            return out
        }

        /** HKDF-SHA256（RFC 5869）：salt 为 null 时用 32 个 0x00（等价于无盐）。 */
        fun hkdf(ikm: ByteArray, salt: ByteArray?, info: ByteArray, length: Int): ByteArray {
            val effSalt = salt ?: ByteArray(32)
            val gen = HKDFBytesGenerator(SHA256Digest())
            gen.init(HKDFParameters(ikm, effSalt, info))
            val out = ByteArray(length)
            gen.generateBytes(out, 0, length)
            return out
        }

        private fun concat(vararg parts: ByteArray): ByteArray {
            val out = ByteArray(parts.sumOf { it.size })
            var off = 0
            for (p in parts) {
                System.arraycopy(p, 0, out, off, p.size)
                off += p.size
            }
            return out
        }
    }
}

