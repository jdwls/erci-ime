//! 进程内剪贴板历史（默认最多120条、单条≤64KiB）；只存RAM，不落盘、不上传，退出即清空。
use std::collections::VecDeque;
#[derive(Clone,Debug,PartialEq,Eq)]
pub enum ClipSource { Local, Remote }
#[derive(Clone,Debug)]
pub struct ClipRecord { pub text:String, pub source:ClipSource, pub captured_at_ms:u128 }
pub struct ClipboardHistory { entries:VecDeque<ClipRecord>, capacity:usize }
impl ClipboardHistory {
    pub fn new(capacity:usize)->Self{Self{entries:VecDeque::new(),capacity:capacity.max(1)}}
    /// 相邻重复移动/刷新到最前，不产生重复条目；超过容量丢最旧，限制单条大小。
    pub fn record(&mut self,text:&str,source:ClipSource)->bool{
        if text.is_empty()||text.len()>64*1024||text.contains('\0'){return false;}
        if let Some(pos)=self.entries.iter().position(|e|e.text==text){let mut old=self.entries.remove(pos).unwrap();old.source=source;old.captured_at_ms=now_ms();self.entries.push_front(old);return true;}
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
#[cfg(test)] mod tests{
    use super::*;
    #[test] fn bounded_dedup_and_search_local_only(){let mut h=ClipboardHistory::new(3);assert!(h.record("项目进度",ClipSource::Local));assert!(h.record("hello world",ClipSource::Local));assert!(h.record("项目日志",ClipSource::Remote));assert!(h.record("第四条",ClipSource::Local));assert_eq!(h.len(),3);assert!(h.all().iter().all(|e|e.text!="项目进度"),"oldest entry must be evicted");assert!(h.record("项目日志",ClipSource::Local));assert_eq!(h.len(),3);assert_eq!(h.search("项目").len(),1);assert_eq!(h.search("LOGS").len(),0);assert_eq!(h.search("   ").len(),3);assert!(!h.record(&"x".repeat(65537),ClipSource::Local));}
}
