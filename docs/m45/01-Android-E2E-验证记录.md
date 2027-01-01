# Android 端到端验证记录（2027-01-01，AOSP 模拟器）

## 环境与方法

- 设备：本机 AVD `m0test`，Android 14 / API 34，`sdk_gphone64_x86_64`，1080×2400 覆盖分辨率，无窗口模式。
- 安装包：ErciLink Android 模拟器 debug 包，实测过程中从 v0.1.60 升至 v0.1.61（versionCode 1061）。
- 对端：临时 Rust `e2e_peer` 实例（仅测试使用，未提交，已删除），通过 `adb forward tcp:47834 tcp:47833` 与模拟器 `:link` 服务认证配对。该路径是真机 TCP 线协议，但不是物理 Wi‑Fi 局域网。
- UI 操作：`adb shell input` + `uiautomator dump` + `screencap` 实际操作系统应用；不是直接向 `AccountLinkShareActivity` 注入测试 Intent（动态目标确认框的最终点击除外：由系统分享面板正常拉起）。
- 测试数据：`erci-share-photo.png`（由项目客户区截图复制，111052字节，SHA‑256 `83517B173C33E51DDF114F4BC8EF15F8B365028A922B377DFAA3732C60581748`）；`desktop-ui-v0.1.59-cutsame.png`（110670字节，SHA‑256 `2D9ACC08F2E8349C3CAF50E6FA493722A306EC1476F7F71A885F2AC7E61BE1C7`）。

## 1. 相册（Google Photos 6.29）真实分享

1. 推送图片到 `/sdcard/Pictures/erci-share-photo.png`，MediaStore 扫描后由 `ACTION_VIEW` 打开 Pixel Photos `HostPhotoPagerActivity`。
2. 点击照片底部 Share，进入 Photos 定制 `SharouselActivity`。
3. **发现**：Photos 自定义面板只列出通用目标「二词输入法」，不展示 Direct Share 推荐行；这是 Photos 面板行为，不是 ErciLink 通用目标缺失。
4. 实际点击「二词输入法」→ ErciLink 自己弹出的确认框：标题「加密发送到已连接设备」、正文「发送 1 个文件？· erci-share-photo.png」。
5. 点击「加密发送」。Rust 实际收到 `erci-share-photo.png`，111052字节，SHA‑256 与源一致。

结论：**相册 → 通用 ErciLink 分享目标 → 确认 → Rust 收件全链路通过**。相册定制面板未暴露动态直达行。

## 2. Chrome 真实分享链接

1. 完成 Chrome 首次运行提示，打开 `example.com`（模拟器当时显示 No internet connection，页面为已有离线缓存；分享内容是浏览器当前 URL）。
2. Chrome 三点菜单 → Share… → 定制底部分享面板。
3. **发现**：Chrome 定制面板同样只列出通用目标「二词输入法」，未显示 Direct Share 推荐行。
4. 点击「二词输入法」→ 确认框：「发送分享文字？https://example.com/」→ 点击「加密发送」。
5. Rust 实际解密收到 `EVENT clipboard ... text=https://example.com/`。

结论：**浏览器 → 通用 ErciLink 分享目标 → 确认 → Rust 收到链接通过**。Chrome 定制面板未暴露动态直达行；实网页面加载未验证（模拟器无外网）。

## 3. 文件管理器真实分享与动态直达目标

应用：`com.google.android.documentsui/com.android.documentsui.files.FilesActivity`；分享面板：`com.android.intentresolver/.ChooserActivity`。

### 发现并修复的三个问题

1. 首次 `dumpsys shortcut` 显示快捷方式存在、类别 `android.category.SHARE_TARGET`，但 Files 原生分享面板只显示通用 Erci 目标，并显示 “No recommended people to share with”。
2. 第一次修复将快捷方式启动 Intent 指向 `AccountLinkShareActivity`（与 `setActivity` 相同），仍然不显示。
3. 反编译模拟器 `IntentResolver.apk` 与框架 `services.jar` 确认 AOSP 规则：
   - `ShortcutPackage.getMatchingShareTargets` 从应用 XML 的静态 `<share-target>` 读取目标 Activity、MIME 与 category，再匹配动态快捷方式的 categories；仅设置平台 `setCategories("android.category.SHARE_TARGET")` 不够。
   - `ShortcutService` 只扫描 **MAIN/LAUNCHER 主 Activity** 的 `android.app.shortcuts` 元数据。最初放在没有 MAIN 的分享 Activity 上，因此从未解析。
4. 最终修复（Android v0.1.61）：
   - 新增 `res/xml/erci_share_targets.xml`：`<share-target targetClass="com.erci.ime.ui.link.AccountLinkShareActivity">`，声明文本/图片/视频/音频/文件 MIME 与自定义 category `com.erci.ime.category.LINK_SHARE_TARGET`。
   - 将 `android:name="android.app.shortcuts"` 元数据放在主入口 `SettingsActivity`。
   - 动态快捷方式 categories 改为同一个自定义 category；快捷方式 Intent 与 target Activity 均指向分享页。

### 修复后真实 UI 结果

