package com.erci.link.protocol.platform

import com.erci.link.protocol.Platform

/** 本机设备信息（ADR-02 §2.9.3）。`deviceId` 一经生成不再变化。 */
interface DeviceInfo {
    val deviceId: String
    val name: String
    val platform: Platform
    val appVersion: String
}
