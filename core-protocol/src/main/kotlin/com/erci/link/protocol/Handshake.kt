package com.erci.link.protocol

import java.security.SecureRandom

/** 本端静态资料（握手/配对时展示给对方，不含密钥）。 */
data class LocalProfile(
    val deviceId: String,
    val name: String,
    val platform: Platform,
    val appVersion: String,
)

/** 监听方为一次会话生成的常量（`hello.ack` 下发）。 */
class SessionIds(
    /** 32 位小写 hex。 */
    val sessionId: String,
    /** 32 字节，配对 proof 绑定用。 */
    val pairNonce: ByteArray,
    /** 32 字节，kSession 派生盐。 */
    val sessionSalt: ByteArray,
)

/** 配对凭据样式（ADR-02 §2.5.4：二维码 120s / 6 位互联码 300s）。 */
enum class PairMode {
    QR,
    CODE,
}

/**
 * 一次性配对凭据：`token` 只留在桌面内存里**不上线**，对外只发不可逆的 [id]。
 */
data class PairToken(
    val value: String,
    val mode: PairMode,
    val createdAt: Long,
    val ttlMs: Long,
) {
    /** SHA-256(token)[0..<16] hex，随 `pair.request.tokenId` 上线。 */
    val id: String get() = CryptoBox.tokenId(value)
}

/** 信任判定结果。 */
data class TrustDecision(
    val trusted: Boolean,
    /** 命中的 pin（未命中为 null）。 */
    val pin: TrustedPeer?,
) {
    // cyc：TrustedPeer 是 @Serializable data class，无引用环
}

/**
 * 握手与配对的状态机（纯函数，无 IO、无协程；ADR-02 §2.4.8 / §2.5.4）。
 *
 * 会话驱动（真正的 hello→hello.ack→pair.request→pair.confirm 循环、超时、重连、心跳）
 * 由 `:app-desktop` 的 `PeerClient`/`PeerServer` 实现负责；这里只给出双方必须一致的
 * 构造、校验、密钥派生与判定规则，保证两个平台算出的字节完全相同。
 */
object Handshake {

    /**
     * 生成会话常量：[sessionId] 32 hex；[pairNonce]/[sessionSalt] 各 32 字节随机。
     */
    fun newSessionIds(
        random: SecureRandom = SecureRandom(),
    ): SessionIds = SessionIds(
        sessionId = randomHex(32, random),
        pairNonce = randomBytes(32, random),
        sessionSalt = randomBytes(32, random),
    )

    /** 构造 `hello`（明文帧）。 */
    fun hello(
        profile: LocalProfile,
        identity: Identity,
        eph: Identity,
        role: Role,
        ts: Long = SystemClock.nowMs(),
        caps: List<String> = Caps.DEFAULT,
    ): Hello = Hello(
        deviceId = profile.deviceId,
        name = profile.name,
        platform = profile.platform,
        appVersion = profile.appVersion,
        protocol = Protocol.VERSION,
        fingerprint = CryptoBox.fingerprint(identity.pub),
        staticPub = B64.encode(identity.pub),
        ephPub = B64.encode(eph.pub),
        role = role,
        caps = caps,
    )

    /**
     * 构造 `hello.ack`（明文帧，回给 initiator）。
     *
     * @param trusted 先 [evaluateTrust]，再把 `decision.trusted` 传进来；`confirmPending` 一律 false。
     */
    fun helloAck(
        profile: LocalProfile,
        identity: Identity,
        eph: Identity,
        ids: SessionIds,
        peer: Hello,
        trusted: Boolean,
        ts: Long = SystemClock.nowMs(),
        caps: List<String> = Caps.DEFAULT,
    ): HelloAck {
        validateHello(peer, expectedPeerRole = Role.INITIATOR)
        return HelloAck(
            deviceId = profile.deviceId,
            name = profile.name,
            platform = profile.platform,
            appVersion = profile.appVersion,
            protocol = Protocol.VERSION,
            fingerprint = CryptoBox.fingerprint(identity.pub),
            staticPub = B64.encode(identity.pub),
            ephPub = B64.encode(eph.pub),
            sessionId = ids.sessionId,
            serverTs = ts,
            pairNonce = B64.encode(ids.pairNonce),
            sessionSalt = B64.encode(ids.sessionSalt),
            trusted = trusted,
            role = Role.LISTENER,
            caps = capsIntersection(caps, peer.caps),
        )
    }

