package com.erci.ime.ui.voice

import android.content.Context
import android.net.Uri
import com.erci.engine.ContextNgramModel
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * v0.1.69 模型管理：用户通过系统文件选择器导入原始 .erng 或其 zip压缩包。
 * 只接收一个普通流，先写 .install.part；最多80,000,000字节，解析验证ERCI-NG1头后才原子替换files里的只读模型。
 * 不执行zip内路径、不写明文、不联网；zip中仅寻找一个 *.erng，拒绝加密/超大/多文件歧义。
 */
object ContextModelManager {
    const val MAX_BYTES: Long = 80_000_000L
    const val RELATIVE_PATH = "models/context/context-zh.erng"

    data class Imported(val bytes: Long, val sha256: String)
    sealed interface ImportResult {
        data class Ok(val imported: Imported) : ImportResult
        data class Failed(val reason: String) : ImportResult
    }

    fun modelFile(context: Context): File = File(context.filesDir, RELATIVE_PATH)

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(64 * 1024).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 255) }
    }

    fun remove(context: Context): Boolean {
        val file = modelFile(context)
        return !file.exists() || file.delete()
    }

    fun import(context: Context, uri: Uri): ImportResult {
        val destination = modelFile(context)
        val parent = destination.parentFile ?: return ImportResult.Failed("model_dir_unavailable")
        if (!parent.isDirectory && !parent.mkdirs()) return ImportResult.Failed("model_dir_unavailable")
        val temp = File(parent, destination.name + ".install.part")
        temp.delete()
        try {
            val raw = context.contentResolver.openInputStream(uri) ?: return ImportResult.Failed("file_unreadable")
            val opened = raw.use { BufferedInputStream(it, 64 * 1024) }
            opened.mark(4); val magic = ByteArray(4); val got = opened.read(magic)
            opened.reset()
            val isZip = got == 4 && magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte()
            val md = MessageDigest.getInstance("SHA-256")
            val byteCount = if (!isZip) copyBounded(opened, temp, md, MAX_BYTES)
            else copyOneErngFromZip(opened, temp, md, MAX_BYTES)
            if (byteCount <= 0L) throw IllegalStateException("empty_model")
            if (byteCount > MAX_BYTES) throw IllegalStateException("over_80MB_budget")
            // 完整解析头/词表/各段偏移并mmap验证；任何坏文件在替换前被拒绝。
            val model = ContextNgramModel.open(temp.toPath())
            if (model.fileBytes != byteCount) throw IllegalStateException("declared_size_mismatch")
            temp.inputStream().use { } // ensure readable before publish
            try {
                Files.move(temp.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            return ImportResult.Ok(Imported(byteCount, md.digest().joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 255) }))
        } catch (t: Throwable) {
            temp.delete()
            return ImportResult.Failed(t.message?.take(64) ?: t.javaClass.simpleName)
        }
    }

    private fun copyBounded(input: InputStream, temp: File, md: MessageDigest, limit: Long): Long {
        var total = 0L
        val buf = ByteArray(64 * 1024)
        FileOutputStream(temp).use { out ->
            while (true) {
                val n = input.read(buf); if (n < 0) break
                total += n
                if (total > limit) throw IllegalStateException("over_80MB_budget")
                md.update(buf, 0, n); out.write(buf, 0, n)
            }
            out.fd.sync()
        }
        return total
    }

    private fun copyOneErngFromZip(raw: InputStream, temp: File, md: MessageDigest, limit: Long): Long {
        // PushbackInputStream is not required: ZipInputStream consumes our already-marked BufferedInputStream directly.
        raw.reset()
        ZipInputStream(raw).use { zip ->
            var found = 0
            var total = 0L
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name.substringAfterLast('/')
                if (entry.isDirectory || !name.endsWith(".erng") || entry.name.contains("..")) continue
                found++
                if (found > 1) throw IllegalStateException("multiple_erng_entries")
                total = copyBounded(zip, temp, md, limit)
                // ZipInputStream does not close underlying until end; after selected erng no second erng permitted.
            }
            // Continue scanning entries would require draining selected; loop above already drains via read to -1.
            if (found != 1) throw IllegalStateException("zip_missing_erng")
            return total
        }
    }
}
