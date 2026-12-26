package com.erci.link.protocol

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 分块重组（ADR-02 §2.7）：乱序、重复、越界、断点续传、整文件 sha256。
 * 全文件校验由 [InMemoryFileSink.digest] 提供，覆盖"平台能算 digest"与"算不了退化"两条路径。
 */
class ChunkAssemblerTest {

    private val chunk = 16

    private fun entry(fileId: String = "f1", size: Int = 40, sha: String = "") = FileEntry(
        fileId = fileId,
        name = "示例.bin",
        relPath = null,
        size = size.toLong(),
        sha256 = sha,
    )

    private fun assembler(sink: InMemoryFileSink, chunkSize: Int = chunk): ChunkAssembler = ChunkAssembler(sink, chunkSize = chunkSize)

    private fun bytes(n: Int, seed: Int = 0): ByteArray = ByteArray(n) { i -> (seed + i).toByte() }

    @Test
    fun `顺序接收并提交`(): Unit = runBlocking {
        val sink = InMemoryFileSink()
        val data = bytes(40)
        val a = assembler(sink)
        a.begin(entry(sha = CryptoBox.sha256Hex(data)))
        assertEquals(16L, a.accept("f1", 0, data.copyOfRange(0, 16), chunkSha(data, 0, 16)))
        assertEquals(32L, a.accept("f1", 16, data.copyOfRange(16, 32), chunkSha(data, 16, 16)))
        assertEquals(40L, a.accept("f1", 32, data.copyOfRange(32, 40), chunkSha(data, 32, 8)))
        val path = a.commit("f1")
        assertTrue(path.toString().contains("f1"))
        assertEquals(Hex.of(data), Hex.of(sink.fullBytes("f1")!!))
    }

    @Test
    fun `乱序块必须等待、不得静默丢`(): Unit = runBlocking {
        val sink = InMemoryFileSink()
        val data = bytes(40)
        val a = assembler(sink)
        a.begin(entry(sha = CryptoBox.sha256Hex(data)))
        val gap = assertThrows(ProtocolException::class.java) {
            runBlocking { a.accept("f1", 16, data.copyOfRange(16, 32), chunkSha(data, 16, 16)) }
        }
        assertEquals(ErrCode.E4002, gap.code)
        assertEquals(0L, a.receivedOf("f1"))
    }

    @Test
    fun `重复块幂等返回已收字节数`(): Unit = runBlocking {
        val sink = InMemoryFileSink()
        val data = bytes(32)
        val a = assembler(sink)
        a.begin(entry(size = 32, sha = CryptoBox.sha256Hex(data)))
        val blk = data.copyOfRange(0, 16)
        val sha = chunkSha(data, 0, 16)
        assertEquals(16L, a.accept("f1", 0, blk, sha))
        assertEquals(16L, a.accept("f1", 0, blk, sha))
        assertEquals(16L, a.receivedOf("f1"))
    }

    @Test
    fun `越界与跨块重叠都拒 E4002`(): Unit = runBlocking {
        val sink = InMemoryFileSink()
        val data = bytes(40)
        val a = assembler(sink)
        a.begin(entry(sha = CryptoBox.sha256Hex(data)))
        a.accept("f1", 0, data.copyOfRange(0, 16), chunkSha(data, 0, 16))
        val overlap = assertThrows(ProtocolException::class.java) {
            runBlocking { a.accept("f1", 8, data.copyOfRange(8, 24), chunkSha(data, 8, 16)) }
        }
        assertEquals(ErrCode.E4002, overlap.code)
        val beyond = assertThrows(ProtocolException::class.java) {
            runBlocking { a.accept("f1", 40, ByteArray(4), CryptoBox.sha256Hex(ByteArray(4))) }
        }
        assertEquals(ErrCode.E4002, beyond.code)
    }

    @Test
    fun `断点续传从已有 offset 继续`(): Unit = runBlocking {
        val sink = InMemoryFileSink()
        val data = bytes(40)
        sink.preload("f1", data.copyOfRange(0, 16))
        val a = assembler(sink)
        a.begin(entry(sha = CryptoBox.sha256Hex(data)), resumeOffset = 16)
        assertEquals(16L, a.receivedOf("f1"))
        a.accept("f1", 16, data.copyOfRange(16, 32), chunkSha(data, 16, 16))
        a.accept("f1", 32, data.copyOfRange(32, 40), chunkSha(data, 32, 8))
        a.commit("f1")
        assertEquals(Hex.of(data), Hex.of(sink.fullBytes("f1")!!))
    }

    @Test
    fun `整文件 sha 不符拒 E4001 且丢弃 part`(): Unit = runBlocking {
        val sink = InMemoryFileSink()
        val data = bytes(32)
        val a = assembler(sink)
        a.begin(entry(size = 32, sha = "00".repeat(32)))
        a.accept("f1", 0, data.copyOfRange(0, 16), chunkSha(data, 0, 16))
        a.accept("f1", 16, data.copyOfRange(16, 32), chunkSha(data, 16, 16))
        val e = assertThrows(ProtocolException::class.java) { runBlocking { a.commit("f1") } }
        assertEquals(ErrCode.E4001, e.code)
        assertTrue(sink.aborted.contains("f1"))
    }

    @Test
    fun `单块 sha 不符拒 E4007`(): Unit = runBlocking {
        val sink = InMemoryFileSink()
        val a = assembler(sink)
        a.begin(entry(size = 40))
        val e = assertThrows(ProtocolException::class.java) {
            runBlocking { a.accept("f1", 0, ByteArray(16), "deadbeef") }
        }
        assertEquals(ErrCode.E4007, e.code)
    }

    @Test
    fun `未收满就 commit 拒 E4001`(): Unit = runBlocking {
        val sink = InMemoryFileSink()
        val a = assembler(sink)
        a.begin(entry())
        val e = assertThrows(ProtocolException::class.java) { runBlocking { a.commit("f1") } }
        assertEquals(ErrCode.E4001, e.code)
        assertTrue(sink.aborted.contains("f1"))
    }

    @Test
    fun `未知 fileId 拒 E4004`(): Unit = runBlocking {
        val sink = InMemoryFileSink()
        val a = assembler(sink)
        val e = assertThrows(ProtocolException::class.java) {
            runBlocking { a.accept("nope", 0, ByteArray(4), "00") }
        }
        assertEquals(ErrCode.E4004, e.code)
    }

    private fun chunkSha(data: ByteArray, offset: Int, len: Int): String =
        CryptoBox.sha256Hex(data.copyOfRange(offset, offset + len))
}
