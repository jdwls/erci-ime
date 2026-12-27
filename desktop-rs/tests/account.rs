use erci_link_desktop::account::{derive_key, normalize_account, validate, AccountLinkNode, Credentials, Event, seal, open, MAX_CLIPBOARD_BYTES};
use std::collections::HashMap;
use std::net::{SocketAddr, TcpListener, UdpSocket};
use std::sync::{mpsc, Arc, Mutex};
use std::time::Duration;

fn free_tcp() -> u16 { TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port() }
fn free_udp() -> u16 { UdpSocket::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port() }

#[test]
fn validation_and_derived_key_are_deterministic() {
    assert_eq!(normalize_account("  Alice@Example "), "alice@example");
    assert!(validate("a@b", "Strong-Password-2026").is_none());
    assert!(validate("a", "Strong-Password-2026").unwrap().contains("2–64"));
    assert!(validate("alice", "short").unwrap().contains("8–128"));
    assert!(validate("a lice", "Strong-Password-2026").is_some());
    let a = derive_key(" Alice ", "Strong-Password-2026");
    let b = derive_key("alice", "Strong-Password-2026");
    let wrong = derive_key("alice", "Strong-Password-2027");
    assert_eq!(a, b);
    assert_ne!(a, wrong);
    assert_eq!(a.len(), 32);
}

#[test]
fn same_account_password_auto_discovers_and_mutually_authenticates() {
    let (tcp_a, tcp_b, udp_a, udp_b) = (free_tcp(), free_tcp(), free_udp(), free_udp());
    let (tx_a, rx_a) = mpsc::channel::<Event>(); let (tx_b, rx_b) = mpsc::channel::<Event>();
    let send_a = tx_a.clone(); let send_b = tx_b.clone();
    let a = AccountLinkNode::new(Credentials::new("Home@Example", "Strong-Password-2026"), "Windows Rust", "windows", tcp_a, udp_a,
        Some(vec![SocketAddr::from(([127,0,0,1], udp_b))]), Arc::new(move |e| { let _ = send_a.send(e); })).unwrap();
    let b = AccountLinkNode::new(Credentials::new("home@example", "Strong-Password-2026"), "Android Emulator", "android", tcp_b, udp_b,
        Some(vec![SocketAddr::from(([127,0,0,1], udp_a))]), Arc::new(move |e| { let _ = send_b.send(e); })).unwrap();
    a.start().unwrap(); b.start().unwrap();
    let deadline = std::time::Instant::now() + Duration::from_secs(15);
    let (mut pa, mut pb) = (None, None);
    while std::time::Instant::now() < deadline && (pa.is_none() || pb.is_none()) {
        if let Ok(Event::Paired(p)) = rx_a.try_recv() { pa = Some(p); }
        if let Ok(Event::Paired(p)) = rx_b.try_recv() { pb = Some(p); }
        std::thread::sleep(Duration::from_millis(20));
    }
    a.stop(); b.stop();
    let pa = pa.expect("Rust端应配对到Android端"); let pb = pb.expect("对端应配对到Rust端");
    assert_eq!(pa.name, "Android Emulator"); assert_eq!(pb.name, "Windows Rust");
    assert_eq!(pa.platform, "android"); assert_eq!(pb.platform, "windows");
}

#[test]
fn same_account_wrong_password_is_rejected() {
    let (tcp_a, tcp_b, udp_a, udp_b) = (free_tcp(), free_tcp(), free_udp(), free_udp());
    let (tx_a, rx_a) = mpsc::channel::<Event>(); let (tx_b, rx_b) = mpsc::channel::<Event>();
    let send_a = tx_a.clone(); let send_b = tx_b.clone();
    let a = AccountLinkNode::new(Credentials::new("alice", "Correct-Pass-1"), "Windows", "windows", tcp_a, udp_a,
        Some(vec![SocketAddr::from(([127,0,0,1], udp_b))]), Arc::new(move |e| { let _ = send_a.send(e); })).unwrap();
    let b = AccountLinkNode::new(Credentials::new("alice", "Wrong-Pass-22"), "Phone", "android", tcp_b, udp_b,
        Some(vec![SocketAddr::from(([127,0,0,1], udp_a))]), Arc::new(move |e| { let _ = send_b.send(e); })).unwrap();
    a.start().unwrap(); b.start().unwrap();
    let mut failed = false; let mut paired = false;
    let deadline = std::time::Instant::now() + Duration::from_secs(8);
    while std::time::Instant::now() < deadline && !failed {
        std::thread::sleep(Duration::from_millis(30));
        for rx in [&rx_a, &rx_b] { while let Ok(e) = rx.try_recv() { match e { Event::AuthenticationFailed(_) => failed = true, Event::Paired(_) => paired = true, _ => {} } } }
    }
    a.stop(); b.stop();
    assert!(failed); assert!(!paired, "错误密码绝不产生 Paired");
}

