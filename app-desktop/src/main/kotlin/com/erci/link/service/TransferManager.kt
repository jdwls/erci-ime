package com.erci.link.service

import com.erci.link.Log
import com.erci.link.net.BlobHandler
import com.erci.link.protocol.CancelReason
import com.erci.link.protocol.ChunkAssembler
import com.erci.link.protocol.CryptoBox
import com.erci.link.protocol.ErrorCodes
import com.erci.link.protocol.FileAccept
import com.erci.link.protocol.FileCancel
import com.erci.link.protocol.FileChunkAck
import com.erci.link.protocol.FileDigest
import com.erci.link.protocol.FileEntry
import com.erci.link.protocol.FileFinish
import com.erci.link.protocol.FileOffer
import com.erci.link.protocol.FileProgress
import com.erci.link.protocol.Frame
import com.erci.link.protocol.MsgType
import com.erci.link.protocol.ProgressStatus
import com.erci.link.protocol.Protocol
import com.erci.link.protocol.ProtocolException
import com.erci.link.protocol.SystemClock
import com.erci.link.protocol.Ulid
import com.erci.link.protocol.platform.FileSink
import com.erci.link.store.HistoryEntry
import com.erci.link.store.HistoryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

enum class TxDirection { IN, OUT }

enum class TxStatus { PENDING, ACTIVE, COMPLETED, FAILED, CANCELED }

data class TxFile(val fileId: String, val name: String, val size: Long, val received: Long) {
    val fraction: Float get() = if (size <= 0) 1f else (received.toDouble() / size).toFloat()
}

data class TransferView(
    val transferId: String,
    val peerId: String,
    val direction: TxDirection,
    val status: TxStatus,
    val totalBytes: Long,
    val receivedBytes: Long,
    val bps: Long,
    val etaSec: Int?,
    val startedAt: Long,
    val updatedAt: Long,
    val files: List<TxFile>,
    val errorCode: Int? = null,
) {
    val fraction: Float get() = if (totalBytes <= 0) 0f else (receivedBytes.toDouble() / totalBytes).toFloat()
}

data class TransferDone(val transferId: String, val direction: TxDirection, val paths: List<String>)

/**
 * 文件传输（ADR-02 §2.7）：1MB 分块、并发 2、`.part` 落盘、`receivedOffset` 续传、≤4GiB/文件。
 *
 * 发送侧进度来自 `DesktopSession.upload`；接收侧 blob 由 [onBlob] 处理（解密已在会话层完成）。
 * 续传偏移持久化在 `<metaDir>/<transferId>/<fileId>.meta`（纯文本十进制字节数）。
 */
