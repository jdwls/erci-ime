use erci_link_desktop::account::{safe_file_name, AccountLinkNode, Credentials, Event};
use std::fs;
use std::net::{SocketAddr, TcpListener, UdpSocket};
use std::path::PathBuf;
use std::sync::{mpsc, Arc};
use std::time::{Duration, Instant};

fn free_tcp() -> u16 { TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port() }
fn free_udp() -> u16 { UdpSocket::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port() }
fn temp_case(name: &str) -> PathBuf { let p=PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("target-msvc").join("test-artifacts").join(format!("{name}-{}",std::process::id())); let _=fs::remove_dir_all(&p); fs::create_dir_all(&p).unwrap(); p }

fn pair(sender_dir:&PathBuf, receiver_dir:&PathBuf)->(AccountLinkNode,AccountLinkNode,mpsc::Receiver<Event>,mpsc::Receiver<Event>) {
    let (tcp_a,tcp_b,udp_a,udp_b)=(free_tcp(),free_tcp(),free_udp(),free_udp());
    let (ta,ra)=mpsc::channel(); let (tb,rb)=mpsc::channel(); let sa=ta.clone(); let sb=tb.clone();
    let a=AccountLinkNode::new(Credentials::new("file-test","Shared-Password-2026"),"Sender","windows",tcp_a,udp_a,
        Some(vec![SocketAddr::from(([127,0,0,1],udp_b))]),Arc::new(move|e|{let _=sa.send(e);})).unwrap().with_download_dir(sender_dir.clone());
    let b=AccountLinkNode::new(Credentials::new("file-test","Shared-Password-2026"),"Receiver","android",tcp_b,udp_b,
        Some(vec![SocketAddr::from(([127,0,0,1],udp_a))]),Arc::new(move|e|{let _=sb.send(e);})).unwrap().with_download_dir(receiver_dir.clone());
    a.start().unwrap(); b.start().unwrap();
    let until=Instant::now()+Duration::from_secs(15); let mut count=0;
    while Instant::now()<until && count<2 { for rx in [&ra,&rb] { while let Ok(e)=rx.try_recv() { if matches!(e,Event::Paired(_)){count+=1;} } } std::thread::sleep(Duration::from_millis(20)); }
    assert_eq!(count,2,"双方须先认证配对"); (a,b,ra,rb)
}
fn wait_received(rx:&mpsc::Receiver<Event>)->(PathBuf,Vec<(u64,u64)>){
    let until=Instant::now()+Duration::from_secs(25); let mut progress=vec![];
    while Instant::now()<until {
        match rx.recv_timeout(Duration::from_millis(200)) {
            Ok(Event::FileProgress{received,total,..})=>progress.push((received,total)),
            Ok(Event::FileReceived{path,..})=>return (PathBuf::from(path),progress),
            Ok(Event::FileError{message,..})=>panic!("接收错误：{message}"),
            _=>{}
        }
    }
    panic!("文件接收超时，进度={progress:?}");
}

#[test]
fn multi_chunk_file_is_encrypted_transferred_and_digest_verified() {
    let root=temp_case("multi"); let src=root.join("source"); let dst=root.join("downloads"); fs::create_dir_all(&src).unwrap(); fs::create_dir_all(&dst).unwrap();
    let input=src.join("家庭照片.bin"); let mut bytes=vec![0u8;2*1024*1024+12345]; for (i,b) in bytes.iter_mut().enumerate(){*b=((i*31+i/251)%251) as u8;} bytes[0]=0; bytes[1048576]=255; fs::write(&input,&bytes).unwrap();
    let (a,b,_ra,rb)=pair(&src,&dst);
    let (_,sent,_)=a.send_file(&input).unwrap(); assert_eq!(sent,bytes.len() as u64);
    let (path,progress)=wait_received(&rb); assert_eq!(fs::read(&path).unwrap(),bytes,"分块重组后逐字节一致"); assert_eq!(path.file_name().unwrap().to_string_lossy(),"家庭照片.bin");
    assert_eq!(progress.last().copied(),Some((bytes.len() as u64,bytes.len() as u64))); assert!(progress.len()>=3,"至少应有3个进度事件");
    assert!(fs::read_dir(&dst).unwrap().all(|e| !e.unwrap().file_name().to_string_lossy().ends_with(".erci-part"))); assert_eq!(fs::read_dir(&dst).unwrap().count(),1,"不残留临时文件");
    // 同名再发：接收端保留前一份，新文件自动编号，不覆盖。
    a.send_file(&input).unwrap(); let (second,_)=wait_received(&rb); assert_ne!(path,second); assert_eq!(fs::read(&second).unwrap(),bytes); assert_eq!(fs::read(&path).unwrap(),bytes);
    a.stop(); b.stop();
}

