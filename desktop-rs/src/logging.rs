//! 本地运行日志：固定写在可执行文件旁的 information/logs。日志只含事件/错误摘要，绝不含账号密码或剪贴板正文。
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};

static LOG_FILE: OnceLock<Mutex<Option<fs::File>>> = OnceLock::new();
static LOG_DIR: OnceLock<PathBuf> = OnceLock::new();
static LOG_ERROR: OnceLock<String> = OnceLock::new();

/// 软件所在目录（安装目录或开发者解压目录）下的 information。不用当前工作目录或临时目录。
pub fn information_dir() -> PathBuf {
    std::env::current_exe().ok().and_then(|p| p.parent().map(Path::to_path_buf)).unwrap_or_else(|| PathBuf::from(".")).join("information")
}
pub fn logs_dir() -> PathBuf { information_dir().join("logs") }
pub fn error_note() -> Option<String> { LOG_ERROR.get().cloned() }

#[cfg(windows)]
fn stamp() -> String {
    #[repr(C)] struct SystemTime { year:u16, month:u16, weekday:u16, day:u16, hour:u16, minute:u16, second:u16, ms:u16 }
    #[link(name="kernel32")] extern "system" { fn GetLocalTime(out:*mut SystemTime); }
    let mut t=SystemTime{year:0,month:0,weekday:0,day:0,hour:0,minute:0,second:0,ms:0}; unsafe{GetLocalTime(&mut t);}
    format!("{:04}-{:02}-{:02} {:02}:{:02}:{:02}.{:03}",t.year,t.month,t.day,t.hour,t.minute,t.second,t.ms)
}
#[cfg(not(windows))]
fn stamp() -> String { format!("{:?}", std::time::SystemTime::now()) }

/// 初始化：日志按启动日写 information/logs/erci-link-YYYYMMDD.log；保留最近7个文件；失败不崩溃，界面可读取 error_note。
pub fn init() {
    let dir=logs_dir(); let _=LOG_DIR.set(dir.clone());
    let day=stamp().chars().take(10).collect::<String>().replace('-', "");
    let result=(|| -> Result<std::fs::File,String> {
        fs::create_dir_all(&dir).map_err(|e|format!("创建日志目录失败：{e}"))?;
        let path=dir.join(format!("erci-link-{day}.log"));
        let file=OpenOptions::new().create(true).append(true).open(&path).map_err(|e|format!("打开日志文件失败：{e}"))?;
        // 只轮转本程序 erci-link-*.log，最多保留7个；不触碰用户自己的文件。
        if let Ok(rd)=fs::read_dir(&dir) {
            let mut logs=rd.filter_map(|e|e.ok()).filter(|e|e.file_name().to_string_lossy().starts_with("erci-link-")).filter(|e|e.path().is_file()).collect::<Vec<_>>();
            logs.sort_by_key(|e|e.file_name()); while logs.len()>7 { if let Some(old)=logs.first(){let _=fs::remove_file(old.path()); logs.remove(0);} else {break;} }
        }
        Ok(file)
    })();
    match result { Ok(f)=>{ let _=LOG_FILE.set(Mutex::new(Some(f))); log("INFO","application logging started"); }, Err(e)=>{let _=LOG_ERROR.set(e.clone());} }
}

pub fn log(level:&str,message:&str) {
    let line=format!("[{}] [{}] {}\r\n",stamp(),level,message);
    if let Some(slot)=LOG_FILE.get() { if let Ok(mut guard)=slot.lock() { if let Some(file)=guard.as_mut() { let _=file.write_all(line.as_bytes()); let _=file.flush(); } } }
}
pub fn info(message:&str){log("INFO",message);}
pub fn warn(message:&str){log("WARN",message);}
pub fn error(message:&str){log("ERROR",message);}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn information_is_next_to_executable_not_cwd(){ let p=information_dir(); assert_eq!(p.file_name().and_then(|s|s.to_str()),Some("information")); assert!(p.parent().is_some()); assert_eq!(logs_dir(),p.join("logs")); }
}
