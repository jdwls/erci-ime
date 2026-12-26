package com.erci.link.protocol

import com.erci.link.protocol.platform.FileSink
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Path
import java.security.MessageDigest

/**
 * 分块接收器（ADR-02 §2.7.5 / §2.9.2）。
 *
 * - 严格顺序：同 `fileId` 只接受 `offset == 已收字节数` 的块；旧块重发按幂等返回 `received` 不落盘；
 *   跳号/跨过 received 的重叠一律 E4002（不写盘，避免 `.part` 被写脏）。
 * - 块级校验：`expectSha256` 为**明文块** SHA-256，不符 E4007 且不落盘（发送方只重发该块）。
 * - 整文件校验：`begin(entry)` 记录 `entry.sha256`；`commit` 前比对，不符则 [FileSink.abort] 并抛 E4001。
 *   全程从 0 顺序接收时用流式摘要；断点续传时优先用 [FileSink.digest]（平台可选能力）。
 *
 * 本类不碰文件系统：落盘全部经由 [FileSink]。
 */
class ChunkAssembler(
    private val sink: FileSink,
    private val chunkSize: Int = Protocol.CHUNK_SIZE,
    private val clock: ProtocolClock = SystemClock,
) {
    private class State(val entry: FileEntry, val handle: FileSink.Handle) {
        var received: Long = 0
        val digest: MessageDigest = MessageDigest.getInstance("SHA-256")

        /** 流式摘要已覆盖到的字节数（从 0 连续才可用）。 */
        var digestCoverage: Long = 0
    }

    private val states = HashMap<String, State>()
    private val mutex = Mutex()

    /** 登记一次接收（可带续传起点），返回平台句柄。重复 begin 视为重启并覆盖旧状态。 */
    suspend fun begin(entry: FileEntry, resumeOffset: Long = 0): FileSink.Handle = mutex.withLock {
        if (entry.size < 0 || entry.size > Protocol.MAX_FILE_SIZE) {
            throw ProtocolException(ErrorCodes.E_FILE_TOO_LARGE)
        }
        if (resumeOffset < 0 || resumeOffset > entry.size) {
            throw ProtocolException(ErrorCodes.E_FILE_OFFSET_GAP, "续传偏移越界")
        }
        val stale = states.remove(entry.fileId)
        if (stale != null) runCatching { sink.abort(stale.handle) }
        val handle = sink.begin(entry)
        val state = State(entry, handle).also { it.received = resumeOffset }
        states[entry.fileId] = state
        handle
    }

    /** 接收一块；返回服务端已连续收到的字节数。 */
    suspend fun accept(fileId: String, offset: Long, plain: ByteArray, expectSha256: String): Long = mutex.withLock {
        val st = states[fileId] ?: throw ProtocolException(ErrorCodes.E_TRANSFER_GONE)
        if (plain.isEmpty() || plain.size > chunkSize) {
            throw ProtocolException(ErrorCodes.E_BLOB_BAD_CHUNK, "块长度非法")
        }
        if (!CryptoBox.sha256Hex(plain).equals(expectSha256, ignoreCase = true)) {
            throw ProtocolException(ErrorCodes.E_BLOB_BAD_CHUNK, "块 SHA-256 不符")
        }
        if (offset < 0 || offset + plain.size > st.entry.size) {
            throw ProtocolException(ErrorCodes.E_FILE_OFFSET_GAP, "块越过文件末尾")
        }
        // 幂等：完整落在已收区间内的旧块，不写盘直接回 received
        if (offset < st.received) {
            if (offset + plain.size <= st.received) return@withLock st.received
            throw ProtocolException(ErrorCodes.E_FILE_OFFSET_GAP, "跨过已收位置的重叠块")
        }
        if (offset > st.received) throw ProtocolException(ErrorCodes.E_FILE_OFFSET_GAP, "偏移跳跃")
        sink.append(st.handle, offset, plain)
        st.received = offset + plain.size
        if (st.digestCoverage == offset) {
            st.digest.update(plain)
            st.digestCoverage = st.received
        }
        st.received
    }

    /** 收尾：校整文件 SHA-256 → 平台原子改名，返回最终路径。 */
    suspend fun commit(fileId: String): Path = mutex.withLock {
        val st = states.remove(fileId) ?: throw ProtocolException(ErrorCodes.E_TRANSFER_GONE)
        if (st.received != st.entry.size) {
            runCatching { sink.abort(st.handle) }
            throw ProtocolException(ErrorCodes.E_FILE_HASH_MISMATCH, "文件未接收完整")
        }
        val streamed = if (st.digestCoverage == st.received) Hex.of(st.digest.digest()) else null
        val actual = sink.digest(st.handle) ?: streamed
        if (actual != null && !actual.equals(st.entry.sha256, ignoreCase = true)) {
            runCatching { sink.abort(st.handle) }
            throw ProtocolException(ErrorCodes.E_FILE_HASH_MISMATCH, "整文件 SHA-256 不一致")
        }
        Path.of(sink.commit(st.handle))
    }

    suspend fun abort(fileId: String) {
        val st = mutex.withLock { states.remove(fileId) }
        st?.let { runCatching { sink.abort(it.handle) } }
    }

    /** 当前已连续收到的字节数（会话层回 `file.chunk.ack` 用）。 */
    fun receivedOf(fileId: String): Long? = states[fileId]?.received

    /** 声称要续传的偏移是否与本地实际一致（`file.accept` 前的预检）。 */
    fun supportsResume(fileId: String, offset: Long): Boolean {
        val st = states[fileId] ?: return false
        return offset == st.received
    }
}
