//! Windows single-instance guard: named mutex + loopback activation/file-offer channel.
use std::collections::VecDeque;
use std::ffi::c_void;
use std::fs;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::thread;
use std::time::Duration;

const CONTROL_PORT: u16 = 47831;
const MUTEX_NAME: &str = "Local\\ErciLinkRustDesktopSingleInstanceR6";
const MAX_CONTROL_MESSAGE: usize = 1024 * 1024;
const MAX_PENDING_FILES: usize = 256;
static PENDING_FILES: OnceLock<Mutex<VecDeque<PathBuf>>> = OnceLock::new();

#[link(name = "kernel32")]
extern "system" {
    fn CreateMutexW(attributes: *mut c_void, initial_owner: i32, name: *const u16) -> *mut c_void;
    fn GetLastError() -> u32;
    fn CloseHandle(handle: *mut c_void) -> i32;
}
#[link(name = "user32")]
extern "system" {
    fn FindWindowW(class_name: *const u16, window_name: *const u16) -> *mut c_void;
    fn ShowWindow(handle: *mut c_void, command: i32) -> i32;
    fn SetForegroundWindow(handle: *mut c_void) -> i32;
    fn PostMessageW(handle: *mut c_void, message: u32, wparam: usize, lparam: isize) -> i32;
}

/// Wake a hidden/minimized GUI window by its exact title, even when its UI loop is suspended.
pub fn show_window_title(title: &str) -> bool {
    let wide: Vec<u16> = title.encode_utf16().chain(std::iter::once(0)).collect();
    let hwnd = unsafe { FindWindowW(std::ptr::null(), wide.as_ptr()) };
    if hwnd.is_null() { return false; }
    unsafe { ShowWindow(hwnd, 9); SetForegroundWindow(hwnd); }
    true
}

/// 后台抓屏前用原生SW_HIDE隐藏主窗口，绕开egui隐藏视口的排队命令竞态；抓屏后再show_window_title。
pub fn hide_window_title(title:&str)->bool {
    #[link(name="user32")] extern "system" { fn SetWindowPos(hwnd:*mut c_void,after:*mut c_void,x:i32,y:i32,cx:i32,cy:i32,flags:u32)->i32; }
    let wide:Vec<u16>=title.encode_utf16().chain(std::iter::once(0)).collect();
    let hwnd=unsafe{FindWindowW(std::ptr::null(),wide.as_ptr())}; if hwnd.is_null(){return false;}
    // v0.1.72：移到屏幕外，不改变winit可见/最小化状态，既能抓干净桌面又保证回来后持续绘制。SWP_NOSIZE|NOZORDER|NOACTIVATE。
    unsafe{SetWindowPos(hwnd,std::ptr::null_mut(),-12000,-12000,0,0,0x0001|0x0004|0x0010)!=0}
}

/// 把主窗口按真实物理像素铺满主屏用于冻结截图覆盖层；SWP_SHOWWINDOW|SWP_NOZORDER。
pub fn place_window_rect_title(title:&str,x:i32,y:i32,width:i32,height:i32)->bool {
    #[link(name="user32")] extern "system" { fn SetWindowPos(hwnd:*mut c_void,after:*mut c_void,x:i32,y:i32,cx:i32,cy:i32,flags:u32)->i32; }
    let wide:Vec<u16>=title.encode_utf16().chain(std::iter::once(0)).collect();
    let hwnd=unsafe{FindWindowW(std::ptr::null(),wide.as_ptr())}; if hwnd.is_null(){return false;}
    unsafe{SetWindowPos(hwnd,std::ptr::null_mut(),x,y,width,height,0x0004|0x0040)!=0}
}

