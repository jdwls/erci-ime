//! R2 Rust 原生桌面窗口：账号密码自动配对。其它页签在迁移完成前不伪造入口。
use crate::account::{validate, AccountLinkNode, Credentials, Event};
use eframe::egui::{self, Color32, FontData, FontDefinitions, FontFamily, RichText, Vec2};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tray_icon::menu::{Menu, MenuEvent, MenuItem};
use tray_icon::{MouseButton, MouseButtonState, TrayIcon, TrayIconBuilder, TrayIconEvent};
use std::sync::atomic::{AtomicBool, Ordering};

const VERSION: &str = env!("CARGO_PKG_VERSION");
const WINDOW_TITLE: &str = "ErciLink · Rust";
static TRAY_EXIT_REQUESTED: AtomicBool = AtomicBool::new(false);
const TRAY_SHOW_ID: &str = "erci-rust-tray-show";
const TRAY_QUIT_ID: &str = "erci-rust-tray-quit";

struct TrayState {
    _icon: TrayIcon,
    _show: MenuItem,
    _quit: MenuItem,
}

fn make_tray() -> Option<TrayState> {
    let menu=Menu::new();
    let show=MenuItem::with_id(TRAY_SHOW_ID,"打开 ErciLink 主窗口",true,None);
    let quit=MenuItem::with_id(TRAY_QUIT_ID,"退出 ErciLink",true,None);
    if menu.append(&show).is_err() || menu.append(&quit).is_err() { return None; }
    // 32x32 自绘蓝色圆底白E图标；不依赖外部资源文件。
    let mut rgba=vec![0u8;32*32*4];
    for y in 0..32u32 { for x in 0..32u32 {
        let dx=x as i32-16; let dy=y as i32-16; let i=((y*32+x)*4) as usize;
        if dx*dx+dy*dy<=15*15 {
            let white=(x>=9&&x<=21&&(y>=9&&y<=12||y>=14&&y<=17||y>=19&&y<=22))||(x>=9&&x<=12&&y>=9&&y<=22);
            if white {rgba[i..i+4].copy_from_slice(&[255,255,255,255]);} else {rgba[i..i+4].copy_from_slice(&[10,116,232,255]);}
        }
    }}
    let mut builder=TrayIconBuilder::new().with_menu(Box::new(menu)).with_tooltip("ErciLink Rust · 加密互联后台服务");
    if let Ok(icon)=tray_icon::Icon::from_rgba(rgba,32,32){ builder=builder.with_icon(icon); }
    let icon=builder.build().ok()?;
    let show_id=show.id().clone(); let quit_id=quit.id().clone();
    // 托盘事件可能发生在窗口隐藏/UI暂停时：原生回调直接恢复窗口或投递正常退出消息，不依赖egui轮询。
    TrayIconEvent::set_event_handler(Some(Box::new(move |event| {
        if matches!(event,TrayIconEvent::Click{button:MouseButton::Left,button_state:MouseButtonState::Up,..}|TrayIconEvent::DoubleClick{button:MouseButton::Left,..}) {
            #[cfg(windows)] { let _=crate::instance::show_window_title(WINDOW_TITLE); }
        }
    })));
    MenuEvent::set_event_handler(Some(Box::new(move |event: MenuEvent| {
        if event.id==show_id {
            #[cfg(windows)] { let _=crate::instance::show_window_title(WINDOW_TITLE); }
        } else if event.id==quit_id {
            TRAY_EXIT_REQUESTED.store(true,Ordering::SeqCst);
            #[cfg(windows)] { let _=crate::instance::post_close_title(WINDOW_TITLE); }
        }
    })));
    Some(TrayState{_icon:icon,_show:show,_quit:quit})
}

pub fn run(activated: Arc<std::sync::atomic::AtomicBool>) -> eframe::Result<()> {
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_title("ErciLink · Rust")
            .with_inner_size(Vec2::new(620.0, 900.0))
            .with_min_inner_size(Vec2::new(500.0, 640.0)),
        ..Default::default()
    };
    eframe::run_native("ErciLink · Rust", options, Box::new(move |cc| Ok(Box::new(PairingApp::new(cc, activated)))))
}

/// GUI发送队列唯一后台工作者持有；失败项和取消后暂停项分开，只有显式重试/继续才再次出队。
#[derive(Default)]
struct OutgoingState {
    queue: std::collections::VecDeque<std::path::PathBuf>,
    failed: Vec<std::path::PathBuf>,
    active: Option<std::path::PathBuf>,
    progress: (u64, u64),
    sent: usize,
    worker: bool,
    paused: bool,
}