    /**
     * 逐条校验对端 `hello`/`hello.ack`（ADR-02 §2.5.4 表第一行）。
     *
     * 不校验 `ts`（bootstrap 帧豁免，§2.5.6）；失败抛 [ProtocolException]。
     */
    fun validateHello(hello: Hello, expectedPeerRole: Role) {
        if (hello.protocol !in Protocol.ACCEPTED_VERSIONS) throw ProtocolException(ErrorCodes.E_VERSION_UNSUPPORTED)
        if (hello.role != expectedPeerRole) {
            throw ProtocolException(ErrorCodes.E_CODEC, "角色不匹配：期望 $expectedPeerRole，收到 ${hello.role}")
        }
        if (!DEVICE_ID_RE.matches(hello.deviceId)) {
            throw ProtocolException(ErrorCodes.E_CODEC, "deviceId 必须是 32 位小写 hex")
        }
        val staticPub = decodeKey(hello.staticPub, "staticPub")
        val ephPub = decodeKey(hello.ephPub, "ephPub")
        if (hello.fingerprint != CryptoBox.fingerprint(staticPub)) {
            throw ProtocolException(ErrorCodes.E_CODEC, "fingerprint 与 staticPub 不一致")
        }
        if (ephPub.size != 32) throw ProtocolException(ErrorCodes.E_CODEC, "ephPub 必须 32 字节")
    }

    /**
     * 用本地信任库判定对端身份（ADR-02 §2.5.4 重连校验）：
     * `state==trusted && pin 完整` → true；`confirmPending`/无记录 → false。
     *
     * pin 存在但公钥/指纹不一致 → E2001（身份变化，必须重新配对）。
     */
    suspend fun evaluateTrust(hello: Hello, store: TrustStore?): TrustDecision {
        val pin = store?.find(hello.deviceId)
            ?: return TrustDecision(trusted = false, pin = null)
        val recordedPub = try {
            B64.decode(pin.staticPub)
        } catch (_: IllegalArgumentException) {
            throw ProtocolException(ErrCode.E2001, "pin.staticPub 损坏")
        }
        val currentPub = decodeKey(hello.staticPub, "staticPub")
        if (!CryptoBox.constantTimeEquals(recordedPub, currentPub) ||
            pin.fingerprint != hello.fingerprint
        ) {
            throw ProtocolException(ErrCode.E2001)
        }
        val complete = pin.pairId.isNotEmpty() && pin.deviceId.isNotEmpty()
        val trusted = pin.status == PeerStatus.TRUSTED && complete
        return TrustDecision(trusted = trusted, pin = pin)
    }

    /** caps 取交集（ADR-02 §2.4.8：双向取交、未知位忽略）。 */
    fun capsIntersection(local: List<String>, peer: List<String>): List<String> =
        Caps.intersect(local, peer).toList()

    /** 4-DH → kSession（入参均为字节，避免调用方各写一遍 base64）。 */
    fun deriveSessionKey(
        role: Role,
        identity: Identity,
        eph: Identity,
        peerStaticPub: ByteArray,
        peerEphPub: ByteArray,
        sessionSalt: ByteArray,
    ): ByteArray = CryptoBox.sessionKey(role, identity, eph, peerStaticPub, peerEphPub, sessionSalt)

    /** 便捷版：直接用 `hello`/`hello.ack` 的 base64url 字段与 `hello.ack.sessionSalt`。 */
    fun deriveSessionKey(
        role: Role,
        identity: Identity,
        eph: Identity,
        peerStaticPubB64: String,
        peerEphPubB64: String,
        sessionSaltB64: String,
    ): ByteArray = deriveSessionKey(
        role = role,
        identity = identity,
        eph = eph,
        peerStaticPub = decodeKey(peerStaticPubB64, "peerStaticPub"),
        peerEphPub = decodeKey(peerEphPubB64, "peerEphPub"),
        sessionSalt = decodeKey(sessionSaltB64, "sessionSalt"),
    )

