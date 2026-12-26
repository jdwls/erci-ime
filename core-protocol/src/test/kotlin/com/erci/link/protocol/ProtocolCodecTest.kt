package com.erci.link.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * 编解码往返 + ADR-02 §2.4.2 九条不变量逐条验证 + AAD 规范串固定向量。
 */
class ProtocolCodecTest {

    private val sessionKey = ByteArray(32) { 5 }

    private fun keyedCodec(): ProtocolCodec = ProtocolCodec(keyResolver = { sessionKey })

    private fun assertCode(code: Int, block: () -> Unit) {
        val e = assertThrows(ProtocolException::class.java) { block() }
        assertEquals(code, e.code, "期望错误码 $code，实际 ${e.code}（${e.message}）")
    }

    // ---------------- 九条不变量 ----------------

    @Test
    fun `不变量1 payload 与 ct 恰有一个`() {
        val codec = Fixtures.codec()
        assertCode(ErrorCodes.E_CODEC) {
            codec.encodeFrame(Fixtures.plainFrame(MsgType.CLIPBOARD_ACK, null))
        }
        val both = Fixtures.sealedFrame(keyedCodec(), sessionKey, Fixtures.helloJson())
        assertCode(ErrorCodes.E_CODEC) {
            codec.encodeFrame(both.copy(payload = Fixtures.helloJson()))
        }
    }

    @Test
    fun `不变量2 明文类型禁止加密`() {
        val codec = keyedCodec()
        val hello = Fixtures.plainFrame(MsgType.HELLO, Fixtures.helloJson())
        val sealed = codec.seal(hello, Fixtures.helloJson(), sessionKey)
        assertCode(ErrorCodes.E_PLAINTEXT_FORBIDDEN) { codec.encodeFrame(sealed) }
    }

    @Test
    fun `不变量3 密文类型必须携带 nonce 与 seq 且禁止内嵌 payload`() {
        val codec = keyedCodec()
        val ok = Fixtures.sealedFrame(codec, sessionKey, Fixtures.helloJson())
        val frame = codec.decodeFrame(codec.encodeFrame(ok))
        assertNotNull(frame.nonce)
        assertNull(frame.payload)

        assertCode(ErrorCodes.E_PLAINTEXT_FORBIDDEN) {
            codec.encodeFrame(Fixtures.plainFrame(MsgType.CLIPBOARD_PUSH, Fixtures.helloJson()))
        }
        assertCode(ErrorCodes.E_CODEC) { codec.encodeFrame(ok.copy(nonce = null)) }
        assertCode(ErrorCodes.E_CODEC) { codec.encodeFrame(ok.copy(seq = null)) }
    }

    @Test
    fun `不变量3 例外——pair-confirm 免 seq`() {
        val codec = keyedCodec()
        val frame = Fixtures.sealedFrame(codec, sessionKey, Fixtures.helloJson(), type = MsgType.PAIR_CONFIRM)
        val decoded = codec.decodeFrame(codec.encodeFrame(frame.copy(seq = null)))
        assertNull(decoded.seq)
        assertEquals(MsgType.PAIR_CONFIRM, decoded.type)
    }

    @Test
    fun `不变量4 协议版本未知即拒`() {
        val frame = Fixtures.plainFrame(MsgType.HELLO, Fixtures.helloJson()).copy(v = 2)
        assertCode(ErrorCodes.E_VERSION_UNSUPPORTED) { Fixtures.codec().encodeFrame(frame) }
    }

    @Test
    fun `不变量5 帧大小上限 512KiB`() {
        val codec = Fixtures.codec()
        val big = JsonObject(mapOf("text" to JsonPrimitive("x".repeat(Protocol.MAX_WS_FRAME + 1024))))
        val frame = Fixtures.plainFrame(MsgType.CLIPBOARD_PUSH, big)
        // 明文帧会被类型规则拦下（E1007）；改用合法密文信封 + 超大体量 ct 验证真实体积检查
        val sealed = Fixtures.sealedFrame(Fixtures.codec(), sessionKey, Fixtures.helloJson())
            .copy(ct = Fixtures.b64(ByteArray(Protocol.MAX_WS_FRAME + 1024) { 7 }))
        assertCode(ErrorCodes.E_FRAME_TOO_LARGE) { codec.encodeFrame(sealed) }
    }

    @Test
    fun `不变量5 超限原始文本在解码端同样被拒`() {
        val codec = Fixtures.codec()
        val text = "{" + "a".repeat(Protocol.MAX_WS_FRAME + 1) + "}"
        assertCode(ErrorCodes.E_FRAME_TOO_LARGE) { codec.decodeFrame(text) }
    }

