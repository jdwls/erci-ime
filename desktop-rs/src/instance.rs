//! Windows single-instance guard: named mutex + loopback activation channel.

use std::ffi::c_void;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

const CONTROL_PORT: u16 = 47831;
const MUTEX_NAME: &str = "Local\\ErciLinkRustDesktopSingleInstanceR6";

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
pub fn show_window_title(title:&str)->bool {
    let wide:Vec<u16>=title.encode_utf16().chain(std::iter::once(0)).collect();
    let hwnd=unsafe{FindWindowW(std::ptr::null(),wide.as_ptr())};
    if hwnd.is_null(){return false;}
    unsafe { ShowWindow(hwnd,9); SetForegroundWindow(hwnd); } // SW_RESTORE
    true
}

/// Ask the actual hidden window to close normally; GUI only permits this after tray Quit flag.
pub fn post_close_title(title:&str)->bool {
    let wide:Vec<u16>=title.encode_utf16().chain(std::iter::once(0)).collect();
    let hwnd=unsafe{FindWindowW(std::ptr::null(),wide.as_ptr())};
    if hwnd.is_null(){return false;}
    unsafe{PostMessageW(hwnd,0x0010,0,0)!=0} // WM_CLOSE
}

struct MutexHandle(*mut c_void);
// Kernel object handle is process-owned and only closed in Drop on the owning main thread.
unsafe impl Send for MutexHandle {}
impl Drop for MutexHandle {
    fn drop(&mut self) {
        if !self.0.is_null() { unsafe { CloseHandle(self.0); } }
    }
}

/// Keeps the primary instance alive and flags `activated` when a second launch asks for this window.
pub struct PrimaryInstance {
    pub activated: Arc<AtomicBool>,
    stop: Arc<AtomicBool>,
    _mutex: MutexHandle,
}

impl Drop for PrimaryInstance {
    fn drop(&mut self) { self.stop.store(true, Ordering::SeqCst); }
}

/// Returns Ok(Some(primary)) for the first process, Ok(None) after successfully waking the existing process.
pub fn try_acquire() -> Result<Option<PrimaryInstance>, String> {
    let wide: Vec<u16> = MUTEX_NAME.encode_utf16().chain(std::iter::once(0)).collect();
    let handle = unsafe { CreateMutexW(std::ptr::null_mut(), 0, wide.as_ptr()) };
    if handle.is_null() { return Err(format!("无法创建单实例互斥量（{}）", std::io::Error::last_os_error())); }
    let already = unsafe { GetLastError() } == 183; // ERROR_ALREADY_EXISTS
    let guard = MutexHandle(handle);
    if already {
        drop(guard);
        if wake_existing() { return Ok(None); }
        return Err("已有实例持有锁，但本机控制端口无法唤起它".into());
    }
    let listener = TcpListener::bind(SocketAddr::from(([127, 0, 0, 1], CONTROL_PORT)))
        .map_err(|e| format!("无法绑定单实例控制端口：{e}"))?;
    listener.set_nonblocking(true).map_err(|e| e.to_string())?;
    let activated = Arc::new(AtomicBool::new(false));
    let stop = Arc::new(AtomicBool::new(false));
    let flag = activated.clone();
    let stop_thread = stop.clone();
    thread::Builder::new().name("erci-link-activation".into()).spawn(move || {
        while !stop_thread.load(Ordering::SeqCst) {
            match listener.accept() {
                Ok((mut stream, _)) => {
                    let _ = stream.set_read_timeout(Some(Duration::from_millis(300)));
                    let mut buf = [0u8; 32];
                    if let Ok(n) = stream.read(&mut buf) {
                        if &buf[..n] == b"activate" { flag.store(true, Ordering::SeqCst); let _ = stream.write_all(b"ok\n"); show_window_title("ErciLink · Rust"); }
                    }
                }
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => thread::sleep(Duration::from_millis(15)),
                Err(_) => thread::sleep(Duration::from_millis(30)),
            }
        }
    }).map_err(|e| format!("无法启动单实例监听线程：{e}"))?;
    Ok(Some(PrimaryInstance { activated, stop, _mutex: guard }))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn second_launch_signals_primary_then_releases_cleanly() {
        let primary=try_acquire().expect("primary").expect("first instance becomes primary");
        assert!(try_acquire().expect("second attempt").is_none(),"第二次启动只能通知已有实例");
        for _ in 0..40 { if primary.activated.load(Ordering::SeqCst){break;} thread::sleep(Duration::from_millis(25)); }
        assert!(primary.activated.load(Ordering::SeqCst),"主实例应被控制消息唤起");
        drop(primary);
        thread::sleep(Duration::from_millis(100));
        let again=try_acquire().expect("reacquire after close").expect("释放后可再次成为主实例");
        drop(again);
    }
}

fn wake_existing() -> bool {
    let addr = SocketAddr::from(([127, 0, 0, 1], CONTROL_PORT));
    for _ in 0..40 {
        if let Ok(mut stream) = TcpStream::connect_timeout(&addr, Duration::from_millis(150)) {
            let _ = stream.set_write_timeout(Some(Duration::from_millis(300)));
            if stream.write_all(b"activate").is_ok() {
                let mut reply = String::new();
                if stream.read_to_string(&mut reply).is_ok() && reply.trim() == "ok" { return true; }
            }
        }
        thread::sleep(Duration::from_millis(50));
    }
    false
}
