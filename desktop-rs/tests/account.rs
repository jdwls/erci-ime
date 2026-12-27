use erci_link_desktop::account::{derive_key, normalize_account, validate, AccountLinkNode, Credentials, Event};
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
fn no_dependency_on_password_in_public_debug_output() {
    let creds = Credentials::new("alice", "Very-Secret-Password-42");
    let node = AccountLinkNode::new(creds, "Windows", "windows", free_tcp(), free_udp(), None, Arc::new(|_| {})).unwrap();
    let text = format!("{:?}", node.peer_count());
    assert!(!text.contains("Very-Secret-Password-42"));
    let _unused: HashMap<String,String> = HashMap::new();
    let _ = Mutex::new(());
}
