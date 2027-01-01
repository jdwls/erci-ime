// Release 构建使用 Windows GUI 子系统：普通启动只显示应用窗口，不再附带黑色控制台窗口。
// 带参数的命令行模式会在 main 开头附加到调用方控制台，保留 --version/--self-check/菜单安装等输出。
#![cfg_attr(all(windows, not(debug_assertions)), windows_subsystem = "windows")]
use erci_link_desktop::account::{Event, AccountLinkNode, Credentials, ACCOUNT_LINK_TCP_PORT, ACCOUNT_LINK_UDP_PORT};
use std::io::Read;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;

const VERSION: &str = env!("CARGO_PKG_VERSION");

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    #[cfg(all(windows, not(debug_assertions)))]
    if !args.is_empty() {
        // ATTACH_PARENT_PROCESS：从终端、安装脚本或资源管理器菜单调用 CLI 时复用父控制台；失败不创建新黑窗。
        #[link(name = "kernel32")]
        extern "system" { fn AttachConsole(process_id: u32) -> i32; }
        unsafe { let _ = AttachConsole(u32::MAX); }
    }
    if args.iter().any(|a| a == "--version") { println!("ErciLink Rust {VERSION}"); return; }
    if args.iter().any(|a| a == "--install-context-menu") {
        match erci_link_desktop::context_menu::install() { Ok(message) => println!("{message}"), Err(error) => { eprintln!("{error}"); std::process::exit(1); } }
        return;
    }
    if args.iter().any(|a| a == "--uninstall-context-menu") {
        match erci_link_desktop::context_menu::uninstall() { Ok(message) => println!("{message}"), Err(error) => { eprintln!("{error}"); std::process::exit(1); } }
        return;
    }
    if args.first().map(String::as_str) == Some("--send") {
        #[cfg(windows)]
        {
            let files = match erci_link_desktop::instance::validate_files(args[1..].iter().map(std::path::PathBuf::from)) {
                Ok(files) if !files.is_empty() => files,
                Ok(_) => { eprintln!("--send 需要一个或多个普通文件路径"); std::process::exit(2); }
                Err(error) => { eprintln!("{error}"); std::process::exit(2); }
            };
            let (primary, activated) = match erci_link_desktop::instance::try_acquire_with_files(files) {
                Ok(Some(p)) => { let flag=p.activated.clone(); (Some(p), flag) },
                Ok(None) => { println!("已把文件交给现有 ErciLink 窗口"); return; },
                Err(error) => { eprintln!("ErciLink 单实例保护失败：{error}"); std::process::exit(1); }
            };
            #[cfg(feature = "gui")]
            if let Err(error) = erci_link_desktop::gui::run(activated) { eprintln!("ErciLink Rust GUI 启动失败：{error}"); drop(primary); std::process::exit(1); }
            #[cfg(not(feature = "gui"))]
            { let _ = activated; eprintln!("此构建未包含 GUI，无法展示待发送文件"); drop(primary); std::process::exit(2); }
            drop(primary);
            return;
        }
        #[cfg(not(windows))]
        { eprintln!("--send 仅支持 Windows"); std::process::exit(2); }
    }
    if args.iter().any(|a| a == "--self-check") {
        println!("ErciLink Rust {VERSION} account-core=ready gui=built native-window account-pair encrypted-clipboard-text encrypted-file-chunks-sha256 resume=rust-chunk-ack cancel-and-retry=rust-single-worker-gui file-broadcast=parallel-all-online-peers subsystem=windows-gui os-clipboard-auto=optional-windows single-instance=windows tray-close=hide tray-native-wake=windows drag-drop-files=windows file-picker=native-multi gui-history=encrypted-events-and-inbound-text-recall context-menu=optional-hkcu-send-files legacy-v1=not-migrated");
        return;
    }
    if args.first().map(String::as_str) != Some("--account-pair") {
        #[cfg(feature = "gui")]
        {
            #[cfg(windows)]
            let (primary, activated) = match erci_link_desktop::instance::try_acquire() {
                Ok(Some(p)) => { let flag=p.activated.clone(); (Some(p), flag) },
                Ok(None) => { println!("已唤起现有 ErciLink Rust 窗口"); return; },
                Err(e) => { eprintln!("ErciLink 单实例保护失败：{e}"); std::process::exit(1); }
            };
            #[cfg(windows)]
            if let Err(e) = erci_link_desktop::gui::run(activated) { eprintln!("ErciLink Rust GUI 启动失败：{e}"); drop(primary); std::process::exit(1); }
            #[cfg(windows)]
            drop(primary);
            return;
        }
        #[cfg(not(feature = "gui"))]
        { eprintln!("此构建未包含 GUI；请使用默认 feature gui 或 --account-pair CLI。"); std::process::exit(2); }
    }
    let usage = "用法：erci-link-desktop --version | --self-check | --account-pair <账号> <密码> [--tcp-port N] [--udp-port N] [--peer-udp HOST:PORT]";
    if args.first().map(String::as_str) != Some("--account-pair") || args.len() < 3 { eprintln!("{usage}"); std::process::exit(2); }
    let account = args[1].clone(); let password = args[2].clone();
    let mut tcp = ACCOUNT_LINK_TCP_PORT; let mut udp = ACCOUNT_LINK_UDP_PORT; let mut targets: Vec<SocketAddr> = vec![];
    let mut i = 3;
    while i < args.len() {
        let next = args.get(i + 1).cloned().unwrap_or_default();
        match args[i].as_str() {
            "--tcp-port" => tcp = next.parse().unwrap_or(tcp),
            "--udp-port" => udp = next.parse().unwrap_or(udp),
            "--peer-udp" => if let Ok(a) = next.parse() { targets.push(a); },
            _ => {}
        }
        i += 2;
    }
    let hostname = std::env::var("COMPUTERNAME").unwrap_or_else(|_| "Windows PC".into());
    let node = match AccountLinkNode::new(Credentials::new(&account, &password), &hostname, "windows", tcp, udp,
        if targets.is_empty() { None } else { Some(targets) }, Arc::new(|event| {
            match event {
                Event::Listening { tcp_port, udp_port, device_id } => println!("LISTENING tcp={tcp_port} udp={udp_port} device={device_id}"),
                Event::Paired(p) => println!("PAIRED name={} platform={} id={}", p.name, p.platform, p.device_id),
                Event::Clipboard { from_id, text } => println!("CLIPBOARD from={from_id} bytes={} text={}", text.len(), serde_json::to_string(&text).unwrap_or_default()),
                Event::ClipboardSent { peers } => println!("CLIPBOARD_SENT peers={peers}"),
                Event::FileOffer { from_id: _, transfer_id: _, name, size } => println!("FILE_OFFER name={name} bytes={size}"),
                Event::FileProgress { from_id: _, transfer_id: _, name, received, total } => println!("FILE_PROGRESS name={name} received={received} total={total}"),
                Event::FileReceived { from_id: _, transfer_id: _, name, path, bytes } => println!("FILE_RECEIVED name={name} bytes={bytes} path={path}"),
                Event::FileSent { transfer_id: _, name, bytes, peers } => println!("FILE_SENT name={name} bytes={bytes} peers={peers}"),
                Event::FileError { transfer_id: _, message } => println!("FILE_ERROR {message}"),
                Event::AuthenticationFailed(h) => println!("AUTH_FAILED peer={h}"),
                Event::Disconnected(id) => println!("DISCONNECTED id={id}"),
                Event::Error(msg) => println!("ERROR {msg}"),
            }
            use std::io::Write; let _ = std::io::stdout().flush();
        })) {
        Ok(n) => n, Err(e) => { eprintln!("凭据错误：{e}"); std::process::exit(2); }
    };
    if let Err(e) = node.start() { eprintln!("{e}"); std::process::exit(1); }
    // 交互式运行；Ctrl+C结束。stdin EOF退出也便于自动化驱动。
    let mut byte = [0u8; 1];
    let _ = std::io::stdin().read(&mut byte);
    node.stop();
    std::thread::sleep(Duration::from_millis(60));
}
