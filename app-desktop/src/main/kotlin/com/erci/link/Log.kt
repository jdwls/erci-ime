package com.erci.link

import java.security.MessageDigest
import java.util.logging.FileHandler
import java.util.logging.Formatter
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * 统一日志（ADR §2.2.7）。
 *
 * 红线：只允许记录 `deviceId[0..8]`、错误码、耗时；不得记录 payload、剪贴板内容、文件名、路径、密钥。
 * 需要引用用户内容时一律走 [redact]，只输出长度与内容哈希前 8 位。
 */
object Log {
    private const val MAX_BYTES = 5L * 1024 * 1024
    private const val MAX_FILES = 5

    private val logger: Logger = Logger.getLogger("com.erci.link")

    @Volatile
    private var fileHandler: FileHandler? = null

    fun initToConsole(enabled: Boolean) {
        if (enabled && logger.handlers.none { it is java.util.logging.ConsoleHandler }) {
            logger.addHandler(java.util.logging.ConsoleHandler().apply { formatter = PlainFormatter() })
        }
        logger.level = Level.INFO
    }

    fun initToFile(handlerTarget: java.nio.file.Path) {
        if (fileHandler != null) return
        runCatching {
            val handler = FileHandler(handlerTarget.toString(), MAX_BYTES.toInt(), MAX_FILES, true)
            // FileHandler 默认跟随平台编码（中文 Windows 为 GBK）；日志统一 UTF-8，便于跨环境读取
            runCatching { handler.setEncoding("UTF-8") }
            handler.formatter = PlainFormatter()
            logger.addHandler(handler)
            fileHandler = handler
        }
    }

    fun info(message: String) = logger.log(Level.INFO, message)

    fun warn(message: String, error: Throwable? = null) =
        logger.log(Level.WARNING, message, error)

    fun error(message: String, error: Throwable? = null) =
        logger.log(Level.SEVERE, message, error)

    fun debug(message: String) = logger.log(Level.FINE, message)

    /** 日志里引用用户内容时使用：只留长度与哈希前缀，原文永不出现在日志里。 */
    fun redact(text: String?): String = if (text == null) "null" else redact(text.toByteArray(Charsets.UTF_8))

    fun redact(bytes: ByteArray?): String {
        if (bytes == null) return "null"
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val prefix = digest.copyOf(8).joinToString("") { "%02x".format(it) }
        return "len=${bytes.size} hash8=$prefix"
    }

    /** 设备 ID 只记录前 8 位。 */
    fun device(deviceId: String?): String =
        if (deviceId.isNullOrEmpty()) "-" else deviceId.take(8)

    private class PlainFormatter : Formatter() {
        override fun format(record: LogRecord): String {
            val ts = java.time.Instant.ofEpochMilli(record.millis).toString()
            val level = record.level.name
            val line = if (record.thrown == null) record.message
            else "${record.message} :: ${record.thrown}"
            return "$ts $level $line\n"
        }
    }
}
