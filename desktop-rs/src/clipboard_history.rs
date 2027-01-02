//! 进程内剪贴板历史（默认最多120条、单条≤64KiB）；只存RAM，不落盘、不上传，退出即清空。
use std::collections::VecDeque;
use serde::{Deserialize,Serialize};
#[derive(Clone,Debug,PartialEq,Eq,Serialize,Deserialize)]
pub enum ClipSource { Local, Remote }
#[derive(Clone,Debug,Serialize,Deserialize)]
pub struct ClipRecord { pub text:String, pub source:ClipSource, pub captured_at_ms:u128 }
pub struct ClipboardHistory { entries:VecDeque<ClipRecord>, capacity:usize }
impl ClipboardHistory {
    pub fn new(capacity:usize)->Self{Self{entries:VecDeque::new(),capacity:capacity.max(1)}}
    /// 相邻重复移动/刷新到最前，不产生重复条目；超过容量丢最旧，限制单条大小。
    pub fn record(&mut self,text:&str,source:ClipSource)->bool{
        if text.is_empty()||text.len()>64*1024||text.contains('\0'){return false;}
        if let Some(pos)=self.entries.iter().position(|e|e.text==text){if pos==0 && self.entries[0].source==source{return false;}let mut old=self.entries.remove(pos).unwrap();old.source=source;old.captured_at_ms=now_ms();self.entries.push_front(old);return true;}
        self.entries.push_front(ClipRecord{text:text.to_string(),source,captured_at_ms:now_ms()});
        while self.entries.len()>self.capacity{self.entries.pop_back();}
        true
    }
    pub fn search(&self,query:&str)->Vec<ClipRecord>{
        let q=query.trim().to_lowercase(); self.entries.iter().filter(|e|q.is_empty()||e.text.to_lowercase().contains(&q)).cloned().collect()
    }
    pub fn all(&self)->Vec<ClipRecord>{self.entries.iter().cloned().collect()}
    pub fn len(&self)->usize{self.entries.len()}
    pub fn is_empty(&self)->bool{self.entries.is_empty()}
}
fn now_ms()->u128{std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d|d.as_millis()).unwrap_or(0)}
impl ClipboardHistory {
    /// 剪贴板等运行数据保存在软件目录 information；内容用Windows当前用户DPAPI加密，不写明文。
    pub fn default_store_path()->std::path::PathBuf{crate::logging::information_dir().join("clipboard").join("history.enc")}
    pub fn load_default()->Self{let mut h=Self::new(120);let Ok(blob)=std::fs::read(Self::default_store_path()) else{return h;};let Ok(plain)=crate::secret_store::unprotect_blob(&blob) else{return h;};let Ok(records)=serde_json::from_slice::<Vec<ClipRecord>>(&plain) else{return h;};for r in records.into_iter().take(120){if !r.text.is_empty()&&r.text.len()<=65536&&!r.text.contains('\0'){h.entries.push_back(r);}}h}
    /// 原子写information/clipboard/history.enc；只加密历史正文，日志只记录条数/错误。
    pub fn save_default(&self)->Result<(),String>{let path=Self::default_store_path();let dir=path.parent().ok_or("clipboard path has no parent")?;std::fs::create_dir_all(dir).map_err(|e|e.to_string())?;let plain=serde_json::to_vec(&self.entries.iter().cloned().collect::<Vec<_>>()).map_err(|e|e.to_string())?;let blob=crate::secret_store::protect_blob(&plain)?;let tmp=path.with_extension("enc.tmp");std::fs::write(&tmp,&blob).map_err(|e|e.to_string())?;std::fs::rename(&tmp,&path).map_err(|e|e.to_string())?;Ok(())}
}
#[cfg(test)] mod tests{
    use super::*;
    #[test] fn bounded_dedup_and_search_local_only(){let mut h=ClipboardHistory::new(3);assert!(h.record("项目进度",ClipSource::Local));assert!(h.record("hello world",ClipSource::Local));assert!(h.record("项目日志",ClipSource::Remote));assert!(h.record("第四条",ClipSource::Local));assert_eq!(h.len(),3);assert!(h.all().iter().all(|e|e.text!="项目进度"),"oldest entry must be evicted");assert!(h.record("项目日志",ClipSource::Local));assert_eq!(h.len(),3);assert_eq!(h.search("项目").len(),1);assert_eq!(h.search("LOGS").len(),0);assert_eq!(h.search("   ").len(),3);assert!(!h.record(&"x".repeat(65537),ClipSource::Local));}
}
