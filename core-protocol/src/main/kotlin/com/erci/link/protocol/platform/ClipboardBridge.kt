package com.erci.link.protocol.platform

import com.erci.link.protocol.ClipKind
import com.erci.link.protocol.ClipPayload
import kotlinx.coroutines.flow.Flow

/**
 * 系统剪贴板桥（ADR-02 §2.9.3 / §2.6.2）。
 *
 * `markGuard` 写后置守卫环（TITLE 回环抑制）：收到远端内容写入本机剪贴板后记录
 * `(origin, hash)`，本机随后侦听到同 hash 时不回传（[isGuardHit]）。
 */
interface ClipboardBridge {
    /** 读当前剪贴板；无内容/不支持的类型返回 null。 */
    fun read(): ClipPayload?

    /** 写入系统剪贴板（文本/文件引用/图片）。 */
    fun write(payload: ClipPayload)

    /** 置回环守卫（默认 5s）。 */
    fun markGuard(origin: String, hash: String, ttlMs: Long = 5000)

    /** 守卫命中：本机这次变化来自远端写入，不应回传。 */
    fun isGuardHit(origin: String, hash: String): Boolean

    /** 剪贴板变化流（桌面轮询、Android 监听）。 */
    val changes: Flow<ClipPayload>

    /** 支持的剪贴板类型（能力协商层用；默认仅文本）。 */
    fun supportedKinds(): Set<ClipKind> = setOf(ClipKind.TEXT)
}
