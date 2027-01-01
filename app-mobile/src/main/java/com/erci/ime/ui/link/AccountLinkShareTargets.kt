package com.erci.ime.ui.link

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import com.erci.ime.R
import com.erci.link.account.AccountPeer

/**
 * M48 Android 10+ Direct Share 动态目标：只发布当前服务已认证在线设备，断开/停止立即撤回。
 * 系统在用户发起分享时把选中 shortcut ID 放入 Intent.EXTRA_SHORTCUT_ID，由分享 Activity 定向发送。
 * 不持久化设备名、账号或消息；旧系统仅保留普通分享入口。
 */
object AccountLinkShareTargets {
    const val PREFIX = "erci-share-"
    const val EXTRA_SHORTCUT_ID = "android.intent.extra.shortcut.ID"
    /** 与 res/xml/erci_share_targets.xml 中 share-target 的 category 一致；系统只会返回匹配该静态目标的动态快捷方式。 */
    const val SHARE_CATEGORY = "com.erci.ime.category.LINK_SHARE_TARGET"

    fun shortcutId(deviceId: String): String = PREFIX + deviceId

    /** 从直达 Intent 解析设备ID；非本应用快捷方式ID或空值返回 null（按普通分享/全部在线设备处理）。 */
    fun targetDeviceId(intent: Intent?): String? {
        val id = intent?.getStringExtra(EXTRA_SHORTCUT_ID) ?: return null
        if (!id.startsWith(PREFIX)) return null
        val deviceId = id.removePrefix(PREFIX)
        return deviceId.takeIf { it.isNotBlank() && it.length <= 64 }
    }

    fun publish(context: Context, peers: List<AccountPeer>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        runCatching {
            val manager = context.getSystemService(ShortcutManager::class.java) ?: return
            val capacity = minOf(manager.maxShortcutCountPerActivity.coerceAtLeast(1), 5)
            val target = ComponentName(context, AccountLinkShareActivity::class.java)
            val shortcuts = peers.distinctBy { it.deviceId }.take(capacity).mapIndexed { rank, peer ->
                val name = peer.name.trim().ifBlank { "已连接设备" }
                // Direct Share 只把快捷方式视为目标的活动；Intent 与 setActivity 必须指向同一 Activity。
                // 无分享内容时从桌面启动会进入分享页的“未找到可发送内容”提示，不会误发。
                val open = Intent(context, AccountLinkShareActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain").apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP) }
                ShortcutInfo.Builder(context, shortcutId(peer.deviceId))
                    .setShortLabel(takeCodePoints(name, 12))
                    .setLongLabel("发送到 " + takeCodePoints(name, 48))
                    .setIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
                    .setIntent(open)
                    .setActivity(target)
                    .setCategories(setOf(SHARE_CATEGORY))
                    .setLongLived(true)
                    .setRank(rank)
                    .build()
            }
            if (!manager.setDynamicShortcuts(shortcuts)) android.util.Log.w("ErciShareTargets", "系统暂未接受动态目标（可能处于限频或锁屏状态）")
        }.onFailure { android.util.Log.w("ErciShareTargets", "动态目标发布失败：${it.javaClass.simpleName}: ${it.message}") }
    }

    /** 仅撤回本功能拥有的动态目标；进程被杀后残留也在下次服务创建时清理。 */
    fun clear(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        runCatching {
            val manager = context.getSystemService(ShortcutManager::class.java) ?: return
            val owned = manager.dynamicShortcuts.map { it.id }.filter { it.startsWith(PREFIX) }
            if (owned.isNotEmpty()) manager.removeDynamicShortcuts(owned)
        }
    }

    private fun takeCodePoints(value: String, max: Int): String {
        val points = value.codePoints().limit(max.toLong()).toArray()
        return String(points, 0, points.size)
    }
}