/// v0.1.65：把小窗（剪贴板/右键选设备）放到主屏可用工作区右下角，避开任务栏；返回是否定位成功。
pub fn place_bottom_right_title(title:&str,width:i32,height:i32)->bool {
    #[repr(C)] #[derive(Default)] struct Rect{left:i32,top:i32,right:i32,bottom:i32}
    #[link(name="user32")] extern "system" {
        fn SystemParametersInfoW(action:u32,param:u32,data:*mut Rect,update:u32)->i32;
        fn SetWindowPos(hwnd:*mut c_void,insert_after:*mut c_void,x:i32,y:i32,cx:i32,cy:i32,flags:u32)->i32;
        fn GetWindowRect(hwnd:*mut c_void,rect:*mut Rect)->i32;
    }
    let wide:Vec<u16>=title.encode_utf16().chain(std::iter::once(0)).collect();
    let hwnd=unsafe{FindWindowW(std::ptr::null(),wide.as_ptr())}; if hwnd.is_null(){return false;}
    let mut area=Rect::default();
    if unsafe{SystemParametersInfoW(0x0030,0,&mut area,0)}==0{return false;}
    // DPI缩放后egui会设定实际物理尺寸；用真实窗口矩形定位并保留大小，避免按逻辑像素算宽导致右边裁切。
    let mut actual=Rect::default(); if unsafe{GetWindowRect(hwnd,&mut actual)}==0{return false;}
    let _=(width,height); // 实际尺寸由winit/egui与DPI决定；定位必须用真实物理像素，不能再用经验下限改变留白。
    let (w,h)=((actual.right-actual.left).max(1),(actual.bottom-actual.top).max(1));
    let x=(area.right-w-10).max(area.left); let y=(area.bottom-h-10).max(area.top);
    unsafe{SetWindowPos(hwnd,std::ptr::null_mut(),x,y,0,0,0x0001|0x0004|0x0010)!=0}
}

/// Ask the actual hidden window to close normally; GUI only permits this after tray Quit flag.
pub fn post_close_title(title: &str) -> bool {
    let wide: Vec<u16> = title.encode_utf16().chain(std::iter::once(0)).collect();
    let hwnd = unsafe { FindWindowW(std::ptr::null(), wide.as_ptr()) };
    if hwnd.is_null() { return false; }
    unsafe { PostMessageW(hwnd, 0x0010, 0, 0) != 0 }
}

struct MutexHandle(*mut c_void);
unsafe impl Send for MutexHandle {}
impl Drop for MutexHandle {
    fn drop(&mut self) { if !self.0.is_null() { unsafe { CloseHandle(self.0); } } }
}

/// Keeps the primary instance alive and flags `activated` when a second launch asks for its window.
pub struct PrimaryInstance {
    pub activated: Arc<AtomicBool>,
    stop: Arc<AtomicBool>,
    _mutex: MutexHandle,
}
impl Drop for PrimaryInstance { fn drop(&mut self) { self.stop.store(true, Ordering::SeqCst); } }

pub fn validate_files(paths: impl IntoIterator<Item = PathBuf>) -> Result<Vec<PathBuf>, String> {
    let mut result = Vec::new();
    for path in paths {
        let absolute = fs::canonicalize(&path).map_err(|e| format!("无法找到要发送的文件 {}：{e}", path.display()))?;
        if !fs::metadata(&absolute).map_err(|e| e.to_string())?.is_file() {
            return Err(format!("仅能发送普通文件：{}", path.display()));
        }
        absolute.to_str().ok_or_else(|| format!("文件路径不是有效 Unicode：{}", path.display()))?;
        if result.len() >= MAX_PENDING_FILES { return Err("一次待发送文件过多".into()); }
        result.push(absolute);
    }
    Ok(result)
}

fn encode_control(files: &[PathBuf]) -> Result<Vec<u8>, String> {
    if files.is_empty() { return Ok(b"activate".to_vec()); }
    let readable: Vec<&str> = files.iter().map(|p| p.to_str()).collect::<Option<_>>().ok_or("文件路径不是有效 Unicode")?;
    let mut message = b"send\t".to_vec();
    message.extend(serde_json::to_vec(&readable).map_err(|e| e.to_string())?);
    message.push(b'\n');
    if message.len() > MAX_CONTROL_MESSAGE { return Err("待发送文件路径列表过长".into()); }
    Ok(message)
}

