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
const RECEIVE_TOAST_TITLE: &str = "ErciLink 接收提示";
// cutsame 风格：Material 绿色种子 #2F6F4E，近白 surface + 浅绿灰卡片 + 低对比描边。
const BG: Color32 = Color32::WHITE;
const CARD: Color32 = Color32::WHITE;
const INK: Color32 = Color32::from_rgb(25, 32, 28);
const MUTED: Color32 = Color32::from_rgb(93, 108, 98);
const BORDER: Color32 = Color32::from_rgb(216, 229, 220);
const PRIMARY: Color32 = Color32::from_rgb(47, 111, 78);
const PRIMARY_DARK: Color32 = Color32::from_rgb(28, 82, 57);
const TEAL: Color32 = Color32::from_rgb(47, 111, 78);
const TEAL_DARK: Color32 = Color32::from_rgb(25, 86, 60);
const MINT: Color32 = Color32::from_rgb(219, 242, 225);
const SLATE: Color32 = Color32::from_rgb(86, 100, 91);
const DANGER: Color32 = Color32::from_rgb(180, 35, 24);
const WARN: Color32 = Color32::from_rgb(140, 87, 0);

fn action_button(text: &str, fill: Color32, min_width: f32) -> egui::Button<'static> {
    egui::Button::new(RichText::new(text.to_owned()).size(14.0).strong().color(Color32::WHITE)).fill(fill).corner_radius(9.0).min_size(Vec2::new(min_width, 40.0))
}
fn soft_button(text: &str, min_width: f32, min_height: f32) -> egui::Button<'static> {
    egui::Button::new(RichText::new(text.to_owned()).size(13.0).strong().color(PRIMARY_DARK)).fill(Color32::from_rgb(223, 239, 227)).corner_radius(8.0).min_size(Vec2::new(min_width, min_height))
}
fn compact_button(text: impl Into<String>, fill: Color32, color: Color32) -> egui::Button<'static> {
    egui::Button::new(RichText::new(text.into()).size(12.0).strong().color(color)).fill(fill).corner_radius(8.0).min_size(Vec2::new(0.0, 30.0))
}
#[derive(Clone, Copy)]
enum TitlebarGlyph { Minimize, Close }
/// 无边框窗口的自绘控制：不依赖系统标题栏字体，使用几何线条绘制最小化/关闭。
fn titlebar_control(ui: &mut egui::Ui, glyph: TitlebarGlyph) -> egui::Response {
    let (rect, response) = ui.allocate_exact_size(Vec2::new(34.0, 30.0), egui::Sense::click());
    let close = matches!(glyph, TitlebarGlyph::Close);
    let hover = response.hovered();
    let fill = if hover { if close { Color32::from_rgb(255, 229, 225) } else { Color32::from_rgb(225, 239, 228) } } else { Color32::TRANSPARENT };
    ui.painter().rect_filled(rect, 8.0, fill);
    let c = rect.center();
    let stroke = egui::Stroke::new(1.6, if close && hover { DANGER } else { Color32::from_rgb(73, 91, 80) });
    match glyph {
        TitlebarGlyph::Minimize => { ui.painter().line_segment([c + Vec2::new(-5.0, 0.0), c + Vec2::new(5.0, 0.0)], stroke); }
        TitlebarGlyph::Close => {
            ui.painter().line_segment([c + Vec2::new(-4.5, -4.5), c + Vec2::new(4.5, 4.5)], stroke);
            ui.painter().line_segment([c + Vec2::new(-4.5, 4.5), c + Vec2::new(4.5, -4.5)], stroke);
        }
    }
    response
}
fn card<R>(ui: &mut egui::Ui, add_contents: impl FnOnce(&mut egui::Ui) -> R) -> R {
    egui::Frame::new().fill(CARD).stroke(egui::Stroke::new(1.0, BORDER)).corner_radius(14.0).inner_margin(18.0).show(ui, add_contents).inner

}
fn fold_row(ui: &mut egui::Ui, title: &str, open: bool) -> bool {
    let text = format!("{}  ·  {}", title, if open { "点击收起" } else { "点击展开" });
    ui.add_sized([ui.available_width(), 44.0], egui::Button::new(RichText::new(text).size(14.0).strong().color(INK)).fill(Color32::WHITE).stroke(egui::Stroke::new(1.0, BORDER)).corner_radius(10.0)).clicked()
}
fn section_header(ui: &mut egui::Ui, title: &str, subtitle: &str) {
    ui.label(RichText::new(title).size(18.0).strong().color(INK));
    ui.label(RichText::new(subtitle).size(12.5).color(MUTED));
}
static GUI_CTX: std::sync::OnceLock<egui::Context> = std::sync::OnceLock::new();
static TRAY_EXIT_REQUESTED: AtomicBool = AtomicBool::new(false);
static TRAY_CLIP_REQUESTED: AtomicBool = AtomicBool::new(false);
static TRAY_SCREENSHOT_REQUESTED: AtomicBool = AtomicBool::new(false);
const TRAY_SHOW_ID: &str = "erci-rust-tray-show";
const TRAY_CLIP_ID: &str = "erci-rust-tray-clipboard";
const TRAY_SCREENSHOT_ID: &str = "erci-rust-tray-screenshot";
const TRAY_QUIT_ID: &str = "erci-rust-tray-quit";

struct TrayState { _icon: TrayIcon, _show: MenuItem, _clip: MenuItem, _shot: MenuItem, _quit: MenuItem }
#[derive(Clone,Copy,PartialEq,Eq)] enum Page { Files, Clipboard, Screenshot, Settings }
enum OcrUiState { Idle, Running(std::sync::mpsc::Receiver<Result<String,String>>), Done(String), Failed(String) }
#[derive(Clone,Copy,PartialEq,Eq)] enum ShotTool { Select, Rect, Arrow, Pen, Mosaic, Text }
struct ScreenshotEditor {
    tool: ShotTool,
    text_input: String,
    text_target: Option<usize>,
    shapes: Vec<crate::screenshot::ShotShape>,
    redo: Vec<crate::screenshot::ShotShape>,
    current: Option<crate::screenshot::ShotShape>,
    capture: crate::screenshot::ScreenCapture,
    texture: egui::TextureHandle,
    drag_start: Option<[u32;2]>,
    selection: Option<[u32;4]>, // x,y,w,h in captured physical pixels
    ocr: OcrUiState,
    save_note: Option<String>,
    drag_points: Option<(egui::Pos2,egui::Pos2)>,
    last_pointer: egui::Pos2,
}
#[derive(Clone,Default)] struct IncomingNotice { active:bool, completed:bool, name:String, received:u64, total:u64, path:String }

fn make_tray() -> Option<TrayState> {
    let menu=Menu::new();
    let show=MenuItem::with_id(TRAY_SHOW_ID,"打开 ErciLink 主窗口",true,None);
    let clip=MenuItem::with_id(TRAY_CLIP_ID,"打开剪贴板小窗",true,None);
    let shot=MenuItem::with_id(TRAY_SCREENSHOT_ID,"截图 OCR",true,None);
    let quit=MenuItem::with_id(TRAY_QUIT_ID,"退出 ErciLink",true,None);
    if menu.append(&show).is_err() || menu.append(&clip).is_err() || menu.append(&shot).is_err() || menu.append(&quit).is_err() { return None; }
    // 32x32 自绘蓝色圆底白E图标；不依赖外部资源文件。
    let mut rgba=vec![0u8;32*32*4];
    for y in 0..32u32 { for x in 0..32u32 {
        let dx=x as i32-16; let dy=y as i32-16; let i=((y*32+x)*4) as usize;
        if dx*dx+dy*dy<=15*15 {
            let white=(x>=9&&x<=21&&(y>=9&&y<=12||y>=14&&y<=17||y>=19&&y<=22))||(x>=9&&x<=12&&y>=9&&y<=22);
            if white {rgba[i..i+4].copy_from_slice(&[255,255,255,255]);} else {rgba[i..i+4].copy_from_slice(&[47,111,78,255]);}
        }
    }}
    let mut builder=TrayIconBuilder::new().with_menu(Box::new(menu)).with_tooltip("ErciLink Rust · 加密互联后台服务");
    if let Ok(icon)=tray_icon::Icon::from_rgba(rgba,32,32){ builder=builder.with_icon(icon); }
    let icon=builder.build().ok()?;
    let show_id=show.id().clone(); let clip_id=clip.id().clone(); let shot_id=shot.id().clone(); let quit_id=quit.id().clone();
    // 托盘事件可能发生在窗口隐藏/UI暂停时：原生回调直接恢复窗口或投递正常退出消息，不依赖egui轮询。
    TrayIconEvent::set_event_handler(Some(Box::new(move |event| {
        if matches!(event,TrayIconEvent::Click{button:MouseButton::Left,button_state:MouseButtonState::Up,..}|TrayIconEvent::DoubleClick{button:MouseButton::Left,..}) {
            #[cfg(windows)] { let _=crate::instance::show_window_title(WINDOW_TITLE); }
        }
    })));
    MenuEvent::set_event_handler(Some(Box::new(move |event: MenuEvent| {
        if event.id==show_id {
            #[cfg(windows)] { let _=crate::instance::show_window_title(WINDOW_TITLE); }
        } else if event.id==clip_id {
            TRAY_CLIP_REQUESTED.store(true,Ordering::SeqCst);
            #[cfg(windows)] { let _=crate::instance::show_window_title(WINDOW_TITLE); }
        } else if event.id==shot_id {
            TRAY_SCREENSHOT_REQUESTED.store(true,Ordering::SeqCst);
            #[cfg(windows)] { let _=crate::instance::show_window_title(WINDOW_TITLE); }
        } else if event.id==quit_id {
            TRAY_EXIT_REQUESTED.store(true,Ordering::SeqCst);
            #[cfg(windows)] { let _=crate::instance::post_close_title(WINDOW_TITLE); }
        }
    })));
    Some(TrayState{_icon:icon,_show:show,_clip:clip,_shot:shot,_quit:quit})
}

pub fn run(activated: Arc<std::sync::atomic::AtomicBool>) -> eframe::Result<()> {
    // v0.1.64：日志固定落软件目录 information/logs；调用CLI --version等不创建日志目录。
    crate::logging::init();
    crate::logging::info(&format!("launch ErciLink desktop v{VERSION}"));
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_title("ErciLink · Rust")
            .with_decorations(false)
            .with_transparent(false)
            .with_inner_size(Vec2::new(900.0, 780.0))
            .with_min_inner_size(Vec2::new(720.0, 620.0))
            .with_icon(load_window_icon()),
        ..Default::default()
    };
    eframe::run_native("ErciLink · Rust", options, Box::new(move |cc| Ok(Box::new(PairingApp::new(cc, activated)))))
}

/// GUI发送队列唯一后台工作者持有；失败项和取消后暂停项分开，只有显式重试/继续才再次出队。
#[derive(Clone)] struct QueuedFile { path: std::path::PathBuf, selected_peer: Option<String> }
#[derive(Default)]
struct OutgoingState {
    queue: std::collections::VecDeque<QueuedFile>,
    failed: Vec<QueuedFile>,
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
    protected_credentials: Option<String>,
    show_settings: bool,
    show_history: bool,
    page: Page,
    clip_history: crate::clipboard_history::ClipboardHistory,
    clip_search: String,
    last_history_incoming: String,
    clipboard_popup: bool,
    position_popup_frames: u8,
    popup_placement: Option<(i32,i32)>,
    last_toast_key: String,
    toast_place_frames: u8,
    hotkey_spec: String,
    screenshot_hotkey: String,
    hotkey_note: String,
    incoming_notice: Arc<Mutex<IncomingNotice>>,
    pending_target_choice: Vec<std::path::PathBuf>,
    sender_target: Option<String>,
    screenshot: Option<ScreenshotEditor>,
    screenshot_capture_pending: bool,
    screenshot_capture_at: Option<std::time::Instant>,
    screenshot_capture_rx: Option<std::sync::mpsc::Receiver<Result<crate::screenshot::ScreenCapture,String>>>,
}

