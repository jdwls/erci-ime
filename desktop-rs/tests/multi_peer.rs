//! 独立二进制运行三节点拓扑，避免与 file_transfer 的并行临时端口分配互相干扰。
use erci_link_desktop::account::{AccountLinkNode, Credentials, Event};
use std::fs;
use std::net::{SocketAddr, TcpListener, UdpSocket};
use std::path::PathBuf;
use std::sync::{mpsc, Arc};
use std::time::{Duration, Instant};

fn free_tcp() -> u16 { TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port() }
fn free_udp() -> u16 { UdpSocket::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port() }
fn wait_received(rx:&mpsc::Receiver<Event>)->PathBuf {
    let until=Instant::now()+Duration::from_secs(25);
    while Instant::now()<until {
        match rx.recv_timeout(Duration::from_millis(200)) {
            Ok(Event::FileReceived{path,..})=>return PathBuf::from(path),
            Ok(Event::FileError{message,..})=>panic!("接收错误：{message}"),
            _=>{}
        }
    }
    panic!("文件接收超时");
}

#[test]
fn default_file_send_reaches_all_authenticated_online_devices() {
    let root=PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("target-msvc").join("test-artifacts").join(format!("multi-peer-send-{}",std::process::id()));
    let _=fs::remove_dir_all(&root); let src=root.join("source"); let db=root.join("dst-b"); let dc=root.join("dst-c");
    fs::create_dir_all(&src).unwrap(); fs::create_dir_all(&db).unwrap(); fs::create_dir_all(&dc).unwrap();
    let (ta,ra)=mpsc::channel(); let (tb,rb)=mpsc::channel(); let (tc,rc)=mpsc::channel(); let sb=tb.clone(); let sc=tc.clone();
    let (tcp_a,tcp_b,tcp_c,udp_a,udp_b,udp_c)=(free_tcp(),free_tcp(),free_tcp(),free_udp(),free_udp(),free_udp());
    let creds=||Credentials::new("multi-file-test","Shared-Password-2026");
    let a=AccountLinkNode::new(creds(),"Sender","windows",tcp_a,udp_a,Some(vec![SocketAddr::from(([127,0,0,1],udp_b)),SocketAddr::from(([127,0,0,1],udp_c))]),Arc::new(move|e|{let _=ta.send(e);})).unwrap();
    let b=AccountLinkNode::new(creds(),"Phone-B","android",tcp_b,udp_b,Some(vec![SocketAddr::from(([127,0,0,1],udp_a)),SocketAddr::from(([127,0,0,1],udp_c))]),Arc::new(move|e|{let _=sb.send(e);})).unwrap().with_download_dir(db.clone());
    let c=AccountLinkNode::new(creds(),"Phone-C","android",tcp_c,udp_c,Some(vec![SocketAddr::from(([127,0,0,1],udp_a)),SocketAddr::from(([127,0,0,1],udp_b))]),Arc::new(move|e|{let _=sc.send(e);})).unwrap().with_download_dir(dc.clone());
    a.start().unwrap(); b.start().unwrap(); c.start().unwrap();
    let until=Instant::now()+Duration::from_secs(15);
    while Instant::now()<until && (a.peer_count()<2 || b.peer_count()<1 || c.peer_count()<1) { std::thread::sleep(Duration::from_millis(30)); }
    if !(a.peer_count()>=2 && b.peer_count()>=1 && c.peer_count()>=1) {
        let ea:Vec<String>=ra.try_iter().map(|e|format!("{e:?}")).collect();
        let eb:Vec<String>=rb.try_iter().map(|e|format!("{e:?}")).collect();
        let ec:Vec<String>=rc.try_iter().map(|e|format!("{e:?}")).collect();
        panic!("三端应形成多设备在线拓扑；a={} {:?} id={} events={ea:?}\nb={} {:?} id={} events={eb:?}\nc={} {:?} id={} events={ec:?}",a.peer_count(),a.peers_snapshot(),a.device_id(),b.peer_count(),b.peers_snapshot(),b.device_id(),c.peer_count(),c.peers_snapshot(),c.device_id());
    }
    let input=src.join("发到两台.bin"); let bytes:Vec<u8>=(0..1024*1024+6543).map(|i|((i*19+i/71)%251) as u8).collect(); fs::write(&input,&bytes).unwrap();
    let (tid,total,peers)=a.send_file(&input).expect("默认应发送到全部在线设备"); assert_eq!(total,bytes.len() as u64); assert_eq!(peers,2); assert!(!tid.is_empty());
    let pb=wait_received(&rb); let pc=wait_received(&rc); assert_eq!(fs::read(pb).unwrap(),bytes); assert_eq!(fs::read(pc).unwrap(),bytes);
    a.stop(); b.stop(); c.stop(); let _=fs::remove_dir_all(&root);
}
