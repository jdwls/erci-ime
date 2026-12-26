package com.erci.asr.model

import android.content.Context
import android.util.Log
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale

/**
 * 模型获取结果。
 *
 * [Failed.reason] 只放原因码或异常类名（如 `network:SocketTimeoutException`、
 * `sha256_mismatch:model.int8.onnx`），不放路径、URL、设备信息等隐私内容。
 */
sealed class InstallResult {
    /** 模型已存在且大小/sha256 校验通过，本次未下载。 */
    object Ready : InstallResult()

    /** 本次完成下载、解压并校验通过。 */
    object Downloaded : InstallResult()

    /** 获取失败；已下载的坏文件会被清理，可重试。 */
    data class Failed(val reason: String) : InstallResult()
}

/**
 * FunASR Paraformer 模型安装器：下载 -> 校验 -> 解压 -> 逐文件校验 -> 原子落盘。
 *
 * - 运行期目录：`filesDir/models/paraformer/{model_quant_sherpa.with_runtime_opt.ort,tokens.txt}`
 * - 下载目录：`filesDir/downloads/model.tar.bz2`（临时文件 `.part`，成功后删除归档）
 * - 线程：同步阻塞，下载/解压/哈希都在调用线程执行。**必须从工作线程调用**，
 *   主线程调用会被系统以 `NetworkOnMainThreadException` 拒绝，最终转成 [InstallResult.Failed]。
 * - 并发：进程内 `synchronized` 串行化；重复调用只会产生一个下载任务，后来者等待后直接命中
 *   [InstallResult.Ready]。
 * - 例外：本入口不抛出异常，所有失败都转成 [InstallResult.Failed]。
 */
object ModelInstaller {

    private const val TAG = "ModelInstaller"
    private const val MANIFEST_ASSET = "model-manifest.json"
    private const val MODEL_SUBDIR = "models/paraformer"
    private const val DOWNLOAD_SUBDIR = "downloads"
    private const val ARCHIVE_NAME = "model.tar.bz2"
    private const val PART_SUFFIX = ".part"
    private const val META_SUFFIX = ".part.meta"

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val BUFFER_SIZE = 64 * 1024
    private const val PROGRESS_INTERVAL_MS = 200L
    private const val MAX_RETRIES = 2

    private val RETRY_DELAY_MS = longArrayOf(2_000L, 4_000L)

    private val lock = Any()

    /** 进程内哈希缓存，避免每次 prepare 都重算 239MB；键含 size+mtime，文件被替换即失效。 */
    private val verifiedCache = HashMap<String, Boolean>()