- Files → Pictures → 长按 `erci-share-photo.png` → Share。
- 原生系统分享面板第一行实际显示：**发送到 E2E Rust Peer · 二词输入法**。证据截图 `docs/m45/assets/android-v0.1.61-direct-target.png`。
- 实际点击该直达目标 → 确认框标题 **「加密发送到 E2E Rust Peer」**、正文包含 `erci-share-photo.png`。证据截图 `docs/m45/assets/android-v0.1.61-direct-confirm.png`。
- 点击「加密发送」→ Rust 收到 `erci-share-photo (1).png`，111052字节，SHA‑256 `83517B…1748` 与源一致（去重命名因为之前其中一份已存在）。

结论：**文件管理器 → 原生系统分享面板 → 动态直达设备目标 → 定向确认 → Rust 收件通过**。

## 4. 剪贴板自动同步（默认 Erci IME）

- `ime enable` + `ime set com.erci.ime/.ErciImeService`；`settings get secure default_input_method` 实际为 Erci。注意先启动服务再设默认 IME，`force-stop` 后系统会退回 Gboard。
- Android→Rust：保持 Chrome 前台、ErciLink UI 不在前台，复制唯一文本 `ERCI_BG_COPY_20270101_1420`。
  - 首次测试 Rust 收到两条相同 `EVENT clipboard` → **发现重复发送缺陷**。
  - 修复后再次复制 `ERCI_BG_COPY_V2_20270101_1450`，只产生一条 `EVENT clipboard`，由 Rust 解密收到。
- Rust→Android：Rust `send_clipboard` 返回 peers=1；随后在 Chrome 地址栏直接粘贴，EditText 实际内容为 Rust 发出的唯一 token，证明写入了系统剪贴板。
  - 首次测试 Rust 发出后又收到 Android 回传的同一 token → **回声抑制失效**。
  - 根因：Android 对一次剪贴板变更可能回调多次；旧逻辑第一次匹配摘要后立即清空，第二次回调便把回写文字又发出去。
  - 修复：按摘要做远端 3 秒 / 本机 0.9 秒时间窗去重，期间重复回调刷新时间，不再第一次消耗摘要；停止监听时清零状态。只保存 SHA‑256 与时间戳，不保存明文。
  - 修复后 Rust 再发 `RUST_TO_ANDROID_V2_ECHO_CHECK_20270101`，探测日志只有 `clipboard_sent peers=1`，没有回传的 `clipboard` 事件。

## 5. 熄屏锁屏与后台服务

- `input keyevent KEYCODE_SLEEP` 后 `dumpsys power`：`mWakefulness=Asleep`。
- 熄屏期间保持默认 Erci IME、`AccountLinkService` 为前台服务（`dumpsys activity services`：`isForeground=true`、`startRequested=true`）。
- Rust→Android 发文字 `LOCKED_SCREEN_CLIP_20270101`、发 110670字节文件：均成功返回 peers=1；Android 实际接收文件 SHA‑256 与源一致；`:link` 与 IME 进程保持存活。
- 解锁后 Chrome 地址栏粘贴得到 `LOCKED_SCREEN_CLIP_20270101`，证明锁屏期间的远端写入在主线程恢复后完成且保留在系统剪贴板。
- Rust 发出的文字未回传，回声抑制在锁屏回写场景仍生效。
- 未验证：锁屏状态下从其他 App UI 主动复制（锁屏无可用输入 UI）；锁屏密码/生物识别安全锁；不同厂商深度省电/“墓碑”机制。

## 6. 网络中断与恢复

- 关闭 Wi‑Fi：`svc wifi disable` → `settings get global wifi_on` 为0；ErciLink 两个进程仍存活，前台服务未停止。
- 移除 `adb forward tcp:47834` 并切换 Wi‑Fi，恢复转发与 Wi‑Fi 后 Rust 探测自动重试重新出现 `EVENT paired`，`status peers=1`；`dumpsys activity services` 仍为前台服务。
- 该测试验证了服务生命周期和断链自动重拨；通道是 `adb forward` 模拟的，不等同于真实 Wi‑Fi 切换、IP 变化、AP 隔离或跨网段发现。

## 7. 不能在本机覆盖的范围

- OEM 厂商（小米/华为/OPPO/vivo/三星等）对同 UID 默认输入法后台剪贴板是否继续豁免、后台省电/自启动/锁屏清理：只有 AOSP Android 14 模拟器结果，**无 OEM 真机，不能推断全部厂商通过**。
- 真实 arm64 手机与物理 Windows 电脑同 Wi‑Fi 自动发现/传输仍待真机验收。
- Photos/Chrome 使用各自定制分享面板时只显示普通目标；动态直达目标已在原生 Files ChooserActivity 实测，不保证每个定制分享 UI 都展示 Direct Share。

## 8. 最终 Android v0.1.61 构建

- `:core-account-link:test`：AccountLink 9、History 3、RustInterop 1，共13项通过。
- arm64 device debug APK：24,556,537字节，SHA‑256 `183548A69133235FD966B029087D3570616DEA0E393FB4F535D2E2C4A5D7AB2A`。
- emulator debug APK：24,922,619字节，SHA‑256 `CA052ACB5CD34F0638B733CE4A443B83206B16BAD644BA8F2BAABEEB3A985650`。
- 两套 lint：0 errors / 85 warnings。
- 临时 Rust 对端、模拟器、ADB 转发、测试文件与大体积反编译临时文件已清理；用户原有未跟踪 `docs/m39/00-扩展词库按钮实施计划.md` 未改动。