    @Test
    fun `不变量6 会话内序号只增不减`() {
        val codec = keyedCodec()
        val guard = ReplayGuard(SystemClock)
        val sid = "abcdefabcdefabcdefabcdefabcdefab"
        guard.reset(sid)

        val f1 = Fixtures.sealedFrame(codec, sessionKey, Fixtures.helloJson(), sid = sid, seq = 5)
        codec.decodeFrame(codec.encodeFrame(f1), guard)

        val rollback = Fixtures.sealedFrame(codec, sessionKey, Fixtures.helloJson(), sid = sid, seq = 5)
        assertCode(ErrorCodes.E_REPLAY_OR_SKEW) { codec.decodeFrame(codec.encodeFrame(rollback), guard) }

        val f2 = Fixtures.sealedFrame(codec, sessionKey, Fixtures.helloJson(), sid = sid, seq = 6)
        assertEquals(6L, codec.decodeFrame(codec.encodeFrame(f2), guard).seq)
    }

    @Test
    fun `不变量7 重复 id 返回缓存应答`() {
        val codec = keyedCodec()
        val guard = ReplayGuard(SystemClock)
        val frame = Fixtures.sealedFrame(codec, sessionKey, Fixtures.helloJson())
        guard.reset(frame.sid!!)
        val text = codec.encodeFrame(frame)

        codec.decodeFrame(text, guard)
        val reply = JsonObject(mapOf("applied" to JsonPrimitive(true)))
        guard.rememberReply(frame.id, reply)

        val dup = assertThrows(DuplicateFrameException::class.java) { codec.decodeFrame(text, guard) }
        assertEquals(frame.id, dup.id)
        assertEquals(reply, dup.cachedReply)
    }

    @Test
    fun `不变量8 时间戳窗口 30s，握手帧例外`() {
        val codec = Fixtures.codec()
        val old = SystemClock.nowMs() - Protocol.TS_WINDOW_MS - 5_000
        val push = Fixtures.sealedFrame(codec, sessionKey, Fixtures.helloJson(), ts = old)
        assertCode(ErrorCodes.E_REPLAY_OR_SKEW) { codec.decodeFrame(codec.encodeFrame(push), null) }

        val hello = Fixtures.plainFrame(MsgType.HELLO, Fixtures.helloJson(), ts = old)
        assertEquals(MsgType.HELLO, codec.decodeFrame(codec.encodeFrame(hello)).type)
    }

    @Test
    fun `不变量9 密文帧 nonce 注册表查重`() {
        val codec = keyedCodec()
        val guard = ReplayGuard(SystemClock)
        val sid = "abcdefabcdefabcdefabcdefabcdefab"
        guard.reset(sid)

        val nonce = B64.encode(ByteArray(12) { 1 })
        val a = Fixtures.sealedFrame(codec, sessionKey, Fixtures.helloJson(), sid = sid, seq = 1).copy(nonce = nonce)
        codec.decodeFrame(codec.encodeFrame(a), guard)

        val b = Fixtures.sealedFrame(codec, sessionKey, Fixtures.helloJson(), sid = sid, seq = 2).copy(nonce = nonce)
        assertCode(ErrorCodes.E_AEAD_FAILED) { codec.decodeFrame(codec.encodeFrame(b), guard) }
    }

    // ---------------- 其他结构校验 ----------------

    @Test
    fun `AAD 规范串固定向量`() {
        val codec = Fixtures.codec()
        val f1 = Frame(
            v = 1,
            type = MsgType.CLIPBOARD_PUSH,
            id = "01ARZ3NDEKTSV4RRFFQ69G5FAV",
            ts = 1_700_000_000_000,
            sid = "0123456789abcdef0123456789abcdef",
            seq = 5,
        )
        assertEquals(
            "1|clipboard.push|01ARZ3NDEKTSV4RRFFQ69G5FAV|1700000000000|0123456789abcdef0123456789abcdef|5",
            codec.aadOf(f1).decodeToString(),
        )
        val f2 = Fixtures.plainFrame(MsgType.HELLO, null)
        assertEquals("1|hello|${f2.id}|${f2.ts}||", codec.aadOf(f2).decodeToString())
    }

    @Test
    fun `明文 hello 编解码往返`() {
        val codec = Fixtures.codec()
        val hello = Fixtures.helloJson()
        val frame = Fixtures.plainFrame(MsgType.HELLO, hello)
        val decoded = codec.decodeFrame(codec.encodeFrame(frame))
        assertEquals(hello, decoded.payload)
        val msg = codec.decodePayload(MsgType.HELLO, decoded.payload!!, Hello::class)
        assertEquals(Fixtures.DESKTOP_ID, msg.deviceId)
        assertEquals(Role.INITIATOR, msg.role)
    }

