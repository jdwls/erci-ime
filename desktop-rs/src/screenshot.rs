//! Windows 桌面截图与离线OCR：GDI抓取主屏，区域裁剪后交给系统Windows.Media.Ocr（中文简体）。
//! 图像只在本机内存/临时文件处理；临时PNG与OCR脚本结束即删除，不联网、不上传。
use std::path::Path;
use std::time::{Duration,Instant};

#[derive(Clone)]
pub struct ScreenCapture { pub width:u32, pub height:u32, pub rgba:Vec<u8> }

impl ScreenCapture {
    pub fn crop(&self,x:u32,y:u32,w:u32,h:u32)->Result<Self,String>{
        if w==0||h==0||x>=self.width||y>=self.height||x.saturating_add(w)>self.width||y.saturating_add(h)>self.height{return Err("截图选区超出屏幕范围".into());}
        let mut rgba=vec![0u8;w as usize*h as usize*4]; let stride=self.width as usize*4; let row=w as usize*4;
        for j in 0..h as usize { let src=(y as usize+j)*stride+x as usize*4; let dst=j*row; rgba[dst..dst+row].copy_from_slice(&self.rgba[src..src+row]); }
        Ok(Self{width:w,height:h,rgba})
    }
    pub fn encode_png(&self)->Result<Vec<u8>,String>{
        let mut out=Vec::new(); let mut encoder=png::Encoder::new(&mut out,self.width,self.height);
        encoder.set_color(png::ColorType::Rgba); encoder.set_depth(png::BitDepth::Eight);
        let mut writer=encoder.write_header().map_err(|e|format!("PNG编码头失败：{e}"))?;
        writer.write_image_data(&self.rgba).map_err(|e|format!("PNG编码失败：{e}"))?; drop(writer); Ok(out)
    }
    pub fn save_png(&self,path:&Path)->Result<(),String>{let bytes=self.encode_png()?; std::fs::write(path,bytes).map_err(|e|format!("保存截图失败：{e}"))}
}

#[cfg(windows)]
pub fn capture_primary_screen()->Result<ScreenCapture,String>{
    use std::ffi::c_void;
    type Hdc=*mut c_void; type Hbmp=*mut c_void; type Hgdi=*mut c_void;
    #[repr(C)] #[derive(Default)] struct BitmapInfoHeader{size:u32,width:i32,height:i32,planes:u16,bit_count:u16,compression:u32,size_image:u32,x_pels:i32,y_pels:i32,clr_used:u32,clr_important:u32}
    #[link(name="user32")] extern "system"{
        fn GetDC(hwnd:*mut c_void)->Hdc; fn ReleaseDC(hwnd:*mut c_void,hdc:Hdc)->i32; fn GetSystemMetrics(index:i32)->i32;
    }
    #[link(name="gdi32")] extern "system"{
        fn CreateCompatibleDC(hdc:Hdc)->Hdc; fn DeleteDC(hdc:Hdc)->i32; fn CreateCompatibleBitmap(hdc:Hdc,w:i32,h:i32)->Hbmp; fn DeleteObject(obj:Hgdi)->i32;
        fn SelectObject(hdc:Hdc,obj:Hgdi)->Hgdi; fn BitBlt(dst:Hdc,x:i32,y:i32,w:i32,h:i32,src:Hdc,sx:i32,sy:i32,rop:u32)->i32;
        fn GetDIBits(hdc:Hdc,hbm:Hbmp,start:u32,lines:u32,bits:*mut c_void,bmi:*mut BitmapInfoHeader,usage:u32)->i32;
    }
    let width=unsafe{GetSystemMetrics(0)}; let height=unsafe{GetSystemMetrics(1)};
    if width<=0||height<=0{return Err("无法获取主屏尺寸".into());}
    unsafe{
        let screen=GetDC(std::ptr::null_mut()); if screen.is_null(){return Err("无法访问桌面显示上下文".into());}
        let mem=CreateCompatibleDC(screen); let bitmap=CreateCompatibleBitmap(screen,width,height);
        if mem.is_null()||bitmap.is_null(){if !bitmap.is_null(){DeleteObject(bitmap);}if !mem.is_null(){DeleteDC(mem);}ReleaseDC(std::ptr::null_mut(),screen);return Err("创建屏幕捕获缓冲失败".into());}
        let old=SelectObject(mem,bitmap);
        // 只用SRCCOPY抓实际可见屏幕；不加CAPTUREBLT，避免把已隐藏但仍有分层缓存的Erci主窗口抓进冻结图。
        let copied=BitBlt(mem,0,0,width,height,screen,0,0,0x00CC0020);
        SelectObject(mem,old);
        if copied==0{DeleteObject(bitmap);DeleteDC(mem);ReleaseDC(std::ptr::null_mut(),screen);return Err(format!("抓取屏幕失败：{}",std::io::Error::last_os_error()));}
        let mut info=BitmapInfoHeader{size:std::mem::size_of::<BitmapInfoHeader>() as u32,width,height:-height,planes:1,bit_count:32,compression:0,..Default::default()};
        let mut bgra=vec![0u8;width as usize*height as usize*4];
        let lines=GetDIBits(mem,bitmap,0,height as u32,bgra.as_mut_ptr() as *mut c_void,&mut info,0);
        DeleteObject(bitmap);DeleteDC(mem);ReleaseDC(std::ptr::null_mut(),screen);
        if lines!=height{return Err(format!("读取屏幕像素失败（{lines}/{height}行）"));}
        // GDI 32bpp BI_RGB是BGRA，alpha未定义；转换为egui/PNG需要的RGBA且alpha统一255。
        for px in bgra.chunks_exact_mut(4){px.swap(0,2);px[3]=255;}
        Ok(ScreenCapture{width:width as u32,height:height as u32,rgba:bgra})
    }
}
#[cfg(not(windows))]
pub fn capture_primary_screen()->Result<ScreenCapture,String>{Err("截图仅支持 Windows".into())}

