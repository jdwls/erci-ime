//! Optional encrypted desktop event history. Stores only UI event summaries, never clipboard plaintext.
use aes_gcm::{aead::{Aead, KeyInit, Payload}, Aes256Gcm, Nonce};
use rand::{rngs::OsRng, RngCore};
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};

const MAGIC: &[u8;8]=b"ERCIH001";
const AAD:&[u8]=b"erci-link-rust-history-v1";
const MAX_ENTRIES:usize=200;
const MAX_CIPHERTEXT:usize=1024*1024;

#[derive(Debug,Clone,Serialize,Deserialize,PartialEq,Eq)]
pub struct HistoryRecord { pub seq:u64, pub kind:String, pub summary:String, #[serde(default)] pub payload:Option<String> }

pub fn seal_history(key:&[u8;32], records:&[HistoryRecord])->Result<Vec<u8>,String>{
    let plain=serde_json::to_vec(records).map_err(|e|e.to_string())?;
    let mut nonce=[0u8;12]; OsRng.fill_bytes(&mut nonce);
    let cipher=Aes256Gcm::new_from_slice(key).map_err(|_|"历史密钥错误".to_string())?
        .encrypt(Nonce::from_slice(&nonce),Payload{msg:&plain,aad:AAD}).map_err(|_|"历史加密失败".to_string())?;
    let mut out=Vec::with_capacity(8+12+cipher.len()); out.extend_from_slice(MAGIC); out.extend_from_slice(&nonce); out.extend_from_slice(&cipher); Ok(out)
}
pub fn open_history(key:&[u8;32], blob:&[u8])->Result<Vec<HistoryRecord>,String>{
    if blob.len()<28 || blob.len()>MAX_CIPHERTEXT || &blob[..8]!=MAGIC{return Err("历史文件格式错误".into());}
    let plain=Aes256Gcm::new_from_slice(key).map_err(|_|"历史密钥错误".to_string())?
        .decrypt(Nonce::from_slice(&blob[8..20]),Payload{msg:&blob[20..],aad:AAD}).map_err(|_|"历史认证失败：账号密码不匹配或文件被篡改".to_string())?;
    let mut records:Vec<HistoryRecord>=serde_json::from_slice(&plain).map_err(|_|"历史内容损坏".to_string())?;
    if records.len()>MAX_ENTRIES {let n=records.len()-MAX_ENTRIES;records.drain(..n);} Ok(records)
}
pub fn load_from(path:&Path,key:&[u8;32])->Result<Vec<HistoryRecord>,String>{
    if !path.exists(){return Ok(Vec::new());} let blob=fs::read(path).map_err(|e|format!("读取历史失败：{e}"))?; open_history(key,&blob)
}
pub fn save_to(path:&Path,key:&[u8;32],records:&[HistoryRecord])->Result<(),String>{
    let parent=path.parent().ok_or_else(||"历史路径无父目录".to_string())?; fs::create_dir_all(parent).map_err(|e|e.to_string())?;
    let mut keep=records.to_vec(); if keep.len()>MAX_ENTRIES{let n=keep.len()-MAX_ENTRIES;keep.drain(..n);}
    let blob=seal_history(key,&keep)?; let tmp=path.with_extension("enc.tmp"); fs::write(&tmp,&blob).map_err(|e|e.to_string())?; fs::rename(&tmp,path).map_err(|e|e.to_string())
}
pub fn default_history_path()->PathBuf{ crate::logging::information_dir().join("history").join("history.enc") }
pub fn legacy_history_path()->Option<PathBuf>{std::env::var("LOCALAPPDATA").ok().map(|d|PathBuf::from(d).join("ErciLink").join("history.enc"))}

#[cfg(test)]
mod tests{
    use super::*;
    use crate::account::{derive_key, Credentials};
    #[test]
    fn event_history_is_encrypted_authenticated_and_recoverable_with_same_credentials(){
        let dir=std::env::temp_dir().join(format!("erci-rust-history-{}",std::process::id())); let _=fs::remove_dir_all(&dir); let path=dir.join("history.enc");
        let c=Credentials::new("family-account","Correct Horse Battery Staple"); let key=derive_key(&c.account,&c.password);
        let records=vec![HistoryRecord{seq:1,kind:"paired".into(),summary:"已配对：Windows PC（windows）".into(),payload:None},HistoryRecord{seq:2,kind:"clipboard".into(),summary:"已收到加密文字".into(),payload:Some("私密传入文字-仅内存解密后显示".into())}];
        save_to(&path,&key,&records).unwrap(); let blob=fs::read(&path).unwrap(); assert_eq!(&blob[..8],MAGIC); assert!(!blob.windows(6).any(|w|w=="私密".as_bytes()),"加密历史文件不能出现正文或事件明文");
        assert_eq!(load_from(&path,&key).unwrap(),records);
        let wrong=derive_key(&c.account,"wrong password"); assert!(load_from(&path,&wrong).is_err(),"不同密码不能读出历史");
        let mut tampered=blob.clone(); let last=tampered.len()-1; tampered[last]^=1; assert!(open_history(&key,&tampered).is_err());
        fs::remove_file(&path).unwrap(); fs::remove_dir_all(&dir).unwrap();
    }
}