fn decode_control(bytes: &[u8]) -> Result<Vec<PathBuf>, String> {
    if bytes.len() > MAX_CONTROL_MESSAGE { return Err("控制消息过长".into()); }
    if bytes.starts_with(b"activate") { return Ok(Vec::new()); }
    let line = bytes.strip_prefix(b"send\t").ok_or("未知控制命令")?;
    let line = line.strip_suffix(b"\n").unwrap_or(line);
    let names: Vec<String> = serde_json::from_slice(line).map_err(|_| "控制消息格式无效")?;
    if names.is_empty() || names.len() > MAX_PENDING_FILES { return Err("待发送文件数量无效".into()); }
    validate_files(names.into_iter().map(PathBuf::from))
}

/// The UI sole consumer; a path remains queued while pairing is not started.
pub fn take_pending_files() -> Vec<PathBuf> {
    PENDING_FILES.get_or_init(|| Mutex::new(VecDeque::new())).lock().map(|mut q| q.drain(..).collect()).unwrap_or_default()
}

fn read_control(stream: &mut TcpStream) -> Result<Vec<u8>, String> {
    let mut bytes = Vec::new();
    let mut chunk = [0u8; 4096];
    loop {
        match stream.read(&mut chunk) {
            Ok(0) => break,
            Ok(n) => {
                bytes.extend_from_slice(&chunk[..n]);
                if bytes.len() > MAX_CONTROL_MESSAGE { return Err("控制消息过长".into()); }
                // 旧 activate 客户端不关闭写端；新版 send 以换行结束。
                if bytes.starts_with(b"activate") || bytes.contains(&b'\n') { break; }
            }
            Err(e) if matches!(e.kind(), std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut) => {
                if bytes.is_empty() { return Err("读取控制消息超时".into()); }
                break;
            }
            Err(e) => return Err(e.to_string()),
        }
    }
    if bytes.is_empty() { return Err("控制消息为空".into()); }
    Ok(bytes)
}

/// Returns Ok(Some(primary)) for the first process, Ok(None) after successfully delivering files and waking existing process.
pub fn try_acquire() -> Result<Option<PrimaryInstance>, String> { try_acquire_with_files(Vec::new()) }

pub fn try_acquire_with_files(files: Vec<PathBuf>) -> Result<Option<PrimaryInstance>, String> {
    let files = validate_files(files)?;
    let payload = encode_control(&files)?;
    let wide: Vec<u16> = MUTEX_NAME.encode_utf16().chain(std::iter::once(0)).collect();
    let handle = unsafe { CreateMutexW(std::ptr::null_mut(), 0, wide.as_ptr()) };
    if handle.is_null() { return Err(format!("无法创建单实例互斥量（{}）", std::io::Error::last_os_error())); }
    let already = unsafe { GetLastError() } == 183;
    let guard = MutexHandle(handle);
    if already {
        drop(guard);
        if wake_existing(&payload) { return Ok(None); }
        return Err("已有实例持有锁，但本机控制端口无法接收发送请求".into());
    }
    let listener = TcpListener::bind(SocketAddr::from(([127, 0, 0, 1], CONTROL_PORT))).map_err(|e| format!("无法绑定单实例控制端口：{e}"))?;
    listener.set_nonblocking(true).map_err(|e| e.to_string())?;
    let activated = Arc::new(AtomicBool::new(false));
    let stop = Arc::new(AtomicBool::new(false));
    let flag = activated.clone(); let stop_thread = stop.clone();
    if !files.is_empty() { PENDING_FILES.get_or_init(|| Mutex::new(VecDeque::new())).lock().map_err(|_| "待发送队列不可用")?.extend(files); }
    thread::Builder::new().name("erci-link-activation".into()).spawn(move || {
        while !stop_thread.load(Ordering::SeqCst) {
            match listener.accept() {
                Ok((mut stream, _)) => {
                    let _ = stream.set_nonblocking(false);
                    let _ = stream.set_read_timeout(Some(Duration::from_millis(300)));
                    let _ = stream.set_write_timeout(Some(Duration::from_millis(300)));
                    let reply = match read_control(&mut stream).and_then(|raw| decode_control(&raw)) {
                        Ok(paths) => {
                            if !paths.is_empty() {
                                if let Ok(mut queue) = PENDING_FILES.get_or_init(|| Mutex::new(VecDeque::new())).lock() { queue.extend(paths); }
                            }
                            flag.store(true, Ordering::SeqCst);
                            show_window_title("ErciLink · Rust");
                            b"ok\n".as_slice()
                        }
                        Err(_) => b"err\n".as_slice(),
                    };
                    let _ = stream.write_all(reply);
                }
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => thread::sleep(Duration::from_millis(15)),
                Err(_) => thread::sleep(Duration::from_millis(30)),
            }
        }
    }).map_err(|e| format!("无法启动单实例监听线程：{e}"))?;
    Ok(Some(PrimaryInstance { activated, stop, _mutex: guard }))
}