struct PairingApp {
    account: String,
    password: String,
    error: Option<String>,
    status: Arc<Mutex<String>>,
    node: Option<Arc<AccountLinkNode>>,
    history: Arc<Mutex<Vec<crate::history::HistoryRecord>>>,
    history_note: String,
    history_enabled: Arc<AtomicBool>,
    send_text: String,
    send_file: String,
    clip_status: Arc<Mutex<String>>,
    received: Arc<Mutex<String>>,
    clipboard: Option<arboard::Clipboard>,
    clip_sync: crate::clipboard_sync::ClipboardSyncState,
    activation: Arc<std::sync::atomic::AtomicBool>,
    download_dir: String,
    device_name: String,
    prefs_note: String,
    tray: Option<TrayState>,
    allow_exit: bool,
    pending_send: Vec<std::path::PathBuf>,
    context_note: String,
    outgoing: Arc<Mutex<OutgoingState>>,
}

impl PairingApp {
    fn new(cc: &eframe::CreationContext<'_>, activation: Arc<std::sync::atomic::AtomicBool>) -> Self {
        install_cjk_font(&cc.egui_ctx);
        let mut visuals = egui::Visuals::light();
        visuals.panel_fill = Color32::from_rgb(244, 246, 251);
        visuals.window_fill = Color32::from_rgb(244, 246, 251);
        cc.egui_ctx.set_visuals(visuals);
        let saved=crate::prefs::RustPrefs::load_default();
        let download_dir=saved.effective_download_dir().to_string_lossy().into_owned();
        let device_name=crate::prefs::effective_device_name(saved.device_name.as_deref().unwrap_or(""));
        let clipboard_auto=saved.clipboard_auto.unwrap_or(false);
        let mut clipboard=arboard::Clipboard::new().ok();
        let baseline=if clipboard_auto {clipboard.as_mut().and_then(|cb|cb.get_text().ok())}else{None};
        let clip_sync=crate::clipboard_sync::ClipboardSyncState::new(clipboard_auto,baseline.as_deref());
        let history_enabled=saved.history_enabled.unwrap_or(true);
        let tray=make_tray();
        Self { account: String::new(), password: String::new(), error: None,
            status: Arc::new(Mutex::new("尚未开启。输入与手机相同的账号和密码。".into())), node: None,
            history: Arc::new(Mutex::new(Vec::new())), history_note: "输入并成功配对的账号密码可解密本机历史".into(), history_enabled: Arc::new(AtomicBool::new(history_enabled)),
            send_text: String::new(), send_file: String::new(), clip_status: Arc::new(Mutex::new("配对成功后，可加密发送文字；收到内容只显示在本窗口，不自动写入系统剪贴板。".into())),
            received: Arc::new(Mutex::new(String::new())), clipboard, clip_sync, activation, download_dir, device_name, prefs_note: String::new(), tray, allow_exit:false, pending_send: Vec::new(), context_note: String::new(), outgoing: Arc::new(Mutex::new(OutgoingState::default())) }
    }
    fn running(&self) -> bool { self.node.is_some() }
    fn stop(&mut self) {
        if let Some(n) = self.node.take() { n.cancel_file_send(); n.stop(); }
        if let Ok(mut s) = self.status.lock() { *s = "已停止自动配对".into(); }
    }
    fn start(&mut self) {
        self.error = None;
        if let Some(e) = validate(&self.account, &self.password) { self.error = Some(e.into()); return; }
        self.stop();
        let status = self.status.clone();
        let event_status = status.clone();
        let event_clip = self.clip_status.clone();
        let event_outgoing = self.outgoing.clone();
        let event_received = self.received.clone();
        let event_history = self.history.clone();
        let history_key=crate::account::derive_key(&self.account,&self.password);
        let history_ready=Arc::new(std::sync::atomic::AtomicBool::new(false));
        let history_ready_event=history_ready.clone();
        let history_enabled_event=self.history_enabled.clone();
        match crate::history::load_from(&crate::history::default_history_path(),&history_key){
            Ok(records)=> { self.history_note=if records.is_empty(){"尚无历史；首次成功配对后开始加密记录事件".into()}else{format!("已解密恢复 {} 条事件记录",records.len())}; if let Ok(mut h)=self.history.lock(){*h=records;} },
            Err(e)=> { self.history_note=e; if let Ok(mut h)=self.history.lock(){h.clear();} },
        }
        let host = crate::prefs::effective_device_name(&self.device_name);
        let creds = Credentials::new(&self.account, &self.password);
        let incoming_dir = if self.download_dir.trim().is_empty() { crate::prefs::default_download_dir() } else { std::path::PathBuf::from(self.download_dir.trim()) };
        let node = AccountLinkNode::new(creds, &host, "windows", crate::account::ACCOUNT_LINK_TCP_PORT, crate::account::ACCOUNT_LINK_UDP_PORT, None,
            Arc::new(move |event| {
                let mut history_payload:Option<String>=None;
                let text = match event {
                    Event::Listening { .. } => "正在同一局域网寻找同一账号的设备…".to_string(),
                    Event::Paired(p) => { history_ready_event.store(true,std::sync::atomic::Ordering::SeqCst); format!("已配对：{}（{}）", p.name, p.platform) },
                    Event::Clipboard { from_id: _, text } => { if text.len()<=2048 {history_payload=Some(text.clone());} if let Ok(mut r)=event_received.lock(){*r=text;} if let Ok(mut c)=event_clip.lock(){*c="已安全收到对方发送的文字（AES-256-GCM 认证通过）".into();} "已配对，对方发来加密文字".into() },
                    Event::ClipboardSent { peers } => { if let Ok(mut c)=event_clip.lock(){*c=format!("已加密发送给 {peers} 台在线设备");} "已配对，加密文字已发送".into() },
                    Event::FileOffer { from_id, transfer_id: _, name, size } => format!("文件传输请求：{name}（{}），来自 {}", human_bytes(size), if from_id.len()>8{&from_id[..8]}else{&from_id}),
                    Event::FileProgress { from_id: _, transfer_id: _, name, received, total } => {
                        // 队列进度条按实际分块事件刷新；仅匹配当前发送文件名，不让接收/历史事件污染。
                        if let Ok(mut queue)=event_outgoing.lock() {
                            if queue.active.as_ref().and_then(|p|p.file_name()).map(|n|n.to_string_lossy()==name).unwrap_or(false) { queue.progress=(received,total); }
                        }
                        format!("正在传输 {name}：{} / {}", human_bytes(received), human_bytes(total))
                    },
                    Event::FileReceived { from_id: _, transfer_id: _, name, path, bytes } => format!("已接收 {name}（{}）并通过SHA-256校验，保存到 {path}", human_bytes(bytes)),
                    Event::FileSent { transfer_id: _, name, bytes, peers } => format!("已发送 {name}（{}）给 {peers} 台设备", human_bytes(bytes)),
                    Event::FileError { transfer_id: _, message } => format!("文件传输失败：{message}"),
                    Event::AuthenticationFailed(_) => "认证未通过：请确认两端账号、密码完全一致".into(),
                    Event::Disconnected(_) => "对方已断开，继续自动寻找设备…".into(),
                    Event::Error(msg) => format!("网络提示：{msg}"),
                };
                // M10：仅事件摘要加密落盘（不含剪贴板明文）；未成功配对前不写磁盘，避免错密码覆盖历史。
                let kind=if text.starts_with("已配对："){"paired"}else if text.contains("加密文字")||text.contains("加密发送"){"clipboard"}else if text.contains("传输")||text.contains("文件"){"file"}else if text.contains("认证"){"auth"}else if text.contains("断开"){"disconnect"}else{"network"};
                if let Ok(mut h)=event_history.lock() {
                    let seq=h.last().map(|r|r.seq).unwrap_or(0)+1;
                    h.push(crate::history::HistoryRecord{seq,kind:kind.into(),summary:text.clone(),payload:history_payload}); if h.len()>200 { let n=h.len()-200; h.drain(..n); }
                    if history_enabled_event.load(std::sync::atomic::Ordering::SeqCst) && history_ready_event.load(std::sync::atomic::Ordering::SeqCst) && !text.starts_with("正在传输") {
                        let _=crate::history::save_to(&crate::history::default_history_path(),&history_key,&h);
                    }
                }
                if let Ok(mut s) = event_status.lock() { *s = text; }
            })).map(|n| n.with_download_dir(incoming_dir.clone()));
        match node {
            Ok(n) => match n.start() {
                Ok(()) => { self.node = Some(Arc::new(n)); self.password.clear(); if let Ok(mut s)=status.lock(){*s="正在同一局域网寻找同一账号的设备…".into();} }
                Err(e) => { n.stop(); self.error=Some(e); }
            },
            Err(e) => self.error = Some(e),
        }
    }
}

