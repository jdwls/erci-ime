//! Rust 对 Kotlin `com.erci.link.account.AccountLinkNode` 的线协议兼容实现。
//! 独立通道 TCP 47833 / UDP 48101；只做认证配对在线状态，不含剪贴板/文件正文。
use aes_gcm::{aead::{Aead, KeyInit, Payload}, Aes256Gcm, Nonce as GcmNonce};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use hmac::{Hmac, Mac};
use pbkdf2::pbkdf2_hmac;
use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::fs::{self, File};
use std::fs::OpenOptions;
use std::io::{BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::sync::mpsc;
use std::path::{Path, PathBuf};
use std::net::{Ipv4Addr, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

pub const ACCOUNT_LINK_VERSION: u32 = 1;
pub const ACCOUNT_LINK_TCP_PORT: u16 = 47833;
pub const ACCOUNT_LINK_UDP_PORT: u16 = 48101;
const MAGIC: &str = "ERCALINK_ACCOUNT";
type HmacSha256 = Hmac<Sha256>;

#[derive(Clone, Debug)]
pub struct Credentials {
    pub account: String,
    pub password: String,
}
impl Credentials {
    pub fn new(account: &str, password: &str) -> Self {
        Self { account: normalize_account(account), password: password.into() }
    }
}
pub fn normalize_account(raw: &str) -> String { raw.trim().to_lowercase() }

pub fn validate(account: &str, password: &str) -> Option<&'static str> {
    let a = normalize_account(account);
    let chars = a.chars().count();
    if !(2..=64).contains(&chars) { return Some("账号长度需为2–64个字符"); }
    if a.chars().any(|c| c.is_whitespace() || c.is_control()) { return Some("账号不能包含空格或控制字符"); }
    let pw_len = password.chars().count();
    if !(8..=128).contains(&pw_len) { return Some("密码长度需为8–128个字符"); }
    if password.chars().any(|c| c == '\n' || c == '\r' || c == '\0') { return Some("密码包含非法字符"); }
    None
}

/// 与 Kotlin PBKDF2WithHmacSHA256(盐="erci-link-account-v1|"+归一化账号, 120000, 256bit) 一致。
/// 仅用密码在本机派生密钥，不保存、不传输明文密码。
pub fn derive_key(account: &str, password: &str) -> [u8; 32] {
    let normalized = normalize_account(account);
    let salt = format!("erci-link-account-v1|{normalized}");
    let mut out = [0u8; 32];
    pbkdf2_hmac::<Sha256>(password.as_bytes(), salt.as_bytes(), 120_000, &mut out);
    out
}

pub fn account_tag(account: &str) -> String {
    let digest = Sha256::digest(format!("erci-account-tag|{}", normalize_account(account)).as_bytes());
    hex(&digest)[..20].to_string()
}

pub fn proof(key: &[u8; 32], role: &str, account: &str, client_nonce: &str, server_nonce: &str, client_id: &str, server_id: &str) -> String {
    let mut mac = <HmacSha256 as Mac>::new_from_slice(key).expect("HMAC key");
    let message = format!("erci-link-account-auth-v1|{role}|{}|{client_nonce}|{server_nonce}|{client_id}|{server_id}", normalize_account(account));
    mac.update(message.as_bytes());
    URL_SAFE_NO_PAD.encode(mac.finalize().into_bytes())
}

fn constant_time(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() { return false; }
    a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}
fn nonce() -> String { let mut b = [0u8; 32]; OsRng.fill_bytes(&mut b); URL_SAFE_NO_PAD.encode(b) }
fn hex(bytes: &[u8]) -> String { bytes.iter().map(|b| format!("{b:02x}")).collect() }
fn now_ms() -> u128 { SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_millis() }

#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct Peer { pub device_id: String, pub name: String, pub platform: String, pub host: String, pub paired_at_ms: u128 }

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Event {
    Listening { tcp_port: u16, udp_port: u16, device_id: String },
    Paired(Peer),
    Clipboard { from_id: String, text: String },
    ClipboardSent { peers: usize },
    FileOffer { from_id: String, transfer_id: String, name: String, size: u64 },
    FileProgress { from_id: String, transfer_id: String, name: String, received: u64, total: u64 },
    FileReceived { from_id: String, transfer_id: String, name: String, path: String, bytes: u64 },
    FileSent { transfer_id: String, name: String, bytes: u64, peers: usize },
    FileError { transfer_id: String, message: String },
    AuthenticationFailed(String),
    Disconnected(String),
    Error(String),
}

#[derive(Serialize, Deserialize)]
struct Hello { #[serde(default = "default_version")] v: u32, role: String, #[serde(rename = "deviceId")] device_id: String, name: String, platform: String, account: String, nonce: String }
#[derive(Serialize, Deserialize)]
struct Challenge { #[serde(default = "default_version")] v: u32, #[serde(rename = "deviceId")] device_id: String, name: String, platform: String, nonce: String }
#[derive(Serialize, Deserialize)]
struct ProofWire { account: String, proof: String }
#[derive(Serialize, Deserialize)]
struct AcceptWire { proof: String }
#[derive(Serialize, Deserialize)]
struct FailWire { code: String }
#[derive(Serialize, Deserialize)]
struct E2eEnvelope { #[serde(default = "default_version")] v: u32, kind: String, from: String, nonce: String, cipher: String }
#[derive(Serialize, Deserialize)]
struct ClipboardPayload { #[serde(rename = "type")] kind: String, text: String }
#[derive(Serialize, Deserialize)]
struct FileOfferPayload { #[serde(rename = "type")] kind: String, transfer_id: String, name: String, size: u64, sha256: String, #[serde(default)] chunk_bytes: Option<u32> }
#[derive(Serialize, Deserialize)]
struct FileChunkPayload { #[serde(rename = "type")] kind: String, transfer_id: String, index: u32, offset: u64, data: String }
#[derive(Serialize, Deserialize)]
struct FileAckPayload { #[serde(rename = "type")] kind: String, transfer_id: String, offset: u64, #[serde(default)] chunk_bytes: Option<u32> }
fn ack_key(peer_id:&str, transfer_id:&str) -> String { format!("{peer_id}|{transfer_id}") }
pub fn file_transfer_id(name:&str,size:u64,sha256:&str) -> String { let d=Sha256::digest(format!("erci-file-v1|{name}|{size}|{}",sha256.to_ascii_lowercase()).as_bytes()); hex(&d[..16]) }
struct IncomingFile { temp: PathBuf, file: File, name: String, size: u64, sha256: String, received: u64, next_index: u32, hasher: Sha256, chunk_bytes: usize }
fn valid_transfer_id(id: &str) -> bool { id.len()==32 && id.bytes().all(|b| b.is_ascii_hexdigit()) }
pub fn safe_file_name(name: &str) -> Option<String> {
    if name.is_empty() || name.len()>180 || name=="." || name==".." || name.contains('/') || name.contains('\\') || name.contains('\0') || name.contains(':') { return None; }
    if name.chars().any(|c| c.is_control()) { return None; }
    Some(name.into())
}
pub const MAX_CLIPBOARD_BYTES: usize = 64 * 1024;
pub const FILE_CHUNK_BYTES: usize = 1024 * 1024;
/// v0.1.71：新端协商4MiB分块；旧端无ACK能力时自动退回1MiB兼容线格式。
pub const PREFERRED_CHUNK_BYTES: usize = 4 * 1024 * 1024;
pub const MAX_FILE_BYTES: u64 = 4_u64 * 1024 * 1024 * 1024;
const MAX_ENVELOPE_BYTES: usize = 2 * 1024 * 1024;

/// 应用层加密：账号派生密钥 + 每次独立96位nonce + AES-256-GCM。
/// AAD绑定方向类别与发送设备ID，密文/标签/元数据任一篡改都会认证失败。
pub fn seal(kind: &str, from: &str, key: &[u8; 32], plaintext: &[u8]) -> Result<(String, String), String> {
    if plaintext.len() > MAX_ENVELOPE_BYTES { return Err("单条加密消息超过限制".into()); }
    let mut nonce = [0u8; 12]; OsRng.fill_bytes(&mut nonce);
    let aad = format!("erci-link-e2e-v1|{kind}|{from}");
    let cipher = Aes256Gcm::new_from_slice(key).map_err(|_| "密钥初始化失败".to_string())?;
    let enc = cipher.encrypt(GcmNonce::from_slice(&nonce), Payload { msg: plaintext, aad: aad.as_bytes() }).map_err(|_| "加密失败".to_string())?;
    Ok((URL_SAFE_NO_PAD.encode(nonce), URL_SAFE_NO_PAD.encode(enc)))
}
pub fn open(kind: &str, from: &str, key: &[u8; 32], nonce_b64: &str, cipher_b64: &str) -> Result<Vec<u8>, String> {
    let nonce = URL_SAFE_NO_PAD.decode(nonce_b64).map_err(|_| "nonce格式错误".to_string())?;
    if nonce.len() != 12 { return Err("nonce长度错误".into()); }
    let data = URL_SAFE_NO_PAD.decode(cipher_b64).map_err(|_| "密文格式错误".to_string())?;
    if data.len() > MAX_ENVELOPE_BYTES + 32 { return Err("密文超过限制".into()); }
    let aad = format!("erci-link-e2e-v1|{kind}|{from}");
    let cipher = Aes256Gcm::new_from_slice(key).map_err(|_| "密钥初始化失败".to_string())?;
    cipher.decrypt(GcmNonce::from_slice(&nonce), Payload { msg: &data, aad: aad.as_bytes() }).map_err(|_| "认证失败：密文被篡改或密钥不匹配".to_string())
}
fn default_version() -> u32 { ACCOUNT_LINK_VERSION }

pub struct AccountLinkNode {
    account: String,
    password: String,
    device_id: String,
    name: String,
    platform: String,
    tcp_port: u16,
    udp_port: u16,
    /// 测试/显式指定接收方；默认通过UDP广播发现。
    announce_targets: Option<Vec<SocketAddr>>,
    running: Arc<AtomicBool>,
    key: [u8; 32],
    peers: Arc<Mutex<HashMap<String, Peer>>>,
    writers: Arc<Mutex<HashMap<String, TcpStream>>>,
    file_acks: Arc<Mutex<HashMap<String, mpsc::Sender<FileAckPayload>>>>,
    /// 仅取消当前单线程发送；每个分块前协作检查，保留接收端.erci-part供续传。
    file_cancel: Arc<AtomicBool>,
    download_dir: Option<PathBuf>,
    on_event: Arc<dyn Fn(Event) + Send + Sync>,
}

impl AccountLinkNode {
    pub fn new(creds: Credentials, name: &str, platform: &str, tcp_port: u16, udp_port: u16,
               announce_targets: Option<Vec<SocketAddr>>, on_event: Arc<dyn Fn(Event) + Send + Sync>) -> Result<Self, String> {
        if let Some(err) = validate(&creds.account, &creds.password) { return Err(err.into()); }
        let mut random_id = [0u8; 16]; OsRng.fill_bytes(&mut random_id);
        random_id[6] = (random_id[6] & 0x0f) | 0x40; random_id[8] = (random_id[8] & 0x3f) | 0x80;
        let h = hex(&random_id);
        let device_id = format!("{}-{}-{}-{}-{}", &h[0..8], &h[8..12], &h[12..16], &h[16..20], &h[20..32]);
        let key = derive_key(&creds.account, &creds.password);
        Ok(Self { account: creds.account, password: creds.password, device_id, name: name.chars().take(64).collect(),
            platform: platform.chars().take(24).collect(), tcp_port, udp_port, announce_targets, running: Arc::new(AtomicBool::new(false)),
            key, peers: Arc::new(Mutex::new(HashMap::new())), writers: Arc::new(Mutex::new(HashMap::new())), file_acks: Arc::new(Mutex::new(HashMap::new())), file_cancel: Arc::new(AtomicBool::new(false)), download_dir: None, on_event })
    }
    /// 指定接收文件目录；未指定时拒绝入站文件，不落盘。
    pub fn with_download_dir(mut self, dir: PathBuf) -> Self { self.download_dir=Some(dir); self }
    /// 当前保留待续传的隐藏临时文件数量（供状态/测试，不返回文件内容）。
    pub fn pending_part_count(&self) -> usize { self.download_dir.as_ref().map(|d| fs::read_dir(d).map(|rd| rd.filter_map(|e|e.ok()).filter(|e|e.file_name().to_string_lossy().ends_with(".erci-part")).count()).unwrap_or(0)).unwrap_or(0) }
    pub fn peer_count(&self) -> usize { self.peers.lock().map(|m| m.len()).unwrap_or(0) }
    pub fn device_id(&self) -> &str { &self.device_id }

    /// 显式拨号到指定主机端口（真实局域网广播不可达时的兜底/诊断入口）。
    /// 仍执行完整双向HMAC挑战与账号密码校验，不跳过证书证明；失败通过 Event::AuthenticationFailed 报告。
    pub fn dial_manual(&self, host: &str, port: u16) -> Result<(), String> {
        if !self.running.load(Ordering::SeqCst) { return Err("自动配对未开启".into()); }
        // 手动连接是长时间保活的会话，必须后台拨号；返回成功仅表示已提交连接任务，结果由 Paired/AuthenticationFailed/Error 事件报告。
        let host=host.to_string(); let account=self.account.clone(); let key=self.key; let device_id=self.device_id.clone();
        let name=self.name.clone(); let platform=self.platform.clone(); let running=self.running.clone(); let peers=self.peers.clone();
        let writers=self.writers.clone(); let download_dir=self.download_dir.clone(); let file_acks=self.file_acks.clone(); let event=self.on_event.clone();
        std::thread::Builder::new().name("erci-account-manual-dial".into()).spawn(move|| {
            let reporter=event.clone();
            if let Err(e)=connect_client(&host,port,&account,&key,&device_id,&name,&platform,&running,&peers,&writers,download_dir,file_acks,&event) {
                if !e.contains("auth") && !e.contains("proof") && !e.contains("accept") { reporter(Event::Error(format!("手动连接未成功：{e}"))); }
            }
        }).map_err(|e|format!("无法启动手动连接线程：{e}"))?;
        Ok(())
    }

    pub fn start(&self) -> Result<(), String> {
        if self.running.swap(true, Ordering::SeqCst) { return Err("自动配对已在运行".into()); }
        let listener = match TcpListener::bind(("0.0.0.0", self.tcp_port)) {
            Ok(l) => l,
            Err(e) => { self.running.store(false, Ordering::SeqCst); return Err(format!("启动失败：{e}")); }
        };
        listener.set_nonblocking(true).map_err(|e| { self.running.store(false, Ordering::SeqCst); e.to_string() })?;
        let udp = UdpSocket::bind(("0.0.0.0", self.udp_port)).ok();
        if let Some(u) = &udp { let _ = u.set_broadcast(true); }
        let actual_tcp = listener.local_addr().map(|a| a.port()).unwrap_or(self.tcp_port);
        let actual_udp = udp.as_ref().and_then(|u| u.local_addr().ok()).map(|a| a.port()).unwrap_or(0);
        let key = self.key; let account = self.account.clone(); let device_id = self.device_id.clone();
        let name = self.name.clone(); let platform = self.platform.clone(); let running = self.running.clone();
        let event = self.on_event.clone();
        let peers = self.peers.clone();
        let writers = self.writers.clone();
        let download_dir = self.download_dir.clone();
        let file_acks = self.file_acks.clone();
        (self.on_event)(Event::Listening { tcp_port: actual_tcp, udp_port: actual_udp, device_id: self.device_id.clone() });
        // 服务端 accept
        { let srv_event=event.clone(); let srv_running=running.clone(); let srv_peers=peers.clone(); let srv_writers=writers.clone(); let srv_download_dir=download_dir.clone(); let srv_acks=file_acks.clone(); let srv_me=device_id.clone();
          let srv_account=account.clone(); let srv_name=name.clone(); let srv_platform=platform.clone();
          thread::spawn(move || {
              while srv_running.load(Ordering::SeqCst) {
                  match listener.accept() {
                      Ok((stream, addr)) => { let _=stream.set_nonblocking(false); let key=key; let account=srv_account.clone(); let me=srv_me.clone(); let name=srv_name.clone(); let platform=srv_platform.clone(); let event=srv_event.clone(); let peers=srv_peers.clone(); let running=srv_running.clone(); let writers=srv_writers.clone(); let download_dir=srv_download_dir.clone(); let acks=srv_acks.clone();
                          thread::spawn(move || { let _=handle_server(stream, &addr.ip().to_string(), &account, &key, &me, &name, &platform, &running, &peers, &writers, download_dir, acks, &event); }); }
                      Err(e) if e.kind()==std::io::ErrorKind::WouldBlock => thread::sleep(Duration::from_millis(15)),
                      Err(_) => break,
                  }
              }
          });
        }
        if let Some(sock) = udp {
            let sock = Arc::new(sock);
            // UDP发现：只比较账号标签，只有设备ID字典序较小的一方拨号。
            { let sock=sock.clone(); let running=running.clone(); let event=event.clone(); let peers=peers.clone(); let me=device_id.clone(); let account=account.clone(); let tcp=actual_tcp; let name=name.clone(); let platform=platform.clone(); let writers=writers.clone(); let file_acks=file_acks.clone();
              thread::spawn(move || {
                  let mut buf=[0u8;1024];
                  while running.load(Ordering::SeqCst) {
                      match sock.recv_from(&mut buf) {
                          Ok((n,from)) => { let text=String::from_utf8_lossy(&buf[..n]); let parts:Vec<&str>=text.split('|').collect();
                              if parts.len()!=8 || parts[0]!=MAGIC || parts[1]!="1" || parts[2]!=account_tag(&account) || parts[3]==me || me.as_str()>=parts[3] { continue; }
                              if let Ok(port)=parts[6].parse::<u16>() { let host=from.ip().to_string(); if peers.lock().map(|p|p.contains_key(parts[3])).unwrap_or(false){continue;}
                                  let dial_event=event.clone(); let dial_peers=peers.clone(); let dial_key=key; let dial_account=account.clone(); let dial_me=me.clone(); let dial_name=name.clone(); let dial_platform=platform.clone(); let dial_tcp=tcp; let dial_running=running.clone(); let dial_writers=writers.clone(); let dial_download_dir=download_dir.clone(); let dial_acks=file_acks.clone();
                                  let _=dial_tcp;
                                  thread::spawn(move || {
                                      if let Err(e)=connect_client(&host, port, &dial_account, &dial_key, &dial_me, &dial_name, &dial_platform, &dial_running, &dial_peers, &dial_writers, dial_download_dir, dial_acks, &dial_event) {
                                          // 仅上报错误类别/短原因，不泄露密钥或内容；失败后仍由周期公告继续重试。
                                          (dial_event)(Event::Error(format!("发现设备后拨号未完成：{e}")));
                                      }
                                  });
                              }
                          }
                          Err(e) if e.kind()==std::io::ErrorKind::WouldBlock || e.kind()==std::io::ErrorKind::TimedOut => thread::sleep(Duration::from_millis(20)),
                          Err(_) => break,
                      }
                  }
              });
            }
            // 周期公告
            { let sock=sock.clone(); let running=running.clone(); let account=account.clone(); let me=device_id.clone(); let name=name.clone(); let platform=platform.clone(); let targets=self.announce_targets.clone();
              thread::spawn(move || {
                  let encoded_name: String = name.chars().map(|c| if c.is_ascii_alphanumeric() {' '} else { c }).collect();
                  let _=encoded_name;
                  let payload=format!("{MAGIC}|1|{}|{me}|{}|{}|{}|{}", account_tag(&account), name.replace('|'," "), platform, actual_tcp, me);
                  let targets = targets.unwrap_or_else(|| vec![SocketAddr::from((Ipv4Addr::BROADCAST, ACCOUNT_LINK_UDP_PORT))]);
                  while running.load(Ordering::SeqCst) {
                      for target in &targets { let _=sock.send_to(payload.as_bytes(), target); }
                      thread::sleep(Duration::from_secs(1));
                  }
              });
            }
        }
        Ok(())
    }
    /// 仅向已经通过双向HMAC认证的在线设备发送剪贴板文字。应用层AES-GCM加密。
    pub fn send_clipboard(&self, text: &str) -> Result<usize, String> {
        if !self.running.load(Ordering::SeqCst) { return Err("自动配对未开启".into()); }
        if text.is_empty() { return Err("剪贴板文字为空".into()); }
        if text.len() > MAX_CLIPBOARD_BYTES { return Err("文字超过64KiB限制".into()); }
        let payload=serde_json::to_vec(&ClipboardPayload{kind:"clipboard".into(),text:text.into()}).map_err(|e|e.to_string())?;
        let sent=self.broadcast_encrypted("clipboard",&payload)?;
        (self.on_event)(Event::ClipboardSent{peers:sent});
        Ok(sent)
    }

    fn broadcast_encrypted(&self, kind:&str, payload:&[u8]) -> Result<usize,String> {
        if !self.running.load(Ordering::SeqCst) { return Err("自动配对未开启".into()); }
        let (nonce,cipher)=seal(kind,self.device_id(),&self.key,payload)?;
        let mut line=serde_json::to_string(&E2eEnvelope{v:1,kind:kind.into(),from:self.device_id.clone(),nonce,cipher}).map_err(|e|e.to_string())?;
        line.push('\n');
        let mut map=self.writers.lock().map_err(|_|"会话列表不可用".to_string())?;
        let mut sent=0usize; let mut dead=vec![];
        for (id,w) in map.iter_mut() { if w.write_all(line.as_bytes()).and_then(|_|w.flush()).is_ok(){sent+=1}else{dead.push(id.clone());} }
        for id in dead { map.remove(&id); }
        if sent==0 { return Err("没有已配对在线设备".into()); }
        Ok(sent)
    }

    /// 请求取消当前文件发送；不关闭连接，已写入接收端的完整分块保留供下次续传。
    pub fn cancel_file_send(&self) { self.file_cancel.store(true, Ordering::SeqCst); }

    /// 是否收到当前/最近一次发送的取消请求；GUI用它在部分设备已成功后不再重排当前文件。
    pub fn file_cancel_requested(&self) -> bool { self.file_cancel.load(Ordering::SeqCst) }

    /// 默认发送到全部已认证在线设备：顺序逐台发送，每台独立1MiB加密分块、续传确认与摘要校验。
    /// 全部失败返回Err；取消且尚未发送任何设备返回含“发送已取消”的Err；其余返回成功台数。
    pub fn send_file(&self, path:&Path) -> Result<(String,u64,usize),String> { self.send_file_targets(path, None) }

    /// v0.1.64：发送给用户明确选中的一台设备。即使只有一台也必须由调用者传入目标，不复用广播语义。
    pub fn send_file_to(&self, path:&Path, peer_id:&str) -> Result<(String,u64,usize),String> { self.send_file_targets(path, Some(peer_id)) }

    fn send_file_targets(&self, path:&Path, selected:Option<&str>) -> Result<(String,u64,usize),String> {
        if !self.running.load(Ordering::SeqCst) { return Err("自动配对未开启".into()); }
        self.file_cancel.store(false, Ordering::SeqCst);
        let meta=fs::metadata(path).map_err(|e|format!("无法读取文件：{e}"))?;
        if !meta.is_file() { return Err("只支持普通文件".into()); }
        if meta.len()==0 { return Err("空文件暂不支持".into()); }
        if meta.len()>MAX_FILE_BYTES { return Err("文件超过4GiB限制".into()); }
        let name=safe_file_name(path.file_name().and_then(|s|s.to_str()).unwrap_or("")).ok_or_else(||"文件名含非法字符".to_string())?;
        let mut source=File::open(path).map_err(|e|e.to_string())?;
        let mut hasher=Sha256::new(); let mut buf=vec![0u8;FILE_CHUNK_BYTES]; let mut total=0u64;
        loop { let n=source.read(&mut buf).map_err(|e|e.to_string())?; if n==0{break;} hasher.update(&buf[..n]); total+=n as u64; }
        if total!=meta.len() { return Err("读取期间文件大小发生变化".into()); }
        let digest=hex(&hasher.finalize());
        let transfer_id=file_transfer_id(&name,total,&digest);
        let online:Vec<String>=self.writers.lock().map_err(|_|"会话列表不可用".to_string())?.keys().cloned().collect();
        let peers:Vec<String>=match selected {
            Some(target)=>if online.iter().any(|p|p==target){vec![target.to_string()]}else{return Err("所选设备已离线，请重新选择目标设备".into())},
            None=>online,
        };
        if peers.is_empty() { return Err("没有已配对在线设备".into()); }
        // 每台设备一条并行加密流；共享取消标志，各设备独立ack与套接字，接收端线格式不变。
        let results:Vec<Result<(),String>>=std::thread::scope(|scope| {
            let handles:Vec<_>=peers.iter().map(|peer_id|{
                let peer=peer_id.clone(); let source=path.to_path_buf(); let file_name=name.clone(); let sha=digest.clone(); let tid=transfer_id.clone();
                scope.spawn(move||self.send_file_peer(&source,&peer,file_name,total,sha,tid))
            }).collect();
            handles.into_iter().map(|h|h.join().unwrap_or_else(|_|Err("发送线程异常终止".into()))).collect()
        });
        let mut sent=0usize; let mut failures=Vec::new();
        for (peer_id,outcome) in peers.iter().zip(results) {
            match outcome { Ok(())=>sent+=1, Err(e)=>failures.push(format!("{}：{e}",peer_id.chars().take(8).collect::<String>())) }
        }
        if sent==0 {
            let msg=if self.file_cancel.load(Ordering::SeqCst) { format!("发送已取消，保留临时文件供续传{}",if failures.is_empty(){"".into()}else{format!("（{}）",failures.join("；"))}) } else { format!("文件发送失败：{}",failures.join("；")) };
            return Err(msg);
        }
        (self.on_event)(Event::FileSent{transfer_id:transfer_id.clone(),name,bytes:total,peers:sent});
        Ok((transfer_id,total,sent))
    }

    #[allow(clippy::too_many_arguments)]
    fn send_file_peer(&self, path:&Path, peer_id:&str, name:String, total:u64, digest:String, transfer_id:String) -> Result<(),String> {
        let mut buf=vec![0u8;PREFERRED_CHUNK_BYTES];
        let mut source=File::open(path).map_err(|e|e.to_string())?;
        let (ack_tx,ack_rx)=mpsc::channel::<FileAckPayload>();
        // 同一文件并发发往多台时 transfer_id相同；确认队列按“对端ID|传输ID”隔离，接收端协议无需变化。
        let ack_key=ack_key(peer_id,&transfer_id);
        if let Ok(mut acks)=self.file_acks.lock(){ acks.insert(ack_key.clone(),ack_tx); }
        let offer=serde_json::to_vec(&FileOfferPayload{kind:"file_offer".into(),transfer_id:transfer_id.clone(),name:name.clone(),size:total,sha256:digest,chunk_bytes:Some(PREFERRED_CHUNK_BYTES as u32)}).map_err(|e|e.to_string())?;
        if let Err(e)=self.send_encrypted_to(&peer_id,"file_offer",&offer){
            if let Ok(mut a)=self.file_acks.lock(){a.remove(&ack_key);} (self.on_event)(Event::FileError{transfer_id,message:e.clone()}); return Err(e);
        }
        (self.on_event)(Event::FileOffer{from_id:self.device_id.clone(),transfer_id:transfer_id.clone(),name:name.clone(),size:total});
        // 等待接收端确认续传偏移；每100ms协作检查取消，避免取消后还卡在15秒等待。
        let deadline=Instant::now()+Duration::from_secs(15);
        let ack_value=loop {
            if self.file_cancel.load(Ordering::SeqCst) {
                if let Ok(mut acks)=self.file_acks.lock(){ acks.remove(&ack_key); }
                let msg="发送已取消，保留临时文件供续传".to_string(); (self.on_event)(Event::FileError{transfer_id,message:msg.clone()}); return Err(msg);
            }
            match ack_rx.recv_timeout(Duration::from_millis(100)) {
                Ok(value)=>break value,
                Err(mpsc::RecvTimeoutError::Timeout)=>if Instant::now()>=deadline {
                    if let Ok(mut a)=self.file_acks.lock(){a.remove(&ack_key);} let msg="等待接收端确认超时/已断开".to_string();(self.on_event)(Event::FileError{transfer_id,message:msg.clone()});return Err(msg);
                },
                Err(mpsc::RecvTimeoutError::Disconnected)=>{ if let Ok(mut a)=self.file_acks.lock(){a.remove(&ack_key);} let msg="等待接收端确认时连接已断开".to_string();(self.on_event)(Event::FileError{transfer_id,message:msg.clone()});return Err(msg); }
            }
        };
        let start=ack_value.offset;
        let chunk_size=match ack_value.chunk_bytes { Some(n) if n as usize == PREFERRED_CHUNK_BYTES => PREFERRED_CHUNK_BYTES, Some(n) if n as usize == FILE_CHUNK_BYTES => FILE_CHUNK_BYTES, _ => FILE_CHUNK_BYTES };
        if start>=total || start% (chunk_size as u64)!=0 { let msg="接收端续传偏移无效".to_string();(self.on_event)(Event::FileError{transfer_id,message:msg.clone()});return Err(msg); }
        source=File::open(path).map_err(|e|e.to_string())?; source.seek(SeekFrom::Start(start)).map_err(|e|e.to_string())?;
        let mut offset=start; let mut index=(start/(chunk_size as u64)) as u32;
        while offset<total {
            if self.file_cancel.load(Ordering::SeqCst) {
                let msg="发送已取消，保留临时文件供续传".to_string(); (self.on_event)(Event::FileError{transfer_id,message:msg.clone()}); return Err(msg);
            }
            let want=((total-offset).min(chunk_size as u64)) as usize;
            source.read_exact(&mut buf[..want]).map_err(|e|e.to_string())?;
            let chunk=serde_json::to_vec(&FileChunkPayload{kind:"file_chunk".into(),transfer_id:transfer_id.clone(),index,offset,data:URL_SAFE_NO_PAD.encode(&buf[..want])}).map_err(|e|e.to_string())?;
            if let Err(e)=self.send_encrypted_to(&peer_id,"file_chunk",&chunk){ (self.on_event)(Event::FileError{transfer_id,message:e.clone()}); return Err(e); }
            offset+=want as u64; index+=1;
            (self.on_event)(Event::FileProgress{from_id:self.device_id.clone(),transfer_id:transfer_id.clone(),name:name.clone(),received:offset,total});
        }
        Ok(())
    }

    fn send_encrypted_to(&self, peer_id:&str, kind:&str, payload:&[u8]) -> Result<(),String> {
        let (nonce,cipher)=seal(kind,self.device_id(),&self.key,payload)?;
        let mut line=serde_json::to_string(&E2eEnvelope{v:1,kind:kind.into(),from:self.device_id.clone(),nonce,cipher}).map_err(|e|e.to_string())?; line.push('\n');
        let mut map=self.writers.lock().map_err(|_|"会话列表不可用".to_string())?;
        let w=map.get_mut(peer_id).ok_or_else(||"接收设备已离线".to_string())?;
        w.write_all(line.as_bytes()).and_then(|_|w.flush()).map_err(|e|format!("发送失败：{e}"))
    }

    pub fn stop(&self) { self.running.store(false, Ordering::SeqCst); }
    pub fn peers_snapshot(&self) -> Vec<Peer> { self.peers.lock().map(|m|m.values().cloned().collect()).unwrap_or_default() }
    pub fn password_len(&self) -> usize { self.password.chars().count() }
}

#[allow(clippy::too_many_arguments)]
fn handle_server(mut stream: TcpStream, host: &str, account: &str, key: &[u8;32], me: &str, name: &str, platform: &str,
                 running: &AtomicBool, peers: &Arc<Mutex<HashMap<String,Peer>>>, writers: &Arc<Mutex<HashMap<String,TcpStream>>>, download_dir: Option<PathBuf>, file_acks: Arc<Mutex<HashMap<String,mpsc::Sender<FileAckPayload>>>>, event: &Arc<dyn Fn(Event)+Send+Sync>) -> Result<(), String> {
    stream.set_read_timeout(Some(Duration::from_secs(10))).ok(); stream.set_nodelay(true).ok();
    let reader_stream=stream.try_clone().map_err(|e|e.to_string())?;
    let mut reader=BufReader::new(reader_stream);
    let mut hello_line=String::new(); reader.read_line(&mut hello_line).map_err(|e|e.to_string())?;
    let hello:Hello=serde_json::from_str(&hello_line).map_err(|e|e.to_string())?;
    if hello.v!=ACCOUNT_LINK_VERSION || hello.role!="client" || hello.account!=account || hello.device_id==me || !(8..=80).contains(&hello.device_id.len()) {
        (event)(Event::AuthenticationFailed("remote".into())); let _=send_json(&mut stream,&FailWire{code:"auth_failed".into()}); return Err("auth".into());
    }
    let server_nonce=nonce();
    send_json(&mut stream,&Challenge{v:ACCOUNT_LINK_VERSION,device_id:me.into(),name:name.into(),platform:platform.into(),nonce:server_nonce.clone()})?;
    let mut proof_line=String::new(); reader.read_line(&mut proof_line).map_err(|e|e.to_string())?;
    let received:ProofWire=serde_json::from_str(&proof_line).map_err(|e|e.to_string())?;
    let expected=proof(key,"client",account,&hello.nonce,&server_nonce,&hello.device_id,me);
    if received.account!=account || !constant_time(received.proof.as_bytes(),expected.as_bytes()) {
        (event)(Event::AuthenticationFailed("remote".into())); let _=send_json(&mut stream,&FailWire{code:"auth_failed".into()}); return Err("auth".into());
    }
    send_json(&mut stream,&AcceptWire{proof:proof(key,"server",account,&hello.nonce,&server_nonce,&hello.device_id,me)})?;
    let peer=Peer{device_id:hello.device_id.clone(),name:hello.name.chars().take(64).collect(),platform:hello.platform.chars().take(24).collect(),host:host.into(),paired_at_ms:now_ms()};
    hold(peer,reader,stream,me,key,running,peers,writers,download_dir,file_acks,event);
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn connect_client(host:&str,port:u16,account:&str,key:&[u8;32],me:&str,name:&str,platform:&str,
                  running:&AtomicBool,peers:&Arc<Mutex<HashMap<String,Peer>>>,writers:&Arc<Mutex<HashMap<String,TcpStream>>>,download_dir: Option<PathBuf>, file_acks: Arc<Mutex<HashMap<String,mpsc::Sender<FileAckPayload>>>>, event:&Arc<dyn Fn(Event)+Send+Sync>) -> Result<(),String> {
    let socket_addr=format!("{host}:{port}").parse::<SocketAddr>().map_err(|e|e.to_string())?;
    let mut stream=TcpStream::connect_timeout(&socket_addr,Duration::from_millis(2500)).map_err(|e|e.to_string())?;
    stream.set_read_timeout(Some(Duration::from_secs(10))).ok(); stream.set_nodelay(true).ok();
    let reader_stream=stream.try_clone().map_err(|e|e.to_string())?;
    let mut reader=BufReader::new(reader_stream);
    let client_nonce=nonce();
    send_json(&mut stream,&Hello{v:ACCOUNT_LINK_VERSION,role:"client".into(),device_id:me.into(),name:name.into(),platform:platform.into(),account:account.into(),nonce:client_nonce.clone()})?;
    let mut challenge_line=String::new(); reader.read_line(&mut challenge_line).map_err(|e|e.to_string())?;
    let challenge:Challenge=serde_json::from_str(&challenge_line).map_err(|_|{(event)(Event::AuthenticationFailed(host.into()));"challenge_format_or_rejected".to_string()})?;
    if challenge.v!=ACCOUNT_LINK_VERSION { (event)(Event::AuthenticationFailed(host.into())); return Err("challenge_version".into()); }
    send_json(&mut stream,&ProofWire{account:account.into(),proof:proof(key,"client",account,&client_nonce,&challenge.nonce,me,&challenge.device_id)})?;
    let mut accept_line=String::new(); reader.read_line(&mut accept_line).map_err(|e|e.to_string())?;
    let accept:AcceptWire=serde_json::from_str(&accept_line).map_err(|_|{(event)(Event::AuthenticationFailed(host.into()));"accept_format_or_client_proof_rejected".to_string()})?;
    let expected=proof(key,"server",account,&client_nonce,&challenge.nonce,me,&challenge.device_id);
    if !constant_time(accept.proof.as_bytes(),expected.as_bytes()) { (event)(Event::AuthenticationFailed(host.into())); return Err("server_proof_mismatch".into()); }
    let peer=Peer{device_id:challenge.device_id,name:challenge.name.chars().take(64).collect(),platform:challenge.platform.chars().take(24).collect(),host:host.into(),paired_at_ms:now_ms()};
    hold(peer,reader,stream,me,key,running,peers,writers,download_dir,file_acks,event);
    Ok(())
}

fn hold(peer:Peer, mut reader:BufReader<TcpStream>, stream:TcpStream, local_id:&str, key:&[u8;32], running:&AtomicBool, peers:&Arc<Mutex<HashMap<String,Peer>>>, writers:&Arc<Mutex<HashMap<String,TcpStream>>>, download_dir: Option<PathBuf>, file_acks: Arc<Mutex<HashMap<String,mpsc::Sender<FileAckPayload>>>>, event:&Arc<dyn Fn(Event)+Send+Sync>) {
    let mut incoming: HashMap<String, IncomingFile> = HashMap::new();
    if !running.load(Ordering::SeqCst){return;}
    // 同一对端的并发拨号只能有一个存活会话：在写表锁内检查并插入，重复认证连接直接关闭且不发布Paired。
    let Ok(writer)=stream.try_clone() else {return;};
    if let Ok(mut map)=writers.lock() {
        if map.contains_key(&peer.device_id) { return; }
        map.insert(peer.device_id.clone(),writer);
    } else { return; }
    if let Ok(mut map)=peers.lock(){map.insert(peer.device_id.clone(),peer.clone());}
    (event)(Event::Paired(peer.clone()));
    reader.get_ref().set_read_timeout(Some(Duration::from_millis(500))).ok();
    let mut line=String::new();
    while running.load(Ordering::SeqCst) {
        line.clear();
        match reader.read_line(&mut line) {
            Ok(0)=>break,
            Ok(_)=> {
                if line.len()>MAX_ENVELOPE_BYTES+256*1024 { (event)(Event::Error("密文帧超过限制".into())); break; }
                let Ok(env)=serde_json::from_str::<E2eEnvelope>(&line) else { continue };
                if env.v!=ACCOUNT_LINK_VERSION || env.from!=peer.device_id || !matches!(env.kind.as_str(),"clipboard"|"file_offer"|"file_chunk"|"file_ack") { continue; }
                match open(&env.kind,&env.from,key,&env.nonce,&env.cipher) {
                    Ok(bytes) if env.kind=="clipboard" => match serde_json::from_slice::<ClipboardPayload>(&bytes) {
                        Ok(payload) if payload.kind=="clipboard" && bytes.len()<=MAX_CLIPBOARD_BYTES => (event)(Event::Clipboard{from_id:env.from,text:payload.text}),
                        _=> (event)(Event::Error("收到无效加密消息".into())),
                    },
                    Ok(bytes) if env.kind=="file_offer" => match serde_json::from_slice::<FileOfferPayload>(&bytes) {
                        Ok(payload) => {
                            let chosen=payload.chunk_bytes.filter(|n|*n as usize==PREFERRED_CHUNK_BYTES||*n as usize==FILE_CHUNK_BYTES);
                            if let Some((tid,offset))=receive_file_offer(&env.from,payload,&mut incoming,download_dir.as_deref(),event) {
                                let ack=FileAckPayload{kind:"file_ack".into(),transfer_id:tid,offset,chunk_bytes:Some(chosen.unwrap_or((FILE_CHUNK_BYTES as u32)))};
                                if let Err(e)=send_file_ack(local_id,key,&env.from,&ack,writers){(event)(Event::FileError{transfer_id:ack.transfer_id,message:e});}
                            }
                        },
                        Err(_)=> (event)(Event::FileError{transfer_id:"unknown".into(),message:"收到无效文件请求".into()}),
                    },
                    Ok(bytes) if env.kind=="file_ack" => if let Ok(ack)=serde_json::from_slice::<FileAckPayload>(&bytes) {
                        if ack.kind=="file_ack" && valid_transfer_id(&ack.transfer_id) { if let Ok(mut pending)=file_acks.lock(){ if let Some(tx)=pending.remove(&ack_key(&env.from,&ack.transfer_id)){let _=tx.send(ack);} } }
                    },
                    Ok(bytes) if env.kind=="file_chunk" => match serde_json::from_slice::<FileChunkPayload>(&bytes) {
                        Ok(payload) => receive_file_chunk(&env.from,payload,&mut incoming,event),
                        Err(_)=> (event)(Event::FileError{transfer_id:"unknown".into(),message:"收到无效文件分块".into()}),
                    },
                    Ok(_)=> (event)(Event::Error("收到无效加密消息".into())),
                    Err(_)=> (event)(Event::Error("密文认证失败，消息已丢弃".into())),
                }
            }
            Err(e) if e.kind()==std::io::ErrorKind::WouldBlock || e.kind()==std::io::ErrorKind::TimedOut=>{},
            Err(_)=>break,
        }
    }
    // 断线时仅 flush 并保留已验证分块边界的 .erci-part 供下次续传；已完成的临时文件早已重命名。
    for file in incoming.values_mut() { let _=file.file.flush(); }
    if let Ok(mut map)=writers.lock(){map.remove(&peer.device_id);}
    if let Ok(mut map)=peers.lock(){map.remove(&peer.device_id);}
    drop(stream);
    (event)(Event::Disconnected(peer.device_id));
}
fn unique_destination(dir:&Path, name:&str) -> PathBuf {
    let first=dir.join(name);
    if !first.exists(){return first;}
    let p=Path::new(name); let stem=p.file_stem().and_then(|s|s.to_str()).unwrap_or("file"); let ext=p.extension().and_then(|s|s.to_str());
    for i in 1..100_000u32 { let candidate=match ext {Some(e)=>format!("{stem} ({i}).{e}"),None=>format!("{stem} ({i})")}; let path=dir.join(candidate); if !path.exists(){return path;} }
    dir.join(format!("{stem}-{}",now_ms()))
}

fn send_file_ack(local_id:&str,key:&[u8;32],peer_id:&str,ack:&FileAckPayload,writers:&Arc<Mutex<HashMap<String,TcpStream>>>) -> Result<(),String> {
    let bytes=serde_json::to_vec(ack).map_err(|e|e.to_string())?; let (nonce,cipher)=seal("file_ack",local_id,key,&bytes)?;
    let mut line=serde_json::to_string(&E2eEnvelope{v:1,kind:"file_ack".into(),from:local_id.into(),nonce,cipher}).map_err(|e|e.to_string())?; line.push('\n');
    let mut map=writers.lock().map_err(|_|"会话列表不可用".to_string())?; let w=map.get_mut(peer_id).ok_or_else(||"原发送端已离线".to_string())?;
    w.write_all(line.as_bytes()).and_then(|_|w.flush()).map_err(|e|format!("发送续传确认失败：{e}"))
}

fn receive_file_offer(from:&str, payload:FileOfferPayload, incoming:&mut HashMap<String,IncomingFile>, dir:Option<&Path>, event:&Arc<dyn Fn(Event)+Send+Sync>) -> Option<(String,u64)> {
    let fail=|msg:&str| (event)(Event::FileError{transfer_id:payload.transfer_id.clone(),message:msg.into()});
    if payload.kind!="file_offer" || !valid_transfer_id(&payload.transfer_id) { fail("无效的文件请求"); return None; }
    // 同连接取消后重发：相同元数据的旧请求关闭句柄并沿用对齐临时文件；不一致的重复ID拒绝，不能覆盖进行中的接收。
    if let Some(old)=incoming.get(&payload.transfer_id) {
        if old.name!=payload.name || old.size!=payload.size || old.sha256!=payload.sha256.to_ascii_lowercase() { fail("重复的文件请求与原请求不一致"); return None; }
        incoming.remove(&payload.transfer_id);
    }
    let Some(name)=safe_file_name(&payload.name) else { fail("文件名不安全，已拒绝"); return None; };
    if payload.size==0 || payload.size>MAX_FILE_BYTES || payload.sha256.len()!=64 || !payload.sha256.bytes().all(|b|b.is_ascii_hexdigit()) { fail("文件大小或摘要无效"); return None; }
    let Some(dir)=dir else { fail("本端未配置接收目录，已拒绝"); return None; };
    if let Err(e)=fs::create_dir_all(dir) { fail(&format!("无法创建接收目录：{e}")); return None; }
    let temp=dir.join(format!(".{}.erci-part",payload.transfer_id));
    let mut hasher=Sha256::new(); let mut offset=0u64;
    let chunk_bytes=payload.chunk_bytes.filter(|n|*n as usize==PREFERRED_CHUNK_BYTES||*n as usize==FILE_CHUNK_BYTES).map(|n|n as usize).unwrap_or(FILE_CHUNK_BYTES);
    let existing_len=fs::metadata(&temp).map(|m|m.len()).unwrap_or(0);
    let aligned=(existing_len/(chunk_bytes as u64))*(chunk_bytes as u64);
    if aligned>0 && aligned<payload.size {
        let Ok(mut old)=File::open(&temp) else { fail("无法读取已有续传文件"); return None; };
        let mut buf=vec![0u8;65536]; let mut left=aligned;
        while left>0 { let want=left.min(65536) as usize; if old.read_exact(&mut buf[..want]).is_err(){fail("续传文件读取失败");return None;} hasher.update(&buf[..want]); left-=want as u64; }
        offset=aligned;
    }
    let file_result=if offset>0 {
        // Windows 的 append 模式不允许 set_len；用写权限打开后显式定位到已确认偏移再追加。
        let f=OpenOptions::new().write(true).open(&temp).and_then(|mut f| { f.set_len(offset)?; f.seek(SeekFrom::Start(offset))?; Ok(f) });
        f
    } else { File::create(&temp) };
    let file=match file_result {Ok(f)=>f,Err(e)=>{fail(&format!("无法建立临时文件：{e}"));return None;}};
    let transfer_id=payload.transfer_id.clone();
    incoming.insert(transfer_id.clone(),IncomingFile{temp,file,name:name.clone(),size:payload.size,sha256:payload.sha256.to_ascii_lowercase(),received:offset,next_index:(offset/(chunk_bytes as u64)) as u32,hasher,chunk_bytes});
    (event)(Event::FileOffer{from_id:from.into(),transfer_id:transfer_id.clone(),name:name.clone(),size:payload.size});
    (event)(Event::FileProgress{from_id:from.into(),transfer_id:transfer_id.clone(),name,received:offset,total:payload.size});
    Some((transfer_id,offset))
}

fn receive_file_chunk(from:&str, payload:FileChunkPayload, incoming:&mut HashMap<String,IncomingFile>, event:&Arc<dyn Fn(Event)+Send+Sync>) {
    let Some(state)=incoming.get_mut(&payload.transfer_id) else {(event)(Event::FileError{transfer_id:payload.transfer_id,message:"没有对应的文件请求".into()});return;};
    let reject=|incoming:&mut HashMap<String,IncomingFile>,msg:String|{
        if let Some(mut f)=incoming.remove(&payload.transfer_id){let _=f.file.flush();let _=fs::remove_file(&f.temp);}
        (event)(Event::FileError{transfer_id:payload.transfer_id.clone(),message:msg});
    };
    if payload.kind!="file_chunk" { return reject(incoming,"消息类别不匹配".into()); }
    let Ok(data)=URL_SAFE_NO_PAD.decode(payload.data.as_bytes()) else {return reject(incoming,"文件分块编码错误".into());};
    if data.is_empty() || data.len()>state.chunk_bytes || payload.index!=state.next_index || payload.offset!=state.received || state.received.saturating_add(data.len() as u64)>state.size {
        return reject(incoming,"文件分块序号/偏移不连续或超长".into());
    }
    if let Err(e)=state.file.write_all(&data).and_then(|_|state.file.flush()) {return reject(incoming,format!("写入接收文件失败：{e}"));}
    state.hasher.update(&data); state.received+=data.len() as u64; state.next_index+=1;
    (event)(Event::FileProgress{from_id:from.into(),transfer_id:payload.transfer_id.clone(),name:state.name.clone(),received:state.received,total:state.size});
    if state.received==state.size {
        let Some(mut finished)=incoming.remove(&payload.transfer_id) else{return};
        let _=finished.file.flush(); let digest=hex(&finished.hasher.clone().finalize());
        if digest!=finished.sha256 { let _=fs::remove_file(&finished.temp); (event)(Event::FileError{transfer_id:payload.transfer_id,message:"文件SHA-256校验失败，已删除临时文件".into()}); return; }
        let Some(dir)=finished.temp.parent() else{(event)(Event::FileError{transfer_id:payload.transfer_id,message:"接收目录无效".into()});return;};
        let final_path=unique_destination(dir,&finished.name);
        match fs::rename(&finished.temp,&final_path) {
            Ok(())=>(event)(Event::FileReceived{from_id:from.into(),transfer_id:payload.transfer_id,name:finished.name,path:final_path.to_string_lossy().into_owned(),bytes:finished.size}),
            Err(e)=>{let _=fs::remove_file(&finished.temp);(event)(Event::FileError{transfer_id:payload.transfer_id,message:format!("完成文件失败：{e}")});}
        }
    }
}

fn send_json<T:Serialize>(stream:&mut TcpStream, value:&T)->Result<(),String>{ let mut s=serde_json::to_string(value).map_err(|e|e.to_string())?;s.push('\n');stream.write_all(s.as_bytes()).map_err(|e|e.to_string())?;stream.flush().map_err(|e|e.to_string()) }
