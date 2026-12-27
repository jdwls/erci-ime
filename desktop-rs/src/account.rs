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
use std::io::{BufRead, BufReader, Write};
use std::net::{Ipv4Addr, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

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
pub const MAX_CLIPBOARD_BYTES: usize = 64 * 1024;

/// 应用层加密：账号派生密钥 + 每次独立96位nonce + AES-256-GCM。
/// AAD绑定方向类别与发送设备ID，密文/标签/元数据任一篡改都会认证失败。
pub fn seal(kind: &str, from: &str, key: &[u8; 32], plaintext: &[u8]) -> Result<(String, String), String> {
    if plaintext.len() > MAX_CLIPBOARD_BYTES { return Err("消息超过64KiB限制".into()); }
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
    if data.len() > MAX_CLIPBOARD_BYTES + 32 { return Err("密文超过限制".into()); }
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
            key, peers: Arc::new(Mutex::new(HashMap::new())), writers: Arc::new(Mutex::new(HashMap::new())), on_event })
    }
    pub fn peer_count(&self) -> usize { self.peers.lock().map(|m| m.len()).unwrap_or(0) }
    pub fn device_id(&self) -> &str { &self.device_id }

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
        (self.on_event)(Event::Listening { tcp_port: actual_tcp, udp_port: actual_udp, device_id: self.device_id.clone() });
        // 服务端 accept
        { let srv_event=event.clone(); let srv_running=running.clone(); let srv_peers=peers.clone(); let srv_writers=writers.clone(); let srv_me=device_id.clone();
          let srv_account=account.clone(); let srv_name=name.clone(); let srv_platform=platform.clone();
          thread::spawn(move || {
              while srv_running.load(Ordering::SeqCst) {
                  match listener.accept() {
                      Ok((stream, addr)) => { let _=stream.set_nonblocking(false); let key=key; let account=srv_account.clone(); let me=srv_me.clone(); let name=srv_name.clone(); let platform=srv_platform.clone(); let event=srv_event.clone(); let peers=srv_peers.clone(); let running=srv_running.clone(); let writers=srv_writers.clone();
                          thread::spawn(move || { let _=handle_server(stream, &addr.ip().to_string(), &account, &key, &me, &name, &platform, &running, &peers, &writers, &event); }); }
                      Err(e) if e.kind()==std::io::ErrorKind::WouldBlock => thread::sleep(Duration::from_millis(15)),
                      Err(_) => break,
                  }
              }
          });
        }
        if let Some(sock) = udp {
            let sock = Arc::new(sock);
            // UDP发现：只比较账号标签，只有设备ID字典序较小的一方拨号。
            { let sock=sock.clone(); let running=running.clone(); let event=event.clone(); let peers=peers.clone(); let me=device_id.clone(); let account=account.clone(); let tcp=actual_tcp; let name=name.clone(); let platform=platform.clone(); let writers=writers.clone();
              thread::spawn(move || {
                  let mut buf=[0u8;1024];
                  while running.load(Ordering::SeqCst) {
                      match sock.recv_from(&mut buf) {
                          Ok((n,from)) => { let text=String::from_utf8_lossy(&buf[..n]); let parts:Vec<&str>=text.split('|').collect();
                              if parts.len()!=8 || parts[0]!=MAGIC || parts[1]!="1" || parts[2]!=account_tag(&account) || parts[3]==me || me.as_str()>=parts[3] { continue; }
                              if let Ok(port)=parts[6].parse::<u16>() { let host=from.ip().to_string(); if peers.lock().map(|p|p.contains_key(parts[3])).unwrap_or(false){continue;}
                                  let dial_event=event.clone(); let dial_peers=peers.clone(); let dial_key=key; let dial_account=account.clone(); let dial_me=me.clone(); let dial_name=name.clone(); let dial_platform=platform.clone(); let dial_tcp=tcp; let dial_running=running.clone(); let dial_writers=writers.clone();
                                  let _=dial_tcp;
                                  thread::spawn(move || { let _=connect_client(&host, port, &dial_account, &dial_key, &dial_me, &dial_name, &dial_platform, &dial_running, &dial_peers, &dial_writers, &dial_event); });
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
        let (nonce,cipher)=seal("clipboard",self.device_id(),&self.key,&payload)?;
        let mut line=serde_json::to_string(&E2eEnvelope{v:1,kind:"clipboard".into(),from:self.device_id.clone(),nonce,cipher}).map_err(|e|e.to_string())?;
        line.push('\n');
        let mut map=self.writers.lock().map_err(|_|"会话列表不可用".to_string())?;
        let mut sent=0usize; let mut dead=vec![];
        for (id,w) in map.iter_mut() {
            if w.write_all(line.as_bytes()).and_then(|_| w.flush()).is_ok(){sent+=1;}else{dead.push(id.clone());}
        }
        for id in dead {map.remove(&id);}
        if sent==0{return Err("没有已配对在线设备".into());}
        (self.on_event)(Event::ClipboardSent{peers:sent});
        Ok(sent)
    }

    pub fn stop(&self) { self.running.store(false, Ordering::SeqCst); }
    pub fn peers_snapshot(&self) -> Vec<Peer> { self.peers.lock().map(|m|m.values().cloned().collect()).unwrap_or_default() }
    pub fn password_len(&self) -> usize { self.password.chars().count() }
}

#[allow(clippy::too_many_arguments)]
fn handle_server(mut stream: TcpStream, host: &str, account: &str, key: &[u8;32], me: &str, name: &str, platform: &str,
                 running: &AtomicBool, peers: &Arc<Mutex<HashMap<String,Peer>>>, writers: &Arc<Mutex<HashMap<String,TcpStream>>>, event: &Arc<dyn Fn(Event)+Send+Sync>) -> Result<(), String> {
    stream.set_read_timeout(Some(Duration::from_secs(10))).ok();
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
    hold(peer,reader,stream,key,running,peers,writers,event);
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn connect_client(host:&str,port:u16,account:&str,key:&[u8;32],me:&str,name:&str,platform:&str,
                  running:&AtomicBool,peers:&Arc<Mutex<HashMap<String,Peer>>>,writers:&Arc<Mutex<HashMap<String,TcpStream>>>,event:&Arc<dyn Fn(Event)+Send+Sync>) -> Result<(),String> {
    let socket_addr=format!("{host}:{port}").parse::<SocketAddr>().map_err(|e|e.to_string())?;
    let mut stream=TcpStream::connect_timeout(&socket_addr,Duration::from_millis(2500)).map_err(|e|e.to_string())?;
    stream.set_read_timeout(Some(Duration::from_secs(10))).ok();
    let reader_stream=stream.try_clone().map_err(|e|e.to_string())?;
    let mut reader=BufReader::new(reader_stream);
    let client_nonce=nonce();
    send_json(&mut stream,&Hello{v:ACCOUNT_LINK_VERSION,role:"client".into(),device_id:me.into(),name:name.into(),platform:platform.into(),account:account.into(),nonce:client_nonce.clone()})?;
    let mut challenge_line=String::new(); reader.read_line(&mut challenge_line).map_err(|e|e.to_string())?;
    let challenge:Challenge=serde_json::from_str(&challenge_line).map_err(|_|{(event)(Event::AuthenticationFailed(host.into()));"auth".to_string()})?;
    if challenge.v!=ACCOUNT_LINK_VERSION { return Err("version".into()); }
    send_json(&mut stream,&ProofWire{account:account.into(),proof:proof(key,"client",account,&client_nonce,&challenge.nonce,me,&challenge.device_id)})?;
    let mut accept_line=String::new(); reader.read_line(&mut accept_line).map_err(|e|e.to_string())?;
    let accept:AcceptWire=serde_json::from_str(&accept_line).map_err(|_|{(event)(Event::AuthenticationFailed(host.into()));"auth".to_string()})?;
    let expected=proof(key,"server",account,&client_nonce,&challenge.nonce,me,&challenge.device_id);
    if !constant_time(accept.proof.as_bytes(),expected.as_bytes()) { (event)(Event::AuthenticationFailed(host.into())); return Err("auth".into()); }
    let peer=Peer{device_id:challenge.device_id,name:challenge.name.chars().take(64).collect(),platform:challenge.platform.chars().take(24).collect(),host:host.into(),paired_at_ms:now_ms()};
    hold(peer,reader,stream,key,running,peers,writers,event);
    Ok(())
}

fn hold(peer:Peer, mut reader:BufReader<TcpStream>, stream:TcpStream, key:&[u8;32], running:&AtomicBool, peers:&Arc<Mutex<HashMap<String,Peer>>>, writers:&Arc<Mutex<HashMap<String,TcpStream>>>, event:&Arc<dyn Fn(Event)+Send+Sync>) {
    if !running.load(Ordering::SeqCst){return;}
    if let Ok(mut map)=peers.lock(){map.insert(peer.device_id.clone(),peer.clone());}
    if let Ok(mut map)=writers.lock(){ if let Ok(w)=stream.try_clone(){map.insert(peer.device_id.clone(),w);} }
    (event)(Event::Paired(peer.clone()));
    reader.get_ref().set_read_timeout(Some(Duration::from_millis(500))).ok();
    let mut line=String::new();
    while running.load(Ordering::SeqCst) {
        line.clear();
        match reader.read_line(&mut line) {
            Ok(0)=>break,
            Ok(_)=> {
                if line.len()>256*1024 { (event)(Event::Error("密文帧超过限制".into())); break; }
                let Ok(env)=serde_json::from_str::<E2eEnvelope>(&line) else { continue };
                if env.v!=ACCOUNT_LINK_VERSION || env.kind!="clipboard" || env.from!=peer.device_id { continue; }
                match open(&env.kind,&env.from,key,&env.nonce,&env.cipher) {
                    Ok(bytes)=> match serde_json::from_slice::<ClipboardPayload>(&bytes) {
                        Ok(payload) if payload.kind=="clipboard" && bytes.len()<=MAX_CLIPBOARD_BYTES => (event)(Event::Clipboard{from_id:env.from,text:payload.text}),
                        _=> (event)(Event::Error("收到无效加密消息".into())),
                    },
                    Err(_)=> (event)(Event::Error("密文认证失败，消息已丢弃".into())),
                }
            }
            Err(e) if e.kind()==std::io::ErrorKind::WouldBlock || e.kind()==std::io::ErrorKind::TimedOut=>{},
            Err(_)=>break,
        }
    }
    if let Ok(mut map)=writers.lock(){map.remove(&peer.device_id);}
    if let Ok(mut map)=peers.lock(){map.remove(&peer.device_id);}
    drop(stream);
    (event)(Event::Disconnected(peer.device_id));
}
fn send_json<T:Serialize>(stream:&mut TcpStream, value:&T)->Result<(),String>{ let mut s=serde_json::to_string(value).map_err(|e|e.to_string())?;s.push('\n');stream.write_all(s.as_bytes()).map_err(|e|e.to_string())?;stream.flush().map_err(|e|e.to_string()) }
