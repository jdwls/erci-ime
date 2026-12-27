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
 * M46 Android系统分享面板单条文本/单文件入口。
 * 不缓存内容：容量、加密、发送全部复用已认证账号通道；未开启配对时明确提示后打开互联页，不静默丢入后台。
 */
class AccountLinkShareActivity : Activity() {
    private var binder: AccountLinkService.LocalBinder? = null
    private var bound = false
    private var handled = false
    private val connection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            bound = true; binder = service as? AccountLinkService.LocalBinder
            dispatch()
        }
        override fun onServiceDisconnected(name: ComponentName?) { binder = null; bound = false }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null || intent?.action != Intent.ACTION_SEND) { finish(); return }
        bound = bindService(Intent(this, AccountLinkService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    private fun dispatch() {
        if (handled) return; handled = true
        val service = binder
        if (service == null || !service.isActive()) {
            Toast.makeText(this, "请先在二词输入法互联页开启自动配对并等待电脑在线，再重新分享", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, AccountLinkActivity::class.java))
            finish(); return
        }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        val stream: Uri? = intent.getParcelableExtra(Intent.EXTRA_STREAM)
        if (text != null && stream == null) {
            if (text.isBlank() || text.toByteArray(Charsets.UTF_8).size > 65536) {
                Toast.makeText(this, "分享文字为空或超过64KiB", Toast.LENGTH_LONG).show(); finish(); return
            }
            confirm("发送分享文字？\n${text.take(80)}${if (text.length > 80) "…" else ""}") { sendText(service, text) }
        } else if (stream != null) {
            val name = shareFileName(displayName(stream))
            val extra = if (text != null) "（同时含文字，本次只发送文件）\n" else ""
            confirm("${extra}发送文件：$name") { sendStream(service, stream, name) }
        } else {
            Toast.makeText(this, "这次分享没有可发送的文字或文件", Toast.LENGTH_SHORT).show(); finish()
        }
    }

    private fun confirm(message: String, action: () -> Unit) {
        if (isFinishing) return
        AlertDialog.Builder(this)
            .setTitle("加密发送到已连接设备")
            .setMessage(message)
            .setNegativeButton("取消") { _, _ -> finish() }
            .setPositiveButton("加密发送") { _, _ -> action() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun sendText(service: AccountLinkService.LocalBinder, text: String) {
        Toast.makeText(this, "正在加密发送分享文字…", Toast.LENGTH_SHORT).show()
        Thread({
            val result = service.sendClipboard(text)
            runOnUiThread { if (!isDestroyed) Toast.makeText(this, result.fold({ "已加密发送到 $it 台在线设备" }, { "分享发送失败：${it.message ?: "未知错误"}" }), Toast.LENGTH_LONG).show(); finish() }
        }, "erci-share-text").start()
    }

    private fun sendStream(service: AccountLinkService.LocalBinder, stream: Uri, name: String) {
        Toast.makeText(this, "正在准备分享文件…", Toast.LENGTH_SHORT).show()
        Thread({
            var folder: File? = null
            val result = runCatching {
                // 每个分享独立目录 + 原始安全文件名：对端看到真实文件名，命中的同名续传语义保持一致。
                folder = File(cacheDir, "share-${System.nanoTime()}").apply { if (!mkdirs()) error("无法创建分享缓存目录") }
                val tmp = File(folder, name)
                contentResolver.openInputStream(stream)?.use { input -> tmp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024); var total = 0L
                    while (true) {
                        val n = input.read(buffer); if (n < 0) break
                        total += n; if (total > MAX_SHARE_BYTES) error("文件超过4GiB")
                        output.write(buffer, 0, n)
                    }
                } } ?: error("无法读取分享的文件")
                if (tmp.length() <= 0L) error("文件为空")
                service.sendFile(tmp)
            }
            folder?.deleteRecursively()
            runOnUiThread { if (!isDestroyed) Toast.makeText(this, result.fold({ "分享文件已加密发送" }, { "分享发送失败：${it.message ?: it.javaClass.simpleName}" }), Toast.LENGTH_LONG).show(); finish() }
        }, "erci-share-file").start()
    }

    private fun displayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    /** 仅保留可安全落盘且符合账号通道限制（UTF-8 ≤ 180字节）的普通文件名。 */
    internal fun shareFileName(raw: String?): String {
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

    private companion object { const val MAX_SHARE_BYTES = 4L * 1024 * 1024 * 1024 }

    override fun onDestroy() {
        if (bound) runCatching { unbindService(connection) }
        bound = false
        super.onDestroy()
    }
}