impl PairingApp {
    fn show_window(&self, ctx:&egui::Context) {
        ctx.send_viewport_cmd(egui::ViewportCommand::Visible(true));
        ctx.send_viewport_cmd(egui::ViewportCommand::Focus);
    }

    /// 托盘回调在UI线程外执行；这里只消费它设置的退出请求，确保正常关窗/释放。
    fn poll_tray(&mut self) {
        if TRAY_EXIT_REQUESTED.swap(false,Ordering::SeqCst) { self.allow_exit=true; self.stop(); }
    }

    fn queue_files(&self, paths:Vec<std::path::PathBuf>) {
        if paths.is_empty() || self.node.is_none() { return; }
        let added = paths.len();
        if let Ok(mut state)=self.outgoing.lock() { state.queue.extend(paths); } else { return; }
        if let Ok(mut s)=self.status.lock(){*s=format!("已加入 {added} 个待发送文件…");}
        self.launch_outgoing();
    }

    fn retry_failed(&self) {
        if self.node.is_none() { return; }
        if let Ok(mut state)=self.outgoing.lock() {
            if state.failed.is_empty() { return; }
            let failed=std::mem::take(&mut state.failed); state.queue.extend(failed); state.paused=false;
        } else { return; }
        self.launch_outgoing();
    }

