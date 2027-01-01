# Xiaomi HyperOS 真机 E2E 验证记录（2027-01-01）

测试对象：真实 Redmi 手机 `2510DRK44C`，Android 17 / API 37，HyperOS `V816`，arm64。通过同一 Wi-Fi 下的无线 ADB 调试连接电脑；未使用模拟器结果替代本节真机结论。测试包为仓库 `app-mobile-device-debug.apk`（versionName `0.1.61`、versionCode `1061`），使用 `adb install -r` 覆盖原有 debug 包 v0.1.45，未清数据。

## 结果总览

| 项目 | 真机结果 | 证据/边界 |
|---|---|---|
| 安装与启动 | 有条件通过 | 系统弹出 Android 17 “16 KB 页对齐”兼容性警告；点“确定”后应用可运行。原生库 `libsherpa-onnx-jni.so` 对齐失败、`libonnxruntime.so` 未知错误，需后续修复。 |
| 无线 ADB 配对测试 | 通过 | 临时 Rust E2E 对端经 `adb forward tcp:47834 tcp:47833` 与手机配对；手机通知/Rust 事件均显示 Paired。默认小米输入法未能可靠接收 ADB 注入字母，因此测试期间临时切到已启用的 Erci 输入法；不表示默认输入法有故障。 |
| MIUI Gallery 真机分享 | 通过（普通 Erci 入口） | MIUI Gallery 打开测试图 → 发送 → 应用列表选“二词输入法” → 确认“加密发送到已连接设备” → Rust 收到 `erci-real-photo.png` 109245字节，源/Rust SHA-256 均为 `7B47D626F73524E583270BD0C497D6FE56495A5FEECB4C214259B05C179163E5`。 |
| Mi Browser 真机分享 | 通过（普通 Erci 入口，截图文件） | 打开 example.com → 浏览器菜单“分享”→ 更多 → 系统分享页选“二词输入法”→ 确认；Rust 收到 `share_1039821979.jpg` 76132字节。Mi Browser 分享给第三方的是截图文件且提示附带文字不发送，因此这条验证的是图片文件分享，不把它算作 URL 文本分享。 |
| 文件管理器真机分享 | 通过（普通 Erci 入口） | MI File Manager 长按我们推送的测试图 → 发送 → 选“二词输入法”→ 确认；Rust 收到同名冲突编号 `erci-real-photo (1).png` 109245字节，摘要与源一致。 |
| 真机动态 Direct Share 行 | 未能验收 | `dumpsys shortcut` 确认真实系统登记了 `erci-share-377dc1b6-…`，activity 为 `AccountLinkShareActivity`、category 为 `com.erci.ime.category.LINK_SHARE_TARGET`、长标签“发送到 E2E Rust Peer”。但实测 Gallery、Mi Browser、文件管理器都进入 MIUI 定制分享面板，只显示普通“二词输入法”，未展示 AOSP 动态直达设备行。需区分：动态快捷方式已登记，MIUI 定制面板不呈现；不能称真机动态点击通过。 |
| Android→Rust 后台剪贴板 | 通过 | Erci 为默认输入法；ErciLink 账号页前台复制 `realphoneclipv1` 自动到 Rust 一条；切到 Mi Browser 前台（ErciLink 不在前台）复制 `realphonebgcopy2027` 自动到 Rust 一条，无重复。 |
| Rust→Android 剪贴板与回声抑制 | 通过 | 亮屏 Rust 发送 `realphone-from-rust-2027`，Mi Browser 地址栏实际粘贴得到；Rust 只记录 `clipboard_sent peers=1`，等待后回传0条。之后亮屏发送 `realphone-awake-from-rust-2027` 仍成功粘贴。 |
| 密码框敏感剪贴板 | 真机未验证 | 从密码 EditText 全选复制后 Rust 未收到，但随后正常粘贴仍为旧内容，说明 MIUI 阻止了复制/没写入新内容；无法据此单独证明应用的 `EXTRA_IS_SENSITIVE` 过滤生效。 |
| 熄屏/锁屏收发 | 通过 | `KEYCODE_SLEEP` 后 `mWakefulness=Dozing`、`mDreamingLockscreen=true`、`isKeyguardShowing=true`；`:link` 与 IME 进程仍活，服务 `isForeground=true foregroundId=47833`。Rust 发送 `rust-to-real-locked.bin` 1,234,567字节，Android 落盘源/收 SHA-256 均 `BD00CFE84DD349C99512A1E63ED1BDA2C447A66F02968AEBDC61CF15E0E2655A`。 |
| 熄屏期间写剪贴板 | 通过 | 第一次解锁后在 AccountLink 字段粘贴未替换旧值属于字段选择/粘贴问题；改用可靠的 Mi Browser 地址栏复测：熄屏 Rust 发送 `realphone-locked-clip-check2`，唤醒解锁后地址栏粘贴得到完整新值，Rust 仅 `clipboard_sent peers=1`。 |
| Wi-Fi/移动网络切换 | 本轮未做 | 无线 ADB 依赖 Wi-Fi；关闭 Wi-Fi 会断开唯一控制/观察通道，未冒险切换以免无法恢复手机连接。此前 AOSP 模拟器 `svc wifi disable`→恢复转发→重新配对只作模拟器证据，不算 OEM 真机网络切换通过。 |