impl PairingApp {
    fn new(cc: &eframe::CreationContext<'_>, activation: Arc<std::sync::atomic::AtomicBool>) -> Self {
        install_cjk_font(&cc.egui_ctx);
        let _=GUI_CTX.set(cc.egui_ctx.clone());
        let mut visuals = egui::Visuals::light();
        visuals.panel_fill = BG;
        visuals.window_fill = BG;
        visuals.faint_bg_color = Color32::WHITE;
        visuals.selection.bg_fill = Color32::from_rgb(196, 231, 205);
        visuals.selection.stroke = egui::Stroke::new(1.0, PRIMARY);
        visuals.hyperlink_color = PRIMARY;
        visuals.extreme_bg_color = Color32::WHITE;
        for w in [&mut visuals.widgets.inactive, &mut visuals.widgets.hovered, &mut visuals.widgets.active, &mut visuals.widgets.open] {
            w.corner_radius = egui::CornerRadius::same(9);
            w.bg_fill = Color32::WHITE;
            w.weak_bg_fill = Color32::WHITE;
        }
        visuals.widgets.hovered.bg_fill = Color32::from_rgb(227, 240, 229);
        visuals.widgets.hovered.weak_bg_fill = Color32::from_rgb(227, 240, 229);
        visuals.widgets.active.bg_fill = Color32::from_rgb(209, 232, 214);
        visuals.widgets.active.weak_bg_fill = Color32::from_rgb(209, 232, 214);
        visuals.widgets.inactive.fg_stroke = egui::Stroke::new(1.0, INK);
        visuals.widgets.hovered.fg_stroke = egui::Stroke::new(1.0, INK);
        visuals.widgets.active.fg_stroke = egui::Stroke::new(1.0, PRIMARY_DARK);
        visuals.widgets.inactive.bg_stroke = egui::Stroke::new(1.0, Color32::from_rgb(213, 226, 216));
        visuals.widgets.hovered.bg_stroke = egui::Stroke::new(1.0, Color32::from_rgb(145, 181, 157));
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
        let protected_credentials=saved.protected_credentials.clone();
        let mut load_error=None;
        let (saved_account,saved_password)=match protected_credentials.as_deref() {
            Some(token)=>match crate::secret_store::unseal(token) {
                Ok((a,p)) if validate(&a,&p).is_none()=>(a,p),
                _=>{load_error=Some("本机保存的账号密码无法解密，请重新输入；传输与历史未被修改".to_string());(String::new(),String::new())}
            },
            None=>(String::new(),String::new()),
        };
        let hotkey_spec=saved.clipboard_hotkey.clone().unwrap_or_else(||"Ctrl+Alt+V".into());
        let screenshot_hotkey=saved.screenshot_hotkey.clone().unwrap_or_else(||"Ctrl+Alt+S".into());
        let hotkey_note=match crate::global_hotkey::apply_all(&hotkey_spec,&screenshot_hotkey){Ok(())=>format!("全局热键已启用：剪贴板 {hotkey_spec}；截图 {}",if screenshot_hotkey.is_empty(){"已禁用"}else{&screenshot_hotkey}),Err(e)=>e};
        let mut app=Self { account: saved_account, password: saved_password, error: load_error,
            status: Arc::new(Mutex::new("尚未开启。输入与手机相同的账号和密码。".into())), node: None,
            history: Arc::new(Mutex::new(Vec::new())), history_note: "输入并成功配对的账号密码可解密本机历史".into(), history_enabled: Arc::new(AtomicBool::new(history_enabled)),
            send_text: String::new(), send_file: String::new(), clip_status: Arc::new(Mutex::new("自动同步默认关闭；开启后仅非敏感单条纯文本自动加密发送到全部在线设备，并加密保存在软件目录 information\\clipboard。".into())),
            received: Arc::new(Mutex::new(String::new())), clipboard, clip_sync, activation, download_dir, device_name, prefs_note: String::new(), tray, allow_exit:false, pending_send: Vec::new(), context_note: String::new(), outgoing: Arc::new(Mutex::new(OutgoingState::default())), protected_credentials, show_settings: false, show_history: false,
            page: Page::Files, clip_history: crate::clipboard_history::ClipboardHistory::load_default(), clip_search: String::new(), last_history_incoming: String::new(), clipboard_popup: false, position_popup_frames: 0, popup_placement: None, last_toast_key: String::new(), toast_place_frames: 0, hotkey_spec, screenshot_hotkey, hotkey_note: hotkey_note.clone(), incoming_notice: Arc::new(Mutex::new(IncomingNotice::default())), pending_target_choice: Vec::new(), sender_target: None, screenshot: None, screenshot_capture_pending: false, screenshot_capture_at: None, screenshot_capture_rx: None };
        crate::logging::info(&format!("clipboard encrypted store loaded entries={}",app.clip_history.len()));
        // 载入时已过滤应用自身说明文字；立即原子重写，清除旧版本误收集的说明记录，不写明文。
        if let Err(e)=app.clip_history.save_default(){crate::logging::warn(&format!("clipboard history cleanup save failed: {e}"));}
        crate::logging::info(&format!("GUI v{VERSION} initialized; information={}; {} files_info={}", crate::logging::information_dir().display(), hotkey_note, 0));
        // 已安全保存过凭据时，桌面端启动即恢复自动配对，无需每次重新输入。
        if app.error.is_none() && !app.account.is_empty() && !app.password.is_empty() { app.start(); }
        app
    }
    fn running(&self) -> bool { self.node.is_some() }
    fn stop(&mut self) {
        if let Some(n) = self.node.take() { n.cancel_file_send(); n.stop(); }
        if let Ok(mut s) = self.status.lock() { *s = "已停止自动配对".into(); }
    }
    fn start(&mut self) {
        self.error = None;
        if let Some(e) = validate(&self.account, &self.password) { self.error = Some(e.into()); return; }
        // 先持久化受 DPAPI 保护的凭据；保存失败时拒绝启动，不能静默退化成只保留内存。
        match crate::secret_store::seal(&self.account, &self.password) {
            Ok(token)=>{self.protected_credentials=Some(token); self.persist_preferences(); if self.prefs_note.starts_with("本机设置保存失败") { self.error=Some(format!("无法保存受保护凭据：{}",self.prefs_note)); return; }},
            Err(e)=>{self.error=Some(format!("账号密码无法安全保存：{e}")); return;},
        }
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
        let history_path=crate::history::default_history_path();
        let history_loaded=if history_path.exists(){crate::history::load_from(&history_path,&history_key)}else if let Some(old)=crate::history::legacy_history_path().filter(|p|p.exists()){crate::history::load_from(&old,&history_key)}else{Ok(Vec::new())};
        match history_loaded {
            Ok(records)=> { self.history_note=if records.is_empty(){"尚无历史；首次成功配对后开始加密记录事件".into()}else{format!("已解密恢复 {} 条事件记录",records.len())}; if let Ok(mut h)=self.history.lock(){*h=records;} },
            Err(e)=> { self.history_note=e; if let Ok(mut h)=self.history.lock(){h.clear();} },
        }
        let local_id=Arc::new(std::sync::OnceLock::<String>::new());
        let local_event_id=local_id.clone();
        let incoming_event=self.incoming_notice.clone();
        crate::logging::info("starting account pairing");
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
                    Event::FileOffer { from_id, transfer_id: _, name, size } => {
                        if local_event_id.get().map(|id|id!=(&from_id)).unwrap_or(false) {
                            if let Ok(mut n)=incoming_event.lock(){*n=IncomingNotice{active:true,completed:false,name:name.clone(),received:0,total:size,path:String::new()};}
                            // v0.1.68：只唤醒GUI事件循环绘制独立接收小窗；绝不恢复/唤起主窗口。
                            if let Some(gui)=GUI_CTX.get(){gui.request_repaint();}
                        }
                        format!("文件传输请求：{name}（{}），来自 {}", human_bytes(size), if from_id.len()>8{&from_id[..8]}else{&from_id})
                    },
                    Event::FileProgress { from_id, transfer_id: _, name, received, total } => {
                        let incoming=local_event_id.get().map(|id|id!=(&from_id)).unwrap_or(false);
                        if incoming {
                            if let Ok(mut n)=incoming_event.lock(){ if n.name==name || n.name.is_empty(){n.active=true;n.name=name.clone();n.received=received;n.total=total;} }
                        } else if let Ok(mut queue)=event_outgoing.lock() {
                            // 队列进度条按实际分块事件刷新；仅匹配当前发送文件名，不让接收/历史事件污染。
                            if queue.active.as_ref().and_then(|p|p.file_name()).map(|n|n.to_string_lossy()==name).unwrap_or(false) { queue.progress=(received,total); }
                        }
                        format!("正在传输 {name}：{} / {}", human_bytes(received), human_bytes(total))
                    },
                    Event::FileReceived { from_id, transfer_id: _, name, path, bytes } => {
                        if local_event_id.get().map(|id|id!=(&from_id)).unwrap_or(false) {
                            if let Ok(mut n)=incoming_event.lock(){*n=IncomingNotice{active:true,completed:true,name:name.clone(),received:bytes,total:bytes,path:path.clone()};}
                        }
                        format!("已接收 {name}（{}）并通过SHA-256校验，保存到 {path}", human_bytes(bytes))
                    },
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
                crate::logging::info(&text);
                if let Ok(mut s) = event_status.lock() { *s = text; }
            })).map(|n| n.with_download_dir(incoming_dir.clone()));
        match node {
            Ok(n) => { let _=local_id.set(n.device_id().to_string()); match n.start() {
                Ok(()) => { self.node = Some(Arc::new(n)); if let Ok(mut s)=status.lock(){*s="正在同一局域网寻找同一账号的设备…".into();} }
                Err(e) => { n.stop(); self.error=Some(e); }
            } },
            Err(e) => self.error = Some(e),
        }
    }
}

impl PairingApp {
    fn show_window(&self, ctx:&egui::Context) {
        // 无边框窗口也可能先被自绘按钮最小化；托盘/单实例唤起时同时恢复最小化状态。
        ctx.send_viewport_cmd(egui::ViewportCommand::Minimized(false));
        ctx.send_viewport_cmd(egui::ViewportCommand::Visible(true));
        ctx.send_viewport_cmd(egui::ViewportCommand::Focus);
    }

    /// 托盘回调在UI线程外执行；这里只消费它设置的退出请求，确保正常关窗/释放。
    fn poll_tray(&mut self, ctx:&egui::Context) {
        if TRAY_EXIT_REQUESTED.swap(false,Ordering::SeqCst) { self.allow_exit=true; self.stop(); }
        let hotkey=crate::global_hotkey::take_triggered();
        if TRAY_CLIP_REQUESTED.swap(false,Ordering::SeqCst) || hotkey { self.open_clipboard_popup(ctx); }
        if TRAY_SCREENSHOT_REQUESTED.swap(false,Ordering::SeqCst) || crate::global_hotkey::take_screenshot_triggered() {
            // v0.1.73：从任意前台/托盘触发；先复位到主窗口尺寸语义，隐藏自身后抓屏，退出恢复原主窗。
            if self.screenshot.is_none() && !self.screenshot_capture_pending { self.show_window(ctx); self.request_screenshot(ctx); }
        }
    }
    fn open_clipboard_popup(&mut self,ctx:&egui::Context){ if !self.pending_target_choice.is_empty(){return;} self.clipboard_popup=true; self.clip_search.clear(); self.show_window(ctx); ctx.send_viewport_cmd(egui::ViewportCommand::InnerSize(Vec2::new(390.0,386.0))); self.popup_placement=Some((390,386)); self.position_popup_frames=4; }
    /// 点剪贴板小窗的×：只关闭小窗并回到后台托盘，不显示/唤起主窗口；“返回主窗口”按钮才切换到主界面。
    fn hide_clipboard_popup_to_tray(&mut self,ctx:&egui::Context){ self.clipboard_popup=false; self.clip_search.clear(); ctx.send_viewport_cmd(egui::ViewportCommand::InnerSize(Vec2::new(900.0,780.0))); self.popup_placement=Some((900,780)); self.position_popup_frames=4; ctx.send_viewport_cmd(egui::ViewportCommand::Visible(false)); }
    fn close_clipboard_popup(&mut self,ctx:&egui::Context){ self.clipboard_popup=false; self.clip_search.clear(); self.pending_target_choice.clear(); self.sender_target=None; ctx.send_viewport_cmd(egui::ViewportCommand::InnerSize(Vec2::new(900.0,780.0))); self.popup_placement=Some((900,780)); self.position_popup_frames=4; }
    fn open_target_picker(&mut self,ctx:&egui::Context,paths:Vec<std::path::PathBuf>){ self.clipboard_popup=false; self.pending_target_choice.extend(paths); self.sender_target=None; self.page=Page::Files; self.show_window(ctx); ctx.send_viewport_cmd(egui::ViewportCommand::InnerSize(Vec2::new(360.0,460.0))); self.popup_placement=Some((360,460)); self.position_popup_frames=4; }