fn wake_existing(payload: &[u8]) -> bool {
    let addr = SocketAddr::from(([127, 0, 0, 1], CONTROL_PORT));
    for _ in 0..40 {
        if let Ok(mut stream) = TcpStream::connect_timeout(&addr, Duration::from_millis(150)) {
            let _ = stream.set_write_timeout(Some(Duration::from_millis(300)));
            if stream.write_all(payload).is_ok() && stream.flush().is_ok() {
                if payload.starts_with(b"send\t") { let _ = stream.shutdown(std::net::Shutdown::Write); }
                let mut reply = String::new();
                if stream.read_to_string(&mut reply).is_ok() && reply.trim() == "ok" { return true; }
            }
        }
        thread::sleep(Duration::from_millis(50));
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn control_round_trip_preserves_unicode_and_spaces() {
        let dir = std::env::temp_dir().join(format!("erci-control-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let file = dir.join("季度 报告 2026.bin"); fs::write(&file, b"x").unwrap();
        let files = validate_files([file.clone()]).unwrap();
        let raw = encode_control(&files).unwrap();
        assert_eq!(decode_control(&raw).unwrap(), files);
        assert_eq!(decode_control(b"activate").unwrap(), Vec::<PathBuf>::new());
        assert!(decode_control(b"send\tnot-json\n").is_err());
        assert!(validate_files([dir.join("missing.bin")]).is_err());
        assert!(validate_files([dir.clone()]).is_err());
        fs::remove_dir_all(dir).unwrap();
    }
    #[test]
    fn second_launch_signals_primary_then_releases_cleanly() {
        let primary=try_acquire().expect("primary").expect("first instance becomes primary");
        assert!(try_acquire_with_files(Vec::new()).expect("second attempt").is_none(),"第二次启动只能通知已有实例");
        for _ in 0..40 { if primary.activated.load(Ordering::SeqCst){break;} thread::sleep(Duration::from_millis(25)); }
        assert!(primary.activated.load(Ordering::SeqCst),"主实例应被控制消息唤起");
        let dir = std::env::temp_dir().join(format!("erci-forward-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap(); let file = dir.join("右键 文件.bin"); fs::write(&file, b"data").unwrap();
        let canonical = validate_files([file.clone()]).unwrap();
        assert!(try_acquire_with_files(vec![file.clone()]).expect("forward to primary").is_none());
        assert_eq!(take_pending_files(), canonical, "主实例 GUI 队列应收到次实例投递的真实路径");
        fs::remove_dir_all(dir).unwrap();
        drop(primary);
        thread::sleep(Duration::from_millis(100));
        let again=try_acquire().expect("reacquire after close").expect("释放后可再次成为主实例");
        drop(again);
    }
}
