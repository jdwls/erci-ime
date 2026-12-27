package com.erci.link.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Dialpad
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import com.erci.link.account.AccountCredentials
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.erci.link.APP_VERSION
import com.erci.link.AppRuntime
import com.erci.link.FilePrompt
import com.erci.link.PairDisplay
import com.erci.link.platformLabel
import com.erci.link.protocol.ClipKind
import com.erci.link.protocol.ClipPayload
import com.erci.link.protocol.CryptoBox
import com.erci.link.protocol.Protocol
import com.erci.link.service.ClipView
import com.erci.link.service.PairPrompt
import com.erci.link.service.PeerView
import com.erci.link.service.ServiceStatus
import com.erci.link.protocol.TrustedPeer
import com.erci.link.service.TransferView
import com.erci.link.service.TxDirection
import com.erci.link.service.TxStatus
import com.erci.link.transferStatusLabel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.JFileChooser
import javax.swing.SwingUtilities

private val Brand = Color(0xFF2F6BFF)
private val Bg = Color(0xFFF4F6FB)
private val Ink = Color(0xFF1B2333)
private val Muted = Color(0xFF6B7688)
private val Ok = Color(0xFF16A36A)
private val Warn = Color(0xFFD9822B)
private val Bad = Color(0xFFD64545)
private val Line = Color(0xFFE3E8F0)
private val SoftBlue = Color(0xFFE9EFFF)

/** 桌面端主界面：设备 / 剪贴板 / 文件 / 设置 四个页签 + 配对、入站文件确认对话框。 */
@Composable
fun ErciLinkApp(rt: AppRuntime) {
    MaterialTheme(colorScheme = lightColorScheme(primary = Brand, background = Bg, surface = Color.White)) {
        var tab by remember { mutableStateOf("devices") }
        val requestedTab by rt.requestedTab.collectAsState()
        LaunchedEffect(requestedTab) {
            val want = requestedTab ?: return@LaunchedEffect
            tab = want
            rt.requestedTab.value = null
        }
        val status by rt.service.status.collectAsState()
        val trusted by rt.service.trusted.collectAsState()
        val peers by rt.service.peers.collectAsState()
        val clipItems by rt.service.clipboard.items.collectAsState()
        val txItems by rt.service.transferItems.collectAsState()
        val prompt by rt.service.pairingPrompt.collectAsState()
        val display by rt.pairDisplay.collectAsState()
        val filePrompt by rt.filePrompt.collectAsState()
        val settings by rt.settings.collectAsState()

        Surface(Modifier.fillMaxSize(), color = Bg) {
            Row(Modifier.fillMaxSize()) {
                Sidebar(tab, status, onSelect = { tab = it })
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    when (tab) {
                        "devices" -> DevicesScreen(rt, status, trusted, peers)
                        "clipboard" -> ClipboardScreen(rt, settings.paused, clipItems)
                        "files" -> FilesScreen(rt, txItems, peers, trusted)
                        else -> SettingsScreen(rt, settings, status)
                    }
                }
            }
        }
        prompt?.let { PairConfirmDialog(it, onAnswer = { ok -> rt.service.pairing.respond(it.id, ok) }) }
        display?.let { PairDisplayDialog(rt, it) }
        filePrompt?.let { FilePromptDialog(it, onAnswer = { ok -> rt.respondFile(it.id, ok) }) }
    }
}

