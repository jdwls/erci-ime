package com.erci.link.service

import com.erci.link.Log
import com.erci.link.protocol.ClipboardPush
import com.erci.link.protocol.ConnState
import com.erci.link.protocol.CryptoBox
import com.erci.link.protocol.ErrorCodes
import com.erci.link.protocol.FileAccept
import com.erci.link.protocol.FileEntry
import com.erci.link.protocol.FileOffer
import com.erci.link.protocol.FileProgress
import com.erci.link.protocol.Frame
import com.erci.link.protocol.MsgType
import com.erci.link.protocol.Ping
import com.erci.link.protocol.ProgressStatus
import com.erci.link.protocol.Protocol
import com.erci.link.protocol.ProtocolException
import com.erci.link.protocol.Sealed
import com.erci.link.protocol.Session
import com.erci.link.protocol.SystemClock
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/** 已建立的会话（[Session] 的桌面实现）：RPC 关联、入站解密、心跳、文件上传。 */
class DesktopSession(
    private val wire: Wire,
    override val peerId: String,
    private val scope: CoroutineScope,
) : Session {

    private val _state = MutableStateFlow(ConnState.ONLINE)
    override val state: StateFlow<ConnState> = _state.asStateFlow()

    private val _inbound = MutableSharedFlow<Frame>(extraBufferCapacity = 64)
    private val pending = mutableListOf<Pending>()
    private val closed = CompletableDeferred<Unit>()

    /** 发送方上传时把 [FileEntry] 映射回本地路径（由 TransferManager 在开始前设置）。 */
    var pathResolver: ((FileEntry) -> Path?)? = null

    /** 会话结束回调（服务层据此注销 blob 处理器、更新设备列表）。 */
    var onClosed: (() -> Unit)? = null

    /** 本连接的 sid（blob 处理器按它路由）。 */
    val sid: String? get() = wire.sid

    /** 本连接的 AEAD 密钥（blob 块解密用）。 */
    val sessionKey: ByteArray? get() = wire.sessionKey

    /** 解码已解密的入站帧（剪贴板/传输等业务帧）。 */
    fun <T : Any> decode(type: String, frame: Frame, kClass: kotlin.reflect.KClass<T>): T =
        wire.decode(type, frame, kClass)

    private var heartbeat: Job? = null
    private var pongCount = 0

    private class Pending(
        val wanted: Set<String>,
        val correlation: String?,
        val deferred: CompletableDeferred<Frame>,
    )

    /** 主动关闭：先断开传输，再通知上层（onClosed 只会触发一次）。 */
    suspend fun close() {
        runCatching { wire.close() }
        markClosed()
    }

    fun markClosed() {
        val first = closed.isCompleted.not()
        _state.value = ConnState.IDLE
        closed.complete(Unit)
        heartbeat?.cancel()
        if (first) runCatching { onClosed?.invoke() }
    }

    /** 连接彻底结束（服务端据此回收会话）。 */
    suspend fun awaitClosed() = closed.await()

    fun start() {
        wire.onPong = { synchronized(this) { pongCount += 1 } }
        scope.launch {
            try {
                dispatch()
            } finally {
                markClosed()
            }
        }
        heartbeat = scope.launch {
            var misses = 0
            while (isActive) {
                delay(Protocol.HEARTBEAT_INTERVAL_MS)
                val before = synchronized(this) { pongCount }
                val ponged = runCatching {
                    wire.sendPlain(MsgType.PING, Ping(wire.nowTs()))
                    awaitPong(before)
                }.getOrDefault(false)
                misses = if (ponged) 0 else misses + 1
                _state.value = when {
                    misses == 0 -> ConnState.ONLINE
                    misses < Protocol.OFFLINE_AFTER_MISSES -> ConnState.DEGRADED
                    else -> ConnState.RECONNECTING
                }
                if (misses >= Protocol.OFFLINE_AFTER_MISSES) {
                    Log.info("心跳连续丢失 peer=${peerId.take(8)}")
                    runCatching { wire.close() }
                    break
                }
            }
        }
    }

    private suspend fun awaitPong(before: Int): Boolean {
        val deadline = SystemClock.nowMs() + 5_000
        while (SystemClock.nowMs() < deadline) {
            if (synchronized(this) { pongCount } > before) return true
            delay(50)
        }
        return false
    }

    private suspend fun dispatch() {
        wire.inboxFlow().collect { frame ->
            val decrypted = decrypt(frame) ?: return@collect
            val hit = synchronized(pending) {
                pending.firstOrNull { p ->
                    decrypted.type in p.wanted &&
                        (p.correlation == null || correlationOf(decrypted) == p.correlation)
                }
            }
            if (hit != null) {
                hit.deferred.complete(decrypted)
            } else {
                _inbound.tryEmit(decrypted)
            }
        }
    }

    private fun decrypt(frame: Frame): Frame? {
        if (frame.ct == null) return frame
        val key = wire.sessionKey ?: return null
        return try {
            frame.copy(payload = wire.codec.open(frame, key))
        } catch (e: ProtocolException) {
            Log.warn("入站解密失败（code=${e.code}）")
            null
        }
    }

    override suspend fun request(type: String, payload: Any, timeoutMs: Long): Frame? {
        val wanted = MsgType.RESPONSE_OF[type]
        if (wanted == null) {
            notify(type, payload)
            return null
        }
        val deferred = CompletableDeferred<Frame>()
        val entry = Pending(wanted, correlationOfPayload(payload), deferred)
        synchronized(pending) { pending += entry }
        try {
            wire.sendSealed(type, payload)
            return withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            synchronized(pending) { pending -= entry }
        }
    }

    override suspend fun notify(type: String, payload: Any) {
        wire.sendSealed(type, payload)
    }

    override fun inbound(): Flow<Frame> = _inbound.asSharedFlow()

    override suspend fun upload(offer: FileOffer, accept: FileAccept, progress: (FileProgress) -> Unit) {
        val key = wire.sessionKey ?: throw ProtocolException(ErrorCodes.E_NOT_SECURED)
        val accepted = accept.accepted.toSet()
        val chunkMax = accept.maxChunk.coerceIn(Protocol.CHUNK_MIN, Protocol.CHUNK_MAX)
        val concurrency = accept.concurrency.coerceIn(1, Protocol.MAX_CONCURRENCY)
        val done = AtomicLong(0)
        val gate = Semaphore(concurrency)
        coroutineScope {
            offer.files.filter { it.fileId in accepted }
                .map { entry ->
                    async {
                        gate.withPermit {
                            uploadOne(key, offer, accept, entry, chunkMax, done, progress)
                        }
                    }
                }
                .awaitAll()
        }
    }

    private suspend fun uploadOne(
        key: ByteArray,
        offer: FileOffer,
        accept: FileAccept,
        entry: FileEntry,
        chunkMax: Int,
        done: AtomicLong,
        progress: (FileProgress) -> Unit,
    ) {
        val path = pathResolver?.invoke(entry) ?: run {
            Log.warn("上传缺本地路径（fileId=${entry.fileId.take(8)}）")
            return
        }
        var offset = accept.offsets[entry.fileId] ?: 0L
        Files.newInputStream(path).use { input ->
            if (offset > 0) input.skipNBytes(offset)
            while (offset < entry.size) {
                val len = minOf(chunkMax.toLong(), entry.size - offset).toInt()
                val plain = ByteArray(len)
                var read = 0
                while (read < len) {
                    val n = input.read(plain, read, len - read)
                    if (n <= 0) break
                    read += n
                }
                if (read < len) return
                val body = sealChunk(key, offer.transferId, entry.fileId, offset, plain)
                val next = sendChunk(offer.transferId, entry.fileId, offset, plain, body) ?: return
                if (next <= offset) return
                val previous = offset
                offset = next
                progress(
                    FileProgress(
                        transferId = offer.transferId,
                        fileId = entry.fileId,
                        received = done.addAndGet(next - previous),
                        total = offer.totalSize,
                        bps = 0,
                        status = ProgressStatus.TRANSFERRING,
                    ),
                )
            }
        }
    }

    /** 发一块；返回新的 offset，失败返回 null。 */
    private suspend fun sendChunk(
        transferId: String,
        fileId: String,
        offset: Long,
        plain: ByteArray,
        body: ByteArray,
    ): Long? {
        var attempt = 0
        while (attempt < 3) {
            attempt += 1
            val resp = runCatching {
                wire.link.blob(
                    "/v1/blob?t=$transferId&f=$fileId&o=$offset",
                    body,
                    mapOf(
                        "X-Erci-Sid" to (wire.sid ?: ""),
                        "X-Erci-Sha256" to CryptoBox.sha256Hex(plain),
                    ),
                )
            }.getOrNull()
            when {
                resp == null -> continue
                resp.status == 200 -> return resp.ack?.received ?: (offset + plain.size)
                resp.status == 409 -> {
                    // 对端已收到更多块：跳到对端偏移继续，而不是原地重试。
                    val received = resp.ack?.received ?: return null
                    return received.takeIf { it > offset }
                }
                else -> continue
            }
        }
        return null
    }

    /** 解一块 `nonce||ciphertext`（接收侧 blob 用）；AAD 与发送侧一致。 */
    fun openChunk(transferId: String, fileId: String, offset: Long, body: ByteArray): ByteArray {
        val key = sessionKey ?: throw ProtocolException(ErrorCodes.E_NOT_SECURED)
        if (body.size < CryptoBox.NONCE_LEN + CryptoBox.TAG_LEN) throw ProtocolException(ErrorCodes.E_BLOB_BAD_CHUNK)
        val sealed = Sealed(body.copyOfRange(0, CryptoBox.NONCE_LEN), body.copyOfRange(CryptoBox.NONCE_LEN, body.size))
        val len = body.size - CryptoBox.NONCE_LEN - CryptoBox.TAG_LEN
        val aad = "blob|$transferId|$fileId|$offset|$len".toByteArray(Charsets.UTF_8)
        return CryptoBox(key).open(sealed, aad)
    }

    private fun sealChunk(key: ByteArray, transferId: String, fileId: String, offset: Long, plain: ByteArray): ByteArray {
        val aad = "blob|$transferId|$fileId|$offset|${plain.size}".toByteArray(Charsets.UTF_8)
        val sealed = CryptoBox(key).seal(plain, aad)
        return sealed.nonce + sealed.ciphertext
    }

    companion object {
        fun correlationOf(frame: Frame): String? {
            val obj = frame.payload ?: return null
            return obj["itemId"]?.toString()?.trim('"')
                ?: obj["transferId"]?.toString()?.trim('"')
        }

        fun correlationOfPayload(payload: Any): String? = when (payload) {
            is ClipboardPush -> payload.itemId
            is FileOffer -> payload.transferId
            is FileAccept -> payload.transferId
            else -> null
        }
    }
}
