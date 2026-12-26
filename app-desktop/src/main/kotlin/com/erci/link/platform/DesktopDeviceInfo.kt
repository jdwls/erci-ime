package com.erci.link.platform

import com.erci.link.protocol.Platform
import com.erci.link.protocol.platform.DeviceInfo

/** 桌面设备资料（[DeviceInfo] 的平台实现）；deviceId 来自 [com.erci.link.identity.IdentityStore]。 */
class DesktopDeviceInfo(
    override val deviceId: String,
    override val appVersion: String,
    preferredName: String? = null,
) : DeviceInfo {

    override val name: String = preferredName?.takeIf { it.isNotBlank() } ?: hostName()

    override val platform: Platform = currentPlatform()

    companion object {
        fun currentPlatform(): Platform {
            val os = System.getProperty("os.name", "").lowercase()
            return when {
                os.contains("win") -> Platform.WINDOWS
                os.contains("mac") -> Platform.MACOS
                else -> Platform.LINUX
            }
        }

        fun hostName(): String {
            val env = System.getenv("COMPUTERNAME") ?: System.getenv("HOSTNAME")
            if (!env.isNullOrBlank()) return env
            return runCatching { java.net.InetAddress.getLocalHost().hostName }
                .getOrDefault("ErciLink Desktop")
        }
    }
}