#[test]
fn interrupted_part_is_resumed_from_acknowledged_chunk_offset_and_final_digest_still_matches() {
    const CHUNK: usize = 1024*1024;
    let root=temp_case("resume"); let src=root.join("source"); let dst=root.join("downloads"); std::fs::create_dir_all(&src).unwrap(); std::fs::create_dir_all(&dst).unwrap();
    let input=src.join("resume-demo.bin"); let bytes:Vec<u8>=(0..2*CHUNK+4096).map(|i|((i*17+i/97)%251) as u8).collect(); fs::write(&input,&bytes).unwrap();
    let (a,b,ra,rb)=pair(&src,&dst);
    let (transfer_id,total,_)=a.send_file(&input).unwrap(); assert_eq!(total,bytes.len() as u64);
    let (first_path,_)=wait_received(&rb); assert_eq!(fs::read(&first_path).unwrap(),bytes);
    // 模拟上次断线后仅保留第一个已flush分块的隐藏临时文件；重发同一文件必须沿用同ID续传。
    fs::remove_file(&first_path).unwrap();
    let part=dst.join(format!(".{transfer_id}.erci-part")); fs::write(&part,&bytes[..CHUNK]).unwrap(); assert_eq!(b.pending_part_count(),1);
    let resumed=match a.send_file(&input){Ok(v)=>v,Err(e)=>{let mut ev=vec![];while let Ok(x)=rb.try_recv(){ev.push(format!("{x:?}"));}panic!("续传确认失败：{e}；接收事件={ev:?}");}};
    let (resumed_id,total2,_)=resumed; assert_eq!(resumed_id,transfer_id); assert_eq!(total2,bytes.len() as u64);
    let (path,progress)=wait_received(&rb);
    assert_eq!(fs::read(&path).unwrap(),bytes,"续传重组与原始完整文件逐字节一致");
    assert_eq!(progress.first().copied(),Some((CHUNK as u64,total)),"首进度应直接从已确认的1MiB偏移开始");
    assert_eq!(progress.last().copied(),Some((total,total)));
    assert!(!part.exists(),"校验通过后隐藏临时文件应被重命名清理"); assert_eq!(b.pending_part_count(),0);
    // 丢弃ack/模拟损坏字节只能由接收端最终摘要拒绝（此前的独立加密测试已覆盖AES-GCM拒绝篡改）。
    let ra_drain=ra; drop(ra_drain); a.stop(); b.stop();
}

#[test]
fn cancel_preserves_aligned_part_and_same_session_retry_resumes() {
    const CHUNK: usize = 1024*1024;
    let root=temp_case("cancel-retry"); let src=root.join("source"); let dst=root.join("downloads"); fs::create_dir_all(&src).unwrap(); fs::create_dir_all(&dst).unwrap();
    let input=src.join("取消后续传.bin"); let total=16*CHUNK+4096; let bytes:Vec<u8>=(0..total).map(|i|((i*29+i/113)%251) as u8).collect(); fs::write(&input,&bytes).unwrap();
    let (a,b,ra,rb)=pair(&src,&dst); let sender=Arc::new(a); let worker=sender.clone(); let path=input.clone();
    let sending=std::thread::spawn(move||worker.send_file(&path));
    let until=Instant::now()+Duration::from_secs(20);
    loop {
        match ra.recv_timeout(Duration::from_millis(250)) {
            Ok(Event::FileProgress{received,total:reported,..}) if received>0 && received<reported => { assert_eq!(reported,total as u64); sender.cancel_file_send(); break; }
            Err(mpsc::RecvTimeoutError::Timeout) if Instant::now()>=until => panic!("未在期限内观察到可取消的进行中传输"),
            Err(mpsc::RecvTimeoutError::Disconnected) => panic!("发送事件通道提前断开"),
            _=>{}
        }
    }
    let result=sending.join().unwrap(); assert!(result.as_ref().err().is_some_and(|e|e.contains("发送已取消")),"取消必须返回明确错误：{result:?}");
    assert_eq!(b.pending_part_count(),1,"取消后接收端应保留隐藏临时文件且连接不关闭");
    std::thread::sleep(Duration::from_millis(350)); while rb.try_recv().is_ok() {}
    let retried=sender.send_file(&input).expect("同一连接取消后重发应被接收端接受并续传");
    assert_eq!(retried.1,total as u64);
    let (received,progress)=wait_received(&rb); assert_eq!(fs::read(&received).unwrap(),bytes,"续传后完整文件摘要/字节应一致");
    assert!(!progress.is_empty() && progress[0].0>=CHUNK as u64 && progress[0].0<total as u64,"应从已有对齐偏移继续而非从零重发；进度={progress:?}");
    assert_eq!(b.pending_part_count(),0); drop(sender); b.stop(); let _=fs::remove_dir_all(&root);
}

#[test]
fn safe_filename_rules_reject_traversal_and_control_characters() {
    assert_eq!(safe_file_name("报告 final.pdf").as_deref(),Some("报告 final.pdf"));
    for bad in ["../evil.txt","..\\evil.txt","a/b.txt","a\\b.txt","","..",".","nul\u{0000}.txt","C:evil.txt","line\nbreak"] { assert!(safe_file_name(bad).is_none(),"应拒绝：{bad:?}"); }
    let root=temp_case("names"); let src=root.join("src"); let dst=root.join("dst"); fs::create_dir_all(&src).unwrap(); fs::create_dir_all(&dst).unwrap();
    let input=src.join("hello world 你好.txt"); fs::write(&input,b"hello encrypted file").unwrap();
    let (a,b,_ra,rb)=pair(&src,&dst); a.send_file(&input).unwrap(); let (path,_)=wait_received(&rb);
    assert_eq!(path.parent().unwrap(),dst.as_path()); assert_eq!(fs::read(&path).unwrap(),b"hello encrypted file"); a.stop(); b.stop();
    // 直接验证接收函数不可被路径穿越诱导：纯辅助规则在单元测试模块内；此处检查最终产物从未离开dst。
    assert!(path.starts_with(&dst));
}
