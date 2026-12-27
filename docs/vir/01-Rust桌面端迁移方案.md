# ErciLink 桌面端 Kotlin → Rust 迁移方案

日期：2026-12-27。用户要求桌面端改成 Rust。本轮为迁移建立工具链、架构与第一段 Rust 代码；不删除现有 Kotlin 桌面端，直到 Rust 版本达到验收对等后切换。

**本轮实际产物**：`desktop-rs/`（`erci-link-desktop` 0.1.43，Cargo.lock）；`cargo test` 4/4通过，release `desktop-rs/target/release/erci-link-desktop.exe` 1,695,167字节 SHA-256 `CCFF6324F3A58F5B1316F9E14ADF5A2D193E6015CC15B9B32FA17DEF5D4F91C6`。CLI：`--version`、`--self-check`、`--account-pair <账号> <密码> [--tcp-port N --udp-port N --peer-udp HOST:PORT]`。**此exe不是完整桌面GUI，不可替代现有 ErciLink 0.1.43 GUI**；R2窗口、R3–R5尚未完成，旧Kotlin入口仍默认可用。

## 1. 盘点现状与目标

- 现有桌面 `app-desktop`：Kotlin 2.0 / Compose Desktop 1.7.3 / Ktor CIO / JmDNS / JNA(DPAPI)，约28主源文件。功能：二维码/互联码配对（旧v1）、剪贴板文字同步、加密文件分块传输续传、历史、托盘常驻、单实例、设置。
- M45 最新新增账号密码自动配对：共享 JVM模块 `core-account-link`（TCP47833/UDP48101/PBKDF2+HMAC），Android 与 Kotlin桌面共用；当前仅认证配对在线状态。
- Rust 目标：在 `desktop-rs/` 新建原生可执行项目，最终出 Windows `erci-link.exe`；同账号密码自动配对先迁移，再迁移旧v1与UI。协议兼容必须由跨语言向量/回环验证，不凭同名结构猜。

## 2. 工具链与可复现

- 本机原无 Rust；已下载官方 `rustup-init.exe` 到忽略目录 `build/rust-tooling`，安装隔离的 `RUSTUP_HOME`/`CARGO_HOME`（不改系统 PATH）。
- 目标工具链 `stable-x86_64-pc-windows-gnu`（自带 GNU链接器，避免要求 MSVC cl）；`cargo test`/`cargo build --release` 固定工具链版本写入 `desktop-rs/rust-toolchain.toml`（待rustup完成后记录实际版本）。
- 版本与手机/桌面统一 `0.1.43` 起点；下一发布按用户规则递增。
- `Cargo.lock` 提交、依赖许可清单更新；工具链和target不进Git。

## 3. 模块边界（建议）

### `desktop-rs/src/core/` 纯逻辑、可跨平台单测
- `account.rs`：先迁账号密码自动配对（PBKDF2/HMAC、nonce、证明格式与 core-account-link字节级一致）。
- `protocol.rs`/`crypto.rs`：再迁旧v1帧/握手/加解密；BouncyCastle/Curve25519功能选纯Rust `dalek`/`aes-gcm`等，必须过现有测试向量及真实Kotlin端互操作，不兼容则保留旧协议适配边界。
- `transfer.rs`：分块/续传/摘要状态机。

### `desktop-rs/src/platform/` Windows实现
- 文件、DPAPI（windows crate）、系统托盘（tray-icon）、剪贴板（arboard 或 Win32）、单实例命名管道/互斥。
- 网络：TCP/UDP发现可用 std/tokio；局域网发现先保证账号通道广播，再迁mDNS。

### `desktop-rs/src/ui/`
- 首选 egui/eframe 原生跨平台，保留四页视觉语言：设备、剪贴板、文件、设置；先账号密码配对卡。Rust依赖体积以实际release产物为准。

### `desktop-rs/src/main.rs`
- `--self-check`无界面模式；`--version`；`--data-dir`；默认GUI；后续 `--autostart`。

## 4. 分阶段验收

| 阶段 | 可验证输出 | 状态 |
|---|---|---|
| R0 工具链+项目骨架 | cargo版本可打印、`cargo test`运行 | 已完成：隔离工具链 Rust/Cargo 1.101.0 GNU，`desktop-rs` 可构建 |
| R1 Rust账号配对核心 | Rust单测：同凭据通过、错密码拒绝；与Kotlin真实回环可互认（Rust作为一端） | 已完成：Rust↔Rust真实UDP/TCP回环通过；`RustInteropTest`强制重跑通过，Kotlin节点与Rust release exe跨语言双向HMAC配对成功 |
| R2 Rust桌面入口 | Windows `erci-link.exe --self-check`返回状态/版本；原生窗口显示账号/密码配对并真跑成功 | 基本完成：MSVC release GUI exe 5,194,752 B（SHA-256 `043B719EBD7A121D560D61032F1B1CE8EAC6A61F71DE479E6486B8AA91F53915`）可启动原生窗口，账号/密码、状态区、中文正常；GUI按钮端到端点击未自动化 |
| R3 UI功能对等 | 设备、剪贴板、文件、设置、托盘、单实例 | 部分完成：Rust认证会话AES-256-GCM加密文字手动发送/接收显示已接入GUI；1MiB分块加密文件发送/接收、SHA-256、重名编号已实现并接入GUI路径发送，Rust测试8条通过（文字6+文件2）。可选Windows系统剪贴板桥（arboard，默认关、基线防旧内容、防回环）已编译并启动，GUI端到端仍待测；Rust会话间1MiB分块边界断点续传已实测通过（保留.part、加密ack偏移、Seek续发、最终SHA-256）；Windows单实例互斥量+回环唤起已实测通过（0.335秒二次进程退出、只保留1进程）；托盘常驻/关窗隐藏/原生Win32唤醒已实测；R8增加在线设备列表、后台线程文件发送、Windows拖放多文件、可折叠本次内存运行记录、滚动布局并纠正UI状态文案。托盘菜单点击自动化、旧v1互操作、历史明文内容重放/文件选择器/安装器仍待迁；R9已实现事件元数据AES-GCM加密持久历史并升Rust版0.1.44 |
| R4 旧v1协议对等 | 旧Kotlin↔Rust互操作/加密向量/文件续传，全部旧测试语义覆盖 | 待 |
| R5 切换交付 | Rust zip/exe替代 bat 默认推荐；旧Kotlin保留一个版本回退；README版本同步；未验收不删旧入口 | 待R2-R4 |

## 5. 风险

- 工具链/crates.io网络与GNU编译兼容是当前第一步风险；若GNU失败可转MSVC已装BuildTools；无法下载依赖时不伪造运行成功。
- Rust重写不能复用JVM `core-account-link`二进制；需跨语言wire format/向量及互认测试，不能只各跑各的通过。
- 旧桌面功能广，完整对等是多轮工作；在此之前用户可继续用已交付Kotlin 0.1.43 zip。
- 账号密码通道当前仍仅认证/在线状态，不因换语言扩展其业务范围。
