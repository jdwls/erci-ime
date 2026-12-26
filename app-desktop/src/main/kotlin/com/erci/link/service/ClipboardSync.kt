package com.erci.link.service

import com.erci.link.Log
import com.erci.link.protocol.ClipKind
import com.erci.link.protocol.ClipPayload
import com.erci.link.protocol.ClipboardAck
import com.erci.link.protocol.ClipboardPull
import com.erci.link.protocol.ClipboardPush
import com.erci.link.protocol.ConnState
import com.erci.link.protocol.CryptoBox
import com.erci.link.protocol.ErrorCodes
import com.erci.link.protocol.Frame
import com.erci.link.protocol.MsgType
import com.erci.link.protocol.Protocol
import com.erci.link.protocol.ProtocolException
import com.erci.link.protocol.SystemClock
import com.erci.link.protocol.Ulid
import com.erci.link.protocol.platform.ClipboardBridge
import com.erci.link.store.HistoryEntry
import com.erci.link.store.HistoryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

/** 一条剪贴板记录（UI 列表用）。 */
data class ClipView(
    val hash: String,
    val text: String,
    val origin: String?,
    /** `in` / `out` */
    val direction: String,
    val at: Long,
)

/**
 * 剪贴板同步（ADR-02 §2.6）：
 * 轮询由平台桥自己做（200ms），这里只处理「去重 / 守卫 / 推送 / 应用」。
 *
 * 防回环三重：`origin == selfId` 直接忽略；5s 守卫哈希命中忽略；SHA-256 与已应用值相同忽略。
 */