@Composable
private fun Sidebar(tab: String, status: ServiceStatus, onSelect: (String) -> Unit) {
    Column(
        Modifier.width(188.dp).fillMaxHeight().background(Color.White)
            .border(width = 1.dp, color = Line, shape = RoundedCornerShape(0.dp)).padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 8.dp, top = 8.dp, bottom = 22.dp)) {
            Box(Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)).background(Brand), contentAlignment = Alignment.Center) {
                Text("E", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp)
            }
            Spacer(Modifier.width(10.dp))
            Column {
                Text("ErciLink", color = Ink, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                Text("互联", color = Muted, fontSize = 11.sp)
            }
        }
        NavItem(Icons.Filled.Devices, "设备", tab == "devices") { onSelect("devices") }
        Spacer(Modifier.height(4.dp))
        NavItem(Icons.Filled.ContentPaste, "剪贴板", tab == "clipboard") { onSelect("clipboard") }
        Spacer(Modifier.height(4.dp))
        NavItem(Icons.Filled.Folder, "文件", tab == "files") { onSelect("files") }
        Spacer(Modifier.height(4.dp))
        NavItem(Icons.Filled.Settings, "设置", tab == "settings") { onSelect("settings") }
        Spacer(Modifier.weight(1f))
        HorizontalDivider(color = Line)
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(if (status.running) Ok else Muted))
            Spacer(Modifier.width(8.dp))
            Text(if (status.running) "服务运行中 · ${status.port}" else "服务未启动", color = Muted, fontSize = 12.sp)
        }
        Spacer(Modifier.height(6.dp))
        Text("版本 $APP_VERSION", color = Muted, fontSize = 11.sp, modifier = Modifier.padding(start = 16.dp))
    }
}

@Composable
private fun NavItem(icon: ImageVector, label: String, selected: Boolean, onClick: () -> Unit) {
    val bg = if (selected) SoftBlue else Color.Transparent
    val fg = if (selected) Brand else Muted
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(bg).clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Text(label, color = fg, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, fontSize = 15.sp)
    }
}

@Composable
private fun ScreenTitle(title: String, subtitle: String) {
    Column(Modifier.padding(top = 8.dp, bottom = 18.dp)) {
        Text(title, color = Ink, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text(subtitle, color = Muted, fontSize = 13.sp)
    }
}

@Composable
private fun Panel(title: String? = null, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, Line),
    ) {
        Column(Modifier.padding(20.dp)) {
            if (title != null) {
                Text(title, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(12.dp))
            }
            content()
        }
    }
}

// ---------------------------------------------------------------- 设备

