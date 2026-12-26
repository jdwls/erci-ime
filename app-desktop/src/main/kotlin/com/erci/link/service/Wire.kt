package com.erci.link.service

import com.erci.link.Log
import com.erci.link.protocol.DuplicateFrameException
import com.erci.link.protocol.ErrorCodes
import com.erci.link.protocol.Frame
import com.erci.link.protocol.LocalProfile
import com.erci.link.protocol.MsgType
import com.erci.link.protocol.Ping
import com.erci.link.protocol.Pong
import com.erci.link.protocol.Protocol
import com.erci.link.protocol.ProtocolCodec
import com.erci.link.protocol.ProtocolException
import com.erci.link.protocol.ReplayGuard
import com.erci.link.protocol.SystemClock
import com.erci.link.protocol.TransportLink
import com.erci.link.protocol.Ulid
import java.io.Closeable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/**
 * 一条连接上的线协议封装（ADR §2.4.2/§2.4.3）：帧构造、加密、解码准入、心跳应答与时钟校正。
 *
 * 加密/分帧/预算全部交给 `:core-protocol` 的 [ProtocolCodec]；本类只决定「用哪把钥匙、seq 怎么涨」，
 * 并把解码后的帧通过单一 channel 交给握手或会话（同一时刻只有一个消费者）。
 */
class Wire(
    val link: TransportLink,
    val local: LocalProfile,
) {

    var sessionKey: ByteArray? = null
    var kPair: ByteArray? = null
    var sid: String? = null

    /** 本端已发出的最大 seq（`session.ready.peerSeq` 回报它）。 */
    var seqOut: Long = 0
        private set

    var clockOffsetMs: Long = 0
        set(value) {
            field = value
            codec.clockOffsetMs = value
        }

    val guard = ReplayGuard()

    val codec: ProtocolCodec = ProtocolCodec(
        keyResolver = { type ->
            when {
                type == MsgType.PAIR_CONFIRM -> kPair
                type in Protocol.PLAINTEXT_TYPES -> null
                else -> sessionKey
            }
        },
    )

    private val inbox = Channel<Frame>(Channel.UNLIMITED)
    private var pumpJob: Job? = null

    /** pong 已被本层消费，心跳只能通过这个回调得知「刚收到一次 pong」。 */
    var onPong: (() -> Unit)? = null

    fun startPump(scope: CoroutineScope) {
        if (pumpJob != null) return
        pumpJob = scope.launch {
            try {
                link.incoming().collect { text -> handleRaw(text) }
            } catch (t: Throwable) {
                Log.warn("连接读循环结束（err=${t.javaClass.simpleName}）")
            } finally {
                inbox.close()
            }
        }
    }

    private suspend fun handleRaw(text: String) {
        try {
            val frame = codec.decodeFrame(text, guard)
            when (frame.type) {
                MsgType.PING -> {
                    val t1 = runCatching {
                        codec.decodePayload(MsgType.PING, frame.payload ?: JsonObject(emptyMap()), Ping::class)
                    }.getOrNull()?.t1
                    if (t1 != null) sendPlain(MsgType.PONG, Pong(t1, SystemClock.nowMs()))
                }
                MsgType.PONG -> {
                    runCatching {
                        codec.decodePayload(MsgType.PONG, frame.payload ?: JsonObject(emptyMap()), Pong::class)
                    }.getOrNull()?.let { p ->
                        clockOffsetMs = p.t2 - (p.t1 + SystemClock.nowMs()) / 2
                        onPong?.invoke()
                    }
                }
                MsgType.ERROR -> {
                    val e = runCatching {
                        codec.decodePayload(MsgType.ERROR, frame.payload ?: JsonObject(emptyMap()), com.erci.link.protocol.ErrorBody::class)
                    }.getOrNull()
                    Log.warn("对端报错（code=${e?.code}）")
                    inbox.trySend(frame)
                }
                else -> inbox.trySend(frame)
            }
        } catch (_: DuplicateFrameException) {
            // 幂等命中：不再重复处理
        } catch (e: ProtocolException) {
            Log.warn("帧被拒（code=${e.code}）")
            runCatching { sendError(e.code) }
        } catch (e: Exception) {
            Log.warn("帧解析异常（err=${e.javaClass.simpleName}）")
        }
    }

    fun nowTs(): Long = SystemClock.nowMs() + clockOffsetMs

    suspend fun sendPlain(type: String, payload: Any): Frame {
        val obj = codec.encodeEnvelope(type, payload)
        val frame = Frame(Protocol.VERSION, type, Ulid.newId(), nowTs(), sid, null, null, null, obj)
        link.send(codec.encodeFrame(frame))
        return frame
    }

    suspend fun sendSealed(type: String, payload: Any): Frame {
        val key = if (type == MsgType.PAIR_CONFIRM) kPair else sessionKey
        if (key == null) throw ProtocolException(ErrorCodes.E_NOT_SECURED)
        val obj = codec.encodeEnvelope(type, payload)
        seqOut += 1
        val bare = Frame(Protocol.VERSION, type, Ulid.newId(), nowTs(), sid, seqOut, null, null, null)
        val sealed = codec.seal(bare, obj, key)
        link.send(codec.encodeFrame(sealed))
        return sealed
    }

    suspend fun sendFrame(frame: Frame) = link.send(codec.encodeFrame(frame))

    suspend fun sendError(code: Int) {
        runCatching { sendPlain(MsgType.ERROR, ErrorCodes.errorBody(code)) }
    }

    fun open(frame: Frame, key: ByteArray): JsonObject = codec.open(frame, key)

    /** 用当前会话密钥解出密文帧（握手后、会话建立前读取 ready 等用）。 */
    fun openSealed(frame: Frame): Frame? {
        if (frame.ct == null) return frame
        val key = sessionKey ?: return null
        return runCatching { frame.copy(payload = codec.open(frame, key)) }.getOrNull()
    }

    fun <T : Any> decode(type: String, frame: Frame, kClass: kotlin.reflect.KClass<T>): T =
        codec.decodePayload(type, frame.payload ?: JsonObject(emptyMap()), kClass)

    suspend fun awaitFrame(timeoutMs: Long, predicate: (Frame) -> Boolean): Frame? {
        return withTimeoutOrNull(timeoutMs) {
            var result: Frame? = null
            while (result == null) {
                val f = inbox.receiveCatching().getOrNull() ?: break
                if (predicate(f)) result = f
            }
            result
        }
    }

    fun inboxFlow(): Flow<Frame> = inbox.receiveAsFlow()

    /** 关闭连接（挂起的 pump 由取消驱动）。 */
    suspend fun close() {
        pumpJob?.cancel()
        inbox.close()
        runCatching { link.close() }
    }
}