    fn queue_files(&self, paths:Vec<std::path::PathBuf>) { let items=paths.into_iter().map(|path|QueuedFile{path,selected_peer:None}).collect(); self.queue_items(items); }
    fn queue_files_for_target(&self, paths:Vec<std::path::PathBuf>, target:String) { let items=paths.into_iter().map(|path|QueuedFile{path,selected_peer:Some(target.clone())}).collect(); self.queue_items(items); }
    fn queue_items(&self, items:Vec<QueuedFile>) {
        if items.is_empty() || self.node.is_none() { return; }
        let added = items.len();
        if let Ok(mut state)=self.outgoing.lock() { state.queue.extend(items); } else { return; }
        if let Ok(mut s)=self.status.lock(){*s=format!("已加入 {added} 个待发送文件…");}
        crate::logging::info(&format!("queued {added} outgoing file(s)"));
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
            let (path,target)={ let Ok(mut s)=outgoing.lock() else {break;}; let Some(item)=s.queue.pop_front() else {s.worker=false; s.active=None; s.progress=(0,0); break;}; s.active=Some(item.path.clone()); s.progress=(0,0); (item.path,item.selected_peer) };
            // 右键发送路径必须使用用户选定设备；普通文件页未指定目标时保留并行全部在线语义。
            let result=if let Some(peer)=target.as_deref(){node.send_file_to(&path,peer)}else{node.send_file(&path)};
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
                        s.queue.push_front(QueuedFile{path:path.clone(),selected_peer:target.clone()}); s.progress=(0,0);
                        if let Ok(mut msg)=status.lock(){*msg="发送已取消，尚无设备收到完整文件；已确认分块保留供续传，点击“继续发送等待的文件”后重试".into();}
                    }
                }
                break;
            }
            match result {
                Ok((_,bytes,peers)) => { s.sent+=1; s.progress=(bytes,bytes); let name=path.display().to_string(); if let Ok(mut msg)=status.lock(){*msg=format!("已发送 {name}（{}）到 {peers} 台设备",human_bytes(bytes));} }
                Err(e) => { s.failed.push(QueuedFile{path:path.clone(),selected_peer:target.clone()}); crate::logging::warn(&format!("file send failed: {e}")); if let Ok(mut msg)=status.lock(){*msg=format!("文件发送失败（{}）：{e}；可点击重试失败文件",path.display());} }
            }
        });
    }

    fn persist_preferences(&mut self) {
        let prefs=crate::prefs::RustPrefs{download_dir:Some(self.download_dir.trim().to_string()),clipboard_auto:Some(self.clip_sync.enabled()),history_enabled:Some(self.history_enabled.load(Ordering::SeqCst)),device_name:Some(crate::prefs::effective_device_name(&self.device_name)),protected_credentials:self.protected_credentials.clone(),clipboard_hotkey:Some(self.hotkey_spec.clone()),screenshot_hotkey:Some(self.screenshot_hotkey.clone())};
        self.prefs_note=match prefs.save_default(){Ok(())=>format!("设置已保存到软件目录 information\\config；账号密码由 DPAPI 加密"),Err(e)=>{crate::logging::error(&format!("save prefs failed: {e}"));format!("本机设置保存失败：{e}")}};
        crate::logging::info("preferences saved");
    }

    /// 双向系统剪贴板桥：自动模式才轮询；远端写入后同步基线，防回环。只同步纯文本。
    fn pump_system_clipboard(&mut self) {
        let incoming=self.received.lock().map(|s|s.clone()).unwrap_or_default();
        if !incoming.is_empty() && incoming != self.last_history_incoming { self.last_history_incoming=incoming.clone(); if self.clip_history.record(&incoming,crate::clipboard_history::ClipSource::Remote){self.persist_clipboard_history();} }
        let mut wrote_remote=false;
        if let Some(write)=self.clip_sync.remote_to_write(&incoming) {
            match self.clipboard.as_mut() {
                Some(cb) => match cb.set_text(write.clone()) {
                    Ok(())=>{self.clip_sync.confirm_remote_written(&incoming);wrote_remote=true;if self.clip_history.record(&write,crate::clipboard_history::ClipSource::Remote){self.persist_clipboard_history();}if let Ok(mut s)=self.clip_status.lock(){*s="已自动写入本机系统剪贴板（远端加密文字）".into();}}
                    Err(e)=>if let Ok(mut s)=self.clip_status.lock(){*s=format!("写入系统剪贴板失败：{e}");},
                },
                None=>if let Ok(mut s)=self.clip_status.lock(){*s="系统剪贴板初始化失败，仅显示收到的文字".into();},
            }
        }
        let Some(cb)=self.clipboard.as_mut() else{return};
        if let Ok(text)=cb.get_text() {
            // 剪贴板自动同步到全部在线设备；本机/远端复制记录只加密保存到information/clipboard，不提供手动发送/历史搜索UI。
            if !(wrote_remote && text==incoming) && self.clip_history.record(&text,crate::clipboard_history::ClipSource::Local) { self.persist_clipboard_history(); }
            if self.clip_sync.enabled() {
                if let Some(node)=self.node.as_ref(){ if let Some(outgoing)=self.clip_sync.local_to_send(&text) {
                    match node.send_clipboard(&outgoing) {
                        Ok(_)=>{if let Ok(mut s)=self.clip_status.lock(){*s="检测到本机剪贴板新文字，已加密发送".into();} crate::logging::info("clipboard auto-sent as text");},
                        Err(e)=>{crate::logging::warn(&format!("clipboard auto send failed: {e}"));if let Ok(mut s)=self.clip_status.lock(){*s=format!("自动发送失败：{e}");}},
                    }
                }}
            }
        }
    }
    fn persist_clipboard_history(&self) {
        match self.clip_history.save_default() { Ok(())=>crate::logging::info("clipboard history saved encrypted in information/clipboard"), Err(e)=>crate::logging::warn(&format!("clipboard history save failed: {e}")) }
    }
}

impl PairingApp {
    /// cutsame 风格无边框标题栏：白色 surface、小号绿色品牌标、紧凑状态与轻量窗口按钮。
    fn render_titlebar(&mut self, ctx: &egui::Context, ui: &mut egui::Ui) {
        let running = self.running();
        let status = self.status.lock().map(|s| s.clone()).unwrap_or_default();
        let status_is_error = status.starts_with("认证未通过") || status.starts_with("启动失败") || status.starts_with("文件发送失败");
        let width = ui.available_width();
        let bar_size = Vec2::new(width, 52.0);
        let rect = egui::Rect::from_min_size(ui.cursor().min, bar_size);
        let drag = ui.interact(rect, ui.id().with("borderless_titlebar_drag"), egui::Sense::click_and_drag());
        if drag.drag_started() && !ctx.input(|i| i.viewport().maximized.unwrap_or(false)) {
            ctx.send_viewport_cmd(egui::ViewportCommand::StartDrag);
        }
        let painter = ui.painter();
        painter.rect_filled(rect, 0.0, BG);
        painter.line_segment([rect.left_bottom(), rect.right_bottom()], egui::Stroke::new(1.0, Color32::from_rgb(232, 239, 233)));
        let logo = egui::Rect::from_center_size(egui::pos2(rect.left() + 29.0, rect.center().y), Vec2::new(28.0, 28.0));
        painter.circle_filled(logo.center(), 14.0, PRIMARY);
        painter.text(logo.center(), egui::Align2::CENTER_CENTER, "E", egui::FontId::proportional(16.0), Color32::WHITE);
        painter.text(egui::pos2(rect.left() + 52.0, rect.center().y), egui::Align2::LEFT_CENTER, "ErciLink", egui::FontId::proportional(15.5), INK);
        painter.text(egui::pos2(rect.left() + 124.0, rect.center().y + 0.5), egui::Align2::LEFT_CENTER, format!("v{VERSION}"), egui::FontId::proportional(11.5), MUTED);
        ui.allocate_ui_with_layout(Vec2::new(width, 52.0), egui::Layout::right_to_left(egui::Align::Center), |ui| {
            ui.add_space(6.0);
            let close = titlebar_control(ui, TitlebarGlyph::Close);
            let minimize = titlebar_control(ui, TitlebarGlyph::Minimize);
            if minimize.clicked() { ctx.send_viewport_cmd(egui::ViewportCommand::Minimized(true)); }
            if close.on_hover_text("关闭窗口并驻留系统托盘（后台配对与传输继续，可从托盘恢复）").clicked() {
                if self.clipboard_popup || !self.pending_target_choice.is_empty() {
                    // 小窗关闭：回到主窗口尺寸，右键待选文件取消，不把后台主窗口一起隐藏。
                    let c=ctx.clone(); self.close_clipboard_popup(&c);
                } else if self.tray.is_some() {
                    // 自绘关闭按钮直接隐藏窗口，不再依赖对系统 Close 请求的二次拦截；进程、后台节点、托盘图标和队列继续保留。
                    if let Ok(mut s) = self.status.lock() { *s = "已隐藏到系统托盘 · 后台配对与传输继续运行，点击托盘图标可恢复窗口".into(); }
                    ctx.send_viewport_cmd(egui::ViewportCommand::Visible(false));
                } else {
                    // 系统托盘创建失败时不能制造一个无法恢复的后台进程，按普通关闭退出并走 Drop 清理。
                    self.allow_exit = true;
                    ctx.send_viewport_cmd(egui::ViewportCommand::Close);
                }
            }
            ui.add_space(8.0);
            let (pill_text, pill_fill, pill_ink) = if status_is_error {
                ("●  需要处理", Color32::from_rgb(255, 231, 226), DANGER)
            } else if running { ("●  运行中", MINT, TEAL_DARK) } else { ("●  未连接", Color32::from_rgb(232, 239, 233), MUTED) };
            let (pill_rect, _) = ui.allocate_exact_size(Vec2::new(88.0, 26.0), egui::Sense::hover());
            ui.painter().rect_filled(pill_rect, 13.0, pill_fill);
            ui.painter().text(pill_rect.center(), egui::Align2::CENTER_CENTER, pill_text, egui::FontId::proportional(11.5), pill_ink);
        });
    }

