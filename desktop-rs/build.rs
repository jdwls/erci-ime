//! 仅Windows构建：用SDK rc.exe把多分辨率绿色E图标嵌入主EXE（资源管理器/任务栏/右键发送共用）。
use std::path::PathBuf;
use std::process::Command;
fn main() {
    println!("cargo:rerun-if-changed=packaging/erci-link.ico");
    println!("cargo:rerun-if-changed=packaging/erci-link.rc");
    #[cfg(windows)]
    {
        let root=PathBuf::from(std::env::var("CARGO_MANIFEST_DIR").unwrap());
        let out=PathBuf::from(std::env::var("OUT_DIR").unwrap()).join("erci-link.res");
        let rc_exe=std::env::var("RC_EXE").unwrap_or_else(|_| "rc.exe".into());
        let status=Command::new(&rc_exe).current_dir(&root).args(["/nologo","/fo"]).arg(&out).arg("packaging\\erci-link.rc").status();
        match status { Ok(s) if s.success()=>println!("cargo:rustc-link-arg-bins={}",out.display()), _=>println!("cargo:warning=rc.exe with MSVC/SDK environment is required to embed ErciLink icon") }
    }
}