/// 调用Windows自带中文OCR。输入PNG、输出UTF8文本；powershell脚本放临时目录并在结束删除。
#[cfg(windows)]
pub fn recognize_png(png_path:&Path)->Result<String,String>{
    use std::os::windows::process::CommandExt;
    let stamp=std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d|d.as_nanos()).unwrap_or(0);
    let base=std::env::temp_dir().join(format!("erci-ocr-{}-{stamp}",std::process::id()));
    let script=base.with_extension("ps1"); let output=base.with_extension("txt");
    std::fs::write(&script,include_str!("../tools/ocr.ps1")).map_err(|e|format!("写入OCR临时脚本失败：{e}"))?;
    let powershell=std::env::var_os("SystemRoot").map(std::path::PathBuf::from).unwrap_or_else(||std::path::PathBuf::from(r"C:\Windows")).join(r"System32\WindowsPowerShell\v1.0\powershell.exe");
    let mut child=std::process::Command::new(powershell)
        .args(["-NoProfile","-NonInteractive","-ExecutionPolicy","Bypass","-WindowStyle","Hidden","-File"])
        .arg(&script).arg("-InputImage").arg(png_path).arg("-OutputText").arg(&output)
        .creation_flags(0x08000000).stdout(std::process::Stdio::null()).stderr(std::process::Stdio::piped()).spawn().map_err(|e|{let _=std::fs::remove_file(&script);format!("无法启动Windows OCR：{e}")})?;
    let deadline=Instant::now()+Duration::from_secs(30);
    let status=loop{
        match child.try_wait(){Ok(Some(s))=>break s,Ok(None)=>if Instant::now()>=deadline{let _=child.kill();let _=child.wait();let _=std::fs::remove_file(&script);return Err("OCR超时（30秒），请缩小截图区域后重试".into());}else{std::thread::sleep(Duration::from_millis(50))},Err(e)=>{let _=std::fs::remove_file(&script);return Err(format!("等待OCR失败：{e}"));}}
    };
    let result=if status.success(){std::fs::read_to_string(&output).map_err(|e|format!("读取OCR结果失败：{e}"))}else{let mut err=String::new();if let Some(mut stderr)=child.stderr.take(){use std::io::Read;let _=stderr.read_to_string(&mut err);}Err(format!("Windows OCR失败：{}",err.trim().lines().last().unwrap_or("未知错误")))};
    let _=std::fs::remove_file(&script);let _=std::fs::remove_file(&output);result.map(|s|s.trim_end_matches(['\r','\n']).to_string())
}
#[cfg(not(windows))]
pub fn recognize_png(_png_path:&Path)->Result<String,String>{Err("OCR仅支持 Windows".into())}

#[cfg(test)]
mod tests{
    use super::*;
    #[test] fn crop_and_png_roundtrip_preserve_pixels(){
        let mut rgba=Vec::new(); for y in 0..6u8{for x in 0..8u8{rgba.extend_from_slice(&[x*20,y*30,77,255]);}}
        let src=ScreenCapture{width:8,height:6,rgba}; let part=src.crop(1,1,4,3).unwrap(); assert_eq!((part.width,part.height),(4,3)); assert_eq!(&part.rgba[0..4],&[20,30,77,255]);
        let png=part.encode_png().unwrap(); assert_eq!(&png[..8],&[137,80,78,71,13,10,26,10]);
        let decoder=png::Decoder::new(std::io::Cursor::new(png)); let mut reader=decoder.read_info().unwrap(); let mut buf=vec![0;reader.output_buffer_size()];let info=reader.next_frame(&mut buf).unwrap();assert_eq!((info.width,info.height),(4,3));assert_eq!(&buf[..4],&[20,30,77,255]);
        assert!(src.crop(7,1,2,1).is_err()); assert!(part.crop(0,0,0,1).is_err());
    }
}