    @Test
    fun `密文帧编解码往返并可 open`() {
        val codec = keyedCodec()
        val payload = codec.encodeEnvelope(MsgType.CLIPBOARD_ACK, ClipboardAck(itemId = "01ARZ3NDEKTSV4RRFFQ69G5FAV", applied = true))
        val frame = Fixtures.sealedFrame(codec, sessionKey, payload)
        val decoded = codec.decodeFrame(codec.encodeFrame(frame))
        assertEquals(frame.nonce, decoded.nonce)
        assertEquals(frame.ct, decoded.ct)
        assertEquals(payload, codec.open(decoded, sessionKey))
        val ack = codec.decodePayload(MsgType.CLIPBOARD_ACK, codec.open(decoded, sessionKey), ClipboardAck::class)
        assertEquals(true, ack.applied)
    }

    @Test
    fun `未知类型与非法 nonce`() {
        val codec = Fixtures.codec()
        assertCode(ErrorCodes.E_UNKNOWN_TYPE) {
            codec.encodeFrame(Fixtures.plainFrame("foo.bar", Fixtures.helloJson()))
        }
        val frame = Fixtures.sealedFrame(keyedCodec(), sessionKey, Fixtures.helloJson())
        assertCode(ErrorCodes.E_CODEC) { Fixtures.codec().encodeFrame(frame.copy(nonce = "abc")) }
    }

    @Test
    fun `密文帧在无密钥时会话层拒收 E1006`() {
        val sealed = Fixtures.sealedFrame(keyedCodec(), sessionKey, Fixtures.helloJson())
        val text = keyedCodec().encodeFrame(sealed)
        assertCode(ErrorCodes.E_NOT_SECURED) { Fixtures.codec().decodeFrame(text) }
    }

    @Test
    fun `sid 不属于本会话即拒 E1005`() {
        val codec = keyedCodec()
        val guard = ReplayGuard(SystemClock)
        guard.reset("abcdefabcdefabcdefabcdefabcdefab")
        val frame = Fixtures.sealedFrame(codec, sessionKey, Fixtures.helloJson(), sid = "0123456789abcdef0123456789abcdef")
        assertCode(ErrorCodes.E_SESSION_UNKNOWN) { codec.decodeFrame(codec.encodeFrame(frame), guard) }
    }

    @Test
    fun `剪贴板文本超 256KiB 拒 E3001`() {
        val codec = Fixtures.codec()
        val payload = JsonObject(
            mapOf(
                "itemId" to JsonPrimitive("01ARZ3NDEKTSV4RRFFQ69G5FAV"),
                "kind" to JsonPrimitive("text"),
                "origin" to JsonPrimitive(Fixtures.DESKTOP_ID),
                "hash" to JsonPrimitive("00"),
                "size" to JsonPrimitive(Protocol.CLIP_INLINE_MAX + 1),
                "text" to JsonPrimitive("x".repeat(Protocol.CLIP_INLINE_MAX + 1)),
                "copiedAt" to JsonPrimitive(SystemClock.nowMs()),
            ),
        )
        val sid = "0123456789abcdef0123456789abcdef"
        assertCode(ErrorCodes.E_CLIP_TOO_LARGE) {
            codec.seal(Fixtures.plainFrame(MsgType.CLIPBOARD_PUSH, null, sid = sid, seq = 1), payload, sessionKey)
        }
    }

    @Test
    fun `未知字段与缺字段都拒 E1004`() {
        val codec = Fixtures.codec()
        val base = codec.encodeFrame(Fixtures.plainFrame(MsgType.HELLO, Fixtures.helloJson()))
        val obj = Json.parseToJsonElement(base).jsonObject
        assertCode(ErrorCodes.E_CODEC) {
            codec.decodeFrame(JsonObject(obj + ("extraField" to JsonPrimitive(1))).toString())
        }
        assertCode(ErrorCodes.E_CODEC) { codec.decodeFrame(JsonObject(obj - "id").toString()) }
    }

    @Test
    fun `ULID 为 26 字符且时间戳可单调`() {
        val clock = FixedClock(1_700_000_000_000)
        val a = Ulid.newId(clock)
        clock.advance(1)
        val b = Ulid.newId(clock)
        assertEquals(26, a.length)
        assertEquals(26, b.length)
        assert(a < b)
    }
}