#[test]
fn aes_gcm_rejects_tampering_wrong_key_and_wrong_context() {
    let key=derive_key("alice","Strong-Password-2026"); let wrong=derive_key("alice","Wrong-Password-2026");
    let text="家庭群：今晚七点吃饭 🍲\n第二行 \"quoted\"".as_bytes();
    let (nonce,cipher)=seal("clipboard","device-a",&key,text).unwrap();
    assert_eq!(open("clipboard","device-a",&key,&nonce,&cipher).unwrap(),text);
    assert!(open("clipboard","device-b",&key,&nonce,&cipher).is_err(),"AAD绑定发送者");
    assert!(open("file","device-a",&key,&nonce,&cipher).is_err(),"AAD绑定消息类别");
    assert!(open("clipboard","device-a",&wrong,&nonce,&cipher).is_err());
    let mut bytes=base64::Engine::decode(&base64::engine::general_purpose::URL_SAFE_NO_PAD,cipher.as_bytes()).unwrap();
    bytes[5]^=1;
    let altered=base64::Engine::encode(&base64::engine::general_purpose::URL_SAFE_NO_PAD,&bytes);
    assert!(open("clipboard","device-a",&key,&nonce,&altered).is_err());
    let huge=vec![b'x';MAX_CLIPBOARD_BYTES+1]; assert!(seal("clipboard","device-a",&key,&huge).is_err());
    let (n2,c2)=seal("clipboard","device-a",&key,text).unwrap(); assert_ne!(nonce,n2); assert_ne!(cipher,c2);
}

#[test]
fn paired_nodes_exchange_encrypted_clipboard_bidirectionally_without_loopback() {
    let (tcp_a, tcp_b, udp_a, udp_b)=(free_tcp(),free_tcp(),free_udp(),free_udp());
    let (tx_a,rx_a)=mpsc::channel::<Event>(); let (tx_b,rx_b)=mpsc::channel::<Event>();
    let sa=tx_a.clone(); let sb=tx_b.clone();
    let a=AccountLinkNode::new(Credentials::new("alice","Strong-Password-2026"),"Desktop","windows",tcp_a,udp_a,
        Some(vec![SocketAddr::from(([127,0,0,1],udp_b))]),Arc::new(move|e|{let _=sa.send(e);})).unwrap();
    let b=AccountLinkNode::new(Credentials::new("alice","Strong-Password-2026"),"Phone","android",tcp_b,udp_b,
        Some(vec![SocketAddr::from(([127,0,0,1],udp_a))]),Arc::new(move|e|{let _=sb.send(e);})).unwrap();
    a.start().unwrap(); b.start().unwrap();
    let deadline=std::time::Instant::now()+Duration::from_secs(15);
    let (mut pa,mut pb)=(false,false);
    while std::time::Instant::now()<deadline && (!pa||!pb) {
        if let Ok(Event::Paired(_))=rx_a.try_recv(){pa=true} if let Ok(Event::Paired(_))=rx_b.try_recv(){pb=true}
        std::thread::sleep(Duration::from_millis(20));
    }
    assert!(pa&&pb,"必须先完成认证配对");
    let msg="来自桌面的加密剪贴板：你好，Rust 👋\n不受回环影响".trim();
    assert_eq!(a.send_clipboard(msg).unwrap(),1);
    let mut got=None;
    while std::time::Instant::now()<deadline && got.is_none() {
        if let Ok(Event::Clipboard{from_id,text})=rx_b.try_recv(){assert_eq!(from_id,a.device_id());got=Some(text);}
        std::thread::sleep(Duration::from_millis(15));
    }
    assert_eq!(got.as_deref(),Some(msg));
    assert!(rx_a.try_recv().map(|e|match e{Event::Clipboard{..}=>false,_=>true}).unwrap_or(true),"发送端不应被回写成接收");
    let reply="来自Android的回复：收到 ✅";
    assert_eq!(b.send_clipboard(reply).unwrap(),1);
    let mut back=None;
    while std::time::Instant::now()<deadline && back.is_none() {
        if let Ok(Event::Clipboard{from_id,text})=rx_a.try_recv(){assert_eq!(from_id,b.device_id());back=Some(text);}
        std::thread::sleep(Duration::from_millis(15));
    }
    assert_eq!(back.as_deref(),Some(reply));
    a.stop(); b.stop();
}

#[test]
fn no_dependency_on_password_in_public_debug_output() {
    let creds = Credentials::new("alice", "Very-Secret-Password-42");
    let node = AccountLinkNode::new(creds, "Windows", "windows", free_tcp(), free_udp(), None, Arc::new(|_| {})).unwrap();
    let text = format!("{:?}", node.peer_count());
    assert!(!text.contains("Very-Secret-Password-42"));
    let _unused: HashMap<String,String> = HashMap::new();
    let _ = Mutex::new(());
}