class ClipboardSync(
    private val scope: CoroutineScope,
    private val bridge: ClipboardBridge,
    private val selfId: String,
    private val history: HistoryStore? = null,
    private val clock: () -> Long = SystemClock::nowMs,
) {
    private val sessions = ConcurrentHashMap<String, DesktopSession>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val appliedHashes = ConcurrentHashMap<String, String>()

    private val _items = MutableStateFlow<List<ClipView>>(emptyList())
    val items: StateFlow<List<ClipView>> = _items.asStateFlow()

    private val _received = MutableSharedFlow<ClipPayload>(extraBufferCapacity = 32)
    /** 收到并已写入本机剪贴板的内容（语音输入等订阅方使用）。 */
    val received: SharedFlow<ClipPayload> = _received.asSharedFlow()

    @Volatile
    var paused: Boolean = false

    @Volatile
    private var running: Boolean = false

    private var pollJob: Job? = null

    private val lock = Any()
    private val pending = ArrayDeque<Pending>()
    private val recentSent = LinkedHashMap<String, Long>()

    private data class Pending(val payload: ClipPayload, val hash: String, val at: Long)

    val onlinePeers: List<String> get() = sessions.filterValues {
        it.state.value == ConnState.ONLINE || it.state.value == ConnState.DEGRADED
    }.keys.toList()

    fun start() {
        if (running) return
        running = true
        pollJob = scope.launch {
            try {
                bridge.changes.collect { onLocalChange(it) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.warn("剪贴板轮询结束: ${e.javaClass.simpleName}")
            }
        }
    }

    fun stop() {
        running = false
        pollJob?.cancel()
        pollJob = null
        detachAll()
    }

    fun attach(session: DesktopSession) {
        val peerId = session.peerId
        sessions[peerId] = session
        jobs.remove(peerId)?.cancel()
        jobs[peerId] = scope.launch {
            session.inbound().collect { frame ->
                when (frame.type) {
                    MsgType.CLIPBOARD_PUSH -> onRemotePush(peerId, session, frame)
                    MsgType.CLIPBOARD_PULL -> onPull(peerId, session, frame)
                }
            }
        }
        scope.launch { flushPending(session) }
    }

    fun detach(peerId: String) {
        sessions.remove(peerId)
        jobs.remove(peerId)?.cancel()
        appliedHashes.remove(peerId)
    }

    private fun detachAll() {
        sessions.keys.toList().forEach { detach(it) }
    }

    // ---------------- 本机 -> 远端 ----------------

    internal fun onLocalChange(payload: ClipPayload) {
        if (paused || !running) return
        if (payload.kind != ClipKind.TEXT) return
        val text = payload.text ?: return
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > Protocol.CLIP_INLINE_MAX) {
            Log.warn("剪贴板内容超限 ${bytes.size} 字节，跳过")
            return
        }
        val hash = CryptoBox.sha256Hex(bytes)
        if (bridge.isGuardHit(selfId, hash)) return
        synchronized(lock) {
            val now = clock()
            recentSent.entries.removeAll { now - it.value > Protocol.CLIP_GUARD_TTL_MS }
            if (recentSent.containsKey(hash)) return
            recentSent[hash] = now
        }
        val active = sessions.values.filter {
            it.state.value == ConnState.ONLINE || it.state.value == ConnState.DEGRADED
        }
        if (active.isEmpty()) {
            enqueue(payload, hash)
            return
        }
        active.forEach { session -> scope.launch { push(session, payload, hash) } }
    }

    private fun enqueue(payload: ClipPayload, hash: String) {
        synchronized(lock) {
            val now = clock()
            while (pending.isNotEmpty() && now - pending.first().at > Protocol.OFFLINE_QUEUE_TTL_MS) {
                pending.removeFirst()
            }
            pending.addLast(Pending(payload, hash, now))
            while (pending.size > Protocol.OFFLINE_QUEUE_CAPACITY) pending.removeFirst()
        }
    }

    private suspend fun flushPending(session: DesktopSession) {
        val now = clock()
        val batch = synchronized(lock) {
            val valid = pending.filter { now - it.at <= Protocol.OFFLINE_QUEUE_TTL_MS }
            pending.clear()
            valid
        }
        batch.forEach { item -> push(session, item.payload, item.hash) }
    }

    private suspend fun push(session: DesktopSession, payload: ClipPayload, hash: String) {
        val text = payload.text ?: return
        val item = ClipboardPush(
            itemId = Ulid.newId(),
            kind = ClipKind.TEXT,
            origin = selfId,
            hash = hash,
            size = text.toByteArray(StandardCharsets.UTF_8).size.toLong(),
            text = text,
            copiedAt = clock(),
        )
        val frame = try {
            session.request(MsgType.CLIPBOARD_PUSH, item, Protocol.CLIP_ACK_TIMEOUT_MS)
        } catch (e: Exception) {
            Log.warn("剪贴板推送失败 peer=${session.peerId.take(8)} ${e.javaClass.simpleName}")
            null
        } ?: return
        val ack = try {
            session.decode(MsgType.CLIPBOARD_ACK, frame, ClipboardAck::class)
        } catch (e: ProtocolException) {
            Log.warn("剪贴板 ack 非法 ${e.code}")
            return
        }
        appliedHashes[session.peerId] = hash
        if (ack.applied) {
            record(ClipView(hash, text, selfId, "out", clock()))
            history?.append(
                HistoryEntry(
                    kind = HistoryEntry.CLIP,
                    at = clock(),
                    origin = selfId,
                    hash = hash,
                    size = text.toByteArray(StandardCharsets.UTF_8).size.toLong(),
                    text = text,
                    direction = "out",
                    status = "ok",
                    peerId = session.peerId,
                ),
            )
        } else {
            Log.info("剪贴板被对端忽略 ${ErrorCodes.name(ack.code ?: 0)}")
        }
    }

    // ---------------- 远端 -> 本机 ----------------

    private suspend fun onRemotePush(peerId: String, session: DesktopSession, frame: Frame) {
        val push = try {
            session.decode(MsgType.CLIPBOARD_PUSH, frame, ClipboardPush::class)
        } catch (e: ProtocolException) {
            Log.warn("剪贴板帧非法 ${e.code}")
            return
        }
        if (push.origin == selfId) {
            ack(session, push.itemId, false, ErrorCodes.E_CLIP_SUPPRESSED, "origin=self")
            return
        }
        if (push.kind != ClipKind.TEXT) {
            ack(session, push.itemId, false, ErrorCodes.E_CLIP_KIND_UNSUPPORTED, "kind")
            return
        }
        if (push.size > Protocol.CLIP_INLINE_MAX.toLong() || push.size > Protocol.CLIP_JSON_MAX.toLong()) {
            ack(session, push.itemId, false, ErrorCodes.E_CLIP_TOO_LARGE, "size")
            return
        }
        val text = push.text
        if (text == null || text.toByteArray(StandardCharsets.UTF_8).size.toLong() != push.size) {
            ack(session, push.itemId, false, ErrorCodes.E_CLIP_TOO_LARGE, "size mismatch")
            return
        }
        val hash = CryptoBox.sha256Hex(text.toByteArray(StandardCharsets.UTF_8))
        if (hash != push.hash) {
            ack(session, push.itemId, false, ErrorCodes.E_CODEC, "hash mismatch")
            return
        }
        if (bridge.isGuardHit(push.origin, hash) || appliedHashes[peerId] == hash) {
            ack(session, push.itemId, false, ErrorCodes.E_CLIP_SUPPRESSED, "guard")
            return
        }
        if (paused) {
            ack(session, push.itemId, false, ErrorCodes.E_CLIP_SUPPRESSED, "paused")
            return
        }
        try {
            bridge.write(ClipPayload(ClipKind.TEXT, text = text))
            bridge.markGuard(push.origin, hash, Protocol.CLIP_GUARD_TTL_MS)
        } catch (e: Exception) {
            ack(session, push.itemId, false, ErrorCodes.E_INTERNAL, e.javaClass.simpleName)
            return
        }
        appliedHashes[peerId] = hash
        _received.tryEmit(ClipPayload(ClipKind.TEXT, text = text))
        record(ClipView(hash, text, push.origin, "in", clock()))
        history?.append(
            HistoryEntry(
                kind = HistoryEntry.CLIP,
                at = clock(),
                origin = push.origin,
                hash = hash,
                size = push.size,
                text = text,
                direction = "in",
                status = "ok",
                peerId = peerId,
            ),
        )
        ack(session, push.itemId, true, null, null)
    }

    private fun onPull(peerId: String, session: DesktopSession, frame: Frame) {
        val pull = try {
            session.decode(MsgType.CLIPBOARD_PULL, frame, ClipboardPull::class)
        } catch (e: ProtocolException) {
            Log.warn("剪贴板拉取帧非法 ${e.code}")
            return
        }
        val since = pull.since
        val recent = _items.value.asReversed()
            .filter { since == null || it.at > since }
            .take(pull.limit.coerceIn(1, Protocol.CLIP_PULL_LIMIT))
        recent.forEach { item ->
            val push = ClipboardPush(
                itemId = Ulid.newId(),
                kind = ClipKind.TEXT,
                origin = selfId,
                hash = item.hash,
                size = item.text.toByteArray(StandardCharsets.UTF_8).size.toLong(),
                text = item.text,
                copiedAt = item.at,
                replay = true,
            )
            scope.launch {
                runCatching { session.notify(MsgType.CLIPBOARD_PUSH, push) }
            }
        }
    }

    private suspend fun ack(session: DesktopSession, itemId: String, applied: Boolean, code: Int?, reason: String?) {
        runCatching {
            session.notify(
                MsgType.CLIPBOARD_ACK,
                ClipboardAck(itemId, applied, if (applied) clock() else null, code, reason),
            )
        }
    }

    private fun record(view: ClipView) {
        _items.update { (listOf(view) + it).take(Protocol.CLIP_HISTORY_CAPACITY) }
    }
}

