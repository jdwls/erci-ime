# ErciLink Desktop — Rust 迁移版 0.1.57

> **v0.1.57 无黑框启动修订**：Release 可执行文件改为 Windows GUI 子系统，普通启动只显示 ErciLink 主窗口，不再附带黑色控制台窗口；命令行模式按需附加调用方控制台，保留版本/自检/菜单安装退出码与输出。
>
> **v0.1.56 浅色界面修订**：取消深色大底框，顶部品牌区改为与其他卡片一致的浅色样式；保留蓝色标志、浅色运行状态胶囊、连接/文字/文件三张主卡片、全宽折叠的高级设置与加密历史、独立进度/暂停/失败提示卡和清晰按钮层级。功能与线协议不变（浅色界面客户区截图见 `docs/m45/assets/desktop-ui-v0.1.56-home.png`）。
>
> 当前阶段为 **R2–R15 部分交付，版本0.1.57**：Rust 原生账号密码自动配对窗口 + AES-256-GCM 加密文字与可选Windows系统剪贴板桥 + 加密分块文件默认并行发送到全部在线认证设备（每台独立一条流，确认队列按对端隔离）、SHA-256校验与会话内对齐续传 + Windows单实例与托盘驻留/原生唤起 + 可选当前用户资源管理器右键“发送到 ErciLink” + 真实分块进度、协作取消和显式重试 + 用户级安装/卸载脚本。同对端并发拨号在写表锁内去重，旧会话清理不会移除新会话。旧 v1 协议互操作、已发送正文完整回放、单设备多流加速及 MSI/自动升级尚未实现；不要把预览包当作完整替代品。

## 用户级安装与卸载（预览包脚本）

解压后，在包目录执行 `pwsh -File .\install.ps1`：默认复制到 `%LOCALAPPDATA%\ErciLink`，创建当前用户开始菜单快捷方式并注册右键菜单，不需要管理员权限，不注册开机启动。可选开关：`-NoShortcut`、`-NoContextMenu`、`-InstallDir <目录>`、`-StartMenuDir <目录>`。卸载执行 `pwsh -File .\uninstall.ps1`：移除本程序的开始菜单快捷方式、可选右键菜单以及脚本安装的 exe/README；不递归删除目录，若含其他文件会保留整个目录并提示。安装/卸载脚本只操作当前用户文件与自家菜单，不替代 MSI 或自动升级。

## 资源管理器右键发送（可选，仅当前用户）

在 GUI“本机设置”点击“注册资源管理器右键菜单”，或显式执行 `erci-link-desktop.exe --install-context-menu`。之后普通文件（或其多选）右键菜单出现“发送到 ErciLink”；Windows 11 可能位于“显示更多选项”中。`--uninstall-context-menu` 或 GUI“移除右键菜单”清理本程序的用户级注册表项。程序启动不会自动注册。

选择文件后只把路径交给 ErciLink 窗口待发送队列，不会静默外发；尚未启动配对或电脑不在线时保留在队列，待配对且有已认证在线设备后自动发送，仍需先确认接收端在线。右键入口未实现文件夹、驱动器或一次多选合并成单条消息；资源管理器实机菜单点击仍需人工验收。

## 环境与可复现构建（Windows x64）

已验证：Rust/Cargo 1.101.0、Visual Studio 2019 MSVC 14.16、`eframe/egui 0.31.1`。依赖版本固定在 `Cargo.lock`。

```powershell
rustup toolchain install stable-x86_64-pc-windows-msvc --profile minimal
cmd /d /s /c 'call "PATH\TO\VC\Auxiliary\Build\vcvars64.bat" >nul && set RUSTUP_TOOLCHAIN=stable-x86_64-pc-windows-msvc && cargo build --release --locked --manifest-path desktop-rs\Cargo.toml --target-dir desktop-rs\target-msvc'
```

本机可复现命令：先加载 `F:\code\Environment\visal2019\VC\Auxiliary\Build\vcvars64.bat`；设置 `RUSTUP_HOME`/`CARGO_HOME` 到隔离工具链目录、`RUSTUP_TOOLCHAIN=stable-x86_64-pc-windows-msvc`，再执行上面的 cargo 命令。GNU 最小工具链缺少 `-lmsvcrt/-lmingwex` 导入库，不适合链接 GUI；MSVC 已验证可行。

产物：`desktop-rs\target-msvc\release\erci-link-desktop.exe`。干净构建依赖 crates.io；`--locked` 保证同一依赖树。

## 可运行入口

- 无参数：原生 Rust 窗口（eframe/egui），账号密码自动配对。
- `--version`：输出版本。
- `--self-check`：诚实输出已迁/未迁能力，不把未实现功能报 ready。
- `--account-pair <账号> <密码> [--tcp-port N --udp-port N --peer-udp HOST:PORT]`：CLI；测试用显式公播目标避免广播环回差异，生产GUI使用 UDP48101 广播发现、TCP47833。

## 已实现并验证