## 发现的问题与风险

1. **Android 17 真机 16 KB 页兼容性警告**：HyperOS 弹出“Android 应用兼容性”，指出 `libsherpa-onnx-jni.so` LOAD 段未对齐、`libonnxruntime.so` 未知错误，提示应用不符合 16 KB 对齐。应用点“确定”后可运行并完成全部实测；正式适配 Android 17/16 KB 页设备前需重编/升级原生依赖并复测。该问题与 ErciLink 传输代码无关。
2. **MIUI/HyperOS 定制分享面板不呈现动态直达行**：动态快捷方式真实登记，但 Gallery/Browser/File Manager 的 OEM 面板只列通用应用入口。普通目标可用；如要 OEM 面板显式列出设备，需要后续研究厂商专用分享接口或引导用户走厂商支持的直达形式。
3. **敏感剪贴板过滤未被真机独立验证**：MIUI 密码框复制行为使测试不可判定，不标记通过。
4. **OEM 后台策略仅短时观察**：熄屏立即到 Dozing 时前台服务仍收到文字/文件且后台自动读剪贴板成功；未做数小时待机、深度休眠、不同小米机型/省电模式矩阵。不能推广为所有 OEM 永久保活保证。
5. **Mi Browser 分享内容类型**：MIUI 自带浏览器对第三方“分享网页”提供的是分享截图 JPG 并提示随分享附带文字不发送；ErciLink 正确发送了收到的 URI 文件，但没有收到纯 URL 文本。这与浏览器自己构造的分享内容有关。

## 清理与恢复

- 测试后恢复默认输入法：`com.xiaomi.type/com.mi.ime.MiInputMethodService`；Erci 输入法原本已启用，保持启用但不设默认。
- 恢复应用 SharedPreferences 中原账号（未清应用数据）；删除本次测试账号生成的加密历史文件。
- 删除手机侧推送测试图片、截图、临时 XML、接收文件及仅因测试创建的空目录。
- 临时 Rust E2E 对端源码/进程、`adb forward` 与无线 ADB 连接均已清理；工作区除既有未跟踪 `docs/m39/…` 无代码变更。
- 因 Android 无通用 shell 清空接口，真机系统剪贴板保留最后一条无敏感内容的测试字符串；其余用户数据未主动改动。
- 尝试安装临时剪贴板辅助 APK 被 HyperOS “USB 安装”策略拒绝（`INSTALL_FAILED_USER_RESTRICTED`），未修改该安全设置、未安装辅助包；改用现有应用/浏览器 UI 测试。
