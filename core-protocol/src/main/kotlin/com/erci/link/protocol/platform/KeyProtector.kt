package com.erci.link.protocol.platform

/**
 * 私钥/信任材料的平台保护（ADR-02 §2.5.7）：桌面 DPAPI，Android Keystore，macOS Keychain。
 * `:core-protocol` 只定义接口，从不持有持久化格式。
 */
interface KeyProtector {
    /** 加密（含设备绑定）；输出格式由平台自定，跨进程可用。 */
    fun wrap(plain: ByteArray): ByteArray

    /** 解密；被篡改/换机时抛异常。 */
    fun unwrap(wrapped: ByteArray): ByteArray
}