    fn render_ui(&mut self, ui: &mut egui::Ui) {
        ui.style_mut().spacing.button_padding = Vec2::new(14.0, 8.0);
        ui.style_mut().spacing.item_spacing = Vec2::new(8.0, 8.0);
        if self.clipboard_popup { self.render_clipboard_popup(ui); return; }
        // v0.1.64：文件传输、文字剪贴板、系统设置是独立页面，不再把账号/文件/日志全堆在首页。
        ui.horizontal(|ui| {
            for (page,label) in [(Page::Files,"文件传输"),(Page::Clipboard,"文字剪贴板"),(Page::Screenshot,"截图 OCR"),(Page::Settings,"系统设置")] {
                let active=self.page==page;
                let button=egui::Button::new(RichText::new(label).size(14.0).strong().color(if active{PRIMARY_DARK}else{MUTED}))
                    .fill(if active{MINT}else{Color32::WHITE}).stroke(egui::Stroke::new(1.0,if active{Color32::from_rgb(151,196,169)}else{BORDER})).corner_radius(11.0).min_size(Vec2::new(124.0,38.0));
                if ui.add(button).clicked(){self.page=page;}
            }
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center),|ui|{
                if ui.add(soft_button("打开剪贴板小窗",146.0,32.0)).on_hover_text(format!("全局快捷键：{}",self.hotkey_spec)).clicked(){let ctx=ui.ctx().clone();self.open_clipboard_popup(&ctx);}
            });
        });
        ui.add_space(10.0);
        let running = self.running();
        let can_send = self.node.as_ref().map(|n| n.peer_count() > 0).unwrap_or(false);
        let status = self.status.lock().map(|s| s.clone()).unwrap_or_default();
        let status_is_error = status.starts_with("认证未通过") || status.starts_with("启动失败") || status.starts_with("文件发送失败");
        ui.add_space(2.0);

        // ── 本机状态卡：对齐 cutsame 首页顶部的浅绿本机卡（设备名、运行状态、通道说明）──
        let shown_name = crate::prefs::effective_device_name(&self.device_name);
        card(ui, |ui| {
            ui.horizontal(|ui| {
                let (icon_rect, _) = ui.allocate_exact_size(Vec2::new(38.0, 38.0), egui::Sense::hover());
                ui.painter().rect_filled(icon_rect, 11.0, Color32::from_rgb(205, 235, 214));
                let c = icon_rect.center();
                ui.painter().rect_stroke(egui::Rect::from_min_max(c + Vec2::new(-10.0, -8.0), c + Vec2::new(10.0, 5.0)), 2.5, egui::Stroke::new(1.6, PRIMARY_DARK), egui::StrokeKind::Inside);
                ui.painter().line_segment([c + Vec2::new(0.0, 6.0), c + Vec2::new(0.0, 10.0)], egui::Stroke::new(1.6, PRIMARY_DARK));
                ui.painter().line_segment([c + Vec2::new(-7.0, 11.0), c + Vec2::new(7.0, 11.0)], egui::Stroke::new(1.6, PRIMARY_DARK));
                ui.add_space(4.0);
                ui.vertical(|ui| {
                    ui.label(RichText::new(format!("{shown_name}（Windows）")).size(15.5).strong().color(INK));
                    ui.label(RichText::new(if running { "本机加密通道已启动，正在附近寻找同账号设备" } else { "本机已就绪，输入账号密码即可开始自动发现" }).size(12.0).color(MUTED));
                });
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    egui::Frame::new().fill(if running { MINT } else { Color32::from_rgb(230, 238, 232) }).corner_radius(12.0).inner_margin(egui::Margin::symmetric(10, 5)).show(ui, |ui| {
                        ui.label(RichText::new(if running { "运行中" } else { "未启动" }).size(11.5).strong().color(if running { TEAL_DARK } else { MUTED }));
                    });
                });
            });
            ui.add_space(5.0);
            ui.label(RichText::new(format!("端到端加密文字与文件  ·  AES-256-GCM  ·  Rust 原生 v{VERSION}")).size(11.5).color(MUTED));
        });
        ui.add_space(10.0);
        match self.page {
            Page::Files=>self.render_files_page(ui),
            Page::Clipboard=>self.render_clipboard_page(ui),
            Page::Screenshot=>self.render_screenshot_page(ui),
            Page::Settings=>self.render_settings_page(ui),
        }
    }

    fn request_screenshot(&mut self,ctx:&egui::Context){
        self.page=Page::Screenshot; self.screenshot=None; self.screenshot_capture_pending=true; self.screenshot_capture_at=None;
        // 在UI线程同步原生隐藏，避免egui排队可见性命令与后台抓屏竞态。
        #[cfg(windows)] { let hidden=crate::instance::hide_window_title(WINDOW_TITLE); crate::logging::info(&format!("screenshot native hide={hidden}")); }
        let (tx,rx)=std::sync::mpsc::channel(); self.screenshot_capture_rx=Some(rx);
        crate::logging::info("screenshot requested; main hidden before background capture");
        // 隐藏后egui可能暂停帧更新，因此等待/抓屏/再唤醒由独立后台线程完成。
        let _=std::thread::Builder::new().name("erci-screen-capture".into()).spawn(move||{
            // 等DWM完全移除已同步隐藏的主窗口，再抓取干净的桌面。
            std::thread::sleep(Duration::from_millis(900));
            let result=crate::screenshot::capture_primary_screen();
            let _=tx.send(result);
            // 窗口仍在屏幕外但保持winit可见状态，GUI线程收到repaint后自行移回全屏。
            if let Some(gui)=GUI_CTX.get(){gui.request_repaint();}
        });
    }

    fn render_screenshot_page(&mut self,ui:&mut egui::Ui){
        card(ui,|ui|{
            section_header(ui,"截图 OCR","抓取主屏幕并框选任意区域，松手后自动用 Windows 本机中文OCR识别，无需联网或上传。");
            ui.add_space(8.0);
            if ui.add(action_button("开始截图并 OCR",PRIMARY,210.0)).clicked(){let ctx=ui.ctx().clone();self.request_screenshot(&ctx);}
            if !self.context_note.is_empty() && self.context_note.starts_with("截图") {ui.add_space(5.0);ui.label(RichText::new(&self.context_note).size(12.0).color(DANGER));}
            ui.add_space(8.0);
            ui.label(RichText::new("使用步骤：点击开始截图 → 主窗口暂时隐藏抓取整屏 → 鼠标拖动框选识别区域 → 自动OCR显示可编辑文字 → 复制文字、保存截图或复制图片。").size(12.0).color(MUTED));
            ui.label(RichText::new("ESC 取消截图；截图只保存到用户主动选择的位置，临时OCR文件用完即删。").size(11.5).color(MUTED));
            ui.label(RichText::new("识别引擎：Windows.Media.Ocr（优先中文简体 zh-Hans-CN）。受DRM保护的窗口/游戏画面可能抓取为黑色；手写、艺术字、极小字体准确率有限。").size(11.5).color(MUTED));
        });
    }

    fn finish_screenshot(&mut self,ctx:&egui::Context){
        self.screenshot=None; self.screenshot_capture_pending=false; self.screenshot_capture_at=None;
        ctx.send_viewport_cmd(egui::ViewportCommand::InnerSize(Vec2::new(900.0,780.0)));
        self.popup_placement=Some((900,780)); self.position_popup_frames=4; self.show_window(ctx);
        ctx.request_repaint(); crate::logging::info("screenshot editor closed");
    }

    fn begin_ocr(&mut self,crop:crate::screenshot::ScreenCapture,ctx:&egui::Context){
        let (tx,rx)=std::sync::mpsc::channel(); if let Some(ed)=self.screenshot.as_mut(){ed.ocr=OcrUiState::Running(rx);ed.save_note=None;}
        crate::logging::info(&format!("screenshot OCR started region={}x{}",crop.width,crop.height));
        let _=std::thread::Builder::new().name("erci-screenshot-ocr".into()).spawn(move||{
            let stamp=std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d|d.as_millis()).unwrap_or(0);
            let png=std::env::temp_dir().join(format!("erci-crop-{}-{stamp}.png",std::process::id()));
            let result=match crop.save_png(&png){Ok(())=>crate::screenshot::recognize_png(&png),Err(e)=>Err(e)};
            let _=std::fs::remove_file(&png); let _=tx.send(result); if let Some(gui)=GUI_CTX.get(){gui.request_repaint();}
        });
        ctx.request_repaint();
    }

    fn screenshot_region(&self)->Option<crate::screenshot::ScreenCapture>{
        let ed=self.screenshot.as_ref()?; let rendered=ed.capture.with_annotations(&ed.shapes).ok()?; match ed.selection{Some([x,y,w,h])=>rendered.crop(x,y,w,h).ok(),None=>Some(rendered)}
    }

    fn poll_screenshot_ocr(&mut self){
        let update=if let Some(ed)=self.screenshot.as_ref(){match &ed.ocr{OcrUiState::Running(rx)=>match rx.try_recv(){Ok(r)=>Some(r),Err(std::sync::mpsc::TryRecvError::Empty)=>None,Err(_)=>Some(Err("OCR线程意外结束".into()))},_=>None}}else{None};
        if let Some(result)=update{let Some(ed)=self.screenshot.as_mut() else{return};match result{Ok(text)=>{crate::logging::info(&format!("screenshot OCR completed chars={}",text.chars().count()));ed.ocr=OcrUiState::Done(text);},Err(e)=>{crate::logging::warn(&format!("screenshot OCR failed: {e}"));ed.ocr=OcrUiState::Failed(e);}}}
    }

    fn render_screenshot_editor(&mut self,ctx:&egui::Context){
        let mut trigger_ocr=false; let mut action_copy_text=false; let mut action_copy_line:Option<String>=None; let mut action_save=false; let mut action_copy_image=false; let mut action_exit=false; let mut action_again=false; let mut action_undo=false; let mut action_redo=false;
        let mut screen_rect=egui::Rect::NOTHING;
        if let Some(ed)=self.screenshot.as_mut(){
            egui::CentralPanel::default().frame(egui::Frame::new().fill(Color32::BLACK).inner_margin(egui::Margin::same(0))).show(ctx,|ui|{
                screen_rect=ui.max_rect();
                let full=egui::Rect::from_min_max(egui::pos2(0.0,0.0),egui::pos2(1.0,1.0));
                ui.painter().image(ed.texture.id(),screen_rect,full,Color32::WHITE);
                let hit=ui.interact(screen_rect,ui.id().with("screenshot_select_surface"),egui::Sense::click_and_drag());
                let to_px=|p:egui::Pos2|->[u32;2]{let nx=((p.x-screen_rect.left())/screen_rect.width()).clamp(0.0,1.0);let ny=((p.y-screen_rect.top())/screen_rect.height()).clamp(0.0,1.0);[(nx*ed.capture.width as f32).round() as u32,(ny*ed.capture.height as f32).round() as u32]};
                let mut shape_color=[37,148,92,255];
                if ed.tool==ShotTool::Rect {shape_color=[239,68,68,255];} else if ed.tool==ShotTool::Arrow {shape_color=[245,158,11,255];} else if ed.tool==ShotTool::Pen {shape_color=[239,68,68,255];}
                if hit.drag_started(){if let Some(p)=hit.interact_pointer_pos(){
                    if ed.tool==ShotTool::Select {ed.drag_start=Some(to_px(p));ed.drag_points=Some((p,p));ed.selection=None;ed.ocr=OcrUiState::Idle;ed.save_note=None;}
                    else if ed.tool==ShotTool::Text { /* 单击放置文字，不进入拖画 */ }
                    else if let Some([sx0,sy0,sw,sh])=ed.selection {let q=to_px(p);if q[0]>=sx0&&q[0]<=sx0+sw&&q[1]>=sy0&&q[1]<=sy0+sh {let kind=match ed.tool{ShotTool::Rect=>crate::screenshot::ShapeKind::Rect,ShotTool::Arrow=>crate::screenshot::ShapeKind::Arrow,ShotTool::Pen=>crate::screenshot::ShapeKind::Pen,_=>crate::screenshot::ShapeKind::Mosaic};ed.current=Some(crate::screenshot::ShotShape{kind,points:vec![(q[0],q[1])],color:shape_color,thickness:if kind==crate::screenshot::ShapeKind::Mosaic{16}else{4},text:String::new()});}}
                }}
                if hit.clicked() && ed.tool==ShotTool::Text { if let (Some(p),Some([sx0,sy0,sw,sh]))=(hit.interact_pointer_pos(),ed.selection){let q=to_px(p);if q[0]>=sx0&&q[0]<=sx0+sw&&q[1]>=sy0&&q[1]<=sy0+sh{let idx=ed.shapes.len();ed.shapes.push(crate::screenshot::ShotShape{kind:crate::screenshot::ShapeKind::Text,points:vec![(q[0],q[1])],color:[255,255,255,255],thickness:28,text:"文字".into()});ed.redo.clear();ed.text_target=Some(idx);ed.text_input="文字".into();ed.ocr=OcrUiState::Idle;ed.save_note=None;}} }
                if hit.dragged(){if let Some(p)=hit.interact_pointer_pos(){if ed.tool==ShotTool::Select {if let Some((a,_))=ed.drag_points{ed.drag_points=Some((a,p));}}else if let Some(cur)=ed.current.as_mut(){let q=to_px(p);if cur.kind==crate::screenshot::ShapeKind::Pen {if cur.points.last().map(|l|(l.0 as i32-q[0] as i32).abs()+(l.1 as i32-q[1] as i32).abs()>=3).unwrap_or(true){cur.points.push((q[0],q[1]));}}else if cur.points.len()==1{cur.points.push((q[0],q[1]));}else{cur.points[1]=(q[0],q[1]);}}ed.last_pointer=p;}}
                if hit.drag_stopped(){if ed.tool==ShotTool::Select {if let (Some([sx,sy]),Some((_,p)))= (ed.drag_start,ed.drag_points){let e=to_px(p);let x0=sx.min(e[0]).min(ed.capture.width);let y0=sy.min(e[1]).min(ed.capture.height);let x1=sx.max(e[0]).min(ed.capture.width);let y1=sy.max(e[1]).min(ed.capture.height);if x1.saturating_sub(x0)>=6 && y1.saturating_sub(y0)>=6{ed.selection=Some([x0,y0,x1-x0,y1-y0]);ed.tool=ShotTool::Select;ed.shapes.clear();ed.redo.clear();ed.text_target=None;ed.text_input.clear();ed.current=None;ed.ocr=OcrUiState::Idle;ed.save_note=None;}else{ed.save_note=Some("选区太小，请拖动框选一块区域".into());}}ed.drag_points=None;ed.drag_start=None;}else if let Some(cur)=ed.current.take(){if cur.points.len()>=2{ed.shapes.push(cur);ed.redo.clear();ed.ocr=OcrUiState::Idle;}}}
                // 将当前选择（或正在拖动的框）之外的区域压暗；图片坐标映射回当前窗口逻辑坐标。
                let sx=|x:u32|screen_rect.left()+x as f32/ed.capture.width as f32*screen_rect.width(); let sy=|y:u32|screen_rect.top()+y as f32/ed.capture.height as f32*screen_rect.height();
                let sel=if let Some([x,y,w,h])=ed.selection{Some(egui::Rect::from_min_max(egui::pos2(sx(x),sy(y)),egui::pos2(sx(x+w),sy(y+h))))}else if let Some((a,b))=ed.drag_points{Some(egui::Rect::from_two_pos(a,b))}else{None};
                let dim=Color32::from_black_alpha(150);
                if let Some(r)=sel{let r=r.intersect(screen_rect);for a in [egui::Rect::from_min_max(screen_rect.min,egui::pos2(screen_rect.max.x,r.min.y)),egui::Rect::from_min_max(egui::pos2(screen_rect.min.x,r.max.y),screen_rect.max),egui::Rect::from_min_max(egui::pos2(screen_rect.min.x,r.min.y),egui::pos2(r.min.x,r.max.y)),egui::Rect::from_min_max(egui::pos2(r.max.x,r.min.y),egui::pos2(screen_rect.max.x,r.max.y))]{ui.painter().rect_filled(a,0.0,dim);}ui.painter().rect_stroke(r,0.0,egui::Stroke::new(2.0,Color32::from_rgb(63,198,124)),egui::StrokeKind::Outside);}else{ui.painter().rect_filled(screen_rect,0.0,Color32::from_black_alpha(55));}
                let draw_shape=|ui:&egui::Ui,shape:&crate::screenshot::ShotShape|{if shape.points.is_empty(){return}let col=Color32::from_rgba_unmultiplied(shape.color[0],shape.color[1],shape.color[2],255);let a=egui::pos2(sx(shape.points[0].0),sy(shape.points[0].1));if shape.kind==crate::screenshot::ShapeKind::Text{ui.painter().text(a,egui::Align2::LEFT_TOP,&shape.text,egui::FontId::proportional(shape.thickness as f32),col);return;}if shape.points.len()<2{return}let b=egui::pos2(sx(shape.points[1].0),sy(shape.points[1].1));let stroke=egui::Stroke::new((shape.thickness as f32*0.7).max(2.0),col);match shape.kind{crate::screenshot::ShapeKind::Rect=>{ui.painter().rect_stroke(egui::Rect::from_two_pos(a,b),0.0,stroke,egui::StrokeKind::Middle);},crate::screenshot::ShapeKind::Arrow=>{ui.painter().line_segment([a,b],stroke);let d=b-a;let l=d.length().max(1.0);let head=(l*0.22).clamp(12.0,48.0);for sign in [-1.0f32,1.0]{let ang=0.52*sign;let u=egui::vec2(-d.x*ang.cos()-d.y*ang.sin(),d.x*ang.sin()-d.y*ang.cos())/l;ui.painter().line_segment([b,b+u*head],stroke);}},crate::screenshot::ShapeKind::Pen=>{for pair in shape.points.windows(2){ui.painter().line_segment([egui::pos2(sx(pair[0].0),sy(pair[0].1)),egui::pos2(sx(pair[1].0),sy(pair[1].1))],stroke);}},crate::screenshot::ShapeKind::Mosaic=>{let rr=egui::Rect::from_two_pos(a,b);ui.painter().rect_filled(rr,0.0,Color32::from_rgb(86,100,91));for k in 1..6{let x=rr.left()+(rr.width()*k as f32/6.0);ui.painter().line_segment([egui::pos2(x,rr.top()),egui::pos2(x,rr.bottom())],egui::Stroke::new(1.0,Color32::from_rgb(130,145,135)));let y=rr.top()+rr.height()*k as f32/6.0;ui.painter().line_segment([egui::pos2(rr.left(),y),egui::pos2(rr.right(),y)],egui::Stroke::new(1.0,Color32::from_rgb(130,145,135)));}},crate::screenshot::ShapeKind::Text=>{}}};
                for shape in ed.shapes.iter().chain(ed.current.iter()){draw_shape(ui,shape);}
            });
        }
        let Some(ed)=self.screenshot.as_mut() else{return};
        // 顶部工具条；按钮位于覆盖层同级Area，优先接收点击。
        egui::Area::new(egui::Id::new("screenshot_toolbar")).anchor(egui::Align2::CENTER_TOP,Vec2::new(0.0,14.0)).order(egui::Order::Foreground).show(ctx,|ui|{
            egui::Frame::new().fill(Color32::from_rgb(24,34,28)).corner_radius(12.0).inner_margin(10.0).show(ui,|ui|{ui.horizontal(|ui|{
                ui.label(RichText::new(if ed.selection.is_some(){"已固定选区 · 选择工具标注或点OCR"}else{"拖动鼠标框选区域"}).size(13.0).strong().color(Color32::WHITE));
                if ed.selection.is_some(){
                    for (tool,label) in [(ShotTool::Select,"框选"),(ShotTool::Rect,"矩形"),(ShotTool::Arrow,"箭头"),(ShotTool::Pen,"画笔"),(ShotTool::Mosaic,"马赛克"),(ShotTool::Text,"文字")]{let active=ed.tool==tool;if ui.add(compact_button(label,if active{Color32::from_rgb(47,111,78)}else{Color32::from_rgb(41,57,48)},Color32::WHITE)).clicked(){ed.tool=tool;}}
                    if ed.tool==ShotTool::Text { let resp=ui.add(egui::TextEdit::singleline(&mut ed.text_input).hint_text("输入标注文字…").desired_width(170.0)); if resp.changed(){if let Some(idx)=ed.text_target{if let Some(s)=ed.shapes.get_mut(idx){s.text=ed.text_input.clone();ed.ocr=OcrUiState::Idle;}}} if ui.add_enabled(ed.text_target.is_some()&&!ed.text_input.trim().is_empty(),compact_button("应用文字",Color32::from_rgb(47,111,78),Color32::WHITE)).clicked(){if let Some(idx)=ed.text_target{if let Some(s)=ed.shapes.get_mut(idx){s.text=ed.text_input.clone();}}ed.ocr=OcrUiState::Idle;} }
                    if ui.add_enabled(!ed.shapes.is_empty(),compact_button("撤销",Color32::from_rgb(55,75,64),Color32::WHITE)).clicked(){action_undo=true;}
                    if ui.add_enabled(!ed.redo.is_empty(),compact_button("重做",Color32::from_rgb(55,75,64),Color32::WHITE)).clicked(){action_redo=true;}
                    if ui.add(compact_button("识别 OCR",Color32::from_rgb(47,111,78),Color32::WHITE)).clicked(){trigger_ocr=true;}
                }
                if ui.add(compact_button("重新截图",Color32::from_rgb(55,75,64),Color32::WHITE)).clicked(){action_again=true;}
                if ui.add(compact_button("保存截图",Color32::from_rgb(47,111,78),Color32::WHITE)).clicked(){action_save=true;}
                if ui.add(compact_button("复制图片",Color32::from_rgb(55,75,64),Color32::WHITE)).clicked(){action_copy_image=true;}
                if ui.add(compact_button("退出截图",Color32::from_rgb(100,45,40),Color32::WHITE)).clicked(){action_exit=true;}
            });});
        });
        // OCR结果面板，位于左下，保留图像其余区域可见。
        egui::Area::new(egui::Id::new("screenshot_ocr_result")).anchor(egui::Align2::LEFT_BOTTOM,Vec2::new(18.0,-18.0)).order(egui::Order::Foreground).show(ctx,|ui|{
            egui::Frame::new().fill(Color32::from_rgb(247,250,247)).stroke(egui::Stroke::new(1.0,BORDER)).corner_radius(12.0).inner_margin(12.0).show(ui,|ui|{
                ui.set_width(380.0);
                match &mut ed.ocr{
                    OcrUiState::Idle=>{if ed.selection.is_some(){ui.label(RichText::new("可先标注，再点顶部“识别 OCR”。").size(12.0).color(MUTED));}else{ui.label(RichText::new("拖动鼠标选择截图区域").size(12.0).color(MUTED));}},
                    OcrUiState::Running(_)=>{ui.horizontal(|ui|{ui.spinner();ui.label(RichText::new("正在识别选区文字…").size(13.0).strong().color(PRIMARY_DARK));});},
                    OcrUiState::Failed(e)=>{ui.label(RichText::new("OCR识别失败").size(13.0).strong().color(DANGER));ui.label(RichText::new(e.as_str()).size(11.5).color(WARN));},
                    OcrUiState::Done(text)=>{ui.horizontal(|ui|{ui.label(RichText::new("OCR 识别结果（可编辑）").size(13.0).strong().color(PRIMARY_DARK));ui.with_layout(egui::Layout::right_to_left(egui::Align::Center),|ui|{if ui.add(compact_button("复制全部",Color32::from_rgb(223,239,227),PRIMARY_DARK)).clicked(){action_copy_text=true;}});});ui.add_space(4.0);ui.add(egui::TextEdit::multiline(text).desired_rows(7).desired_width(f32::INFINITY).font(egui::TextStyle::Monospace));
                        let lines=text.split('\n').map(str::trim).filter(|l|!l.is_empty()).map(str::to_string).collect::<Vec<_>>();
                        if lines.len()>1 { ui.add_space(4.0);ui.label(RichText::new("按行复制").size(11.5).strong().color(MUTED));ui.horizontal_wrapped(|ui|{for (idx,line) in lines.iter().enumerate(){let label=if line.chars().count()>14{format!("{}. {}…",idx+1,line.chars().take(12).collect::<String>())}else{format!("{}. {}",idx+1,line)};if ui.add(compact_button(label,Color32::from_rgb(231,242,233),PRIMARY_DARK)).on_hover_text(line.as_str()).clicked(){action_copy_line=Some(line.clone());}}});}
                    },
                }
                if let Some(note)=&ed.save_note{ui.add_space(4.0);ui.label(RichText::new(note.as_str()).size(11.5).color(PRIMARY_DARK));}
            });
        });
        if action_undo{if let Some(ed)=self.screenshot.as_mut(){if let Some(s)=ed.shapes.pop(){ed.redo.push(s);ed.text_target=None;ed.text_input.clear();ed.ocr=OcrUiState::Idle;}}}
        if action_redo{if let Some(ed)=self.screenshot.as_mut(){if let Some(s)=ed.redo.pop(){ed.shapes.push(s);ed.text_target=None;ed.text_input.clear();ed.ocr=OcrUiState::Idle;}}}
        if trigger_ocr{if let Some(ed)=self.screenshot.as_ref(){if let Some([x,y,w,h])=ed.selection{if let Ok(crop)=ed.capture.crop(x,y,w,h){self.begin_ocr(crop,ctx);}}}else if let Some(ed)=self.screenshot.as_mut(){ed.save_note=Some("请先框选要识别的区域".into());}}
        if action_copy_text||action_copy_line.is_some(){let to_copy=if let Some(ed)=self.screenshot.as_mut(){if let OcrUiState::Done(text)=&ed.ocr{let chosen=action_copy_line.clone().unwrap_or_else(||text.clone());if !chosen.is_empty(){Some(chosen)}else{ed.save_note=Some("OCR文字为空".into());None}}else{None}}else{None};if let Some(text)=to_copy{self.clip_sync.remember_recalled(&text);let result=match self.clipboard.as_mut(){Some(cb)=>cb.set_text(text).map_err(|e|e.to_string()),None=>Err("系统剪贴板不可用".into())};if let Some(ed)=self.screenshot.as_mut(){match result{Ok(())=>ed.save_note=Some(if action_copy_line.is_some(){"该行OCR文字已复制到系统剪贴板".into()}else{"OCR全部文字已复制到系统剪贴板".into()}),Err(e)=>{crate::logging::warn(&format!("screenshot copy text failed: {e}"));ed.save_note=Some(format!("复制文字失败：{e}"));}}}}}
        if action_save{if let Some(crop)=self.screenshot_region(){if let Some(path)=rfd::FileDialog::new().set_title("保存截图").add_filter("PNG图像",&["png"]).set_file_name("ErciLink-截图.png").save_file(){match crop.save_png(&path){Ok(())=>{crate::logging::info(&format!("screenshot saved bytes={}",crop.width as usize*crop.height as usize*4));if let Some(ed)=self.screenshot.as_mut(){ed.save_note=Some(format!("截图已保存：{}",path.display()));}},Err(e)=>{if let Some(ed)=self.screenshot.as_mut(){ed.save_note=Some(e);}}}}else if let Some(ed)=self.screenshot.as_mut(){ed.save_note=Some("已取消保存".into());}}}
        if action_copy_image{if let Some(crop)=self.screenshot_region(){let result=(||->Result<(),String>{let mut cb=arboard::Clipboard::new().map_err(|e|e.to_string())?;cb.set_image(arboard::ImageData{width:crop.width as usize,height:crop.height as usize,bytes:std::borrow::Cow::Borrowed(&crop.rgba)}).map_err(|e|e.to_string())})();if let Some(ed)=self.screenshot.as_mut(){match result{Ok(())=>ed.save_note=Some("截图已复制到系统剪贴板（图片）".into()),Err(e)=>{crate::logging::warn(&format!("screenshot copy image failed: {e}"));ed.save_note=Some(format!("复制图片失败：{e}"));}}}}}
        if action_exit{self.finish_screenshot(ctx);}
        if action_again{self.request_screenshot(ctx);}
        ctx.request_repaint();
    }

    fn render_settings_page(&mut self,ui:&mut egui::Ui){
        let running=self.running();
        let status=self.status.lock().map(|s|s.clone()).unwrap_or_default();
        let status_is_error=status.starts_with("认证未通过")||status.starts_with("启动失败")||status.starts_with("文件发送失败");
        // ── 系统设置：连接卡片 ──
        card(ui, |ui| {
            section_header(ui, "账号连接", "同一 Wi-Fi，两端填写相同账号和密码即自动发现并双向认证。无需二维码或相机权限。");
            ui.add_space(8.0);
            ui.columns(2, |columns| {
                columns[0].label(RichText::new("账号").size(12.5).strong().color(MUTED));
                columns[0].add_enabled(!running, egui::TextEdit::singleline(&mut self.account).hint_text("例如：home@example").desired_width(f32::INFINITY));
                columns[1].label(RichText::new("密码（至少 8 位，DPAPI 加密保存）").size(12.5).strong().color(MUTED));
                columns[1].add_enabled(!running, egui::TextEdit::singleline(&mut self.password).password(true).hint_text("已由 Windows DPAPI 加密保存").desired_width(f32::INFINITY));
            });
            if let Some(error) = &self.error {
                ui.add_space(6.0);
                egui::Frame::new().fill(Color32::from_rgb(255, 241, 242)).corner_radius(10.0).inner_margin(10.0).show(ui, |ui| {
                    ui.label(RichText::new(format!("⚠  {error}")).size(13.0).color(DANGER));
                });
            }
            ui.add_space(8.0);
            ui.horizontal(|ui| {
                let label = if running { "停止自动配对" } else { "开始自动配对" };
                let button = action_button(label, if running { SLATE } else { PRIMARY }, 200.0);
                if ui.add(button).clicked() { if running { self.stop(); } else { self.start(); } }
                ui.label(RichText::new(if running { "关闭窗口会驻留托盘，可在托盘菜单退出" } else { "只需一次输入，之后自动重连" }).size(12.0).color(MUTED));
            });
            ui.add_space(6.0);
            let status_color = if status_is_error { DANGER } else if running { TEAL } else { MUTED };
            egui::Frame::new().fill(Color32::WHITE).stroke(egui::Stroke::new(1.0, BORDER)).corner_radius(10.0).inner_margin(10.0).show(ui, |ui| {
                ui.horizontal_wrapped(|ui| {
                    ui.label(RichText::new(if status_is_error { "!  当前状态" } else if running { "●  当前状态" } else { "○  当前状态" }).size(12.5).strong().color(status_color));
                    ui.label(RichText::new(&status).size(13.0).color(INK));
                });
            });
            ui.add_space(8.0);
            if let Some(node) = self.node.as_ref() {
                let peers = node.peers_snapshot();
                if peers.is_empty() {
                    ui.label(RichText::new("在线设备  ·  暂未发现，正在同一局域网寻找…").size(12.0).color(MUTED));
                } else {
                    ui.horizontal_wrapped(|ui| {
                        ui.label(RichText::new(format!("在线设备 {}", peers.len())).size(12.0).strong().color(TEAL));
                        for p in peers.iter().take(6) {
                            egui::Frame::new().fill(MINT).corner_radius(12.0).inner_margin(egui::Margin::symmetric(10, 5)).show(ui, |ui| {
                                ui.label(RichText::new(format!("● {}  ·  {}  ·  {}", p.name, p.platform, p.device_id.chars().take(8).collect::<String>())).size(12.0).color(TEAL_DARK));
                            });
                        }
                    });
                }
            }
            ui.add_space(4.0);
            ui.label(RichText::new("隐私：账号密码经当前 Windows 用户 DPAPI 加密后长期保存，仅用于本机 PBKDF2-HMAC-SHA256 派生；不保存明文、不上传、不写日志，双向 HMAC 校验通过才视为已配对。").size(11.5).color(MUTED));
        });

        ui.add_space(12.0);
        self.render_settings_extra(ui);
    }

    fn render_clipboard_popup(&mut self,ui:&mut egui::Ui){
        let ctx=ui.ctx().clone();
        let header_rect=egui::Rect::from_min_size(ui.cursor().min,Vec2::new(ui.available_width(),30.0));
        let drag=ui.interact(header_rect,ui.id().with("clipboard_popup_drag"),egui::Sense::click_and_drag());
        if drag.drag_started(){ctx.send_viewport_cmd(egui::ViewportCommand::StartDrag);}
        let _=drag.on_hover_cursor(egui::CursorIcon::Grab).on_hover_text("拖动此标题栏移动小窗");
        ui.horizontal(|ui|{
            let (r,_)=ui.allocate_exact_size(Vec2::new(28.0,28.0),egui::Sense::hover()); ui.painter().circle_filled(r.center(),13.0,PRIMARY); ui.painter().text(r.center(),egui::Align2::CENTER_CENTER,"E",egui::FontId::proportional(15.0),Color32::WHITE);
            ui.label(RichText::new("剪贴板记录").size(16.0).strong().color(INK));
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center),|ui|{
                if ui.add(compact_button("返回主窗口",Color32::from_rgb(223,239,227),PRIMARY_DARK)).clicked(){let ctx=ui.ctx().clone();self.close_clipboard_popup(&ctx);}
                if titlebar_control(ui,TitlebarGlyph::Close).on_hover_text("关闭剪贴板小窗并驻留托盘（不打开主窗口）").clicked(){let ctx=ui.ctx().clone();self.hide_clipboard_popup_to_tray(&ctx);}
            });
        });
        ui.add_space(6.0);
        // 搜索只过滤本机已解密的剪贴板历史；输入词不写日志、不发送、不落盘。
        egui::Frame::new().fill(Color32::from_rgb(242,247,243)).stroke(egui::Stroke::new(1.0,BORDER)).corner_radius(9.0).inner_margin(egui::Margin::symmetric(9,4)).show(ui,|ui|{
            ui.horizontal(|ui|{ui.label(RichText::new("搜索").size(11.5).strong().color(PRIMARY_DARK));ui.add(egui::TextEdit::singleline(&mut self.clip_search).hint_text("过滤剪贴板记录…").frame(false).desired_width(f32::INFINITY));});
        });
        ui.add_space(5.0);
        let mut copy:Option<String>=None;
        egui::Frame::new().fill(Color32::WHITE).stroke(egui::Stroke::new(1.0,BORDER)).corner_radius(12.0).inner_margin(12.0).show(ui,|ui|{
            ui.set_min_height(ui.available_height().max(0.0));
            let running=self.running();
            let mut auto_requested=self.clip_sync.enabled();
            let auto_changed=ui.add_enabled(self.clipboard.is_some()&&running,egui::Checkbox::new(&mut auto_requested,RichText::new("自动同步").size(13.0).strong().color(INK))).changed();
            if auto_changed{let baseline=if auto_requested{self.clipboard.as_mut().and_then(|cb|cb.get_text().ok())}else{None};self.clip_sync.set_enabled(auto_requested,baseline.as_deref());if let Ok(mut c)=self.clip_status.lock(){*c=if self.clip_sync.enabled(){"自动同步已开启：之后的非敏感纯文本自动加密发送到全部在线设备".into()}else{"自动同步已关闭：剪贴板不会发送到设备".into()};}self.persist_preferences();}
            // 小窗只显示开关和记录；正常状态/保存路径/条数/操作提示一律不显示，只在真实错误时给出原因。
            let error_only=self.clip_status.lock().map(|s|s.contains("失败")||s.contains("不可用")||s.contains("不可用")).unwrap_or(false);
            if error_only{ui.label(RichText::new(self.clip_status.lock().map(|s|s.clone()).unwrap_or_default()).size(11.5).color(WARN));}
            ui.add_space(6.0);
            let records=self.clip_history.search(&self.clip_search);
            if records.is_empty(){ui.label(RichText::new(if self.clip_search.trim().is_empty(){"暂无记录"}else{"没有匹配的记录"}).size(12.0).color(MUTED));}
            let max_h=(ui.available_height()-2.0).max(64.0);
            egui::ScrollArea::vertical().id_salt("clipboard_record_viewer").max_height(max_h).auto_shrink([false,false]).show(ui,|ui|{
                for rec in records{
                    let src=if matches!(rec.source,crate::clipboard_history::ClipSource::Remote){"远端"}else{"本机"};
                    let preview=rec.text.replace('\n'," ↵ ");
                    let text=if preview.chars().count()>74{format!("{}…",preview.chars().take(74).collect::<String>())}else{preview};
                    let resp=egui::Frame::new().fill(Color32::from_rgb(247,250,247)).stroke(egui::Stroke::new(1.0,BORDER)).corner_radius(8.0).inner_margin(egui::Margin::symmetric(9,6)).show(ui,|ui|{
                        ui.horizontal(|ui|{ui.add(egui::Label::new(RichText::new(text).size(12.0).color(INK)).truncate());ui.with_layout(egui::Layout::right_to_left(egui::Align::Center),|ui|{ui.label(RichText::new(src).size(10.0).color(if src=="远端"{PRIMARY}else{MUTED}));});}).response.interact(egui::Sense::click())
                    }).inner;
                    if resp.on_hover_text("点击复制到系统剪贴板").clicked(){copy=Some(rec.text.clone());}
                    ui.add_space(4.0);
                }
            });
        });
        if let Some(text)=copy{
            self.clip_sync.remember_recalled(&text);
            match self.clipboard.as_mut(){
                Some(cb)=>match cb.set_text(text.clone()){Ok(())=>{if let Ok(mut s)=self.clip_status.lock(){*s="已从剪贴板记录复制到系统剪贴板".into();} crate::logging::info("clipboard record copied back to system clipboard");},Err(e)=>if let Ok(mut s)=self.clip_status.lock(){*s=format!("复制到系统剪贴板失败：{e}");}},
                None=>if let Ok(mut s)=self.clip_status.lock(){*s="系统剪贴板不可用".into();},
            }
        }
    }

    /// 剪贴板只保留自动同步与状态；手动输入、发送按钮、历史列表、搜索全部移除。文字始终自动加密发送到全部在线设备。
    fn render_clipboard_automatic(&mut self,ui:&mut egui::Ui){
        let running=self.running();
        let mut auto_requested=self.clip_sync.enabled();
        let auto_changed=ui.add_enabled(self.clipboard.is_some()&&running,egui::Checkbox::new(&mut auto_requested,RichText::new("自动同步剪贴板到全部在线设备").size(13.0).strong().color(INK))).changed();
        if auto_changed{
            let baseline=if auto_requested{self.clipboard.as_mut().and_then(|cb|cb.get_text().ok())}else{None};
            self.clip_sync.set_enabled(auto_requested,baseline.as_deref());
            if let Ok(mut c)=self.clip_status.lock(){*c=if self.clip_sync.enabled(){"自动同步已开启：当前剪贴板仅作为基线，之后复制的非敏感纯文本自动加密发送到全部在线设备".into()}else{"自动同步已关闭：剪贴板不会发送到设备".into()};}
            self.persist_preferences();
        }
        ui.add_space(4.0);
        ui.label(RichText::new(self.clip_status.lock().map(|s|s.clone()).unwrap_or_default()).size(12.5).color(MUTED));
        ui.add_space(3.0);
        ui.label(RichText::new(if self.clipboard.is_none(){"系统剪贴板不可用，无法自动同步。"}else if !running{"配对服务未启动；请到系统设置开启账号连接。"}else if self.clip_status.lock().map(|s|s.contains("自动发送失败")||s.contains("发送失败")).unwrap_or(false){"同步失败，请检查设备在线状态与网络。"}else{"仅同步非敏感单条纯文本；文字使用AES-256-GCM端到端加密并发送到全部在线设备。"}).size(12.0).color(if self.clipboard.is_none(){WARN}else{MUTED}));
        ui.add_space(6.0);
        ui.label(RichText::new(format!("加密记录 {} 条 · 保存位置 {}",self.clip_history.len(),crate::clipboard_history::ClipboardHistory::default_store_path().display())).size(11.0).color(MUTED));
        ui.label(RichText::new(format!("运行日志：{}",crate::logging::logs_dir().display())).size(11.0).color(MUTED));
        let incoming=self.received.lock().map(|s|s.clone()).unwrap_or_default();
        if !incoming.is_empty(){ui.add_space(6.0);egui::Frame::new().fill(MINT).corner_radius(10.0).inner_margin(10.0).show(ui,|ui|{ui.label(RichText::new("最近收到").size(11.5).strong().color(PRIMARY_DARK));ui.label(RichText::new(&incoming).size(13.0).color(INK));});}
    }

    fn render_clipboard_page(&mut self,ui:&mut egui::Ui){
        card(ui,|ui|{section_header(ui,"文字剪贴板 · 自动同步","剪贴板文字在后台自动加密发送给全部在线设备；无需手动输入或逐条发送。");ui.add_space(6.0);self.render_clipboard_automatic(ui);});
    }

    /// 鼠标右键发送专用小窗：显示文件卡片与在线设备，单一设备也必须点选后才能发送。
    fn render_target_picker_popup(&mut self,ui:&mut egui::Ui){
        egui::Frame::new().inner_margin(egui::Margin::symmetric(16,10)).show(ui,|ui|{
            ui.horizontal(|ui|{
                let (r,_)=ui.allocate_exact_size(Vec2::new(42.0,42.0),egui::Sense::hover());
                ui.painter().rect_filled(r,10.0,Color32::from_rgb(255,222,218));
                ui.painter().text(r.center(),egui::Align2::CENTER_CENTER,"文件",egui::FontId::proportional(12.0),DANGER);
                ui.add_space(4.0); ui.vertical(|ui|{
                    let first=self.pending_target_choice.first().and_then(|p|p.file_name()).map(|n|n.to_string_lossy().into_owned()).unwrap_or_default();
                    ui.label(RichText::new(first).size(15.0).strong().color(INK));
                    ui.label(RichText::new(format!("{} 个文件 · 请选择接收设备",self.pending_target_choice.len())).size(11.5).color(MUTED));
                });
            });
            ui.add_space(10.0);
            let peers=self.node.as_ref().map(|n|n.peers_snapshot()).unwrap_or_default();
            if peers.is_empty(){ui.label(RichText::new("当前没有在线设备。保持小窗打开，待手机上线后再选择。").size(12.5).color(WARN));}
            for p in &peers{
                let selected=self.sender_target.as_deref()==Some(p.device_id.as_str());
                let platform=if p.platform.eq_ignore_ascii_case("android"){"手机"}else{p.platform.as_str()};
                let resp=ui.add(egui::Button::new(RichText::new(format!("{}  {}",if selected{"已选"}else{"未选"},p.name)).size(14.0).strong().color(if selected{PRIMARY_DARK}else{INK})).fill(if selected{MINT}else{Color32::WHITE}).stroke(egui::Stroke::new(1.2,if selected{PRIMARY}else{BORDER})).corner_radius(22.0).min_size(Vec2::new(ui.available_width(),46.0))).on_hover_text(format!("{platform} · {}",p.device_id.chars().take(8).collect::<String>()));
                if resp.clicked(){self.sender_target=Some(p.device_id.clone());}
                ui.add_space(5.0);
            }
            ui.add_space(8.0);
            let chosen=self.sender_target.as_ref().filter(|id|peers.iter().any(|p|&p.device_id==*id)).cloned();
            if ui.add_enabled(chosen.is_some(),action_button("发送到所选设备",if chosen.is_some(){PRIMARY}else{SLATE},ui.available_width())).clicked(){
                if let Some(id)=chosen{let paths=std::mem::take(&mut self.pending_target_choice);self.sender_target=None;self.queue_files_for_target(paths,id);let ctx=ui.ctx().clone();self.close_clipboard_popup(&ctx);}
            }
            ui.add_space(5.0);
            if ui.add(soft_button("取消本次发送",ui.available_width(),36.0)).clicked(){let ctx=ui.ctx().clone();self.close_clipboard_popup(&ctx);}
            ui.label(RichText::new("右键发送必须明确选择一台设备；即使只有一台也不会自动发送。").size(11.0).color(MUTED));
        });
    }

    fn render_files_page(&mut self,ui:&mut egui::Ui){
        let can_send=self.node.as_ref().map(|n|n.peer_count()>0).unwrap_or(false);
        // 右键发送总是先选目标设备，即使在线只有一台也不能自动发出。
        if !self.pending_target_choice.is_empty(){
            card(ui,|ui|{
                section_header(ui,&format!("右键发送 · 选择目标设备（{} 个文件）",self.pending_target_choice.len()),"文件已从资源管理器投递，尚未发送；请明确选择一台在线设备。");
                ui.add_space(6.0);
                let peers=self.node.as_ref().map(|n|n.peers_snapshot()).unwrap_or_default();
                if peers.is_empty(){ui.label(RichText::new("当前没有已配对在线设备。保持程序运行，待手机上线后仍可在此选择。").size(12.5).color(WARN));}
                for p in &peers{
                    let selected=self.sender_target.as_deref()==Some(p.device_id.as_str());
                    let label=format!("{}  {}  ·  {}",if selected{"●"}else{"○"},p.name,p.device_id.chars().take(8).collect::<String>());
                    let resp=ui.add(egui::Button::new(RichText::new(label).size(13.0).color(if selected{PRIMARY_DARK}else{INK})).fill(if selected{MINT}else{Color32::WHITE}).stroke(egui::Stroke::new(1.0,if selected{PRIMARY}else{BORDER})).corner_radius(9.0).min_size(Vec2::new(ui.available_width(),38.0)));
                    if resp.clicked(){self.sender_target=Some(p.device_id.clone());}
                }
                ui.add_space(6.0);
                ui.horizontal(|ui|{
                    let chosen=self.sender_target.as_ref().filter(|id|peers.iter().any(|p|&p.device_id==*id));
                    if ui.add_enabled(chosen.is_some(),action_button("发送到所选设备",PRIMARY,170.0)).clicked(){
                        if let Some(id)=chosen.cloned(){let paths=std::mem::take(&mut self.pending_target_choice);self.sender_target=None;self.queue_files_for_target(paths,id);}
                    }
                    if ui.add(soft_button("取消本次右键发送",132.0,40.0)).clicked(){self.pending_target_choice.clear();self.sender_target=None;}
                });
                ui.label(RichText::new(format!("待选择：{}",self.pending_target_choice.iter().map(|p|p.file_name().unwrap_or_default().to_string_lossy()).collect::<Vec<_>>().join("、"))).size(11.5).color(MUTED));
            });
            ui.add_space(12.0);
        }

        // ── 文件传输卡片 ──
        card(ui, |ui| {
            section_header(ui, "文件传输", "默认并行发送到全部在线设备；每台独立 1 MiB 加密分块、SHA-256 校验，断线后从已确认偏移续传。");
            ui.label(RichText::new(format!("保存到  {}", self.download_dir.trim())).size(11.5).color(MUTED));
            ui.add_space(4.0);
            ui.add_enabled(can_send, egui::TextEdit::singleline(&mut self.send_file).hint_text("输入文件完整路径，或使用下方按钮 / 直接拖入窗口").desired_width(f32::INFINITY));
            ui.horizontal(|ui| {
                if ui.add(soft_button("选择文件…", 112.0, 40.0)).on_hover_text("打开 Windows 文件选择器，可按住 Ctrl 或 Shift 多选").clicked() {
                    if let Some(paths) = rfd::FileDialog::new().set_title("选择要通过 ErciLink 加密发送的文件").pick_files() {
                        if !paths.is_empty() { self.send_file = paths.iter().map(|p| p.display().to_string()).collect::<Vec<_>>().join("; "); self.queue_files(paths); }
                    }
                }
                let button = action_button("加密发送文件", PRIMARY, 170.0);
                if ui.add_enabled(can_send, button).clicked() {
                    let paths = self.send_file.split(';').map(str::trim).filter(|s| !s.is_empty()).map(std::path::PathBuf::from).collect::<Vec<_>>();
                    if paths.is_empty() { if let Ok(mut s) = self.status.lock() { *s = "请输入文件路径或拖入文件".into(); } } else { self.queue_files(paths); }
                }
                ui.label(RichText::new("后台传输，不阻塞窗口").size(12.0).color(MUTED));
            });
            let queued = self.outgoing.lock().map(|s| (s.active.clone(), s.progress, s.queue.len(), s.failed.len(), s.paused, s.sent)).unwrap_or((None, (0, 0), 0, 0, false, 0));
            if let Some(active) = queued.0 {
                ui.add_space(4.0);
                egui::Frame::new().fill(MINT).corner_radius(12.0).inner_margin(12.0).show(ui, |ui| {
                    ui.horizontal(|ui| {
                        ui.label(RichText::new(format!("正在发送  {}", active.file_name().unwrap_or_default().to_string_lossy())).size(13.0).strong().color(TEAL_DARK));
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            if ui.add(compact_button("取消当前发送", Color32::from_rgb(253, 242, 242), DANGER)).clicked() {
                                if let Some(n) = self.node.as_ref() { n.cancel_file_send(); }
                                if let Ok(mut s) = self.status.lock() { *s = "正在取消当前文件发送…".into(); }
                            }
                        });
                    });
                    let (received, total) = queued.1; let fraction = if total > 0 { received as f32 / total as f32 } else { 0.0 };
                    ui.add(egui::ProgressBar::new(fraction.clamp(0.0, 1.0)).show_percentage().fill(TEAL));
                    ui.label(RichText::new(format!("{} / {}   ·   等待队列 {} 个   ·   本次已完成 {} 个", human_bytes(received), human_bytes(total), queued.2, queued.5)).size(11.5).color(TEAL_DARK));
                });
            } else if queued.2 > 0 && queued.4 {
                ui.add_space(4.0);
                egui::Frame::new().fill(Color32::from_rgb(255, 247, 232)).corner_radius(12.0).inner_margin(12.0).show(ui, |ui| {
                    ui.label(RichText::new(format!("发送已暂停 · {} 个文件等待继续", queued.2)).size(13.0).strong().color(WARN));
                    ui.label(RichText::new("已确认分块保留，可用于续传；不会自动重新发送。").size(11.5).color(MUTED));
                    if ui.add(compact_button(format!("继续发送等待的文件（{}）", queued.2), Color32::from_rgb(255, 243, 219), WARN)).clicked() { self.resume_waiting(); }
                });
            } else if queued.2 > 0 {
                ui.add_space(4.0);
                ui.label(RichText::new(format!("待发送队列：{} 个文件", queued.2)).size(12.0).color(MUTED));
            }
            if queued.3 > 0 {
                ui.add_space(4.0);
                egui::Frame::new().fill(Color32::from_rgb(255, 241, 242)).corner_radius(12.0).inner_margin(12.0).show(ui, |ui| {
                    ui.horizontal(|ui| {
                        ui.label(RichText::new(format!("{} 个文件发送失败", queued.3)).size(13.0).strong().color(DANGER));
                        if ui.add(compact_button(format!("重试失败文件（{}）", queued.3), Color32::from_rgb(255, 228, 230), DANGER)).clicked() { self.retry_failed(); }
                    });
                });
            }
            let hovering = ui.ctx().input(|i| !i.raw.hovered_files.is_empty());
            if hovering {
                ui.add_space(4.0);
                egui::Frame::new().fill(Color32::WHITE).stroke(egui::Stroke::new(1.0, BORDER)).corner_radius(10.0).inner_margin(10.0).show(ui, |ui| {
                    ui.label(RichText::new("松开鼠标即可加入加密发送队列").size(13.0).strong().color(PRIMARY_DARK));
                });
            }
            if !self.pending_send.is_empty() {
                ui.add_space(4.0);
                ui.label(RichText::new(format!("等待配对且有设备在线后发送：{}，共 {} 个文件", self.pending_send.first().map(|p| p.file_name().unwrap_or_default().to_string_lossy().into_owned()).unwrap_or_default(), self.pending_send.len())).size(12.0).color(PRIMARY_DARK));
            }
        });

        ui.add_space(14.0);
    }

    fn render_settings_extra(&mut self,ui:&mut egui::Ui){
        // ── 高级设置默认折叠，保留全部原有控件与回调 ──
        card(ui, |ui| {
            if fold_row(ui, "设备与系统设置", self.show_settings) { self.show_settings = !self.show_settings; }
            if self.show_settings { ui.add_space(6.0); ui.vertical(|ui| {
                ui.label(RichText::new("仅在需要时展开；账号密码只以 Windows DPAPI 加密密文保存，不写入明文或剪贴板正文。").size(12.0).color(MUTED));
                ui.add_space(6.0);
                ui.label(RichText::new("设备名称").size(12.0).strong().color(MUTED));
                ui.horizontal(|ui| {
                    let width = (ui.available_width() - 110.0).max(160.0);
                    ui.add(egui::TextEdit::singleline(&mut self.device_name).desired_width(width));
                    if ui.add(soft_button("保存名称", 90.0, 34.0)).clicked() {
                        self.device_name = crate::prefs::effective_device_name(&self.device_name); self.persist_preferences();
                    }
                });
                ui.label(RichText::new("最多 64 字符；不改设备 ID 或账号密钥；停止并重新开始配对后生效。").size(11.5).color(MUTED));
                ui.add_space(6.0);
                ui.label(RichText::new("接收文件的保存目录（可自定义）").size(12.0).strong().color(MUTED));
                ui.horizontal(|ui| {
                    let width = (ui.available_width() - 218.0).max(160.0);
                    ui.add(egui::TextEdit::singleline(&mut self.download_dir).desired_width(width));
                    if ui.add(soft_button("浏览…", 66.0, 34.0)).clicked() {
                        if let Some(dir)=rfd::FileDialog::new().set_title("选择接收文件的保存目录").pick_folder(){
                            self.download_dir=dir.display().to_string();self.persist_preferences();crate::logging::info(&format!("receive directory changed to {}",self.download_dir));
                            if let Some(n)=self.node.as_ref(){let _=n; /* 新目录在该次配对启动时传入，提示重启配对生效 */}
                        }
                    }
                    if ui.add(soft_button("保存目录", 78.0, 34.0)).clicked() { self.persist_preferences(); }
                });
                ui.label(RichText::new("新目录在重新开始配对后用于接收文件；已接收文件不移动。").size(11.5).color(MUTED));
                ui.add_space(6.0);
                ui.label(RichText::new("剪贴板小窗全局快捷键").size(12.0).strong().color(MUTED));
                let old_hotkey=self.hotkey_spec.clone();
                egui::ComboBox::from_id_salt("clipboard_hotkey_combo").selected_text(self.hotkey_spec.as_str()).show_ui(ui,|ui|{
                    for option in crate::global_hotkey::PRESETS { ui.selectable_value(&mut self.hotkey_spec,option.to_string(),*option); }
                });
                if self.hotkey_spec!=old_hotkey {
                    self.hotkey_note=match crate::global_hotkey::apply_all(&self.hotkey_spec,&self.screenshot_hotkey){Ok(())=>{self.persist_preferences();format!("全局快捷键已更新：剪贴板 {}；截图 {}",if self.hotkey_spec.is_empty(){"已禁用"}else{&self.hotkey_spec},if self.screenshot_hotkey.is_empty(){"已禁用"}else{&self.screenshot_hotkey})},Err(e)=>e};
                    crate::logging::info(&self.hotkey_note);
                }
                ui.add_space(5.0);
                ui.label(RichText::new("截图 OCR 全局快捷键（可禁用）").size(12.0).strong().color(MUTED));
                let old_shot=self.screenshot_hotkey.clone();
                egui::ComboBox::from_id_salt("screenshot_hotkey_combo").selected_text(if self.screenshot_hotkey.is_empty(){"已禁用"}else{&self.screenshot_hotkey}).show_ui(ui,|ui|{
                    for option in crate::global_hotkey::SCREENSHOT_PRESETS { ui.selectable_value(&mut self.screenshot_hotkey,option.to_string(),if option.is_empty(){"已禁用"}else{*option}); }
                });
                if self.screenshot_hotkey!=old_shot { self.hotkey_note=match crate::global_hotkey::apply_all(&self.hotkey_spec,&self.screenshot_hotkey){Ok(())=>{self.persist_preferences();format!("全局快捷键已更新：剪贴板 {}；截图 {}",if self.hotkey_spec.is_empty(){"已禁用"}else{&self.hotkey_spec},if self.screenshot_hotkey.is_empty(){"已禁用"}else{&self.screenshot_hotkey})},Err(e)=>e};crate::logging::info(&self.hotkey_note); }
                ui.horizontal(|ui|{ui.label(RichText::new(&self.hotkey_note).size(11.5).color(TEAL_DARK));if ui.add(compact_button("测试打开剪贴板",Color32::from_rgb(223,239,227),PRIMARY_DARK)).clicked(){let ctx=ui.ctx().clone();self.open_clipboard_popup(&ctx);}if ui.add(compact_button("测试截图OCR",Color32::from_rgb(223,239,227),PRIMARY_DARK)).clicked(){let ctx=ui.ctx().clone();self.request_screenshot(&ctx);}});
                ui.label(RichText::new(format!("configuration / logs / history：{}",crate::logging::information_dir().display())).size(11.0).color(MUTED));
                if let Some(err)=crate::logging::error_note(){ui.label(RichText::new(format!("日志初始化提示：{err}")).size(11.5).color(WARN));}
                ui.label(RichText::new(format!("配置文件：{}", crate::prefs::default_path().display())).size(11.0).color(MUTED));
                let mut save_history_switch = self.history_enabled.load(Ordering::SeqCst);
                if ui.checkbox(&mut save_history_switch, RichText::new("保存加密事件历史（摘要与入站 ≤2KB 正文；关闭后不再写入）").size(12.5).color(INK)).changed() {
                    self.history_enabled.store(save_history_switch, Ordering::SeqCst); self.persist_preferences();
                }
                ui.add_space(6.0);
                ui.label(RichText::new("资源管理器右键").size(12.0).strong().color(MUTED));
                ui.horizontal(|ui| {
                    if ui.add(soft_button("注册右键菜单", 132.0, 34.0)).on_hover_text("仅当前用户生效，不需要管理员权限").clicked() { self.context_note = match crate::context_menu::install() { Ok(m) => m, Err(e) => format!("注册失败：{e}") }; }
                    if ui.add(soft_button("移除右键菜单", 132.0, 34.0)).clicked() { self.context_note = match crate::context_menu::uninstall() { Ok(m) => m, Err(e) => format!("移除失败：{e}") }; }
                });
                if !self.context_note.is_empty() { ui.label(RichText::new(&self.context_note).size(12.0).color(TEAL_DARK)); }
                if !self.prefs_note.is_empty() { ui.label(RichText::new(&self.prefs_note).size(12.0).color(TEAL_DARK)); }
            }); }
        });

        ui.add_space(12.0);
        card(ui, |ui| {
            let history = self.history.lock().map(|h| h.clone()).unwrap_or_default();
            if fold_row(ui, &format!("加密历史与运行记录  ·  {} 条", history.len()), self.show_history) { self.show_history = !self.show_history; }
            if self.show_history { ui.add_space(6.0); ui.vertical(|ui| {
                ui.label(RichText::new(format!("{}（整份文件 AES-256-GCM 加密，不写日志）", self.history_note)).size(11.5).color(MUTED));
                if history.is_empty() {
                    ui.label(RichText::new("还没有运行记录。成功配对后开始加密记录事件。").size(12.0).color(MUTED));
                } else {
                    let mut recall: Option<String> = None;
                    egui::ScrollArea::vertical().max_height(210.0).stick_to_bottom(true).show(ui, |ui| {
                        for r in history.iter() {
                            ui.horizontal(|ui| {
                                ui.label(RichText::new(format!("{:03}  [{}]  {}", r.seq, r.kind, r.summary)).size(12.0).color(MUTED));
                                if r.payload.is_some() && ui.add(compact_button("复制到剪贴板", Color32::from_rgb(223, 239, 227), PRIMARY_DARK)).clicked() { recall = r.payload.clone(); }
                            });
                        }
                    });
                    if let Some(recalled) = recall {
                        self.clip_sync.remember_recalled(&recalled);
                        match self.clipboard.as_mut() {
                            Some(c) => match c.set_text(recalled) { Ok(_) => if let Ok(mut s) = self.clip_status.lock() { *s = "已从加密历史恢复文字到本机剪贴板（已设基线，避免自动回传）".into(); }, Err(e) => if let Ok(mut s) = self.clip_status.lock() { *s = format!("历史文字写回系统剪贴板失败：{e}"); } },
                            None => if let Ok(mut s) = self.clip_status.lock() { *s = "系统剪贴板初始化失败，无法恢复历史文字".into(); },
                        }
                    }
                }
            }); }
        });

        ui.add_space(16.0);
        ui.vertical_centered(|ui| {
            ui.label(RichText::new(format!("ErciLink Rust v{VERSION}  ·  本地优先  ·  AES-256-GCM 端到端加密")).size(11.5).color(MUTED));
            ui.label(RichText::new("尚未对等：旧 Kotlin v1 互通 · 单设备多流加速 · MSI 自动升级").size(11.0).color(Color32::from_rgb(119, 134, 124)));
        });
        ui.add_space(8.0);
    }
}

