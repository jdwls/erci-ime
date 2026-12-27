//! 用户级资源管理器右键入口。只在用户明确执行安装命令或点击按钮时写 HKCU，不自动注册。
use std::path::Path;

const MENU_KEY: &str = r"Software\Classes\*\shell\ErciLink.Send";
const HKCU: isize = 0x80000001u32 as i32 as isize;
const KEY_WRITE: u32 = 0x20006;
const REG_SZ: u32 = 1;

#[cfg(windows)]
#[link(name = "advapi32")]
extern "system" {
    fn RegCreateKeyExW(hkey: isize, subkey: *const u16, reserved: u32, class: *mut u16, options: u32, sam: u32, security: *mut std::ffi::c_void, result: *mut isize, disposition: *mut u32) -> i32;
    fn RegSetValueExW(hkey: isize, name: *const u16, reserved: u32, kind: u32, data: *const u8, bytes: u32) -> i32;
    fn RegDeleteTreeW(hkey: isize, subkey: *const u16) -> i32;
    fn RegCloseKey(hkey: isize) -> i32;
}

fn wide(value: &str) -> Vec<u16> { value.encode_utf16().chain(std::iter::once(0)).collect() }

#[cfg(windows)]
fn write_value(subkey: &str, name: &str, value: &str) -> Result<(), String> {
    let key = wide(subkey); let value_name = wide(name); let data = wide(value);
    let mut handle: isize = 0; let mut disposition = 0;
    let code = unsafe { RegCreateKeyExW(HKCU, key.as_ptr(), 0, std::ptr::null_mut(), 0, KEY_WRITE, std::ptr::null_mut(), &mut handle, &mut disposition) };
    if code != 0 { return Err(format!("打开菜单注册表失败：Windows错误 {code}")); }
    let code = unsafe { RegSetValueExW(handle, if name.is_empty() { std::ptr::null() } else { value_name.as_ptr() }, 0, REG_SZ, data.as_ptr() as *const u8, (data.len() * 2) as u32) };
    unsafe { RegCloseKey(handle); }
    if code != 0 { return Err(format!("写入菜单注册表失败：Windows错误 {code}")); }
    Ok(())
}

/// `%1` 由资源管理器替换为所选文件；可执行路径加引号，避免空格拆参数。
pub fn command_line(executable: &Path) -> Result<String, String> {
    let exe = executable.to_str().ok_or("程序路径不是有效 Unicode")?;
    if exe.contains('"') { return Err("程序路径含不支持的引号".into()); }
    Ok(format!("\"{exe}\" --send \"%1\""))
}

#[cfg(windows)]
fn install_for(executable: &Path, menu_key: &str) -> Result<(), String> {
    let command = command_line(executable)?;
    write_value(menu_key, "", "发送到 ErciLink")?;
    let icon = format!("\"{}\"", executable.to_str().ok_or("程序路径不是有效 Unicode")?);
    write_value(menu_key, "Icon", &icon)?;
    if let Err(error) = write_value(&format!("{menu_key}\\command"), "", &command) {
        unsafe { let key = wide(menu_key); RegDeleteTreeW(HKCU, key.as_ptr()); }
        return Err(error);
    }
    Ok(())
}

#[cfg(windows)]
fn remove_for(menu_key: &str) -> Result<(), String> {
    let key = wide(menu_key);
    let code = unsafe { RegDeleteTreeW(HKCU, key.as_ptr()) };
    if code == 0 || code == 2 { Ok(()) } else { Err(format!("移除菜单注册表失败：Windows错误 {code}")) }
}

/// 注册当前用户资源管理器普通文件的静态右键命令，返回给界面展示的结果。
#[cfg(windows)]
pub fn install() -> Result<String, String> {
    let executable = std::env::current_exe().map_err(|e| format!("无法确定当前程序路径：{e}"))?;
    install_for(&executable, MENU_KEY)?;
    Ok(format!("已注册资源管理器右键“发送到 ErciLink”（仅当前用户）\n{}", executable.display()))
}

#[cfg(windows)]
pub fn uninstall() -> Result<String, String> { remove_for(MENU_KEY).map(|_| "已移除资源管理器右键“发送到 ErciLink”".into()) }

#[cfg(not(windows))]
pub fn install() -> Result<String, String> { Err("资源管理器右键入口仅支持 Windows".into()) }
#[cfg(not(windows))]
pub fn uninstall() -> Result<String, String> { Err("资源管理器右键入口仅支持 Windows".into()) }

#[cfg(all(test, windows))]
mod tests {
    use super::*;
    #[test]
    fn command_preserves_spaces_and_quotes_executable() {
        let command = command_line(Path::new(r"C:\Program Files\Erci Link\erci-link-desktop.exe")).unwrap();
        assert_eq!(command, r#""C:\Program Files\Erci Link\erci-link-desktop.exe" --send "%1""#);
        assert!(command_line(Path::new("C:\\bad\"name.exe")).is_err());
    }
    #[test]
    fn isolated_menu_registers_and_removes_only_its_own_key() {
        let key = format!(r"Software\Classes\*\shell\ErciLink.UnitTest{}", std::process::id());
        let _ = remove_for(&key);
        install_for(Path::new(r"C:\Program Files\ErciLink\erci-link-desktop.exe"), &key).unwrap();
        assert!(install_for(Path::new(r"C:\Program Files\ErciLink\erci-link-desktop.exe"), &key).is_ok());
        remove_for(&key).unwrap();
        assert_eq!(remove_for(&key), Ok(()));
    }
}