@Composable
private fun DevicesScreen(
    rt: AppRuntime,
    status: ServiceStatus,
    trusted: List<TrustedPeer>,
    peers: List<PeerView>,
) {
    val scroll = rememberScrollState()
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf(Protocol.TCP_PORT.toString()) }
    var token by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var manualOpen by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 32.dp, vertical = 24.dp)) {
        ScreenTitle("设备", "同一局域网内，可使用账号和密码自动认证配对；剪贴板与文件离开设备前均已端到端加密。")
        AccountPasswordPairingPanel(rt)
        Spacer(Modifier.height(16.dp))
        status.error?.let {
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Warning, null, tint = Warn, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("服务提示：$it", color = Warn, fontSize = 13.sp)
                }
            }
            Spacer(Modifier.height(14.dp))
        }
        Panel("本机") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(SoftBlue), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Devices, null, tint = Brand, modifier = Modifier.size(24.dp))
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(status.deviceName.ifBlank { "本机" }, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Text("设备 ID ${status.deviceId.take(16)}…  ·  监听端口 ${status.port}  ·  协议 v${Protocol.VERSION}", color = Muted, fontSize = 12.sp)
                }
                StatusPill(if (status.running) "在线" else "未启动", if (status.running) Ok else Muted)
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Panel(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.QrCode, null, tint = Brand, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("二维码配对", color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                }
                Spacer(Modifier.height(8.dp))
                Text("用手机 ErciLink 扫描二维码，凭据 120 秒内有效、仅可使用一次。", color = Muted, fontSize = 12.sp, lineHeight = 18.sp)
                Spacer(Modifier.height(14.dp))
                Button(onClick = { rt.beginQrPairing() }, enabled = status.running, colors = ButtonDefaults.buttonColors(containerColor = Brand)) {
                    Text("显示配对二维码")
                }
            }
            Panel(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Dialpad, null, tint = Brand, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("互联码配对", color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                }
                Spacer(Modifier.height(8.dp))
                Text("在手机上输入 6 位互联码；300 秒内有效，连续输错 5 次即作废。", color = Muted, fontSize = 12.sp, lineHeight = 18.sp)
                Spacer(Modifier.height(14.dp))
                OutlinedButton(onClick = { rt.beginCodePairing() }, enabled = status.running) {
                    Text("生成 6 位互联码", color = Brand)
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Link, null, tint = Muted, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("连接另一台设备", color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { manualOpen = !manualOpen }) { Text(if (manualOpen) "收起" else "手动连接", color = Brand) }
            }
            if (manualOpen) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(host, { host = it }, label = { Text("对端 IP 或主机名") }, singleLine = true, modifier = Modifier.weight(1.4f))
                    OutlinedTextField(port, { port = it.filter { c -> c.isDigit() } }, label = { Text("端口") }, singleLine = true, modifier = Modifier.width(110.dp))
                    OutlinedTextField(token, { token = it.trim() }, label = { Text("互联码（未配对设备必填）") }, singleLine = true, modifier = Modifier.weight(1.2f))
                    Button(onClick = {
                        val h = host.trim()
                        val p = port.toIntOrNull()
                        if (h.isEmpty() || p == null) {
                            message = "请填写对端地址与端口"
                        } else {
                            message = "正在连接 $h:$p…"
                            rt.scope.launch {
                                val r = rt.service.dial(h, p, token.trim().ifEmpty { null })
                                message = r.fold(
                                    onSuccess = { "已连接 ${it.name}（${it.peerId.take(8)}）" },
                                    onFailure = { "连接失败：${humanError(it)}" },
                                )
                            }
                        }
                    }) { Text("连接") }
                }
                message?.let { Spacer(Modifier.height(8.dp)); Text(it, color = Muted, fontSize = 13.sp) }
            }
        }
        Spacer(Modifier.height(18.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("已配对设备", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(8.dp))
            Text("${trusted.size} 台", color = Muted, fontSize = 13.sp)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { rt.scope.launch { rt.service.refreshTrusted() } }) {
                Icon(Icons.Filled.Refresh, null, tint = Brand, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("刷新", color = Brand)
            }
        }
        Spacer(Modifier.height(6.dp))
        if (trusted.isEmpty()) {
            Panel {
                Text("还没有已配对的设备。点击上方“显示配对二维码”或“生成 6 位互联码”，在手机上完成配对。", color = Muted, fontSize = 13.sp)
            }
        } else {
            trusted.forEach { peer ->
                val online = peers.any { it.peerId == peer.deviceId }
                Panel(modifier = Modifier.padding(bottom = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(if (online) Ok else Color(0xFFB8C0CC)))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(peer.name.ifBlank { peer.deviceId.take(8) }, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                                Spacer(Modifier.width(8.dp))
                                Text(platformLabel(peer.platform), color = Muted, fontSize = 12.sp)
                                Spacer(Modifier.width(8.dp))
                                Text(if (online) "在线" else "离线", color = if (online) Ok else Muted, fontSize = 12.sp)
                            }
                            Spacer(Modifier.height(3.dp))
                            Text("ID ${peer.deviceId.take(8)} · 指纹 ${peer.fingerprint} · 最近见 ${formatTime(peer.lastSeenAt, withDate = true)}", color = Muted, fontSize = 12.sp)
                        }
                        TextButton(onClick = { rt.scope.launch { rt.service.unpair(peer.deviceId) } }) {
                            Icon(Icons.Filled.Delete, null, tint = Bad, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("取消配对", color = Bad)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusPill(text: String, color: Color) {
    Box(Modifier.clip(RoundedCornerShape(50)).background(color.copy(alpha = 0.12f)).padding(horizontal = 12.dp, vertical = 5.dp)) {
        Text(text, color = color, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun PairConfirmDialog(prompt: PairPrompt, onAnswer: (Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = { },
        title = { Text("收到配对请求", color = Ink, fontWeight = FontWeight.Bold) },
        text = {
            Column {
                Text("${prompt.name.ifBlank { "未知设备" }}（${platformLabel(prompt.platform)}）请求与本机配对。", color = Ink, fontSize = 14.sp)
                Spacer(Modifier.height(6.dp))
                Text("请确认手机屏幕上显示的 6 位数字与下方完全一致，再决定是否接受：", color = Muted, fontSize = 13.sp)
                Spacer(Modifier.height(14.dp))
                Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(SoftBlue).padding(vertical = 16.dp), contentAlignment = Alignment.Center) {
                    Text(prompt.sas.chunked(3).joinToString(" "), color = Brand, fontSize = 34.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                }
                Spacer(Modifier.height(12.dp))
                Text("设备 ID ${prompt.deviceId.take(8)} · 60 秒内未确认将自动拒绝", color = Muted, fontSize = 12.sp)
            }
        },
        confirmButton = { Button(onClick = { onAnswer(true) }, colors = ButtonDefaults.buttonColors(containerColor = Ok)) { Text("数字一致，接受") } },
        dismissButton = { OutlinedButton(onClick = { onAnswer(false) }) { Text("拒绝", color = Bad) } },
    )
}

@Composable
private fun PairDisplayDialog(rt: AppRuntime, d: PairDisplay) {
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(500)
        }
    }
    val remainSec = ((d.expiresAt - now) / 1000).coerceAtLeast(0)
    val expired = remainSec <= 0
    AlertDialog(
        onDismissRequest = { rt.cancelPairing() },
        title = { Text(if (d.kind == "qr") "扫描二维码配对" else "互联码配对", color = Ink, fontWeight = FontWeight.Bold) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.widthIn(min = 280.dp)) {
                if (expired) {
                    Text("凭据已过期，请关闭窗口后重新生成。", color = Warn, fontSize = 14.sp)
                } else if (d.kind == "qr") {
                    Box(Modifier.clip(RoundedCornerShape(12.dp)).background(Color.White).border(1.dp, Line, RoundedCornerShape(12.dp)).padding(10.dp)) {
                        QrCanvas(d.primary, 232)
                    }
                    Spacer(Modifier.height(10.dp))
                    Text("用手机 ErciLink 扫一扫；${remainSec} 秒内有效", color = Muted, fontSize = 13.sp)
                } else {
                    Text("在手机上选择“输入互联码”，然后输入：", color = Muted, fontSize = 13.sp)
                    Spacer(Modifier.height(12.dp))
                    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(SoftBlue).padding(vertical = 18.dp), contentAlignment = Alignment.Center) {
                        Text(d.primary.chunked(3).joinToString("  "), color = Brand, fontSize = 38.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                    }
                    Spacer(Modifier.height(10.dp))
                    Text("${remainSec} 秒内有效 · 最多尝试 5 次", color = Muted, fontSize = 13.sp)
                }
                if (!expired) {
                    Spacer(Modifier.height(8.dp))
                    Text("请只在自己信任的网络上展示，配对完成后凭据立即作废。", color = Muted, fontSize = 12.sp)
                }
            }
        },
        confirmButton = { TextButton(onClick = { rt.cancelPairing() }) { Text("关闭并作废凭据", color = Brand) } },
    )
}

@Composable
private fun QrCanvas(text: String, px: Int) {
    val qr = remember(text) { runCatching { QrCode.encode(text) }.getOrNull() }
    if (qr == null) {
        Text("无法生成二维码", color = Bad, fontSize = 13.sp)
        return
    }
    val quiet = 4
    Canvas(Modifier.size(px.dp)) {
        val total = qr.size + quiet * 2
        val cell = size.minDimension / total
        drawRect(Color.White, size = size)
        for (y in 0 until qr.size) for (x in 0 until qr.size) {
            if (qr.isDark(x, y)) {
                drawRect(Color(0xFF111827), Offset((x + quiet) * cell, (y + quiet) * cell), Size(cell + 0.6f, cell + 0.6f))
            }
        }
    }
}

@Composable
private fun FilePromptDialog(p: FilePrompt, onAnswer: (Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = { },
        title = { Text("收到文件", color = Ink, fontWeight = FontWeight.Bold) },
        text = {
            Column {
                Text("${p.peerName} 想发送 ${p.offer.files.size} 个文件，共 ${formatBytes(p.offer.totalSize)}：", color = Ink, fontSize = 14.sp)
                Spacer(Modifier.height(10.dp))
                Column(Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState())) {
                    p.offer.files.take(50).forEach { f ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                            Text(f.name, color = Ink, fontSize = 13.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Spacer(Modifier.width(10.dp))
                            Text(formatBytes(f.size), color = Muted, fontSize = 12.sp)
                        }
                    }
                    if (p.offer.files.size > 50) Text("… 以及另外 ${p.offer.files.size - 50} 个文件", color = Muted, fontSize = 12.sp)
                }
                Spacer(Modifier.height(10.dp))
                Text("接受后保存到 ${p.offer.note?.takeIf { it.isNotBlank() } ?: "下载目录"}（文件内容会做完整性校验）", color = Muted, fontSize = 12.sp)
            }
        },
        confirmButton = { Button(onClick = { onAnswer(true) }, colors = ButtonDefaults.buttonColors(containerColor = Ok)) { Text("接收并保存") } },
        dismissButton = { OutlinedButton(onClick = { onAnswer(false) }) { Text("拒绝", color = Bad) } },
    )
}

/** 手机/桌面共用账号密码自动配对（无二维码、无6位码）。 */
@Composable
private fun AccountPasswordPairingPanel(rt: AppRuntime) {
    var account by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val status by rt.accountStatus.collectAsState()
    Panel("账号密码自动配对（无需扫码/互联码）") {
        Text("在同一 Wi-Fi 的 Windows 桌面与 Android 手机填写相同账号、密码，自动发现并完成双向认证。密码仅保留在内存用于本机派生，不上传、不写入磁盘或日志。", color = Muted, fontSize = 12.sp, lineHeight = 18.sp)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(account, { account = it.take(64); error = null }, label = { Text("账号") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(password, { password = it.take(128); error = null }, label = { Text("密码（至少8位）") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.weight(1f))
        }
        error?.let { Text(it, color = Bad, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp)) }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = {
                if (rt.accountStatus.value == "已停止自动配对" || rt.accountStatus.value.startsWith("尚未开启")) {
                    error = rt.startAccountLink(account, password)
                    if (error == null) password = ""
                } else { rt.stopAccountLink(); password = ""; error = null }
            }, colors = ButtonDefaults.buttonColors(containerColor = Brand)) {
                Text(if (rt.accountStatus.value.startsWith("已停止") || rt.accountStatus.value.startsWith("尚未开启")) "开始自动配对" else "停止自动配对")
            }
            Spacer(Modifier.width(14.dp))
            Text(status, color = if (status.startsWith("认证未通过")) Bad else Ok, fontSize = 13.sp)
        }
    }
}

// ---------------------------------------------------------------- 剪贴板

@Composable
private fun ClipboardScreen(rt: AppRuntime, paused: Boolean, items: List<ClipView>) {
    val scroll = rememberScrollState()
    var copied by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 32.dp, vertical = 24.dp)) {
        ScreenTitle("剪贴板", "本机复制的文字会加密同步到在线设备；收到远端内容时不会回传。")
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(if (paused) "剪贴板同步已暂停" else "剪贴板同步已开启", color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Spacer(Modifier.height(3.dp))
                    Text(if (paused) "本机复制的内容不会发送，也不会写入远端内容。" else "只同步文本，图片与文件类型暂不支持自动同步。", color = Muted, fontSize = 12.sp)
                }
                Switch(checked = !paused, onCheckedChange = { rt.setPaused(!it) })
            }
        }
        copied?.let {
            Spacer(Modifier.height(12.dp))
            Text(it, color = Ok, fontSize = 13.sp)
        }
        Spacer(Modifier.height(18.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("最近记录", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(8.dp))
            Text("本次运行 ${items.size} 条", color = Muted, fontSize = 13.sp)
        }
        Spacer(Modifier.height(8.dp))
        if (items.isEmpty()) {
            Panel { Text("暂无剪贴板记录。在任意应用中复制一段文字后，它会出现在这里。", color = Muted, fontSize = 13.sp) }
        } else {
            items.forEach { item ->
                Panel(modifier = Modifier.padding(bottom = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusPill(if (item.direction == "in") "收到" else "发出", if (item.direction == "in") Brand else Muted)
                        Spacer(Modifier.width(8.dp))
                        Text(formatTime(item.at), color = Muted, fontSize = 12.sp)
                        item.origin?.takeIf { it.isNotBlank() && item.direction == "in" }?.let {
                            Spacer(Modifier.width(8.dp))
                            Text("来自 ${it.take(8)}", color = Muted, fontSize = 12.sp)
                        }
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { copyBack(rt, item); copied = "已写回本机剪贴板" }) {
                            Icon(Icons.Filled.ContentPaste, null, tint = Brand, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("复制", color = Brand)
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(item.text, color = Ink, fontSize = 14.sp, lineHeight = 20.sp, maxLines = 6, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

private fun copyBack(rt: AppRuntime, item: ClipView) {
    runCatching {
        val payload = ClipPayload(kind = ClipKind.TEXT, text = item.text)
        rt.service.clipboardBridge.write(payload)
        // 标记为界面自写：轮询看到它时不应再当作“本机新复制”广播出去
        val hash = CryptoBox.sha256Hex(item.text.toByteArray(Charsets.UTF_8))
        rt.service.clipboardBridge.markGuard("ui:${rt.service.deviceId}", hash, Protocol.CLIP_GUARD_TTL_MS)
    }
}

// ---------------------------------------------------------------- 文件

@Composable
private fun FilesScreen(rt: AppRuntime, items: List<TransferView>, peers: List<PeerView>, trusted: List<TrustedPeer>) {
    val scroll = rememberScrollState()
    var selectedPeer by remember { mutableStateOf<String?>(null) }
    var dropdown by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val online = peers.filter { it.online }
    LaunchedEffect(online) {
        if (selectedPeer == null || online.none { it.peerId == selectedPeer }) selectedPeer = online.firstOrNull()?.peerId
    }
    val peerName: (String) -> String = { id -> trusted.firstOrNull { it.deviceId == id }?.name ?: id.take(8) }

    Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 32.dp, vertical = 24.dp)) {
        ScreenTitle("文件", "通过局域网直传文件，1MB 分块加密；中断后可从已接收位置续传，已完成内容做 SHA-256 校验。")
        Panel("发送文件") {
            if (online.isEmpty()) {
                Text("当前没有在线设备。请先在“设备”页与手机配对，或等待已配对设备上线。", color = Muted, fontSize = 13.sp)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("发送给", color = Muted, fontSize = 13.sp)
                    Box {
                        OutlinedButton(onClick = { dropdown = true }) {
                            Text(online.firstOrNull { it.peerId == selectedPeer }?.let { "${it.name}（${it.peerId.take(8)}）" } ?: "选择设备", color = Ink)
                        }
                        DropdownMenu(expanded = dropdown, onDismissRequest = { dropdown = false }) {
                            online.forEach { p ->
                                DropdownMenuItem(text = { Text("${p.name}（${p.peerId.take(8)}）") }, onClick = {
                                    selectedPeer = p.peerId
                                    dropdown = false
                                })
                            }
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Button(
                        onClick = {
                            val paths = pickFiles()
                            val pid = selectedPeer
                            if (paths.isNotEmpty() && pid != null) {
                                message = "正在发送 ${paths.size} 个文件…"
                                rt.scope.launch {
                                    val r = runCatching { rt.service.sendFiles(pid, paths) }
                                    message = r.fold(
                                        onSuccess = { v -> if (v == null) "设备已离线，未发送" else "已提交：${v.files.size} 个文件，${formatBytes(v.totalBytes)}" },
                                        onFailure = { "发送失败：${humanError(it)}" },
                                    )
                                }
                            }
                        },
                        enabled = selectedPeer != null,
                        colors = ButtonDefaults.buttonColors(containerColor = Brand),
                    ) {
                        Icon(Icons.Filled.Send, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("选择文件并发送")
                    }
                }
                message?.let { Spacer(Modifier.height(8.dp)); Text(it, color = Muted, fontSize = 13.sp) }
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("下载目录：${rt.downloadDir()}", color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { runCatching { java.awt.Desktop.getDesktop().open(java.io.File(rt.downloadDir().toString()).also { it.mkdirs() }) } }) {
                    Text("打开下载目录", color = Brand)
                }
            }
        }
        Spacer(Modifier.height(18.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("传输记录", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(8.dp))
            Text("${items.size} 项", color = Muted, fontSize = 13.sp)
        }
        Spacer(Modifier.height(8.dp))
        if (items.isEmpty()) {
            Panel { Text("暂无传输记录。", color = Muted, fontSize = 13.sp) }
        } else {
            items.reversed().forEach { v ->
                val incoming = v.direction == TxDirection.IN
                val tone = when (v.status) {
                    TxStatus.COMPLETED -> Ok
                    TxStatus.FAILED -> Bad
                    TxStatus.CANCELED -> Muted
                    else -> Brand
                }
                Panel(modifier = Modifier.padding(bottom = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusPill(if (incoming) "接收" else "发送", if (incoming) Brand else Muted)
                        Spacer(Modifier.width(8.dp))
                        Text(if (incoming) "来自 ${peerName(v.peerId)}" else "发给 ${peerName(v.peerId)}", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.weight(1f))
                        Text(transferStatusLabel(v), color = tone, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                    Spacer(Modifier.height(8.dp))
                    v.files.forEach { f ->
                        Row(Modifier.fillMaxWidth().padding(bottom = 2.dp)) {
                            Text(f.name, color = Ink, fontSize = 13.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Spacer(Modifier.width(8.dp))
                            Text("${formatBytes(f.received)} / ${formatBytes(f.size)}", color = Muted, fontSize = 12.sp)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    if (v.status == TxStatus.ACTIVE) {
                        LinearProgressIndicator(progress = { v.fraction.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)), color = Brand, trackColor = SoftBlue)
                    } else if (v.status == TxStatus.COMPLETED) {
                        LinearProgressIndicator(progress = { 1f }, modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)), color = Ok, trackColor = SoftBlue)
                    }
                    Spacer(Modifier.height(6.dp))
                    val detail = buildString {
                        append("${formatBytes(v.receivedBytes)} / ${formatBytes(v.totalBytes)}")
                        if (v.status == TxStatus.ACTIVE) {
                            append("  ·  ${formatBytes(v.bps)}/s")
                            v.etaSec?.let { append("  ·  剩余约 ${formatEta(it)}") }
                        }
                        append("  ·  ${formatTime(v.startedAt)}")
                    }
                    Text(detail, color = Muted, fontSize = 12.sp)
                }
            }
        }
    }
}

private fun pickFiles(): List<Path> {
    val chooser = JFileChooser()
    chooser.isMultiSelectionEnabled = true
    chooser.fileSelectionMode = JFileChooser.FILES_ONLY
    chooser.dialogTitle = "选择要发送的文件"
    var result = JFileChooser.CANCEL_OPTION
    runCatching { SwingUtilities.invokeAndWait { result = chooser.showOpenDialog(null) } }
    if (result != JFileChooser.APPROVE_OPTION) return emptyList()
    return chooser.selectedFiles.orEmpty().map { it.toPath() }
}

// ---------------------------------------------------------------- 设置

@Composable
private fun SettingsScreen(rt: AppRuntime, s: com.erci.link.AppSettings, status: ServiceStatus) {
    val scroll = rememberScrollState()
    var name by remember(s.deviceName) { mutableStateOf(s.deviceName ?: status.deviceName) }
    var dir by remember(s.downloadDir) { mutableStateOf(s.downloadDir ?: "") }
    var saved by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 32.dp, vertical = 24.dp)) {
        ScreenTitle("设置", "偏好设置只保存在本机，不参与设备间同步。")
        saved?.let {
            Text(it, color = Ok, fontSize = 13.sp)
            Spacer(Modifier.height(10.dp))
        }
        Panel("剪贴板") {
            SettingRow("暂停剪贴板同步", "暂停后本机复制不发送，远端发送的内容也不会写入本机剪贴板。", !s.paused) { rt.setPaused(!it) }
        }
        Spacer(Modifier.height(14.dp))
        Panel("本机设备") {
            Text("设备名称（其他设备看到的名称）", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(name, { name = it }, singleLine = true, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = {
                    val trimmed = name.trim()
                    rt.updateSettings { it.copy(deviceName = trimmed.ifEmpty { null }) }
                    saved = "设备名称已保存，重启应用后生效"
                }) { Text("保存", color = Brand) }
            }
            Spacer(Modifier.height(16.dp))
            Text("文件下载目录", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(dir, { dir = it }, singleLine = true, placeholder = { Text(com.erci.link.AppPaths.defaultDownloadDir.toString()) }, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = {
                    val trimmed = dir.trim()
                    if (trimmed.isNotEmpty() && runCatching { java.nio.file.Paths.get(trimmed) }.isFailure) {
                        saved = null
                    } else {
                        runCatching { java.nio.file.Files.createDirectories(rt.downloadDir()) }
                        rt.updateSettings { it.copy(downloadDir = trimmed.ifEmpty { null }) }
                        saved = "下载目录已保存，对之后的新文件立即生效"
                    }
                }) { Text("保存", color = Brand) }
            }
            Text("留空恢复默认目录 ${com.erci.link.AppPaths.defaultDownloadDir}", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
        }
        Spacer(Modifier.height(14.dp))
        Panel("连接与隐私") {
            SettingRow("允许局域网发现", "通过 mDNS 与 UDP 广播发现已配对设备以便自动重连。关闭并重启后生效；本机仍会监听已配对设备的连接。", s.allowDiscovery) {
                rt.updateSettings { st -> st.copy(allowDiscovery = it) }
                saved = "局域网发现设置已保存，重启应用后生效"
            }
            HorizontalDivider(color = Line, modifier = Modifier.padding(vertical = 12.dp))
            SettingRow("保存剪贴板与传输历史", "历史记录保存在本机数据目录（加密），关闭并重启后不再记录。", s.historyEnabled) {
                rt.updateSettings { st -> st.copy(historyEnabled = it) }
                saved = "历史记录设置已保存，重启应用后生效"
            }
        }
        Spacer(Modifier.height(14.dp))
        Panel("关于") {
            InfoRow("版本", "ErciLink $APP_VERSION（桌面端）")
            InfoRow("协议版本", "v${Protocol.VERSION}")
            InfoRow("数据目录", com.erci.link.AppPaths.root.toString())
            InfoRow("日志目录", com.erci.link.AppPaths.logsDir.toString())
        }
    }
}

@Composable
private fun SettingRow(title: String, desc: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(3.dp))
            Text(desc, color = Muted, fontSize = 12.sp, lineHeight = 18.sp)
        }
        Spacer(Modifier.width(16.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(label, color = Muted, fontSize = 13.sp, modifier = Modifier.width(90.dp))
        Text(value, color = Ink, fontSize = 13.sp, modifier = Modifier.weight(1f))
    }
}

// ---------------------------------------------------------------- 工具

private fun humanError(t: Throwable): String {
    val e = t as? com.erci.link.protocol.ProtocolException
    if (e != null) {
        val msg = com.erci.link.protocol.ErrorCodes.message(e.code)
        return if (msg.isNotBlank()) msg else "错误码 ${e.code}"
    }
    return t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
}

private fun formatBytes(n: Long): String = when {
    n >= 1L shl 30 -> String.format("%.2f GB", n / (1024.0 * 1024 * 1024))
    n >= 1L shl 20 -> String.format("%.1f MB", n / (1024.0 * 1024))
    n >= 1024 -> String.format("%.1f KB", n / 1024.0)
    else -> "$n B"
}

private fun formatEta(sec: Int): String = when {
    sec >= 3600 -> "${sec / 3600} 小时 ${sec % 3600 / 60} 分"
    sec >= 60 -> "${sec / 60} 分 ${sec % 60} 秒"
    else -> "${sec} 秒"
}

private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())
private val DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault())

private fun formatTime(ms: Long, withDate: Boolean = false): String {
    if (ms <= 0) return "—"
    return (if (withDate) DATE_FMT else TIME_FMT).format(Instant.ofEpochMilli(ms))
}