    /**
     * 确保模型就绪。
     *
     * @param onProgress 下载进度回调 `(已下载字节, 总字节)`，按 200ms 节流；拷贝完成时必有一次
     *   `done == total` 的收尾回调。总长度未知时 `total` 取当前 `done`。
     */
    fun ensureModel(
        context: Context,
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }
    ): InstallResult = synchronized(lock) {
        try {
            install(context, onProgress)
        } catch (t: Throwable) {
            if (t is InterruptedException) Thread.currentThread().interrupt()
            Log.w(TAG, "ensureModel failed: " + t.javaClass.simpleName)
            InstallResult.Failed("exception:" + t.javaClass.simpleName)
        }
    }

    private fun install(context: Context, onProgress: (Long, Long) -> Unit): InstallResult {
        val app = context.applicationContext ?: context
        val manifest = readManifest(app)
            ?: return InstallResult.Failed("manifest_missing")

        val modelDir = File(app.filesDir, MODEL_SUBDIR)
        if (!modelDir.isDirectory && !modelDir.mkdirs()) {
            return InstallResult.Failed("io:mkdirs")
        }
        deleteTemps(modelDir)

        if (manifest.files.all { isFileValid(modelDir, it) }) {
            Log.i(TAG, "model ready (verified)")
            return InstallResult.Ready
        }

        val downloadDir = File(app.filesDir, DOWNLOAD_SUBDIR)
        if (!downloadDir.isDirectory && !downloadDir.mkdirs()) {
            return InstallResult.Failed("io:mkdirs")
        }
        val archive = File(downloadDir, ARCHIVE_NAME)
        val part = File(downloadDir, ARCHIVE_NAME + PART_SUFFIX)
        val meta = File(downloadDir, ARCHIVE_NAME + META_SUFFIX)

        // 归档已完整且校验过（例如上次解压失败后重跑）：跳过下载。
        val archiveUsable = archive.isFile &&
            archive.length() == manifest.archiveSize &&
            sha256(archive).equals(manifest.archiveSha256, ignoreCase = true)
        if (!archiveUsable) {
            archive.delete()
            val downloadError = downloadWithRetry(manifest, part, meta, onProgress)
            if (downloadError != null) return downloadError
            if (part.length() != manifest.archiveSize) {
                part.delete()
                meta.delete()
                return InstallResult.Failed("size_mismatch:archive")
            }
            if (!sha256(part).equals(manifest.archiveSha256, ignoreCase = true)) {
                part.delete()
                meta.delete()
                return InstallResult.Failed("sha256_mismatch:archive")
            }
            try {
                moveAtomic(part, archive)
            } catch (e: IOException) {
                Log.w(TAG, "archive move failed: " + e.javaClass.simpleName)
                return InstallResult.Failed("io:" + e.javaClass.simpleName)
            }
        }
        meta.delete()

        val extractError = extract(archive, modelDir, manifest)
        if (extractError != null) {
            archive.delete()
            deleteTemps(modelDir)
            return InstallResult.Failed(extractError)
        }

        for (spec in manifest.files) {
            if (!isFileValid(modelDir, spec)) {
                File(modelDir, spec.name).delete()
                archive.delete()
                return InstallResult.Failed("sha256_mismatch:" + spec.name)
            }
        }

        // 155MB 归档只用于一次安装；解压校验通过后删除，省出设备空间。
        archive.delete()
        Log.i(TAG, "model downloaded and verified")
        return InstallResult.Downloaded
    }

    // ---------------------------------------------------------------- download

    /** @return null 表示成功；否则是已映射好的失败结果。 */
    private fun downloadWithRetry(
        manifest: Manifest,
        part: File,
        meta: File,
        onProgress: (Long, Long) -> Unit
    ): InstallResult? {
        var attempt = 0
        while (true) {
            try {
                downloadOnce(manifest, part, meta, onProgress)
                return null
            } catch (e: IOException) {
                if (attempt >= MAX_RETRIES) {
                    Log.w(TAG, "download failed: " + e.javaClass.simpleName)
                    return InstallResult.Failed("network:" + e.javaClass.simpleName)
                }
                val delay = RETRY_DELAY_MS[attempt]
                attempt++
                Log.w(TAG, "download retry $attempt after ${delay}ms: ${e.javaClass.simpleName}")
                try {
                    Thread.sleep(delay)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return InstallResult.Failed("interrupted")
                }
            }
        }
    }

    /**
     * 单次下载尝试。[part] 存在时用 `Range` 续传，并用上次响应的 `ETag`/`Last-Modified`
     * 作为 `If-Range`，防止服务端内容变化后拼出坏文件。
     */
    private fun downloadOnce(
        manifest: Manifest,
        part: File,
        meta: File,
        onProgress: (Long, Long) -> Unit
    ) {
        val existing = if (part.isFile) part.length() else 0L
        val ifRange = readIfRange(meta)
        val conn = (URL(manifest.url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            // 不要压缩传输，Range 偏移必须对应文件真实字节。
            setRequestProperty("Accept-Encoding", "identity")
            if (existing > 0L) {
                setRequestProperty("Range", "bytes=$existing-")
                if (!ifRange.isNullOrBlank()) setRequestProperty("If-Range", ifRange)
            }
        }
        try {
            when (val code = conn.responseCode) {
                HttpURLConnection.HTTP_PARTIAL -> {
                    val length = conn.contentLengthLong
                    val total = if (length > 0L) existing + length else manifest.archiveSize
                    copyBody(conn, part, existing, total, onProgress)
                }
                HttpURLConnection.HTTP_OK -> {
                    // 服务端忽略 Range（或 If-Range 不匹配）：整包重下。
                    val length = conn.contentLengthLong
                    val total = if (length > 0L) length else manifest.archiveSize
                    copyBody(conn, part, 0L, total, onProgress)
                }
                416 -> { // HTTP_REQUESTED_RANGE_NOT_SATISFIABLE：Android 的 HttpURLConnection 未导出该常量
                    part.delete()
                    meta.delete()
                    throw IOException("http_416")
                }
                else -> throw IOException("http_$code")
            }
            // ETag/Last-Modified 只用于下一次续传的 If-Range，写失败不影响主流程。
            // 弱 ETag（W/"..."）不能作为 If-Range 校验器，退回 Last-Modified。
            val etag = conn.getHeaderField("ETag")
            val validator = if (etag != null && !etag.startsWith("W/", ignoreCase = true)) {
                etag
            } else {
                conn.getHeaderField("Last-Modified")
            }
            writeIfRange(meta, validator)
        } finally {
            conn.disconnect()
        }
    }

    private fun copyBody(
        conn: HttpURLConnection,
        part: File,
        offset: Long,
        total: Long,
        onProgress: (Long, Long) -> Unit
    ) {
        var done = offset
        var lastCallback = 0L
        notifyProgress(onProgress, done, if (total > 0L) total else done)

        BufferedInputStream(conn.inputStream, BUFFER_SIZE).use { input ->
            FileOutputStream(part, offset > 0L).use { out ->
                val buf = ByteArray(BUFFER_SIZE)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    val now = System.currentTimeMillis()
                    if (now - lastCallback >= PROGRESS_INTERVAL_MS) {
                        lastCallback = now
                        notifyProgress(onProgress, done, if (total > 0L) total else done)
                    }
                }
                out.flush()
            }
        }
        val reportedTotal = if (total > 0L) total else done
        notifyProgress(onProgress, done, reportedTotal)
        if (total > 0L && done < total) throw IOException("truncated")
    }

    /** 进度回调是调用方的代码；它抛异常不应把一次正常下载判成失败。 */
    private fun notifyProgress(onProgress: (Long, Long) -> Unit, done: Long, total: Long) {
        try {
            onProgress(done, total)
        } catch (e: Exception) {
            Log.w(TAG, "progress callback failed: " + e.javaClass.simpleName)
        }
    }

    // ---------------------------------------------------------------- extract

    /**
     * 逐条解出清单中的文件：先写 `<name>.tmp`，再原子 rename，避免服务看到半截文件。
     * 归档根目录名不固定（如 `sherpa-onnx-.../model.int8.onnx`），按 basename 匹配。
     *
     * @return null 表示成功；否则为原因码。
     */
    private fun extract(archive: File, modelDir: File, manifest: Manifest): String? {
        val wanted = manifest.files.associateBy { it.name }
        var extracted = 0
        try {
            BZip2CompressorInputStream(
                BufferedInputStream(FileInputStream(archive), BUFFER_SIZE), true
            ).use { bz ->
                TarArchiveInputStream(bz).use { tar ->
                    while (true) {
                        val entry = tar.nextEntry ?: break
                        if (!entry.isFile) continue
                        val name = entry.name.substringAfterLast('/')
                        val spec = wanted[name] ?: continue
                        if (name.isEmpty() || name == "." || name == ".." || spec.name != name) continue
                        val tmp = File(modelDir, name + ".tmp")
                        try {
                            FileOutputStream(tmp).use { out -> copyEntry(tar, out, entry.size) }
                            moveAtomic(tmp, File(modelDir, name))
                        } catch (e: IOException) {
                            tmp.delete()
                            throw e
                        }
                        extracted++
                        Log.i(TAG, "extracted $name (" + entry.size + " B)")
                    }
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "extract failed: " + e.javaClass.simpleName)
            return "extract:" + e.javaClass.simpleName
        }
        if (extracted != manifest.files.size) {
            Log.w(TAG, "extract missing files: $extracted/" + manifest.files.size)
            return "extract:missing_files"
        }
        return null
    }

    private fun copyEntry(input: InputStream, out: OutputStream, declaredSize: Long) {
        val buf = ByteArray(BUFFER_SIZE)
        if (declaredSize < 0L) {
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            return
        }
        var remaining = declaredSize
        while (remaining > 0L) {
            val n = input.read(buf, 0, minOf(remaining, buf.size.toLong()).toInt())
            if (n < 0) throw IOException("tar_eof")
            out.write(buf, 0, n)
            remaining -= n
        }
    }

    // ---------------------------------------------------------------- helpers

    private data class ModelFile(val name: String, val size: Long, val sha256: String)

    private data class Manifest(
        val version: String,
        val url: String,
        val archiveSha256: String,
        val archiveSize: Long,
        val files: List<ModelFile>
    )

    private fun readManifest(context: Context): Manifest? {
        return try {
            val text = context.assets.open(MANIFEST_ASSET)
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            val json = JSONObject(text)
            val array = json.getJSONArray("files")
            val files = ArrayList<ModelFile>(array.length())
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val name = item.getString("path").substringAfterLast('/')
                if (name.isEmpty() || name == "." || name == "..") return null
                files.add(
                    ModelFile(
                        name = name,
                        size = item.getLong("size"),
                        sha256 = item.getString("sha256")
                    )
                )
            }
            if (files.isEmpty()) return null
            Manifest(
                version = json.optString("version"),
                url = json.getString("url"),
                archiveSha256 = json.getString("archiveSha256"),
                archiveSize = json.getLong("archiveSize"),
                files = files
            )
        } catch (e: Exception) {
            Log.w(TAG, "manifest unreadable: " + e.javaClass.simpleName)
            null
        }
    }

    private fun isFileValid(dir: File, spec: ModelFile): Boolean {
        val file = File(dir, spec.name)
        if (!file.isFile || file.length() != spec.size) return false
        val key = file.absolutePath + ":" + file.length() + ":" + file.lastModified()
        if (verifiedCache[key] == true) return true
        val hash = try {
            sha256(file)
        } catch (e: IOException) {
            return false
        }
        val ok = hash.equals(spec.sha256, ignoreCase = true)
        if (ok) {
            if (verifiedCache.size > 16) verifiedCache.clear()
            verifiedCache[key] = true
        }
        return ok
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(BUFFER_SIZE)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    private fun moveAtomic(src: File, dst: File) {
        try {
            Files.move(
                src.toPath(), dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun deleteTemps(dir: File) {
        dir.listFiles()?.filter { it.name.endsWith(".tmp") }?.forEach { it.delete() }
    }

    private fun readIfRange(meta: File): String? = try {
        if (meta.isFile) meta.readText(Charsets.UTF_8).trim().ifEmpty { null } else null
    } catch (e: IOException) {
        null
    }

    private fun writeIfRange(meta: File, token: String?) {
        try {
            if (token.isNullOrBlank()) meta.delete() else meta.writeText(token, Charsets.UTF_8)
        } catch (e: IOException) {
            // 只影响续传优化，忽略。
        }
    }
}
