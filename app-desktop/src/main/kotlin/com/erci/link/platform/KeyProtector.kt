package com.erci.link.platform

import com.erci.link.Log
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

/**
 * Windows DPAPI（当前用户范围，`CRYPTPROTECT_UI_FORBIDDEN`）保护本地密钥（ADR §2.5.7）。
 *
 * 其它平台或 DPAPI 不可用时退化为「本地文件 + 明确标注未加密」，由 [NativeKeyProtector.kdf] 暴露事实，
 * 设置页据此提示用户（M4 只承诺 Windows 走 DPAPI）。
 */
class NativeKeyProtector : com.erci.link.protocol.platform.KeyProtector {

    /** 实际生效的保护方式：`dpapi` / `file`。 */
    var kdf: String = "file"
        private set

    override fun wrap(plain: ByteArray): ByteArray {
        if (isWindows()) {
            runCatching {
                val wrapped = Crypt32Bridge.protect(plain)
                kdf = "dpapi"
                return wrapped
            }.onFailure {
                Log.warn("DPAPI 加密失败，退化为本地文件存储（err=${it.javaClass.simpleName}）")
            }
        }
        kdf = "file"
        return plain.copyOf()
    }

    override fun unwrap(wrapped: ByteArray): ByteArray {
        // 读盘时 kdf 还是初始值，不能拿它判断：直接按「是否 DPAPI 密文」试解，
        // 失败说明身份文件是在退化模式下写的，按明文返回。
        if (isWindows()) {
            val plain = runCatching { Crypt32Bridge.unprotect(wrapped) }.getOrNull()
            if (plain != null) {
                kdf = "dpapi"
                return plain
            }
        }
        kdf = "file"
        return wrapped
    }

    /** 退化模式写盘：尽量收紧权限（Windows 上依赖 LocalAppData 默认 ACL）。 */
    fun writeRestricted(path: Path, bytes: ByteArray) {
        Files.createDirectories(path.parent)
        val tmp = path.resolveSibling(path.fileName.toString() + ".tmp")
        Files.write(tmp, bytes)
        runCatching {
            Files.setPosixFilePermissions(tmp, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
        }
        Files.move(tmp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        fun isWindows(): Boolean = System.getProperty("os.name", "").lowercase().contains("win")
    }
}

/** 把 JNA 调用隔离在一个对象里，便于在非 Windows 环境整体短路（不加载 native 库）。 */
private object Crypt32Bridge {
    fun protect(plain: ByteArray): ByteArray =
        com.sun.jna.platform.win32.Crypt32Util.cryptProtectData(plain)

    fun unprotect(wrapped: ByteArray): ByteArray =
        com.sun.jna.platform.win32.Crypt32Util.cryptUnprotectData(wrapped)
}
