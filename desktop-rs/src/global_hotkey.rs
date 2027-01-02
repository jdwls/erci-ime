//! 可配置Windows全局快捷键：Ctrl/Alt等组合只唤起本机剪贴板或截图，不发送数据。
use std::sync::atomic::{AtomicBool,AtomicU32,Ordering};
use std::sync::{mpsc,Mutex,Arc};
use std::thread::JoinHandle;
static CLIPBOARD_TRIGGERED:AtomicBool=AtomicBool::new(false);
static SCREENSHOT_TRIGGERED:AtomicBool=AtomicBool::new(false);
pub const PRESETS:&[&str]=&["Ctrl+Alt+V","Ctrl+Shift+V","Ctrl+Alt+C","Alt+Shift+V","Ctrl+F9", ""];
pub const SCREENSHOT_PRESETS:&[&str]=&["Ctrl+Alt+S","Ctrl+Shift+S","Alt+Shift+S","Ctrl+F10", ""];
pub fn take_triggered()->bool{CLIPBOARD_TRIGGERED.swap(false,Ordering::SeqCst)}
pub fn take_screenshot_triggered()->bool{SCREENSHOT_TRIGGERED.swap(false,Ordering::SeqCst)}

#[cfg(windows)]
mod imp {
    use super::*; use std::ffi::c_void;
    #[repr(C)] struct Msg { hwnd:*mut c_void, message:u32, wparam:usize, lparam:isize, time:u32, pt_x:i32, pt_y:i32 }
    #[link(name="user32")] extern "system" {
        fn RegisterHotKey(hwnd:*mut c_void,id:i32,modifiers:u32,vk:u32)->i32;
        fn UnregisterHotKey(hwnd:*mut c_void,id:i32)->i32;
        fn GetMessageW(msg:*mut Msg,hwnd:*mut c_void,min:u32,max:u32)->i32;
        fn PostThreadMessageW(thread_id:u32,message:u32,wparam:usize,lparam:isize)->i32;
    }
    #[link(name="kernel32")] extern "system" { fn GetCurrentThreadId()->u32; }
    struct Running{thread_id:Arc<AtomicU32>,handle:JoinHandle<()>}
    static RUNNING:Mutex<Option<Running>>=Mutex::new(None);
    fn parse(spec:&str)->Result<(u32,u32),String>{
        let parts=spec.split('+').map(|s|s.trim().to_uppercase()).collect::<Vec<_>>(); if parts.len()<2{return Err("快捷键格式无效".into());}
        let mut mods=0x4000u32;
        for p in &parts[..parts.len()-1]{match p.as_str(){"CTRL"=>mods|=0x0002,"ALT"=>mods|=0x0001,"SHIFT"=>mods|=0x0004,"WIN"=>mods|=0x0008,_=>return Err("不支持的修饰键".into())}}
        let key=match parts[parts.len()-1].as_str(){"V"=>0x56,"C"=>0x43,"S"=>0x53,"F9"=>0x78,"F10"=>0x79,_=>return Err("不支持的按键".into())}; Ok((mods,key))
    }
    pub fn apply_all(clipboard:&str,screenshot:&str)->Result<(),String>{
        stop(); let clip=if clipboard.is_empty(){None}else{Some(parse(clipboard)?)}; let shot=if screenshot.is_empty(){None}else{Some(parse(screenshot)?)};
        if clip.is_none()&&shot.is_none(){return Ok(());}
        let tid=Arc::new(AtomicU32::new(0)); let tid_in=tid.clone(); let (tx,rx)=mpsc::channel::<Result<(),String>>();
        let clip_err=clipboard.to_string(); let shot_err=screenshot.to_string();
        let handle=std::thread::Builder::new().name("erci-global-hotkeys".into()).spawn(move||unsafe{
            tid_in.store(GetCurrentThreadId(),Ordering::SeqCst); let mut registered=Vec::new();
            if let Some((m,k))=clip { if RegisterHotKey(std::ptr::null_mut(),0x4551,m,k)==0{let _=tx.send(Err(format!("快捷键 {clip_err} 注册失败（可能被其他程序占用）：{}",std::io::Error::last_os_error())));return;} registered.push(0x4551); }
            if let Some((m,k))=shot { if RegisterHotKey(std::ptr::null_mut(),0x4552,m,k)==0{for id in registered{UnregisterHotKey(std::ptr::null_mut(),id);}let _=tx.send(Err(format!("截图快捷键 {shot_err} 注册失败（可能被其他程序占用）：{}",std::io::Error::last_os_error())));return;} registered.push(0x4552); }
            let _=tx.send(Ok(())); let mut msg:Msg=std::mem::zeroed(); while GetMessageW(&mut msg,std::ptr::null_mut(),0,0)>0 { if msg.message==0x0312 {match msg.wparam as i32 {0x4551=>CLIPBOARD_TRIGGERED.store(true,Ordering::SeqCst),0x4552=>SCREENSHOT_TRIGGERED.store(true,Ordering::SeqCst),_=>{}}} }
            for id in registered{UnregisterHotKey(std::ptr::null_mut(),id);}
        }).map_err(|e|e.to_string())?;
        match rx.recv(){Ok(Ok(()))=>{*RUNNING.lock().unwrap()=Some(Running{thread_id:tid,handle});Ok(())},Ok(Err(e))=>{let _=handle.join();Err(e)},Err(_)=>Err("快捷键线程无响应".into())}
    }
    pub fn stop(){if let Some(r)=RUNNING.lock().unwrap().take(){unsafe{PostThreadMessageW(r.thread_id.load(Ordering::SeqCst),0x0012,0,0);}let _=r.handle.join();}}
}
#[cfg(not(windows))]
mod imp{use super::*;pub fn apply_all(_clip:&str,_shot:&str)->Result<(),String>{Err("全局快捷键仅支持 Windows".into())}pub fn stop(){}}
pub use imp::{apply_all,stop};
#[cfg(test)] mod tests{use super::*;#[test] fn presets_are_unique_nonempty(){assert!(!PRESETS.is_empty());let mut v=PRESETS.to_vec();v.sort();v.dedup();assert_eq!(v.len(),PRESETS.len());assert!(SCREENSHOT_PRESETS.contains(&"Ctrl+Alt+S"));assert!(SCREENSHOT_PRESETS.contains(&""));}}
