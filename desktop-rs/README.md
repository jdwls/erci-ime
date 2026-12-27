# ErciLink Desktop — Rust 迁移版 0.1.43

> 当前阶段为 **R2–R5 部分交付**：Rust 原生账号密码自动配对窗口 + AES-256-GCM 加密文字与可选Windows系统剪贴板桥 + 加密分块文件发送/接收、SHA-256校验与Rust会话间断点续传。Windows单实例唤起已实现；旧 v1 协议互操作、托盘、完整设置/历史及安装器尚未迁移，仍使用原 Kotlin 桌面端；不要把本 exe 当作完整替代品。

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

## 尚未迁移（不声称对等）

系统剪贴板GUI端到端验收、旧Kotlin v1剪贴板/消息/文件互操作、托盘常驻/单实例、完整设置、完整历史UI、Windows安装器。当前UI只提供真实的账号配对、Rust间AES-256-GCM加密文字与分块文件功能，不使用假开关。