class TransferManager(
    private val scope: CoroutineScope,
    private val sink: FileSink,
    private val metaDir: Path,
    private val history: HistoryStore? = null,
    private val clock: () -> Long = SystemClock::nowMs,
) {
    /** 接收前的人工确认；null 表示一律拒收（无 UI 的 headless 自检）。 */
    var approval: (suspend (FileOffer, String) -> Boolean)? = null

    /** 接收侧是否已挂好 handler（LinkService 注册 blob 路由需知道）。 */
    var blobReady: Boolean = false
        private set

    /** 测试缝：每收下一块（偏移已落盘）后回调，用于模拟中途掉线验证断点续传。 */
    internal var afterChunkAccepted: (suspend (DesktopSession, Long) -> Unit)? = null

    private class State(
        val transferId: String,
        val peerId: String,
        val direction: TxDirection,
        val entries: Map<String, FileEntry>,
        var status: TxStatus = TxStatus.PENDING,
        var received: Long = 0,
        var errorCode: Int? = null,
    ) {
        val fileReceived = ConcurrentHashMap<String, Long>()
        var startedAt: Long = 0
        var updatedAt: Long = 0
        var lastBps: Long = 0
        var etaSec: Int? = null
        val samples = ArrayDeque<Pair<Long, Long>>()
    }

    private val states = ConcurrentHashMap<String, State>()
    private val assemblers = ConcurrentHashMap<String, ChunkAssembler>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val sendPaths = ConcurrentHashMap<String, ConcurrentHashMap<String, Path>>()

    private val _transfers = MutableStateFlow<List<TransferView>>(emptyList())
    val transfers: StateFlow<List<TransferView>> = _transfers.asStateFlow()

    private val _done = MutableSharedFlow<TransferDone>(extraBufferCapacity = 16)
    val done: SharedFlow<TransferDone> = _done.asSharedFlow()

    private fun key(peerId: String, transferId: String) = "$peerId|$transferId"

    fun attach(session: DesktopSession) {
        val peerId = session.peerId
        session.pathResolver = { entry -> sendPaths[peerId]?.get(entry.fileId) }
        jobs.remove(peerId)?.cancel()
        jobs[peerId] = scope.launch {
            session.inbound().collect { frame -> onFrame(session, peerId, frame) }
        }
        blobReady = true
    }

    /** 供 LinkService 注册到传输层的 blob 路由（sid 由调用方绑定）。 */
    fun blobHandler(session: DesktopSession): BlobHandler = BlobHandler { request ->
        onBlob(session, request.query["t"], request.query["f"], request.query["o"], request.body)
    }

    fun detach(peerId: String) {
        jobs.remove(peerId)?.cancel()
        sendPaths.remove(peerId)
    }

    // ---------------- 发送 ----------------

    suspend fun send(session: DesktopSession, paths: List<Path>): TransferView? {
        if (paths.isEmpty()) return null
        if (paths.size > Protocol.MAX_OFFER_FILES) {
            Log.warn("文件数超限 ${paths.size}")
            return null
        }
        val entries = mutableListOf<FileEntry>()
        var total = 0L
        for (path in paths) {
            if (!Files.isRegularFile(path)) return null
            val size = Files.size(path)
            if (size > Protocol.MAX_FILE_SIZE) {
                Log.warn("单文件超限 $size 字节")
                return null
            }
            total += size
            if (total > Protocol.MAX_TOTAL_SIZE) return null
            entries += FileEntry(
                fileId = Ulid.newId(),
                name = path.getFileName().toString(),
                size = size,
                sha256 = withContext(Dispatchers.IO) { sha256Of(path) },
            )
        }
        val transferId = Ulid.newId()
        val offer = FileOffer(
            transferId = transferId,
            files = entries,
            totalSize = total,
            expiresAt = clock() + Protocol.OFFER_TIMEOUT_MS,
        )
        val peerId = session.peerId
        sendPaths.getOrPut(peerId) { ConcurrentHashMap() }
            .putAll(entries.mapIndexed { i, e -> e.fileId to paths[i] })
        val state = State(transferId, peerId, TxDirection.OUT, entries.associateBy { it.fileId })
        state.status = TxStatus.PENDING
        state.startedAt = clock()
        state.updatedAt = state.startedAt
        states[key(peerId, transferId)] = state
        publish()

        val frame = try {
            session.request(MsgType.FILE_OFFER, offer, Protocol.OFFER_TIMEOUT_MS)
        } catch (e: Exception) {
            state.status = TxStatus.FAILED
            state.errorCode = ErrorCodes.E_INTERNAL
            publish()
            return viewOf(state)
        }
        if (frame == null) {
            state.status = TxStatus.FAILED
            state.errorCode = ErrorCodes.E_TRANSFER_GONE
            publish()
            return viewOf(state)
        }
        val accept = try {
            session.decode(MsgType.FILE_ACCEPT, frame, FileAccept::class)
        } catch (e: ProtocolException) {
            state.status = TxStatus.FAILED
            state.errorCode = e.code
            publish()
            return viewOf(state)
        }
        if (accept.accepted.isEmpty()) {
            state.status = TxStatus.CANCELED
            state.errorCode = accept.code
            publish()
            return viewOf(state)
        }
        state.status = TxStatus.ACTIVE
        publish()
        try {
            session.upload(offer, accept) { progress -> onLocalProgress(state, progress) }
        } catch (e: ProtocolException) {
            state.status = TxStatus.FAILED
            state.errorCode = e.code
            publish()
        } catch (e: Exception) {
            state.status = TxStatus.FAILED
            state.errorCode = ErrorCodes.E_INTERNAL
            publish()
        }
        return viewOf(state)
    }

    private fun onLocalProgress(state: State, progress: FileProgress) {
        val now = clock()
        state.fileReceived[progress.fileId] = progress.received.coerceAtMost(
            state.entries[progress.fileId]?.size ?: progress.received,
        )
        state.received = progress.received
        state.updatedAt = now
        state.samples.addLast(now to progress.received)
        while (state.samples.size > 8) state.samples.removeFirst()
        if (state.samples.size >= 2) {
            val (t0, b0) = state.samples.first()
            val dt = now - t0
            if (dt >= 500) {
                state.lastBps = ((progress.received - b0) * 1000 / dt).coerceAtLeast(0)
                state.etaSec = if (state.lastBps > 0) {
                    ((state.totalBytes() - progress.received) / state.lastBps).toInt().coerceAtLeast(0)
                } else {
                    null
                }
            }
        }
        publish()
    }

    private fun State.totalBytes(): Long = entries.values.sumOf { it.size }

    // ---------------- 接收 ----------------

    private suspend fun onFrame(session: DesktopSession, peerId: String, frame: Frame) {
        try {
            when (frame.type) {
                MsgType.FILE_OFFER -> onOffer(session, peerId, frame)
                MsgType.FILE_PROGRESS -> onRemoteProgress(session, peerId, frame)
                MsgType.FILE_FINISH -> onFinish(session, peerId, frame)
                MsgType.FILE_CANCEL -> onCancel(session, peerId, frame)
            }
        } catch (e: ProtocolException) {
            Log.warn("文件帧被拒 code=${e.code}")
        } catch (e: Exception) {
            Log.warn("文件帧处理异常 ${e.javaClass.simpleName}")
        }
    }

    private suspend fun onOffer(session: DesktopSession, peerId: String, frame: Frame) {
        val offer = session.decode(MsgType.FILE_OFFER, frame, FileOffer::class)
        strictChecks(offer)
        val approved = approval?.invoke(offer, peerId) ?: false
        if (!approved) {
            runCatching {
                session.notify(MsgType.FILE_CANCEL, FileCancel(offer.transferId, null, CancelReason.PEER))
            }
            return
        }
        val assembler = assemblers.getOrPut(peerId) { ChunkAssembler(sink, Protocol.CHUNK_SIZE, SystemClock) }
        val offsets = LinkedHashMap<String, Long>()
        for (entry in offer.files) {
            // 续传偏移按内容摘要寻址：发送方每次发送都会换 transferId/fileId，但同一份文件中断后重发
            // 的 sha256 不变，才能接上上次的 `.part`。偏移已到文件末尾（上次已完成提交）则按新文件从 0 收。
            val saved = readOffset(entry).coerceIn(0, entry.size)
            val resume = if (saved >= entry.size) 0L else saved
            assembler.begin(entry, resume)
            offsets[entry.fileId] = resume
        }
        val state = State(offer.transferId, peerId, TxDirection.IN, offer.files.associateBy { it.fileId })
        state.status = TxStatus.ACTIVE
        state.startedAt = clock()
        state.updatedAt = state.startedAt
        offer.files.forEach { state.fileReceived[it.fileId] = offsets[it.fileId] ?: 0L }
        state.received = state.fileReceived.values.sum()
        states[key(peerId, offer.transferId)] = state
        publish()
        session.notify(
            MsgType.FILE_ACCEPT,
            FileAccept(
                transferId = offer.transferId,
                accepted = offer.files.map { it.fileId },
                offsets = offsets,
                maxChunk = Protocol.CHUNK_SIZE,
                concurrency = Protocol.MAX_CONCURRENCY,
            ),
        )
        Log.info("接收 offer 文件数=${offer.files.size} 总量=${offer.totalSize}")
    }

    private fun strictChecks(offer: FileOffer) {
        if (offer.files.isEmpty() || offer.files.size > Protocol.MAX_OFFER_FILES) {
            throw ProtocolException(ErrorCodes.E_TOO_MANY_TRANSFERS)
        }
        if (offer.totalSize > Protocol.MAX_TOTAL_SIZE) throw ProtocolException(ErrorCodes.E_TOO_MANY_TRANSFERS)
        var sum = 0L
        offer.files.forEach { entry ->
            if (entry.size < 0 || entry.size > Protocol.MAX_FILE_SIZE) {
                throw ProtocolException(ErrorCodes.E_FILE_TOO_LARGE)
            }
            if (entry.name.isBlank() || entry.name.length > 255 || entry.name.any { it == '/' || it == '\\' || it == '\u0000' }) {
                throw ProtocolException(ErrorCodes.E_PATH_INVALID)
            }
            entry.relPath?.let { rel ->
                if (rel.startsWith("/") || rel.contains("..") || rel.length > 512) throw ProtocolException(ErrorCodes.E_PATH_INVALID)
            }
            sum += entry.size
        }
        if (sum > Protocol.MAX_TOTAL_SIZE || offer.totalSize != sum) throw ProtocolException(ErrorCodes.E_TOO_MANY_TRANSFERS)
    }

    /**
     * blob 路由：`req.body` 已是 `nonce||ct` 原文，解密交给 [DesktopSession.openChunk]。
     * 返回 FileChunkAck（200/409/400/413/507 由 [com.erci.link.net.BlobHandler] 调用方映射）。
     */
    suspend fun onBlob(
        session: DesktopSession,
        transferId: String?,
        fileId: String?,
        offsetText: String?,
        body: ByteArray,
    ): com.erci.link.protocol.BlobResponse {
        if (transferId == null || fileId == null || offsetText == null) {
            return badBlob(ErrorCodes.E_BLOB_BAD_CHUNK, 400)
        }
        val offset = offsetText.toLongOrNull() ?: return badBlob(ErrorCodes.E_BLOB_BAD_CHUNK, 400)
        val plain = try {
            session.openChunk(transferId, fileId, offset, body)
        } catch (e: ProtocolException) {
            return badBlob(e.code, 400)
        } catch (e: Exception) {
            return badBlob(ErrorCodes.E_AEAD_FAILED, 400)
        }
        val expectSha = CryptoBox.sha256Hex(plain)
        val assembler = assemblers[session.peerId] ?: return badBlob(ErrorCodes.E_TRANSFER_GONE, 409)
        val state = findInState(session.peerId, transferId) ?: return badBlob(ErrorCodes.E_TRANSFER_GONE, 409)
        val received = try {
            assembler.accept(fileId, offset, plain, expectSha)
        } catch (e: ProtocolException) {
            val code = e.code
            val status = when (code) {
                ErrorCodes.E_FILE_OFFSET_GAP -> 409
                ErrorCodes.E_FILE_TOO_LARGE -> 413
                ErrorCodes.E_DISK_FULL -> 507
                else -> 400
            }
            state.errorCode = code
            state.status = if (status == 409) state.status else TxStatus.FAILED
            publish()
            return badBlob(code, status, state, transferId, fileId, offset)
        }
        state.fileReceived[fileId] = received
        state.entries[fileId]?.let { entry -> writeOffset(entry, received) }
        state.received = state.fileReceived.values.sum()
        state.updatedAt = clock()
        val now = clock()
        state.samples.addLast(now to state.received)
        while (state.samples.size > 8) state.samples.removeFirst()
        if (state.samples.size >= 2) {
            val (t0, b0) = state.samples.first()
            val dt = now - t0
            if (dt >= 500) state.lastBps = ((state.received - b0) * 1000 / dt).coerceAtLeast(0)
        }
        publish()
        afterChunkAccepted?.invoke(session, received)
        val allDone = state.entries.values.all { e -> (state.fileReceived[e.fileId] ?: 0L) >= e.size }
        if (allDone && state.status != TxStatus.COMPLETED) completeIncoming(session, state, assembler)
        val ack = FileChunkAck(received = received, duplicate = false, sha256Ok = true, transferId = transferId, fileId = fileId)
        return com.erci.link.protocol.BlobResponse(200, encodeAck(ack), ack)
    }

    private suspend fun completeIncoming(session: DesktopSession, state: State, assembler: ChunkAssembler) {
        val digests = mutableListOf<FileDigest>()
        val donePaths = mutableListOf<String>()
        try {
            for ((fileId, entry) in state.entries) {
                val path = assembler.commit(fileId)
                donePaths += path.toString()
                digests += FileDigest(fileId, entry.sha256)
                state.fileReceived[fileId] = entry.size
                clearOffset(entry)
            }
        } catch (e: ProtocolException) {
            state.status = TxStatus.FAILED
            state.errorCode = e.code
            publish()
            state.entries.keys.forEach { assembler.abort(it) }
            state.entries.values.forEach { clearOffset(it) }
            return
        } catch (e: Exception) {
            state.status = TxStatus.FAILED
            state.errorCode = ErrorCodes.E_IO
            publish()
            return
        }
        state.status = TxStatus.COMPLETED
        state.received = state.totalBytes()
        state.updatedAt = clock()
        publish()
        runCatching { session.notify(MsgType.FILE_FINISH, FileFinish(state.transferId, digests)) }
        _done.tryEmit(TransferDone(state.transferId, TxDirection.IN, donePaths))
        history?.append(
            HistoryEntry(
                kind = HistoryEntry.TRANSFER,
                at = clock(),
                origin = state.peerId,
                size = state.received,
                fileName = state.entries.values.joinToString(", ") { it.name }.take(200),
                direction = "in",
                status = "ok",
                peerId = state.peerId,
            ),
        )
        Log.info("接收完成 文件数=${donePaths.size} 字节=${state.received}")
    }

    private suspend fun onRemoteProgress(session: DesktopSession, peerId: String, frame: Frame) {
        val p = session.decode(MsgType.FILE_PROGRESS, frame, FileProgress::class)
        val state = findInState(peerId, p.transferId) ?: return
        state.received = p.received
        state.updatedAt = clock()
        state.lastBps = p.bps
        state.etaSec = p.etaSec
        publish()
    }

    private suspend fun onFinish(session: DesktopSession, peerId: String, frame: Frame) {
        val finish = session.decode(MsgType.FILE_FINISH, frame, FileFinish::class)
        val state = findInState(peerId, finish.transferId) ?: return
        if (state.direction != TxDirection.OUT) return
        val expected = state.entries
        val mismatched = finish.files.any { d -> expected[d.fileId]?.sha256?.let { it != d.sha256 } ?: true }
        if (mismatched || finish.files.size != expected.size) {
            state.status = TxStatus.FAILED
            state.errorCode = ErrorCodes.E_FILE_HASH_MISMATCH
        } else {
            state.status = TxStatus.COMPLETED
            state.received = state.totalBytes()
            sendPaths[peerId]?.let { map -> expected.keys.forEach { map.remove(it) } }
        }
        state.updatedAt = clock()
        publish()
        if (state.status == TxStatus.COMPLETED) {
            _done.tryEmit(TransferDone(state.transferId, TxDirection.OUT, emptyList()))
            history?.append(
                HistoryEntry(
                    kind = HistoryEntry.TRANSFER,
                    at = clock(),
                    origin = peerId,
                    size = state.received,
                    fileName = expected.values.joinToString(", ") { it.name }.take(200),
                    direction = "out",
                    status = "ok",
                    peerId = peerId,
                ),
            )
        }
    }

    private suspend fun onCancel(session: DesktopSession, peerId: String, frame: Frame) {
        val cancel = session.decode(MsgType.FILE_CANCEL, frame, FileCancel::class)
        val state = findInState(peerId, cancel.transferId) ?: return
        state.status = when (cancel.reason) {
            CancelReason.USER, CancelReason.PEER -> TxStatus.CANCELED
            else -> TxStatus.FAILED
        }
        state.updatedAt = clock()
        if (state.direction == TxDirection.IN) {
            val assembler = assemblers[peerId]
            state.entries.keys.forEach { runCatching { assembler?.abort(it) } }
            // 取消后 `.part` 已被删除，残留偏移必须清掉，否则下次会按不存在的半截文件续传
            state.entries.values.forEach { clearOffset(it) }
        }
        publish()
    }

    // ---------------- 持久化与工具 ----------------

    /** 续传元数据按文件内容摘要寻址：`<metaDir>/resume/<sha256>.meta`，纯文本十进制已收字节数。 */
    private fun metaFile(entry: FileEntry): Path = metaDir.resolve("resume").resolve("${entry.sha256}.meta")

    private fun readOffset(entry: FileEntry): Long {
        val f = metaFile(entry)
        return runCatching { Files.readString(f).trim().toLong() }.getOrDefault(0L)
    }

    private fun writeOffset(entry: FileEntry, offset: Long) {
        runCatching {
            val f = metaFile(entry)
            Files.createDirectories(f.parent)
            val tmp = f.resolveSibling("${entry.sha256}.meta.tmp")
            Files.writeString(tmp, offset.toString())
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun clearOffset(entry: FileEntry) {
        runCatching { Files.deleteIfExists(metaFile(entry)) }
    }

    private fun findInState(peerId: String, transferId: String): State? = states[key(peerId, transferId)]

    private fun badBlob(
        code: Int,
        status: Int,
        state: State? = null,
        transferId: String? = null,
        fileId: String? = null,
        offset: Long = 0,
    ): com.erci.link.protocol.BlobResponse {
        val ack = FileChunkAck(received = state?.received ?: offset, sha256Ok = false, transferId = transferId, fileId = fileId, code = code)
        return com.erci.link.protocol.BlobResponse(status, encodeAck(ack), ack)
    }

    private fun encodeAck(ack: FileChunkAck): ByteArray =
        kotlinx.serialization.json.Json.encodeToString(FileChunkAck.serializer(), ack).toByteArray(Charsets.UTF_8)

    private fun sha256Of(path: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input: InputStream ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        // 直接取文件内容的摘要：不能再喂给 sha256Hex（那会把摘要二次哈希，和接收侧按内容算出的值对不上）
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun viewOf(state: State): TransferView = TransferView(
        transferId = state.transferId,
        peerId = state.peerId,
        direction = state.direction,
        status = state.status,
        totalBytes = state.totalBytes(),
        receivedBytes = state.received,
        bps = state.lastBps,
        etaSec = state.etaSec,
        startedAt = state.startedAt,
        updatedAt = state.updatedAt,
        files = state.entries.values.map { e -> TxFile(e.fileId, e.name, e.size, state.fileReceived[e.fileId] ?: 0L) },
        errorCode = state.errorCode,
    )

    private fun publish() {
        _transfers.value = states.values.sortedByDescending { it.updatedAt }.map { viewOf(it) }
    }
}