    fn resume_waiting(&self) {
        if self.node.is_none() { return; }
        if let Ok(mut state)=self.outgoing.lock() { state.paused=false; } else { return; }
        self.launch_outgoing();
    }

    fn launch_outgoing(&self) {
        let Some(node)=self.node.as_ref().map(Arc::clone) else {return;};
        let Ok(mut state)=self.outgoing.lock() else {return;};
        if state.worker || state.paused || state.queue.is_empty() { return; }
        state.worker=true; drop(state);
        let outgoing=self.outgoing.clone(); let status=self.status.clone();
        // 单工作者串行发送；等待确认/加密分块均在后台线程，不阻塞egui与托盘。
        let _=std::thread::Builder::new().name("erci-file-send-ui".into()).spawn(move|| loop {
            let path={ let Ok(mut s)=outgoing.lock() else {break;}; let Some(path)=s.queue.pop_front() else {s.worker=false; s.active=None; s.progress=(0,0); break;}; s.active=Some(path.clone()); s.progress=(0,0); path };
            let result=node.send_file(&path);
            let cancel_requested=node.file_cancel_requested();
            let Ok(mut s)=outgoing.lock() else {break;};
            s.active=None;
            if cancel_requested {
                s.paused=true; s.worker=false;
                match &result {
                    Ok((_,bytes,sent)) if *sent>0 => {
                        // 部分/全部设备已收到：不要再把同一文件自动重排，否则重试会给成功设备制造重复文件。
                        s.sent+=1; s.progress=(*bytes,*bytes);
                        if let Ok(mut msg)=status.lock(){*msg=format!("已发送到 {sent} 台设备；已取消其余设备并暂停队列，点击“继续发送等待的文件”可继续余下文件");}
                    }
                    _ => {
                        s.queue.push_front(path); s.progress=(0,0);
                        if let Ok(mut msg)=status.lock(){*msg="发送已取消，尚无设备收到完整文件；已确认分块保留供续传，点击“继续发送等待的文件”后重试".into();}
                    }
                }
                break;
            }
            match result {
                Ok((_,bytes,peers)) => { s.sent+=1; s.progress=(bytes,bytes); let name=path.display().to_string(); if let Ok(mut msg)=status.lock(){*msg=format!("已发送 {name}（{}）到 {peers} 台设备",human_bytes(bytes));} }
                Err(e) => { s.failed.push(path.clone()); if let Ok(mut msg)=status.lock(){*msg=format!("文件发送失败（{}）：{e}；可点击重试失败文件",path.display());} }
            }
        });
    }

    fn persist_preferences(&mut self) {
        let prefs=crate::prefs::RustPrefs{download_dir:Some(self.download_dir.trim().to_string()),clipboard_auto:Some(self.clip_sync.enabled()),history_enabled:Some(self.history_enabled.load(Ordering::SeqCst)),device_name:Some(crate::prefs::effective_device_name(&self.device_name))};
        self.prefs_note=match prefs.save_default(){Ok(())=>"本机设置已保存（不含账号、密码或剪贴板内容）".into(),Err(e)=>format!("本机设置保存失败：{e}")};
    }

    /// 双向系统剪贴板桥：自动模式才轮询；远端写入后同步基线，防回环。只同步纯文本。
    fn pump_system_clipboard(&mut self) {
        let incoming=self.received.lock().map(|s|s.clone()).unwrap_or_default();
        if let Some(write)=self.clip_sync.remote_to_write(&incoming) {
            match self.clipboard.as_mut() {
                Some(cb) => match cb.set_text(write.clone()) {
                    Ok(())=>{self.clip_sync.confirm_remote_written(&incoming);if let Ok(mut s)=self.clip_status.lock(){*s="已自动写入本机系统剪贴板（远端加密文字）".into();}}
                    Err(e)=>if let Ok(mut s)=self.clip_status.lock(){*s=format!("写入系统剪贴板失败：{e}");},
                },
                None=>if let Ok(mut s)=self.clip_status.lock(){*s="系统剪贴板初始化失败，仅显示收到的文字".into();},
            }
        }
        if !self.clip_sync.enabled() { return; }
        let Some(node)=self.node.as_ref() else {return};
        let Some(cb)=self.clipboard.as_mut() else {return};
        if let Ok(text)=cb.get_text() {
            if let Some(outgoing)=self.clip_sync.local_to_send(&text) {
                match node.send_clipboard(&outgoing) {
                    Ok(_)=>if let Ok(mut s)=self.clip_status.lock(){*s="检测到本机剪贴板新文字，已加密发送".into();},
                    Err(e)=>if let Ok(mut s)=self.clip_status.lock(){*s=format!("自动发送失败：{e}");},
                }
            }
        }
    }
}