- PBKDF2-HMAC-SHA256：盐 `erci-link-account-v1|归一化账号`、120000轮、256bit；密码只在内存，UI清空密码，不写盘/日志。
- UDP 发现只携带账号 tag/设备ID/名称/平台/端口，不携带密码或密码哈希。仅设备ID较小方拨号。
- TCP：客户端Hello+nonce → 服务端Challenge+nonce → 双向HMAC proof；算法域 `erci-link-account-auth-v1`。服务端与客户端都验证后才报Paired。
- Rust↔Rust真实UDP/TCP回环4条测试通过，包括错密码拒绝。
- **Kotlin↔Rust跨语言真实回环通过**：`core-account-link` 的 `RustInteropTest` 启动本release exe，经同一Wi-Fi回环完成配对。测试在Rust exe已构建时运行。
- Rust原生窗口实机启动：窗口标题 `ErciLink · Rust`，响应正常，关闭exit0；中文用系统字体加载。

- **M2 Rust 加密剪贴板文字同步**：仅向已经双向HMAC认证的在线会话发送；AES-256-GCM、每次随机96bit nonce、AAD绑定类别与发送设备ID；最大64KiB UTF-8；不向发送端回写。GUI提供配对后的加密文字发送框与收到的文字展示。Rust回环实测双向中文/emoji通过，篡改密文、错密钥、错AAD拒绝。该通道是 Rust↔Rust 自有应用层协议，**不等同于兼容旧Kotlin v1剪贴板帧**，暂不向旧桌面端互通文字。
- **M4 Windows 系统剪贴板桥（可选）**：GUI配对在线时可勾选“自动同步系统剪贴板”，默认关闭。开启先读取当前系统文本作为基线，不广播旧内容；之后只轮询纯文本新值加密发送。收到远端文字在开启自动时写回系统剪贴板，并同步基线/规范化换行防回环；自动关闭时只显示在窗口。复制密码等敏感文字前应关闭自动同步。已编译、初始化系统剪贴板并实际启动窗口，但未做两端GUI勾选后的系统剪贴板端到端实测，属于验证边界。

- **M3 Rust 加密文件传输**：在有已认证在线会话时，GUI可输入本机文件完整路径发送（上限4GiB、空文件暂拒）；接收目录默认 `%USERPROFILE%\Downloads\ErciLink`，不覆盖同名文件而自动编号。文件按1 MiB明文块分块，每块独立AES-256-GCM加密，接收校验序号/偏移/大小，写 `.erci-part` 临时文件，SHA-256通过后原子重命名；失败会删除临时文件。2 MiB多块二进制文件真实回环逐字节一致，同名再发不覆盖；路径穿越/绝对路径/控制字符名在接收端拒绝。文件通道是Rust↔Rust协议，不与旧Kotlin v1文件消息互通。**断点续传**：传输ID由文件名/大小/SHA-256确定性生成；发送先发offer等待接收端加密file_ack回复已接收偏移；接收端保留断线前已flush的完整1MiB分块边界 `.erci-part` 并校验/续写，发送端Seek到该偏移继续，最终仍强制整体SHA-256。真实回环模拟保留首1MiB的未完成临时文件，重发后首进度直接从1MiB偏移开始并最终逐字节一致。

- **R5 单实例闲置/重复启动唤起**：Windows命名互斥量 `Local\ErciLinkRustDesktopSingleInstanceR6` 保证只运行一个 Rust GUI；第二进程连接本机回环控制端口47831发送 `activate`，已有实例的UI线程收到原子标志后发出 Visible+Focus 指令，第二进程30ms–2s内退出0。已实际启动两进程测试：第二进程335ms退出0，首进程存活响应，系统仅1个 `erci-link-desktop` 进程；自动测试覆盖“第二启动只通知、主实例被唤起、释放后可重新取得”。不隐藏到托盘，关窗即结束（托盘尚未实现）。

- **R6 本机偏好**：`prefs.rs` 以原子临时文件+重命名将非敏感偏好保存到 `%LOCALAPPDATA%\ErciLink\rust-settings.json`（回退临时目录）；只含接收目录与用户明确勾选的自动同步状态，不保存账号/密码/剪贴板文字。GUI接收目录可编辑并点“保存目录”，下次开始配对生效；自动同步复选框更改即保存。旧配置损坏回退安全默认。自动测试覆盖写读一致与配置不含password字段。

- **R7 托盘常驻与原生唤起**：`tray-icon 0.21.3`自绘蓝色E圆图标与菜单“打开 ErciLink 主窗口/退出 ErciLink”。关闭窗口请求用 `CancelClose + Visible(false)` 隐藏到托盘，服务/会话继续；托盘左键、双击或菜单打开直接调用Win32 `ShowWindow(SW_RESTORE)+SetForegroundWindow`，可恢复已隐藏且egui暂停更新的窗口；单实例二次启动也由监听线程直接执行原生唤醒。托盘退出设置原子标志并投递WM_CLOSE，GUI放行正常关闭并释放节点/托盘。实测：正常关窗后主窗口从可见窗口枚举消失但进程存活；第二进程退出0后原隐藏HWND恢复可见、运行进程仍只有1个。托盘图标安装成功（关闭被隐藏说明托盘已构建）；托盘菜单鼠标点击的自动化证据尚未取得。

