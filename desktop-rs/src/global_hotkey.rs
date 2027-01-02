//! 可配置的 Windows 全局快捷键（RegisterHotKey，无驱动、无需管理员）。快捷键只打开本机剪贴板小窗，不发送数据。
use std::sync::atomic::{AtomicBool,AtomicU32,Ordering};
use std::sync::{mpsc,Mutex,Arc};
use std::thread::JoinHandle;
static TRIGGERED:AtomicBool=AtomicBool::new(false);
pub const PRESETS:&[&str]=&["Ctrl+Alt+V","Ctrl+Shift+V","Ctrl+Alt+C","Alt+Shift+V","Ctrl+F9"];
pub fn take_triggered()->bool{TRIGGERED.swap(false,Ordering::SeqCst)}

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
        let mut mods=0x4000u32; // MOD_NOREPEAT
        for p in &parts[..parts.len()-1]{match p.as_str(){"CTRL"=>mods|=0x0002,"ALT"=>mods|=0x0001,"SHIFT"=>mods|=0x0004,"WIN"=>mods|=0x0008,_=>return Err("不支持的修饰键".into())}}
        let key=match parts[parts.len()-1].as_str(){"V"=>0x56,"C"=>0x43,"F9"=>0x78,_=>return Err("不支持的按键".into())}; Ok((mods,key))
    }
    pub fn apply(spec:&str)->Result<(),String>{
        stop(); let (mods,key)=parse(spec)?; let spec_owned=spec.to_string(); let tid=Arc::new(AtomicU32::new(0)); let tid_in=tid.clone(); let (tx,rx)=mpsc::channel::<Result<(),String>>();
        let handle=std::thread::Builder::new().name("erci-clip-hotkey".into()).spawn(move||{unsafe{
            tid_in.store(GetCurrentThreadId(),Ordering::SeqCst); let id=0x4552;
            if RegisterHotKey(std::ptr::null_mut(),id,mods,key)==0{let _=tx.send(Err(format!("快捷键 {} 注册失败（可能被其他程序占用）：{}",spec_owned,std::io::Error::last_os_error())));return;} let _=tx.send(Ok(()));
            let mut msg:Msg=std::mem::zeroed(); while GetMessageW(&mut msg,std::ptr::null_mut(),0,0)>0 { if msg.message==0x0312 && msg.wparam as i32==id {TRIGGERED.store(true,Ordering::SeqCst);let _=crate::instance::show_window_title("ErciLink · Rust");} }
            UnregisterHotKey(std::ptr::null_mut(),id);
        }}).map_err(|e|e.to_string())?;
        match rx.recv(){Ok(Ok(()))=>{*RUNNING.lock().unwrap()=Some(Running{thread_id:tid,handle});Ok(())},Ok(Err(e))=>{let _=handle.join();Err(e)},Err(_)=>Err("快捷键线程无响应".into())}
    }
    pub fn stop(){if let Some(r)=RUNNING.lock().unwrap().take(){unsafe{PostThreadMessageW(r.thread_id.load(Ordering::SeqCst),0x0012,0,0);}let _=r.handle.join();}}
}
#[cfg(not(windows))]
mod imp{use super::*;pub fn apply(_spec:&str)->Result<(),String>{Err("全局快捷键仅支持 Windows".into())}pub fn stop(){}}
pub use imp::{apply,stop};
#[cfg(test)] mod tests{use super::*;#[test] fn presets_are_unique_nonempty(){assert!(!PRESETS.is_empty());let mut v=PRESETS.to_vec();v.sort();v.dedup();assert_eq!(v.len(),PRESETS.len());}}