impl eframe::App for PairingApp {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        self.poll_tray();
        if ctx.input(|i| i.viewport().close_requested()) && self.tray.is_some() && !self.allow_exit {
            // 点窗口X只隐藏到托盘，后台节点与剪贴板桥继续运行；真正退出由托盘菜单或Drop回收。
            ctx.send_viewport_cmd(egui::ViewportCommand::CancelClose);
            ctx.send_viewport_cmd(egui::ViewportCommand::Visible(false));
        }
        if self.activation.swap(false, std::sync::atomic::Ordering::SeqCst) {
            self.show_window(ctx);
            if let Ok(mut s)=self.status.lock(){*s="已唤起现有 Rust 实例；同一时间只运行一个桌面窗口".into();}
        }
        let forwarded = crate::instance::take_pending_files();
        if !forwarded.is_empty() {
            self.context_note = format!("资源管理器投递 {} 个文件；在已配对且电脑在线后自动发送", forwarded.len());
            self.pending_send.extend(forwarded);
            self.show_window(ctx);
        }
        // 未配对或等待对端上线时保留队列，不能启动时立即取出后因无在线设备而丢失。
        if self.node.as_ref().is_some_and(|node| node.peer_count() > 0) && !self.pending_send.is_empty() {
            let paths = std::mem::take(&mut self.pending_send); self.queue_files(paths);
        }
        self.pump_system_clipboard();
        // R8：支持把Windows文件拖入窗口发送（多文件依次），文件选择对话框仍可作为后续增强。
        let dropped:Vec<std::path::PathBuf>=ctx.input(|i| i.raw.dropped_files.iter().filter_map(|f|f.path.clone()).filter(|p|p.is_file()).collect());
        if !dropped.is_empty() {
            self.send_file=dropped.iter().map(|p|p.display().to_string()).collect::<Vec<_>>().join("; ");
            self.queue_files(dropped);
        }
        ctx.request_repaint_after(Duration::from_millis(300));
        egui::CentralPanel::default().show(ctx, |ui| {
            // 内容较长（文件/设置/记录）时允许竖向滚动，小屏不裁掉底部操作。
            egui::ScrollArea::vertical().auto_shrink([false,false]).show(ui,|ui|{
            ui.add_space(8.0);
            ui.horizontal(|ui| {
                let (rect, _) = ui.allocate_exact_size(Vec2::new(46.0, 46.0), egui::Sense::hover());
                ui.painter().rect_filled(rect, 13.0, Color32::from_rgb(10, 116, 232));
                ui.painter().text(rect.center(), egui::Align2::CENTER_CENTER, "E", egui::FontId::proportional(25.0), Color32::WHITE);
                ui.add_space(10.0);
                ui.vertical(|ui| {
                    ui.label(RichText::new("ErciLink · Rust 原生版").size(23.0).strong().color(Color32::from_rgb(20, 32, 51)));
                    ui.label(RichText::new(format!("v{VERSION} · 账号密码自动配对")).size(13.0).color(Color32::from_rgb(85, 100, 120)));
                });
            });
            ui.add_space(16.0);
            egui::Frame::new().fill(Color32::WHITE).corner_radius(18.0).inner_margin(18.0).show(ui, |ui| {
                ui.label(RichText::new("同一账号密码自动配对").size(18.0).strong().color(Color32::from_rgb(20, 32, 51)));
                ui.add_space(5.0);
                ui.label(RichText::new("同一 Wi-Fi 下的 Android 手机与这台 Windows 电脑填写相同账号、相同密码，即自动发现并完成双向身份校验。\n无需互联码或二维码，不需要相机权限。").size(13.5).color(Color32::from_rgb(85, 100, 120)));
                ui.add_space(14.0);
                ui.label(RichText::new("账号").size(13.0).strong());
                ui.add_enabled(!self.running(), egui::TextEdit::singleline(&mut self.account).hint_text("例如：home@example").desired_width(f32::INFINITY));
                ui.add_space(10.0);
                ui.label(RichText::new("密码（至少8位，只保留在内存）").size(13.0).strong());
                ui.add_enabled(!self.running(), egui::TextEdit::singleline(&mut self.password).password(true).hint_text("不会保存到磁盘或日志").desired_width(f32::INFINITY));
                if let Some(e) = &self.error { ui.add_space(6.0); ui.label(RichText::new(e).color(Color32::from_rgb(192, 38, 27)).size(13.0)); }
                ui.add_space(14.0);
                let button = egui::Button::new(RichText::new(if self.running() { "停止自动配对" } else { "开始自动配对" }).size(16.0).strong().color(Color32::WHITE))
                    .fill(if self.running() { Color32::from_rgb(85, 100, 120) } else { Color32::from_rgb(10, 116, 232) }).min_size(Vec2::new(180.0, 44.0));
                if ui.add(button).clicked() { if self.running() { self.stop(); } else { self.start(); } }
                ui.add_space(10.0);
                ui.separator();
                ui.add_space(8.0);
                ui.label(RichText::new("当前状态").size(13.0).strong().color(Color32::from_rgb(85, 100, 120)));
                ui.add_space(4.0);
                let status = self.status.lock().map(|s| s.clone()).unwrap_or_default();
                let color = if status.starts_with("认证未通过") || status.starts_with("启动失败") { Color32::from_rgb(192, 38, 27) } else if self.running() { Color32::from_rgb(8, 117, 108) } else { Color32::from_rgb(85, 100, 120) };
                ui.label(RichText::new(status).size(15.0).color(color));
                ui.add_space(8.0);
                ui.label(RichText::new("安全：密码仅用于本机 PBKDF2-HMAC-SHA256 派生，不上传、不写盘、不写日志；服务端与客户端双向校验 HMAC 成功才视为已配对。").size(12.0).color(Color32::from_rgb(100, 112, 130)));
                ui.add_space(10.0);
                ui.separator();
                ui.add_space(8.0);
                ui.label(RichText::new("加密文字同步（AES-256-GCM）").size(15.0).strong().color(Color32::from_rgb(20, 32, 51)));
                let mut auto_requested=self.clip_sync.enabled();
                let auto_changed=ui.add_enabled(self.clipboard.is_some() && self.running(), egui::Checkbox::new(&mut auto_requested, "自动同步系统剪贴板（只同步纯文本，默认关闭；复制密码前请先关闭）")).changed();
                if auto_changed {
                    let baseline=if auto_requested {self.clipboard.as_mut().and_then(|cb|cb.get_text().ok())}else{None};
                    self.clip_sync.set_enabled(auto_requested,baseline.as_deref());
                    if let Ok(mut c)=self.clip_status.lock(){*c=if self.clip_sync.enabled() {"自动同步已开启：已记录当前剪贴板为基线，之后的新文字才发送".into()}else{"自动同步已关闭，仍可手动发送".into()};}
                    self.persist_preferences();
                }
                ui.label(RichText::new(self.clip_status.lock().map(|s|s.clone()).unwrap_or_default()).size(12.5).color(Color32::from_rgb(8,117,108)));
                if let Some(node)=self.node.as_ref() {
                    let peers=node.peers_snapshot();
                    if peers.is_empty() { ui.label(RichText::new("在线已认证设备：暂无（仍在自动发现）").size(12.0).color(Color32::from_rgb(100,112,130))); }
                    else { ui.label(RichText::new(format!("在线已认证设备（{}）",peers.len())).size(12.5).strong().color(Color32::from_rgb(20,32,51)));
                        for p in peers.iter().take(6) { ui.label(RichText::new(format!("● {} · {} · ID {}",p.name,p.platform,p.device_id.chars().take(8).collect::<String>())).size(12.0).color(Color32::from_rgb(8,117,108))); }
                    }
                }
                if self.clipboard.is_none() { ui.label(RichText::new("当前环境无法打开系统剪贴板，将只保留窗口内文字发送/接收。").size(12.0).color(Color32::from_rgb(153,91,0))); }
                let can_send=self.node.as_ref().map(|n|n.peer_count()>0).unwrap_or(false);
                ui.add_enabled(can_send, egui::TextEdit::multiline(&mut self.send_text).hint_text("先与另一台 Rust 端配对，再输入要加密发送的文字").desired_rows(2).desired_width(f32::INFINITY));
                if ui.add_enabled(can_send, egui::Button::new(RichText::new("加密发送文字").color(Color32::WHITE)).fill(Color32::from_rgb(8,117,108))).clicked() {
                    if let Some(n)=self.node.as_ref() {
                        match n.send_clipboard(&self.send_text) {
                            Ok(_)=>{ self.send_text.clear(); }
                            Err(e)=>{ if let Ok(mut c)=self.clip_status.lock(){*c=format!("发送失败：{e}");} }
                        }
                    }
                }
                let incoming=self.received.lock().map(|s|s.clone()).unwrap_or_default();
                if !incoming.is_empty() {
                    ui.label(RichText::new(format!("收到的文字：{incoming}")).size(13.0).color(Color32::from_rgb(20,32,51)));
                }
                ui.add_space(8.0);
                ui.separator();
                ui.add_space(6.0);
                ui.label(RichText::new("加密文件传输（1 MiB分块 / SHA-256校验）").size(15.0).strong().color(Color32::from_rgb(20,32,51)));
                ui.label(RichText::new(format!("接收目录：{}（重名自动编号；断线保留已完成分块的隐藏临时文件，重发同一文件按已确认偏移续传，最终SHA-256校验）",self.download_dir.trim())).size(11.5).color(Color32::from_rgb(100,112,130)));
                ui.add_enabled(can_send, egui::TextEdit::singleline(&mut self.send_file).hint_text("要发送文件的完整路径，也可直接把文件拖入窗口").desired_width(f32::INFINITY));
                ui.horizontal(|ui| {
                if ui.button("选择文件…").on_hover_text("打开Windows原生文件对话框，可按住Ctrl或Shift多选；选完直接后台加密发送").clicked() {
                    if let Some(paths)=rfd::FileDialog::new().set_title("选择要通过 ErciLink 加密发送的文件").pick_files() {
                        if !paths.is_empty() { self.send_file=paths.iter().map(|p|p.display().to_string()).collect::<Vec<_>>().join("; "); self.queue_files(paths); }
                    }
                }
                if ui.add_enabled(can_send, egui::Button::new(RichText::new("加密发送文件（后台不阻塞）").color(Color32::WHITE)).fill(Color32::from_rgb(8,117,108))).clicked() {
                    let paths=self.send_file.split(';').map(str::trim).filter(|s|!s.is_empty()).map(std::path::PathBuf::from).collect::<Vec<_>>();
                    if paths.is_empty(){if let Ok(mut s)=self.status.lock(){*s="请输入文件路径或拖入文件".into();}}
                    else {self.queue_files(paths);}
                }
                });
                let queued=self.outgoing.lock().map(|s|(s.active.clone(),s.progress,s.queue.len(),s.failed.len(),s.paused)).unwrap_or((None,(0,0),0,0,false));
                if let Some(active)=queued.0 {
                    let (received,total)=queued.1; let fraction=if total>0 {received as f32/total as f32}else{0.0};
                    ui.label(RichText::new(format!("正在发送：{} · {} / {} · 等待队列 {} 个",active.file_name().unwrap_or_default().to_string_lossy(),human_bytes(received),human_bytes(total),queued.2)).size(12.5).color(Color32::from_rgb(8,117,108)));
                    ui.add(egui::ProgressBar::new(fraction.clamp(0.0,1.0)).show_percentage());
                    if ui.button("取消当前发送").clicked() { if let Some(n)=self.node.as_ref(){n.cancel_file_send();} if let Ok(mut s)=self.status.lock(){*s="正在取消当前文件发送…".into();} }
                } else if queued.2>0 && queued.4 {
                    ui.label(RichText::new(format!("发送已暂停：{} 个文件等待继续（保留已确认分块，可续传）",queued.2)).size(12.5).color(Color32::from_rgb(180,95,0)));
                    if ui.button(format!("继续发送等待的文件（{}）",queued.2)).clicked(){self.resume_waiting();}
                } else if queued.2>0 {
                    ui.label(RichText::new(format!("待发送队列：{} 个文件",queued.2)).size(12.5).color(Color32::from_rgb(100,112,130)));
                }
                if queued.3>0 {
                    ui.horizontal(|ui|{
                        ui.label(RichText::new(format!("{} 个文件发送失败",queued.3)).size(12.5).color(Color32::from_rgb(192,38,27)));
                        if ui.button(format!("重试失败文件（{}）",queued.3)).clicked(){self.retry_failed();}
                    });
                }
                let hovering=ui.ctx().input(|i| !i.raw.hovered_files.is_empty());
                if hovering { ui.label(RichText::new("松开鼠标即可加密发送拖入的文件").size(13.0).strong().color(Color32::from_rgb(8,117,108))); }
                ui.add_space(10.0); ui.separator(); ui.add_space(6.0);
                ui.label(RichText::new("本机设置（不保存账号、密码或剪贴板内容）").size(15.0).strong().color(Color32::from_rgb(20,32,51)));
                ui.label(RichText::new(format!("配置文件：{}",crate::prefs::default_path().display())).size(11.5).color(Color32::from_rgb(100,112,130)));
                ui.horizontal(|ui|{
                    ui.label("接收目录");
                    ui.add(egui::TextEdit::singleline(&mut self.download_dir).desired_width(330.0));
                    if ui.button("保存目录").clicked(){ self.persist_preferences(); if !self.running(){ if let Ok(mut c)=self.clip_status.lock(){*c="接收目录已保存，下次开始自动配对时生效".into();} } }
                });
                ui.horizontal(|ui|{
                    ui.label("设备名称");
                    ui.add(egui::TextEdit::singleline(&mut self.device_name).desired_width(330.0));
                    if ui.button("保存名称").clicked(){
                        self.device_name=crate::prefs::effective_device_name(&self.device_name);
                        self.persist_preferences();
                        if !self.running(){if let Ok(mut c)=self.clip_status.lock(){*c="设备名称已保存；下次开始自动配对时向对端公布".into();}}
                    }
                });
                ui.label("设备名称最多64字符；不改设备ID和账号密钥；正在运行时停止后重新开始生效。");
                let mut save_history_switch=self.history_enabled.load(Ordering::SeqCst);
                if ui.checkbox(&mut save_history_switch,"保存加密事件历史（摘要+入站≤2KB正文加密保存；关闭后不再写入新事件）").changed(){
                    self.history_enabled.store(save_history_switch,Ordering::SeqCst); self.persist_preferences();
                }
                ui.horizontal(|ui|{
                    if ui.button("注册资源管理器右键菜单").clicked(){ self.context_note=match crate::context_menu::install(){Ok(m)=>m,Err(e)=>format!("注册失败：{e}")}; }
                    if ui.button("移除右键菜单").clicked(){ self.context_note=match crate::context_menu::uninstall(){Ok(m)=>m,Err(e)=>format!("移除失败：{e}")}; }
                });
                ui.label(RichText::new("仅当前用户生效，不要求管理员权限；只注册普通文件右键“发送到 ErciLink”。").size(11.5).color(Color32::from_rgb(100,112,130)));
                if !self.context_note.is_empty(){ ui.label(RichText::new(&self.context_note).size(12.0).color(Color32::from_rgb(8,117,108))); }
                if !self.pending_send.is_empty(){
                    ui.label(RichText::new(format!("等待配对且有设备在线后发送：{}，共 {} 个文件",self.pending_send.first().map(|p|p.file_name().unwrap_or_default().to_string_lossy().into_owned()).unwrap_or_default(),self.pending_send.len())).size(12.5).color(Color32::from_rgb(0,102,214)));
                }
                if !self.prefs_note.is_empty(){ ui.label(RichText::new(&self.prefs_note).size(12.0).color(Color32::from_rgb(8,117,108))); }
                ui.add_space(8.0);
                let history=self.history.lock().map(|h|h.clone()).unwrap_or_default();
                ui.label(RichText::new(format!("加密历史：{}（整份文件AES-256-GCM；摘要+最多2KB入站文字加密保存，不写日志）",self.history_note)).size(11.5).color(Color32::from_rgb(100,112,130)));
                let mut recall:Option<String>=None;
                egui::CollapsingHeader::new(format!("运行记录（{} 条，本机 AES-256-GCM 加密保存）",history.len())).default_open(false).show(ui,|ui|{
                    if history.is_empty(){ui.label(RichText::new("还没有运行记录").size(12.0).color(Color32::from_rgb(100,112,130)));}
                    egui::ScrollArea::vertical().max_height(180.0).stick_to_bottom(true).show(ui,|ui|{
                        for r in history.iter(){
                            ui.horizontal(|ui|{
                                ui.label(RichText::new(format!("{:03} [{}] {}",r.seq,r.kind,r.summary)).size(12.0).color(Color32::from_rgb(70,82,100)));
                                if r.payload.is_some() && ui.small_button("复制到剪贴板").clicked(){recall=r.payload.clone();}
                            });
                        }
                    });
                });
                if let Some(recalled)=recall {
                    self.clip_sync.remember_recalled(&recalled);
                    match self.clipboard.as_mut(){Some(c)=>match c.set_text(recalled){Ok(_)=>if let Ok(mut s)=self.clip_status.lock(){*s="已从加密历史恢复文字到本机剪贴板（已设基线，避免自动回传给对方）".into();},Err(e)=>if let Ok(mut s)=self.clip_status.lock(){*s=format!("历史文字写回系统剪贴板失败：{e}");}},None=>if let Ok(mut s)=self.clip_status.lock(){*s="系统剪贴板初始化失败，无法恢复历史文字".into();}}
                }
            });
            ui.add_space(14.0);
            egui::Frame::new().fill(Color32::from_rgb(233, 238, 250)).corner_radius(14.0).inner_margin(14.0).show(ui, |ui| {
                ui.label(RichText::new("Rust 迁移进度").size(14.0).strong().color(Color32::from_rgb(0, 102, 214)));
                ui.label(RichText::new("● 当前Rust预览：账号密码自动配对、AES-256-GCM加密文字/系统剪贴板桥、加密文件传输/续传、多文件选择与拖放、单实例、托盘驻留、本机偏好、设备名称、历史开关与入站≤2KB文字加密回放\n○ 尚未对等：旧Kotlin v1协议互通、已发送正文/超长/文件历史回放、实际桌面点击端到端留档、安装器。旧Kotlin桌面端保留可用").size(12.5).color(Color32::from_rgb(65, 82, 108)));
            });
            }); // ScrollArea
        });
    }
}

fn install_cjk_font(ctx: &egui::Context) {
    let candidates = ["C:/Windows/Fonts/msyh.ttc", "C:/Windows/Fonts/simhei.ttf", "C:/Windows/Fonts/msyh.ttf"];
    let Some(bytes) = candidates.iter().find_map(|p| std::fs::read(p).ok()) else { return };
    let mut fonts = FontDefinitions::default();
    fonts.font_data.insert("erci_cjk".into(), FontData::from_owned(bytes).into());
    fonts.families.entry(FontFamily::Proportional).or_default().insert(0, "erci_cjk".into());
    fonts.families.entry(FontFamily::Monospace).or_default().push("erci_cjk".into());
    ctx.set_fonts(fonts);
}

fn human_bytes(n:u64)->String { if n>=1024*1024 {format!("{:.2} MiB",n as f64/1048576.0)} else if n>=1024 {format!("{:.1} KiB",n as f64/1024.0)} else {format!("{n} B")} }
impl Drop for PairingApp { fn drop(&mut self) { self.stop(); } }
