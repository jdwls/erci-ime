package com.erci.link.platform

import com.erci.link.Log
import com.erci.link.protocol.FileEntry
import com.erci.link.protocol.Hex
import com.erci.link.protocol.platform.FileSink
import com.erci.link.protocol.platform.FileSink.Handle
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * 桌面落盘（ADR §2.7.3）：`.part` 追加写、提交前 fsync、EOF 校验后原子改名。
 *
 * 目录取设置里的下载目录；文件名做净化（去路径分隔符/控制字符），重名自动加 ` (n)`。
 */
class DesktopFileSink(
    private val targetDir: () -> Path,
) : FileSink {

    override suspend fun begin(entry: FileEntry): Handle {
        val dir = targetDir()
        Files.createDirectories(dir)
        val target = unique(dir.resolve(sanitize(entry.name)))
        val part = target.resolveSibling(target.fileName.toString() + PART_SUFFIX)
        val channel = FileChannel.open(
            part,
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
        )
        val handle = Handle(entry.fileId, entry)
        handle.extras["target"] = target
        handle.extras["part"] = part
        handle.extras["channel"] = channel
        handle.extras["written"] = channel.size()
        return handle
    }

    override suspend fun append(h: Handle, offset: Long, bytes: ByteArray) {
        val channel = channelOf(h)
        if (channel.size() < offset) throw IOException("part 文件比续传偏移短")
        val buffer = ByteBuffer.wrap(bytes)
        var position = offset
        while (buffer.hasRemaining()) {
            val n = channel.write(buffer, position)
            if (n <= 0) throw IOException("写入未前进")
            position += n
        }
        h.extras["written"] = position
    }

    override suspend fun commit(h: Handle): String {
        val channel = channelOf(h)
        channel.force(true)
        channel.close()
        val part = h.extras["part"] as Path
        val target = h.extras["target"] as Path
        Files.move(part, target, StandardCopyOption.REPLACE_EXISTING)
        Log.info("接收完成 size=${(h.extras["written"] as? Long) ?: 0L} fileId=${h.fileId.take(8)}")
        return target.toString()
    }

    override suspend fun abort(h: Handle) {
        runCatching { channelOf(h).close() }
        val part = h.extras["part"] as? Path ?: return
        runCatching { Files.deleteIfExists(part) }
    }

    /** 续传时由整文件摘要复核；顺序接收时 ChunkAssembler 用流式摘要，不会调它。 */
    override suspend fun digest(h: Handle): String? {
        val part = h.extras["part"] as? Path ?: return null
        if (!Files.exists(part)) return null
        return Files.newInputStream(part).use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
            }
            Hex.of(digest.digest())
        }
    }

    private fun channelOf(h: Handle): FileChannel = h.extras["channel"] as FileChannel

    private fun sanitize(name: String): String {
        val cleaned = name
            .map { ch ->
                when {
                    ch.code < 32 -> '_'
                    ch in ILLEGAL -> '_'
                    else -> ch
                }
            }
            .joinToString("")
            .trim()
            .trimStart('.')
        val bounded = cleaned.take(200)
        return bounded.ifBlank { "file-" + java.util.UUID.randomUUID().toString().take(8) }
    }

    private fun unique(desired: Path): Path {
        if (!Files.exists(desired)) return desired
        val name = desired.fileName.toString()
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var index = 1
        while (true) {
            val candidate = desired.resolveSibling("$stem ($index)$ext")
            if (!Files.exists(candidate)) return candidate
            index += 1
            if (index > 999) throw IOException("同名文件过多")
        }
    }

    private companion object {
        const val PART_SUFFIX = ".part"
        val ILLEGAL = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
    }
}