    /** kPair = HKDF(ECDH(staticA, staticB), salt=SHA-256(token))（ADR-02 §2.5.4）。 */
    fun pairKey(identity: Identity, peerStaticPubB64: String, token: String): ByteArray =
        CryptoBox.pairKey(identity, decodeKey(peerStaticPubB64, "peerStaticPub"), token)

    /** 6 位 SAS；`pair.request.sasHint` 与桌面 UI 显示的码都用它。 */
    fun sas(identity: Identity, peerStaticPubB64: String, token: String): String =
        CryptoBox.sas(pairKey(identity, peerStaticPubB64, token))

    /**
     * 构造 `pair.confirm`（密文帧，**唯一**用 kPair 加密、seq 免填的帧，ADR-02 §2.5.4 ADF-05）。
     */
    fun pairConfirmFrame(
        ids: SessionIds,
        kPair: ByteArray,
        payload: PairConfirmPayload,
        ts: Long = SystemClock.nowMs(),
    ): Frame {
        val codec = ProtocolCodec()
        val bare = Frame(
            v = Protocol.VERSION,
            type = MsgType.PAIR_CONFIRM,
            id = Ulid.newId(),
            ts = ts,
            sid = ids.sessionId,
            seq = null,
        )
        return codec.seal(bare, codec.encodeEnvelope(MsgType.PAIR_CONFIRM, payload), kPair)
    }

    /**
     * 手机侧解 `pair.confirm`：kPair 解不开 → E2004；`ok=false`/指纹或 SAS 不一致 → E2004（不落 pin）。
     */
    fun readPairConfirm(
        frame: Frame,
        kPair: ByteArray,
        selfDeviceId: String,
        selfStaticPubB64: String,
        expectedDesktopDeviceId: String,
        expectedDesktopStaticPubB64: String,
    ): PairConfirmPayload {
        if (frame.type != MsgType.PAIR_CONFIRM) throw ProtocolException(ErrorCodes.E_CODEC, "不是 pair.confirm")
        val codec = ProtocolCodec()
        val obj = codec.open(frame, kPair)
        val payload = try {
            codec.decodePayload(MsgType.PAIR_CONFIRM, obj, PairConfirmPayload::class)
        } catch (e: ProtocolException) {
            throw ProtocolException(ErrCode.E2004, "pair.confirm 载荷无法解析", cause = e)
        }
        if (!payload.ok) throw ProtocolException(ErrCode.E2004, "pair.confirm 拒绝")
        val sas = CryptoBox.sas(kPair)
        if (payload.sas != sas) throw ProtocolException(ErrCode.E2004, "SAS 不一致")
        if (payload.desktopDeviceId != expectedDesktopDeviceId ||
            payload.desktopStaticPub != expectedDesktopStaticPubB64
        ) {
            throw ProtocolException(ErrCode.E2004, "桌面身份与本地记录不一致")
        }
        if (payload.phoneDeviceId != selfDeviceId || payload.phoneStaticPub != selfStaticPubB64) {
            throw ProtocolException(ErrCode.E2004, "pair.confirm 回显的本机身份不一致")
        }
        return payload
    }

    @Suppress("UNUSED_PARAMETER")
    private fun randomBytes(length: Int, random: SecureRandom): ByteArray =
        ByteArray(length).also { random.nextBytes(it) }

    private fun randomHex(length: Int, random: SecureRandom): String {
        val bytes = randomBytes(length / 2, random)
        return Hex.of(bytes)
    }

    private fun decodeKey(text: String, field: String): ByteArray {
        val bytes = try {
            B64.decode(text)
        } catch (_: IllegalArgumentException) {
            throw ProtocolException(ErrorCodes.E_CODEC, "$field 不是合法 base64url")
        }
        if (bytes.size != 32) throw ProtocolException(ErrorCodes.E_CODEC, "$field 必须 32 字节")
        return bytes
    }

    private val DEVICE_ID_RE = Regex("^[0-9a-f]{32}$")
}

/**
 * 桌面侧配对门卫：签发一次性 token、校验 `pair.request`、失败计数与冷却（ADR-02 §2.5.4/§2.5.9 T4）。
 *
 * 失败计数键 = `(源IP, tokenId)` 与 `(源IP, 桌面实例)`；≥5 次冷却 10 分钟（E2007）。
 */
