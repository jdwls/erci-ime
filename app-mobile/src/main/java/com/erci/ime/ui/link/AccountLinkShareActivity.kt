package com.erci.ime.ui.link

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.provider.OpenableColumns
import android.widget.Toast
import java.io.File

/**
 * M46/M47 Android 系统分享面板入口：单条文字、单文件或一次分享的多个文件。
 * 文件在独立线程逐一复制、校验、加密发送并立即清理缓存；未配对或离线时明确提示，不静默丢入后台。
 */
class AccountLinkShareActivity : Activity() {
    private data class SharedFile(val uri: Uri, val name: String)
    private var binder: AccountLinkService.LocalBinder? = null
    private var bound = false
    private var handled = false
    @Volatile private var sending = false
    private val connection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            bound = true; binder = service as? AccountLinkService.LocalBinder
            dispatch()
        }
        override fun onServiceDisconnected(name: ComponentName?) { binder = null; bound = false }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val action = intent?.action
        if (savedInstanceState != null || action !in setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) { finish(); return }
        bound = bindService(Intent(this, AccountLinkService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    /** 部分应用只把 URI 放到 ClipData；优先 EXTRA_STREAM，缺失时再从 ClipData 读取文件 URI。 */
    @Suppress("DEPRECATION")
    private fun sharedUris(): List<Uri> {
        val multiple: ArrayList<Uri>? = if (intent.action == Intent.ACTION_SEND_MULTIPLE) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM) else null
        val single: Uri? = if (intent.action == Intent.ACTION_SEND) intent.getParcelableExtra(Intent.EXTRA_STREAM) else null
        val extra: List<Uri?> = multiple ?: listOf(single)
        val clip: List<Uri?> = intent.clipData?.let { data -> (0 until data.itemCount).map { data.getItemAt(it).uri } }.orEmpty()
        val fromExtra = extra.filterNotNull()
        return (if (fromExtra.isNotEmpty()) fromExtra else clip.filterNotNull()).distinct()
    }

    private fun dispatch() {
        if (handled) return; handled = true
        val service = binder
        if (service == null || !service.isActive()) {
            Toast.makeText(this, "请先在二词输入法互联页开启自动配对并等待电脑在线，再重新分享", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, AccountLinkActivity::class.java))
            finish(); return
        }
        val targetId = AccountLinkShareTargets.targetDeviceId(intent)
        val targetName = targetId?.let { service.shareTargetName(it) }
        if (targetId != null && targetName == null) {
            Toast.makeText(this, "直达设备已离线，未发送到任何设备；请等待上线或从普通分享重新选择", Toast.LENGTH_LONG).show(); finish(); return
        }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        val uris = sharedUris()
        if (uris.isEmpty() && intent.action == Intent.ACTION_SEND && text != null) {
            if (text.isBlank() || text.toByteArray(Charsets.UTF_8).size > 65536) {
                Toast.makeText(this, "分享文字为空或超过64KiB", Toast.LENGTH_LONG).show(); finish(); return
            }
            confirm("发送分享文字？\n${text.take(80)}${if (text.length > 80) "…" else ""}", targetName) { sendText(service, text, targetId, targetName) }
        } else if (uris.isNotEmpty()) {
            if (uris.size > MAX_SHARE_FILES) {
                Toast.makeText(this, "一次最多分享 $MAX_SHARE_FILES 个文件，本次选择了 ${uris.size} 个", Toast.LENGTH_LONG).show(); finish(); return
            }
            val files = uris.map { SharedFile(it, shareFileName(displayName(it))) }
            val extra = if (text != null) "（随分享附带的文字不发送）\n" else ""
            val listed = files.take(5).joinToString("\n") { "· ${it.name}" } + if (files.size > 5) "\n…另有 ${files.size - 5} 个文件" else ""
            confirm("${extra}发送 ${files.size} 个文件？\n$listed\n\n将按顺序依次加密发送；某个文件失败不会撤销已发送的文件。", targetName) { sendFiles(service, files, targetId, targetName) }
        } else {
            Toast.makeText(this, "这次分享没有可发送的文字或文件", Toast.LENGTH_SHORT).show(); finish()
        }
    }

    private fun confirm(message: String, targetName: String? = null, action: () -> Unit) {
        if (isFinishing) return
        AlertDialog.Builder(this)
            .setTitle(if (targetName != null) "加密发送到 $targetName" else "加密发送到已连接设备")
            .setMessage(message)
            .setNegativeButton("取消") { _, _ -> finish() }
            .setPositiveButton("加密发送") { _, _ -> action() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun sendText(service: AccountLinkService.LocalBinder, text: String, targetId: String?, targetName: String?) {
        sending = true
        Toast.makeText(this, if (targetName != null) "正在加密发送到 $targetName…" else "正在加密发送分享文字…", Toast.LENGTH_SHORT).show()
        Thread({
            val result = if (targetId != null) service.sendClipboardTo(text, targetId) else service.sendClipboard(text)
            runOnUiThread { if (!isDestroyed) Toast.makeText(this, result.fold({ if (targetName != null) "已加密发送到 $targetName" else "已加密发送到 $it 台在线设备" }, { "分享发送失败：${it.message ?: "未知错误"}" }), Toast.LENGTH_LONG).show(); finish() }
        }, "erci-share-text").start()
    }

    private fun sendFiles(service: AccountLinkService.LocalBinder, files: List<SharedFile>, targetId: String?, targetName: String?) {
        sending = true
        Toast.makeText(this, if (targetName != null) "准备发送 ${files.size} 个文件到 $targetName…" else "准备发送 ${files.size} 个分享文件…", Toast.LENGTH_SHORT).show()
        Thread({
            var sent = 0
            var cancelled = false
            val failed = mutableListOf<String>()
            for (item in files) {
                var folder: File? = null
                val result = runCatching {
                    // 每个文件独立目录保留原始安全文件名；对端同名时协议自动改名，不覆盖已有文件。
                    folder = File(cacheDir, "share-${System.nanoTime()}").apply { if (!mkdirs()) error("无法创建分享缓存目录") }
                    val tmp = File(folder, item.name)
                    contentResolver.openInputStream(item.uri)?.use { input -> tmp.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024); var total = 0L
                        while (true) {
                            val n = input.read(buffer); if (n < 0) break
                            total += n; if (total > MAX_SHARE_BYTES) error("文件超过4GiB")
                            output.write(buffer, 0, n)
                        }
                    } } ?: error("无法读取分享的文件")
                    if (tmp.length() <= 0L) error("文件为空")
                    if (targetId != null) service.sendFileTo(tmp, targetId) else service.sendFile(tmp)
                }
                folder?.deleteRecursively()
                result.onSuccess { sent++ }.onFailure { error ->
                    val message = error.message ?: error.javaClass.simpleName
                    failed += "${item.name}：$message"
                    // 用户在互联页取消的是当前发送；不继续自动启动列表中的下一份。
                    if (message.contains("发送已取消")) cancelled = true
                }
                if (service.isFileSendCancelled()) cancelled = true
                if (cancelled) break
            }
            val unsent = files.size - sent - failed.size
            val summary = buildString {
                append("分享完成：已发送 $sent 个" + if (targetName != null) "到 $targetName" else "")
                if (failed.isNotEmpty()) append("，失败 ${failed.size} 个")
                if (cancelled) append("，已取消部分设备" + if (unsent > 0) "，余下 $unsent 个文件未发送" else "")
                if (failed.isNotEmpty()) append("\n").append(failed.take(3).joinToString("\n")).append(if (failed.size > 3) "\n…其余失败见连接状态" else "")
            }
            runOnUiThread { if (!isDestroyed) Toast.makeText(this, summary, Toast.LENGTH_LONG).show(); finish() }
        }, "erci-share-files").start()
    }

    @Deprecated("Block accidental exit while URI grant and background copy are in use")
    override fun onBackPressed() {
        if (sending) { Toast.makeText(this, "正在发送分享内容，请等待完成", Toast.LENGTH_SHORT).show(); return }
        super.onBackPressed()
    }

    private fun displayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    companion object {
        private const val MAX_SHARE_BYTES = 4L * 1024 * 1024 * 1024
        const val MAX_SHARE_FILES = 32

        /** 仅保留可安全落盘且符合账号通道限制（UTF-8 ≤ 180字节）的普通文件名。 */
        fun shareFileName(raw: String?): String {
            var candidate = raw.orEmpty().substringAfterLast('/').substringAfterLast('\\')
                .map { if (it in ":*?\"<>|" || it.isISOControl()) '_' else it }.joinToString("")
            if (candidate.isBlank() || candidate == "." || candidate == "..") candidate = "shared-file.bin"
            val result = StringBuilder()
            var bytes = 0
            for (cp in candidate.codePoints().toArray()) {
                val part = String(Character.toChars(cp)); val size = part.toByteArray(Charsets.UTF_8).size
                if (bytes + size > 180) break
                result.append(part); bytes += size
            }
            return result.toString().ifBlank { "shared-file.bin" }
        }
    }

    override fun onDestroy() {
        if (bound) runCatching { unbindService(connection) }
        bound = false
        super.onDestroy()
    }
}