- **R8 桌面传输操作/在线设备/运行记录**：在线已认证设备列出名称、平台、ID前8位；文件发送改为后台专用线程（等待确认、分块加密、SHA-256不再阻塞UI/托盘），支持将Windows文件拖入窗口依次发送并显示松手提示；发送框支持分号分隔多路径。窗口内容使用竖向ScrollArea，小屏可滚到文件/偏好/运行记录；修正底部迁移进度文案。运行记录最多200条，**仅本次进程内存**、不写日志或磁盘，记录事件状态而非剪贴板明文快照；关闭重开不保留，与旧Kotlin加密历史落盘不对等。

- **R9 加密事件历史与版本递增**：运行记录从纯内存升级为可选加密落盘 `%LOCALAPPDATA%\ErciLink\history.enc`。只保存事件序号、类别、摘要（配对/文字收发状态/文件接收等），**不保存剪贴板明文或文件内容**；密钥由用户输入的账号密码按既有PBKDF2派生，每次写入AES-256-GCM随机nonce+AAD。未成功配对不写磁盘，错误密码/篡改无法解密且不会覆盖原历史；配对成功后保存，最多200条，文件写入用临时文件+重命名。GUI可展开查看已解密历史及解密状态。R8内存记录不落盘限制已由此替换；仍未做磁盘历史内容重放/完整明文字段。版本升为0.1.44（手机版本独立仍v0.1.42）。

- **R10 历史写入开关与真实事件管线验证**：`RustPrefs.history_enabled` 默认 true，GUI复选框可即时开启/暂停新事件落盘并原子持久；关闭保留既有历史文件/不继续写，重启恢复选择。新增 `tests/history_pipeline.rs`：两个真实Rust认证节点配对并发送加密文字，接收端回调把事件摘要写入AES-GCM历史；断言密文不含剪贴板正文、摘要仅含字符数、同凭据可恢复、错误密码拒绝。此验证的是实际协议事件→持久化链路（无GUI点击），不等同GUI人工流程。Rust总自动测试13条通过。

- **R11 Windows原生多文件选择器与版本0.1.46**：新增 `rfd 0.15.4`（default-features=false，仅Windows原生对话框），文件区“选择文件…”支持Ctrl/Shift多选；选中文件路径填入发送框并立即由后台线程逐个加密发送，不阻塞UI。拖放、分号多路径输入保留；有在线设备时才允许直接发送按钮，选择器本身可先选文件并填入（未配对时仅保存路径，不虚假发送）。发布构建通过，文件对话框点击动作因CUA授权超时未由桌面自动化实测；代码与依赖编译、既有进程回归验证，不宣称人工对话框已验收。

- **R12 入站文字加密历史回放（v0.1.47）**：在R9/R10事件摘要基础上，`HistoryRecord.payload`可选保存**收到的**文字，整份JSON仍由账号密码派生密钥AES-256-GCM加密落盘；仅当正文UTF-8字节≤2048才保存，超长/文件正文不落历史，日志仍无正文。GUI历史行带“复制到剪贴板”，点击才解密已加载的文字写回系统剪贴板，同时更新`last_clipboard`作为防回环基线，避免自动同步把旧入站内容再次广播。自动测试验证含正文记录加密后磁盘字节无明文、同凭据恢复正文、错密码/篡改拒绝。尚未回放*本机发出*的文字（Event::ClipboardSent不含正文）或完整长文本/文件内容；这属于部分历史对等，不是全量正文归档。

- **R13 剪贴板自动同步状态机（v0.1.48）**：抽出 `clipboard_sync.rs::ClipboardSyncState` 并由GUI实际使用。修复：若偏好保存了自动同步开启，应用重启启动时先读取当前系统剪贴板作为基线，不会把旧内容当新复制广播；关闭期间收到的入站更新基线与last_incoming，重新开启只写之后新到的远端文字，不自动落出旧入站；回放历史写入后也重置基线。5条自动测试覆盖旧内容基线、新文字只广播一次、远端只写一次且Windows CRLF规范化不回环、关闭不读写/新基线、空与>64KiB不自动发、历史回放不回传。仍不替代arboard真实窗口点击端到端验收。

- **R14 可编辑设备名称（v0.1.49）**：`RustPrefs.device_name`保存最多64字符的本机公布名，移除控制字符，空值回退`COMPUTERNAME`；GUI设置可编辑/保存，下次启动自动配对时作为Peer name公布，不改变设备ID/KDF身份，不保存账号密码。偏好往返测试同步覆盖中文名与控制字符清理。GUI保存按钮实际点击仍受CUA授权限制未验；核心偏好/名称规范化与完整构建测试通过。

## 尚未迁移（不声称对等）

系统剪贴板GUI端到端验收、旧Kotlin v1剪贴板/消息/文件互操作、托盘菜单点击自动化、完整设置、已发送正文/超长及文件内容历史回放、Windows安装器。入站≤2KB文字加密历史回放已在R12实现（GUI按钮实际点击仍待CUA授权实测）。当前UI只提供真实的账号配对、Rust间AES-256-GCM加密文字与分块文件功能，不使用假开关。