class PairGate(
    private val clock: ProtocolClock = SystemClock,
    private val random: SecureRandom = SecureRandom(),
    private val maxFailures: Int = 5,
    private val cooldownMs: Long = 10 * 60_000L,
) {
    private class Attempt(var count: Int = 0, var cooldownUntil: Long = 0)

    private val tokens = ArrayList<PairToken>()
    private val attempts = HashMap<String, Attempt>()

    /** 签发二维码 token（256 位随机，120s）。 */
    fun issueQr(): PairToken = issue(PairMode.QR)

    /** 签发 6 位互联码（300s，安全性低于二维码）。 */
    fun issueCode(): PairToken = issue(PairMode.CODE)

    fun issue(mode: PairMode): PairToken {
        val value = when (mode) {
            PairMode.QR -> Hex.of(ByteArray(32).also { random.nextBytes(it) })
            PairMode.CODE -> String.format("%06d", random.nextInt(1_000_000))
        }
        val ttl = when (mode) {
            PairMode.QR -> QR_TTL_MS
            PairMode.CODE -> CODE_TTL_MS
        }
        val token = PairToken(value, mode, clock.nowMs(), ttl)
        tokens += token
        // 只保留最近几个未过期 token，避免内存膨胀
        while (tokens.size > MAX_TOKENS) tokens.removeAt(0)
        return token
    }

    /** 当前有效 token（最新签发且未过期）；没有则 null。 */
    fun current(now: Long = clock.nowMs()): PairToken? =
        tokens.lastOrNull()?.takeIf { now - it.createdAt <= it.ttlMs }

    /** 已签发但未过期的 token 列表（二维码与互联码可能并存）。 */
    fun active(now: Long = clock.nowMs()): List<PairToken> =
        tokens.filter { now - it.createdAt <= it.ttlMs }

    /** 用户取消/成功后作废全部未过期 token。 */
    fun burnAll() = tokens.clear()

    /**
     * 校验 `pair.request`。成功会消耗 token（一次性）。
     *
     * @param pairNonce 监听方本次连接生成的 nonce（`hello.ack.pairNonce`）。
     * @param desktopIdentity 桌面静态身份（算 kPair/SAS 用）。
     */
    fun check(
        req: PairRequest,
        sourceIp: String,
        desktopIdentity: Identity,
        pairNonce: ByteArray,
        now: Long = clock.nowMs(),
    ): PairCheck {
        val tokenKey = "$sourceIp|${req.tokenId}"
        val instanceKey = "$sourceIp|*"
        if (inCooldown(tokenKey, now) || inCooldown(instanceKey, now)) {
            return PairCheck.Rejected(ErrCode.E2007, attemptsLeft = 0)
        }

        val token = tokens.firstOrNull { it.id == req.tokenId }
        if (token == null) return fail(tokenKey, instanceKey, ErrCode.E2003, now)
        if (now - token.createdAt > token.ttlMs) return fail(tokenKey, instanceKey, ErrCode.E2002, now)

        val staticPub = decode(req.staticPub)
        val ephPub = decode(req.ephPub)
        if (staticPub == null || ephPub == null) return fail(tokenKey, instanceKey, ErrCode.E2003, now)
        if (allZero(staticPub) || allZero(ephPub)) return fail(tokenKey, instanceKey, ErrCode.E2003, now)
        if (req.fingerprint != CryptoBox.fingerprint(staticPub)) {
            return fail(tokenKey, instanceKey, ErrCode.E2003, now)
        }

        val expected = CryptoBox.proof(token.value, pairNonce, req.deviceId, staticPub, ephPub)
        val given = try {
            B64.decode(req.proof)
        } catch (_: IllegalArgumentException) {
            null
        }
        if (given == null || !CryptoBox.constantTimeEquals(expected, given)) {
            return fail(tokenKey, instanceKey, ErrCode.E2003, now)
        }

        val sas = CryptoBox.sas(CryptoBox.pairKey(desktopIdentity, staticPub, token.value))
        if (req.sasHint != null && req.sasHint != sas) {
            return fail(tokenKey, instanceKey, ErrCode.E2003, now)
        }

        tokens.remove(token)
        reset(tokenKey)
        reset(instanceKey)
        return PairCheck.Accepted(token, attemptsLeft = maxFailures)
    }

    /** 清理过期的失败计数（避免无限增长）。 */
    fun prune(now: Long = clock.nowMs()) {
        val iterator = attempts.values.iterator()
        while (iterator.hasNext()) {
            val attempt = iterator.next()
            if (attempt.count == 0 && attempt.cooldownUntil > 0 && now > attempt.cooldownUntil) iterator.remove()
        }
    }

    private fun inCooldown(key: String, now: Long): Boolean {
        val attempt = attempts[key] ?: return false
        return now < attempt.cooldownUntil
    }

    private fun reset(key: String) {
        attempts.remove(key)
    }

    private fun fail(tokenKey: String, instanceKey: String, code: Int, now: Long): PairCheck.Rejected {
        val a = bump(tokenKey, now)
        val b = bump(instanceKey, now)
        val left = (maxFailures - maxOf(a.count, b.count)).coerceAtLeast(0)
        return PairCheck.Rejected(code, attemptsLeft = left)
    }

    private fun bump(key: String, now: Long): Attempt {
        val attempt = attempts.getOrPut(key) { Attempt() }
        attempt.count += 1
        if (attempt.count >= maxFailures) attempt.cooldownUntil = now + cooldownMs
        return attempt
    }

    private fun decode(text: String): ByteArray? = try {
        B64.decode(text).takeIf { it.size == 32 }
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun allZero(bytes: ByteArray): Boolean = bytes.all { it == 0.toByte() }

    companion object {
        const val QR_TTL_MS: Long = 120_000
        const val CODE_TTL_MS: Long = 300_000
        const val MAX_TOKENS: Int = 3
    }
}

/** `PairGate.check` 的判定结果。 */
sealed interface PairCheck {
    /** 凭据有效；`kPair`/SAS 由调用方按 [token] 派生。 */
    data class Accepted(val token: PairToken, val attemptsLeft: Int) : PairCheck

    /** 拒绝；`attemptsLeft` 供 `pair.reject` 回显。 */
    data class Rejected(val code: Int, val attemptsLeft: Int) : PairCheck
}

/**
 * 桌面侧 NR-04 三阶段 pin 状态机（ADR-02 §2.5.4）：
 * confirmPending → commit（10s 内首个可解密帧）→ 否则 rollback。
 *
 * 只管理内存状态；落盘/删除由调用方用 [TrustStore] 执行。
 */
class PairPinTracker(
    private val clock: ProtocolClock = SystemClock,
    private val confirmWindowMs: Long = 10_000L,
) {
    private class Pending(val pin: TrustedPeer, val deadline: Long)

    private val pending = LinkedHashMap<String, Pending>()

    /** 阶段 1：用户确认 SAS 后立即登记，返回应写入的 confirmPending 记录。 */
    fun stage(pin: TrustedPeer, now: Long = clock.nowMs()): TrustedPeer {
        val staged = pin.copy(status = PeerStatus.CONFIRM_PENDING, lastSeenAt = now)
        pending[pin.pairId] = Pending(staged, now + confirmWindowMs)
        return staged
    }

    /** 阶段 2：10s 内收到可用 kSession 解开的帧 → 转 trusted；超期/不存在返回 null。 */
    fun commit(pairId: String, now: Long = clock.nowMs()): TrustedPeer? {
        val p = pending[pairId] ?: return null
        pending.remove(pairId)
        if (now > p.deadline) return null
        return p.pin.copy(status = PeerStatus.TRUSTED, lastSeenAt = now)
    }

    /** 阶段 3：超时/拒绝/解密失败 → 撤掉 pending，返回被删记录（调用方从信任库删除）。 */
    fun rollback(pairId: String): TrustedPeer? = pending.remove(pairId)?.pin

    /** 扫描到期项：返回应回滚（从信任库删除）的记录。 */
    fun expire(now: Long = clock.nowMs()): List<TrustedPeer> {
        val due = pending.values.filter { now > it.deadline }.map { it.pin }
        if (due.isNotEmpty()) {
            pending.entries.removeIf { now > it.value.deadline }
        }
        return due
    }

    fun isPending(pairId: String): Boolean = pending.containsKey(pairId)

    fun pendingCount(): Int = pending.size

    fun clear() = pending.clear()
}
