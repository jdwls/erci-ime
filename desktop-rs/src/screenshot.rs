//! Windows 桌面截图与离线OCR：GDI抓取主屏，区域裁剪后交给系统Windows.Media.Ocr（中文简体）。
//! 图像只在本机内存/临时文件处理；临时PNG与OCR脚本结束即删除，不联网、不上传。
use std::path::Path;
use std::time::{Duration,Instant};

#[derive(Clone)]
pub struct ScreenCapture { pub width:u32, pub height:u32, pub rgba:Vec<u8> }
#[derive(Clone,Copy,PartialEq,Eq)] pub enum ShapeKind { Rect, Arrow, Pen, Mosaic, Text }
#[derive(Clone)] pub struct ShotShape { pub kind:ShapeKind, pub points:Vec<(u32,u32)>, pub color:[u8;4], pub thickness:u32, pub text:String }
fn plot(img:&mut ScreenCapture,x:i32,y:i32,r:i32,color:[u8;4]){for yy in (y-r)..=(y+r){for xx in (x-r)..=(x+r){if xx>=0&&yy>=0&&(xx as u32)<img.width&&(yy as u32)<img.height{let i=((yy as u32*img.width+xx as u32)*4) as usize;img.rgba[i..i+4].copy_from_slice(&color);}}}}
fn line(img:&mut ScreenCapture,a:(u32,u32),b:(u32,u32),color:[u8;4],thickness:u32){let (x0,y0)=(a.0 as i32,a.1 as i32);let (x1,y1)=(b.0 as i32,b.1 as i32);let steps=(x1-x0).abs().max((y1-y0).abs()).max(1);let r=(thickness as i32/2).max(1);for i in 0..=steps{let x=x0+(x1-x0)*i/steps;let y=y0+(y1-y0)*i/steps;plot(img,x,y,r,color);}}
impl ScreenCapture {
    /// 将标注真正栅格化进截图；马赛克直接替换原像素，导出/复制后不可通过撤销恢复原图。
    pub fn with_annotations(&self,shapes:&[ShotShape])->Result<Self,String>{
        let mut out=self.clone();
        for s in shapes {match s.kind {
            ShapeKind::Rect=>{if s.points.len()<2{continue}let (a,b)=(s.points[0],s.points[1]);let x0=a.0.min(b.0);let x1=a.0.max(b.0);let y0=a.1.min(b.1);let y1=a.1.max(b.1);for (p,q) in [((x0,y0),(x1,y0)),((x1,y0),(x1,y1)),((x1,y1),(x0,y1)),((x0,y1),(x0,y0))]{line(&mut out,p,q,s.color,s.thickness);}},
            ShapeKind::Arrow=>{if s.points.len()<2{continue}let (a,b)=(s.points[0],s.points[1]);line(&mut out,a,b,s.color,s.thickness);let dx=b.0 as f32-a.0 as f32;let dy=b.1 as f32-a.1 as f32;let len=(dx*dx+dy*dy).sqrt().max(1.0);let head=(len*0.22).clamp(12.0,48.0);for sign in [-1.0f32,1.0]{let ang=0.52*sign;let ux=(-dx*ang.cos()-dy*ang.sin())/len;let uy=(dx*ang.sin()-dy*ang.cos())/len;let p=((b.0 as f32+ux*head).max(0.0) as u32,(b.1 as f32+uy*head).max(0.0) as u32);line(&mut out,b,p,s.color,s.thickness);}},
            ShapeKind::Pen=>{for pair in s.points.windows(2){line(&mut out,pair[0],pair[1],s.color,s.thickness);}},
            ShapeKind::Text=>{if s.points.is_empty()||s.text.trim().is_empty(){continue}#[cfg(windows)]{draw_text_gdi(&mut out,s);}#[cfg(not(windows))]{let _=s;}},
            ShapeKind::Mosaic=>{if s.points.len()<2{continue}let (a,b)=(s.points[0],s.points[1]);let x0=a.0.min(b.0).min(out.width-1);let x1=a.0.max(b.0).min(out.width-1);let y0=a.1.min(b.1).min(out.height-1);let y1=a.1.max(b.1).min(out.height-1);let block=12u32.max(s.thickness);let mut yy=y0;while yy<=y1{let mut xx=x0;while xx<=x1{let ex=(xx+block).min(x1+1);let ey=(yy+block).min(y1+1);let mut sum=[0u64;4];let mut n=0u64;for py in yy..ey{for px in xx..ex{let i=((py*out.width+px)*4) as usize;for k in 0..4{sum[k]+=out.rgba[i+k] as u64;}n+=1;}}let avg=[(sum[0]/n) as u8,(sum[1]/n) as u8,(sum[2]/n) as u8,255];for py in yy..ey{for px in xx..ex{let i=((py*out.width+px)*4) as usize;out.rgba[i..i+4].copy_from_slice(&avg);}}xx+=block;}yy+=block;}},
        }} Ok(out)
    }
}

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
/// Windows GDI将中文文字真正栅格化到截图。临时32bpp DIB中先绘制文字灰度，再按覆盖度合成到RGBA目标。
#[cfg(windows)]
fn draw_text_gdi(out:&mut ScreenCapture,s:&ShotShape){
    use std::ffi::c_void;
    type Hdc=*mut c_void; type Hgdi=*mut c_void;
    #[repr(C)] #[derive(Default)] struct BitmapInfoHeader{size:u32,width:i32,height:i32,planes:u16,bit_count:u16,compression:u32,size_image:u32,x_pels:i32,y_pels:i32,clr_used:u32,clr_important:u32}
    #[repr(C)] struct Rect{left:i32,top:i32,right:i32,bottom:i32}
    #[link(name="user32")] extern "system"{fn GetDC(h:*mut c_void)->Hdc;fn ReleaseDC(h:*mut c_void,d:Hdc)->i32;}
    #[link(name="gdi32")] extern "system"{
        fn CreateCompatibleDC(h:Hdc)->Hdc;fn DeleteDC(h:Hdc)->i32;fn CreateDIBSection(h:Hdc,bmi:*const BitmapInfoHeader,usage:u32,bits:*mut *mut c_void,section:*mut c_void,offset:u32)->Hgdi;fn DeleteObject(o:Hgdi)->i32;fn SelectObject(h:Hdc,o:Hgdi)->Hgdi;
        fn SetBkMode(h:Hdc,mode:i32)->i32;fn SetTextColor(h:Hdc,color:u32)->u32;fn CreateFontW(height:i32,width:i32,escapement:i32,orient:i32,weight:i32,italic:u32,underline:u32,strike:u32,charset:u32,outprec:u32,clipprec:u32,quality:u32,pitch:u32,face:*const u16)->Hgdi;fn DrawTextW(h:Hdc,text:*const u16,len:i32,rect:*mut Rect,format:u32)->i32;
    }
    let text=s.text.trim();if text.is_empty(){return;}
    let (x,y)=(s.points[0].0 as i32,s.points[0].1 as i32);let font_px=s.thickness.clamp(16,72) as i32;let step=(text.chars().count() as i32*font_px).min(out.width as i32).max(font_px+8);let maxw=(out.width as i32-x-4).max(font_px+8).min(step*(text.lines().count().max(1) as i32)+font_px);let maxh=(out.height as i32-y-2).max(font_px+8).min(font_px*3*(text.lines().count().max(1) as i32)+16);if x>=out.width as i32-2||y>=out.height as i32-2{return;}
    unsafe{
        let screen=GetDC(std::ptr::null_mut());if screen.is_null(){return;}let mem=CreateCompatibleDC(screen);if mem.is_null(){ReleaseDC(std::ptr::null_mut(),screen);return;}
        let mut info=BitmapInfoHeader{size:std::mem::size_of::<BitmapInfoHeader>() as u32,width:maxw,height:-maxh,planes:1,bit_count:32,compression:0,..Default::default()};let mut bits:*mut c_void=std::ptr::null_mut();
        let bmp=CreateDIBSection(mem,&info,0,&mut bits,std::ptr::null_mut(),0);if bmp.is_null()||bits.is_null(){if !bmp.is_null(){DeleteObject(bmp);}DeleteDC(mem);ReleaseDC(std::ptr::null_mut(),screen);return;}
        let old=SelectObject(mem,bmp);std::ptr::write_bytes(bits as *mut u8,0,maxw as usize*maxh as usize*4);
        SetBkMode(mem,1);let bgr=((s.color[2] as u32)<<16)|((s.color[1] as u32)<<8)|(s.color[0] as u32);SetTextColor(mem,bgr);
        let face:[u16;13]=['M' as u16,'i' as u16,'c' as u16,'r' as u16,'o' as u16,'s' as u16,'o' as u16,'f' as u16,'t' as u16,' ' as u16,'Y' as u16,'a' as u16,0];
        let font=CreateFontW(-font_px,0,0,0,400,0,0,0,1,0,0,4,0,face.as_ptr());let oldf=if font.is_null(){std::ptr::null_mut()}else{SelectObject(mem,font)};
        let mut rect=Rect{left:2,top:2,right:maxw-2,bottom:maxh-2};let wide:Vec<u16>=text.encode_utf16().collect();DrawTextW(mem,wide.as_ptr(),wide.len() as i32,&mut rect,0x0010|0x0000|0x0100|0x0800);
        SelectObject(mem,oldf);if !font.is_null(){DeleteObject(font);}SelectObject(mem,old);
        let src=std::slice::from_raw_parts(bits as *const u8,maxw as usize*maxh as usize*4);
        for row in 0..maxh as usize{for col in 0..maxw as usize{let si=(row*maxw as usize+col)*4;let cover=src[si].max(src[si+1]).max(src[si+2]);if cover==0{continue}let ox=x+col as i32;let oy=y+row as i32;if ox<0||oy<0||ox>=out.width as i32||oy>=out.height as i32{continue}let di=((oy as u32*out.width+ox as u32)*4) as usize;let a=cover as u32;let inv=255-a;for k in 0..3{out.rgba[di+k]=((src[si+k] as u32*a+out.rgba[di+k] as u32*inv+127)/255) as u8;}out.rgba[di+3]=255;}}
        DeleteObject(bmp);DeleteDC(mem);ReleaseDC(std::ptr::null_mut(),screen);
    }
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
    #[test] fn annotations_rasterize_rectangle_arrow_pen_and_irreversible_mosaic(){
        let mut rgba=vec![0u8;32*32*4]; for y in 0..32u32{for x in 0..32u32{let i=((y*32+x)*4) as usize;rgba[i]=(x*7) as u8;rgba[i+1]=(y*9) as u8;rgba[i+2]=((x+y)*3) as u8;rgba[i+3]=255;}}
        let src=ScreenCapture{width:32,height:32,rgba}; let before=src.rgba.clone();
        let shapes=vec![
            ShotShape{kind:ShapeKind::Rect,points:vec![(4,4),(20,18)],color:[255,0,0,255],thickness:2,text:String::new()},
            ShotShape{kind:ShapeKind::Arrow,points:vec![(2,28),(28,20)],color:[0,255,0,255],thickness:2,text:String::new()},
            ShotShape{kind:ShapeKind::Pen,points:vec![(6,24),(10,26),(14,24)],color:[0,0,255,255],thickness:2,text:String::new()},
            ShotShape{kind:ShapeKind::Mosaic,points:vec![(16,16),(29,29)],color:[0,0,0,0],thickness:12,text:String::new()},
        ];
        let out=src.with_annotations(&shapes).unwrap(); assert_eq!(out.rgba.len(),before.len());
        assert_ne!(out.rgba,before,"annotation must change pixels");
        // 马赛克块内全部像素相同；原图与源对象不被修改；撤销只是丢弃形状，导出副本不能还原原始随机像素。
        let p=|x:usize,y:usize|{let i=(y*32+x)*4;out.rgba[i..i+4].to_vec()};
        assert_eq!(p(17,17),p(20,20)); assert_eq!(p(24,24),p(27,27)); assert_ne!(p(17,17),before[(17*32+17)*4..(17*32+17)*4+4].to_vec());
        assert_eq!(src.rgba,before,"source capture must stay immutable");
    }
    #[cfg(windows)] #[test] fn chinese_text_annotation_is_actually_rasterized_into_png_pixels(){
        let src=ScreenCapture{width:240,height:80,rgba:vec![0,0,0,255].repeat(240*80)};
        let shapes=vec![ShotShape{kind:ShapeKind::Text,points:vec![(8,8)],color:[255,255,255,255],thickness:28,text:"中文标注ABC".into()}];
        let out=src.with_annotations(&shapes).unwrap();let changed=out.rgba.chunks_exact(4).filter(|p|p[0]>0||p[1]>0||p[2]>0).count();assert!(changed>200,"expected anti-aliased Chinese glyph pixels, changed={changed}");assert_eq!(out.rgba.len(),src.rgba.len());
    }
}
