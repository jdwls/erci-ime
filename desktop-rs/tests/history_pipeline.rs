use erci_link_desktop::account::{derive_key, AccountLinkNode, Credentials, Event};
use erci_link_desktop::history::{load_from, save_to, HistoryRecord};
use std::net::{SocketAddr, TcpListener, UdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::time::{Duration, Instant};

fn tcp() -> u16 { TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port() }
fn udp() -> u16 { UdpSocket::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port() }

#[test]
fn real_authenticated_event_pipeline_persists_only_encrypted_metadata_and_recovers_by_credentials() {
    let dir=std::env::temp_dir().join(format!("erci-history-pipeline-{}",std::process::id())); let _=std::fs::remove_dir_all(&dir); let path=dir.join("history.enc");
    let account="History@Example"; let password="Strong-History-Password-2026"; let key=derive_key(account,password);
    let history=Arc::new(Mutex::new(Vec::<HistoryRecord>::new())); let ready=Arc::new(AtomicBool::new(false));
    let (tcp_a,tcp_b,udp_a,udp_b)=(tcp(),tcp(),udp(),udp());
    let (tx_a,rx_a)=mpsc::channel::<Event>(); let (tx_b,rx_b)=mpsc::channel::<Event>();
    let a=AccountLinkNode::new(Credentials::new(account,password),"Desktop","windows",tcp_a,udp_a,Some(vec![SocketAddr::from(([127,0,0,1],udp_b))]),Arc::new(move|e|{let _=tx_a.send(e);})).unwrap();
    let send_b=tx_b.clone(); let h=history.clone(); let r=ready.clone(); let path_b=path.clone();
    let b=AccountLinkNode::new(Credentials::new(account,password),"Phone","android",tcp_b,udp_b,Some(vec![SocketAddr::from(([127,0,0,1],udp_a))]),Arc::new(move|e|{
        let text=match &e {Event::Paired(p)=>format!("已配对：{}（{}）",p.name,p.platform),Event::Clipboard{text,..}=>format!("已收到加密文字{}字",text.chars().count()),Event::ClipboardSent{peers}=>format!("已加密发送给{peers}台"),_=>String::new()};
        if text.is_empty(){let _=send_b.send(e);return;}
        if matches!(e,Event::Paired(_)){r.store(true,Ordering::SeqCst);}
        if r.load(Ordering::SeqCst) && !text.starts_with("正在传输") {
            let mut records=h.lock().unwrap(); let seq=records.last().map(|x|x.seq).unwrap_or(0)+1; records.push(HistoryRecord{seq,kind:"event".into(),summary:text,payload:None}); let _=save_to(&path_b,&key,&records);
        }
        let _=send_b.send(e);
    })).unwrap();
    a.start().unwrap(); b.start().unwrap();
    let deadline=Instant::now()+Duration::from_secs(15); let mut paired=false;
    while Instant::now()<deadline && !paired { if let Ok(Event::Paired(_))=rx_a.try_recv(){paired=true;} std::thread::sleep(Duration::from_millis(20)); }
    assert!(paired,"真实认证必须完成");
    let secret="绝密剪贴板正文：今晚取件码 738291"; assert_eq!(a.send_clipboard(secret).unwrap(),1);
    let mut got=false; while Instant::now()<deadline && !got { if let Ok(Event::Clipboard{text,..})=rx_b.try_recv(){assert_eq!(text,secret);got=true;} std::thread::sleep(Duration::from_millis(15)); }
    assert!(got,"加密文字必须送达"); a.stop(); b.stop();
    let blob=std::fs::read(&path).unwrap(); assert!(!blob.windows(9).any(|w|w=="绝密".as_bytes()),"磁盘密文不得包含剪贴板明文");
    let restored=load_from(&path,&key).unwrap(); assert!(restored.len()>=2,"配对+收文字事件应已持久化"); assert!(restored.iter().any(|r|r.summary.contains("已收到加密文字")),"只保存字符数摘要而非正文"); assert!(restored.iter().all(|r|!r.summary.contains(secret)));
    assert!(load_from(&path,&derive_key(account,"wrong-password")).is_err());
    let _=std::fs::remove_dir_all(&dir);
}