impl eframe::App for PairingApp {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        self.poll_tray(ctx);
        // 小窗先请求调整尺寸，等winit处理几帧后用Win32定位到主屏工作区右下角，避开任务栏。
        if self.position_popup_frames>0 {
            self.position_popup_frames-=1;
            if self.position_popup_frames==0 { if let Some((w,h))=self.popup_placement { #[cfg(windows)] { let _=crate::instance::place_bottom_right_title(WINDOW_TITLE,w,h); } } }
        }
        // v0.1.71 截图：隐藏主窗口后延迟抓主屏，再把冻结画面铺满屏幕供框选。
        if self.screenshot_capture_pending {
            let received=self.screenshot_capture_rx.as_ref().map(|rx|match rx.try_recv(){Ok(r)=>Some(r),Err(std::sync::mpsc::TryRecvError::Empty)=>None,Err(_)=>Some(Err("抓屏线程意外结束".into()))}).flatten();
            if let Some(capture_result)=received {
                self.screenshot_capture_pending=false; self.screenshot_capture_rx=None;
                match capture_result {
                    Ok(capture)=>{
                        let texture=ctx.load_texture("erci-screenshot-capture",egui::ColorImage::from_rgba_unmultiplied([capture.width as usize,capture.height as usize],&capture.rgba),egui::TextureOptions::LINEAR);
                        let (w,h)=(capture.width as i32,capture.height as i32); crate::logging::info(&format!("screenshot captured primary screen {w}x{h}"));
                        self.screenshot=Some(ScreenshotEditor{capture,texture,tool:ShotTool::Select,text_input:String::new(),text_target:None,shapes:Vec::new(),redo:Vec::new(),current:None,drag_start:None,selection:None,ocr:OcrUiState::Idle,save_note:None,drag_points:None,last_pointer:egui::pos2(0.0,0.0)});
                        self.clipboard_popup=false; self.show_window(ctx);
                        // 必须通过eframe同步surface大小与窗口物理尺寸，单独SetWindowPos会造成黑边/旧布局。
                        ctx.send_viewport_cmd(egui::ViewportCommand::InnerSize(Vec2::new(w as f32,h as f32)));
                        ctx.send_viewport_cmd(egui::ViewportCommand::OuterPosition(egui::pos2(0.0,0.0)));
                        ctx.send_viewport_cmd(egui::ViewportCommand::Focus); ctx.request_repaint();
                    }
                    Err(e)=>{crate::logging::warn(&format!("screenshot capture failed: {e}"));self.context_note=format!("截图失败：{e}");let ctx2=ctx.clone();self.show_window(&ctx2);ctx.send_viewport_cmd(egui::ViewportCommand::InnerSize(Vec2::new(900.0,780.0)));}
                }
            } else {ctx.request_repaint_after(Duration::from_millis(80));}
        }
        if ctx.input(|i| i.viewport().close_requested()) && self.tray.is_some() && !self.allow_exit {
            // Alt+F4/系统关闭请求也只隐藏到托盘，后台节点与剪贴板桥继续运行；真正退出由托盘菜单或Drop回收。
            ctx.send_viewport_cmd(egui::ViewportCommand::CancelClose);
            ctx.send_viewport_cmd(egui::ViewportCommand::Visible(false));
            if let Ok(mut s) = self.status.lock() { *s = "已隐藏到系统托盘 · 后台配对与传输继续运行，点击托盘图标可恢复窗口".into(); }
        }
        if self.activation.swap(false, std::sync::atomic::Ordering::SeqCst) {
            self.show_window(ctx);
            if let Ok(mut s)=self.status.lock(){*s="已唤起现有 Rust 实例；同一时间只运行一个桌面窗口".into();}
        }
        let forwarded = crate::instance::take_pending_files();
        if !forwarded.is_empty() {
            // 右键发送总在屏幕右下角的独立小窗里明确选择设备，哪怕只有一台在线或尚未上线。
            let count=forwarded.len(); self.context_note=format!("资源管理器投递 {count} 个文件，请在右下角小窗选择目标设备");
            self.open_target_picker(ctx,forwarded);
            crate::logging::info(&format!("context-menu requested send for {} file(s); awaiting device choice in bottom-right picker",self.pending_target_choice.len()));
        }
        self.pump_system_clipboard();
        // R8：支持把Windows文件拖入窗口发送（多文件依次），文件选择对话框仍可作为后续增强。
        let dropped:Vec<std::path::PathBuf>=ctx.input(|i| i.raw.dropped_files.iter().filter_map(|f|f.path.clone()).filter(|p|p.is_file()).collect());
        if !dropped.is_empty() {
            self.send_file=dropped.iter().map(|p|p.display().to_string()).collect::<Vec<_>>().join("; ");
            self.queue_files(dropped);
        }
        if self.screenshot.is_some() {
            if ctx.input(|i|i.key_pressed(egui::Key::Escape)){self.finish_screenshot(ctx);return;}
            self.poll_screenshot_ocr(); self.render_screenshot_editor(ctx); return;
        }
        ctx.request_repaint_after(Duration::from_millis(300));
        egui::CentralPanel::default().frame(egui::Frame::new().fill(BG).inner_margin(egui::Margin::same(0))).show(ctx, |ui| {
            if !self.pending_target_choice.is_empty() {
                self.render_titlebar(ctx,ui); egui::ScrollArea::vertical().auto_shrink([false,false]).show(ui,|ui|{self.render_target_picker_popup(ui);});
            } else if self.clipboard_popup {
                egui::Frame::new().inner_margin(egui::Margin::same(16)).show(ui,|ui|{self.render_clipboard_popup(ui);});
            } else {
                self.render_titlebar(ctx, ui);
                egui::ScrollArea::vertical().auto_shrink([false,false]).show(ui, |ui| {
                    egui::Frame::new().inner_margin(egui::Margin::symmetric(18, 12)).show(ui, |ui| { self.render_ui(ui); });
                });
                let grip = egui::Rect::from_min_size(ctx.screen_rect().right_bottom() - Vec2::new(22.0, 22.0), Vec2::new(22.0, 22.0));
                let resize = ui.interact(grip, ui.id().with("borderless_resize_grip"), egui::Sense::drag());
                if resize.drag_started() { ctx.send_viewport_cmd(egui::ViewportCommand::BeginResize(egui::viewport::ResizeDirection::SouthEast)); }
                let stroke = egui::Stroke::new(1.4, Color32::from_rgb(136, 155, 142));
                let p = ctx.layer_painter(egui::LayerId::new(egui::Order::Foreground, egui::Id::new("borderless_resize_grip_art")));
                for d in [5.0_f32, 10.0, 15.0] { p.line_segment([grip.right_bottom() - Vec2::new(d, 0.0), grip.right_bottom() - Vec2::new(0.0, d)], stroke); }
            }
        });
        // v0.1.66：接收进度/完成是独立原生置顶小窗，不在主窗口内部，固定主屏工作区右下角（避开任务栏）。
        let notice=self.incoming_notice.lock().map(|n|n.clone()).unwrap_or_default();
        let toast_key=if notice.active{format!("{}|{}|{}|{}",notice.name,notice.completed,notice.total,notice.path)}else{String::new()};
        if toast_key!=self.last_toast_key { self.last_toast_key=toast_key; self.toast_place_frames=if notice.active{5}else{0}; }
        if notice.active {
            let toast_height=if notice.completed{154.0}else{140.0};
            let builder=egui::ViewportBuilder::default().with_title(RECEIVE_TOAST_TITLE).with_decorations(false).with_resizable(false).with_always_on_top().with_taskbar(false).with_inner_size(Vec2::new(430.0,toast_height));
            let _=ctx.show_viewport_immediate(egui::ViewportId::from_hash_of("erci-incoming-receive-toast"),builder,|toast_ctx,_class|{
                egui::CentralPanel::default().frame(egui::Frame::new().fill(Color32::WHITE).inner_margin(egui::Margin::same(0))).show(toast_ctx,|ui|{
                    egui::Frame::new().fill(Color32::WHITE).stroke(egui::Stroke::new(1.0,BORDER)).corner_radius(14.0).inner_margin(14.0).show(ui,|ui|{
                        ui.set_width(ui.available_width());
                        ui.horizontal(|ui|{ui.label(RichText::new(if notice.completed{"接收完成"}else{"正在接收文件"}).size(15.0).strong().color(if notice.completed{PRIMARY_DARK}else{PRIMARY}));ui.with_layout(egui::Layout::right_to_left(egui::Align::Center),|ui|{
                            if ui.add(compact_button("关闭",Color32::from_rgb(239,244,240),MUTED)).clicked(){crate::logging::info("receive toast close clicked");if let Ok(mut n)=self.incoming_notice.lock(){n.active=false;} toast_ctx.request_repaint();}
                            if ui.add(compact_button("存储位置查看",Color32::from_rgb(239,244,240),INK)).clicked(){crate::logging::info("receive toast reveal clicked");let target=if notice.completed{notice.path.clone()}else{self.download_dir.clone()};let _=std::process::Command::new("explorer.exe").arg(format!("/select,{}",target)).spawn();}
                        });});
                        ui.add_space(4.0);
                        let short_text=|s:&str,limit:usize|->String{if s.chars().count()>limit{format!("{}…",s.chars().take(limit.saturating_sub(1)).collect::<String>())}else{s.to_string()}};
                        ui.label(RichText::new(short_text(&notice.name,40)).size(13.0).strong().color(INK)).on_hover_text(&notice.name);
                        if !notice.completed {
                            let f=if notice.total>0{notice.received as f32/notice.total as f32}else{0.0};ui.add(egui::ProgressBar::new(f.clamp(0.0,1.0)).show_percentage().fill(PRIMARY));
                            ui.label(RichText::new(format!("{} / {} · 保存到 {}",human_bytes(notice.received),human_bytes(notice.total),self.download_dir.trim())).size(11.0).color(MUTED));
                        } else {
                            ui.label(RichText::new(short_text(&format!("{} · {}",human_bytes(notice.received),notice.path),58)).size(11.0).color(MUTED)).on_hover_text(&notice.path);ui.add_space(3.0);
                            if ui.add(compact_button("打开",PRIMARY,Color32::WHITE)).clicked(){crate::logging::info("receive toast open clicked");let _=std::process::Command::new("explorer.exe").arg(&notice.path).spawn();}
                        }
                    });
                });
            });
            // 只在出现/进度切换后等待新高度稳定再定位一次；不在每帧SetWindowPos，避免打断按钮按压。
            if self.toast_place_frames>0 { self.toast_place_frames-=1; if self.toast_place_frames==0 { #[cfg(windows)] { let _=crate::instance::place_bottom_right_title(RECEIVE_TOAST_TITLE,430,toast_height as i32); } } }
        }
    }
}

fn load_window_icon()->egui::IconData{
    eframe::icon_data::from_png_bytes(include_bytes!("../packaging/erci-link-128.png")).unwrap_or(egui::IconData{rgba:vec![255;4],width:1,height:1})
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
