# ErciLink Desktop — Rust 迁移版 0.1.43

> 当前阶段为 **R2 部分交付**：Rust 原生账号密码自动配对窗口 + 可测试认证/发现/传输内核。旧 v1 剪贴板同步与加密文件传输尚未迁移，仍使用原 Kotlin 桌面端；不要把本 exe 当作完整替代品。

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

## 尚未迁移（不声称对等）

剪贴板双向同步、加密分块文件互传/续传、托盘常驻/单实例、旧v1协议桌面会话、完整设置、文件/历史UI、Windows安装器。当前UI只提供真实的账号配对能力，并明确标注其他未迁；不使用假开关。
