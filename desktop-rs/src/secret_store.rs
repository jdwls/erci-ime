//! 账号凭据的本机持久化保护。Windows 使用当前用户 DPAPI（CryptProtectData），不落盘明文。
//! 密文只是由调用方写入本机偏好；换 Windows 用户或泄露 JSON 文件本身不能解密。
use base64::{engine::general_purpose::STANDARD, Engine as _};
use serde::{Deserialize, Serialize};

#[derive(Serialize, Deserialize)]
struct SavedCredentials { account: String, password: String }
const ENTROPY: &[u8] = b"ErciLink.credentials.v1";

/// 加密账号和密码，输出可放入本机 JSON 的字串。失败时调用方不得退化为明文保存。
pub fn seal(account: &str, password: &str) -> Result<String, String> {
    let payload = serde_json::to_vec(&SavedCredentials { account: account.to_string(), password: password.to_string() }).map_err(|_| "无法编码凭据".to_string())?;
    let encrypted = protect(&payload)?;
    Ok(STANDARD.encode(encrypted))
}

/// 解开由同一 Windows 用户保存的凭据；篡改/跨用户/损坏都返回错误。
pub fn unseal(token: &str) -> Result<(String, String), String> {
    let raw = STANDARD.decode(token.trim()).map_err(|_| "凭据密文格式无效".to_string())?;
    let plain = unprotect(&raw)?;
    let parsed: SavedCredentials = serde_json::from_slice(&plain).map_err(|_| "凭据内容无效".to_string())?;
    if parsed.account.trim().is_empty() || parsed.password.is_empty() { return Err("保存的凭据不完整".into()); }
    Ok((parsed.account, parsed.password))
}

/// 通用本机DPAPI二进制封装：用于information里的加密剪贴板历史等，仅当前Windows用户可解密。
pub fn protect_blob(plain:&[u8])->Result<Vec<u8>,String>{protect(plain)}
pub fn unprotect_blob(cipher:&[u8])->Result<Vec<u8>,String>{unprotect(cipher)}

#[cfg(windows)]
fn protect(plain: &[u8]) -> Result<Vec<u8>, String> {
    use windows_sys::Win32::Foundation::LocalFree;
    use windows_sys::Win32::Security::Cryptography::{CryptProtectData, CRYPTPROTECT_UI_FORBIDDEN, CRYPT_INTEGER_BLOB};
    if plain.is_empty() || plain.len() > u32::MAX as usize { return Err("凭据长度无效".into()); }
    let input = CRYPT_INTEGER_BLOB { cbData: plain.len() as u32, pbData: plain.as_ptr() as *mut u8 };
    let entropy = CRYPT_INTEGER_BLOB { cbData: ENTROPY.len() as u32, pbData: ENTROPY.as_ptr() as *mut u8 };
    let mut output = CRYPT_INTEGER_BLOB { cbData: 0, pbData: std::ptr::null_mut() };
    let ok = unsafe { CryptProtectData(&input, std::ptr::null(), &entropy, std::ptr::null(), std::ptr::null(), CRYPTPROTECT_UI_FORBIDDEN, &mut output) };
    if ok == 0 || output.cbData == 0 || output.pbData.is_null() {
        let code = std::io::Error::last_os_error().raw_os_error().unwrap_or_default();
        return Err(format!("Windows DPAPI 加密失败（错误码 {code}）"));
    }
    let value = unsafe { std::slice::from_raw_parts(output.pbData, output.cbData as usize).to_vec() };
    unsafe { LocalFree(output.pbData as *mut core::ffi::c_void); }
    Ok(value)
}

#[cfg(windows)]
fn unprotect(cipher: &[u8]) -> Result<Vec<u8>, String> {
    use windows_sys::Win32::Foundation::LocalFree;
    use windows_sys::Win32::Security::Cryptography::{CryptUnprotectData, CRYPTPROTECT_UI_FORBIDDEN, CRYPT_INTEGER_BLOB};
    if cipher.is_empty() || cipher.len() > u32::MAX as usize { return Err("凭据密文为空".into()); }
    let input = CRYPT_INTEGER_BLOB { cbData: cipher.len() as u32, pbData: cipher.as_ptr() as *mut u8 };
    let entropy = CRYPT_INTEGER_BLOB { cbData: ENTROPY.len() as u32, pbData: ENTROPY.as_ptr() as *mut u8 };
    let mut output = CRYPT_INTEGER_BLOB { cbData: 0, pbData: std::ptr::null_mut() };
    let ok = unsafe { CryptUnprotectData(&input, std::ptr::null_mut(), &entropy, std::ptr::null(), std::ptr::null(), CRYPTPROTECT_UI_FORBIDDEN, &mut output) };
    if ok == 0 || output.cbData == 0 || output.pbData.is_null() {
        let code = std::io::Error::last_os_error().raw_os_error().unwrap_or_default();
        return Err(format!("保存的凭据无法用当前 Windows 用户解密（错误码 {code}）"));
    }
    let value = unsafe { std::slice::from_raw_parts(output.pbData, output.cbData as usize).to_vec() };
    unsafe { LocalFree(output.pbData as *mut core::ffi::c_void); }
    Ok(value)
}

#[cfg(not(windows))]
fn protect(_plain: &[u8]) -> Result<Vec<u8>, String> { Err("当前平台没有可用的系统凭据保护，拒绝保存明文密码".into()) }
#[cfg(not(windows))]
fn unprotect(_cipher: &[u8]) -> Result<Vec<u8>, String> { Err("当前平台没有可用的系统凭据保护".into()) }

#[cfg(test)]
mod tests {
    use super::*;
    #[cfg(windows)]
    #[test]
    fn dpapi_round_trip_never_contains_plaintext_and_rejects_tamper() {
        let token = seal("vault@example.com", "Very-Private-Pass-2027").unwrap();
        assert!(!token.contains("vault@example.com")); assert!(!token.contains("Very-Private-Pass-2027"));
        assert_eq!(unseal(&token).unwrap(), ("vault@example.com".into(), "Very-Private-Pass-2027".into()));
        let mut bytes = STANDARD.decode(&token).unwrap(); let middle = bytes.len()/2; bytes[middle] ^= 1;
        assert!(unseal(&STANDARD.encode(bytes)).is_err());
        assert!(unseal("not-a-token").is_err());
    }
    #[cfg(windows)]
    #[test]
    fn preferences_persist_only_dpapi_ciphertext_and_restore_after_reload() {
        let dir=std::env::temp_dir().join(format!("erci-rust-secret-prefs-{}",std::process::id())); let _=std::fs::remove_dir_all(&dir); std::fs::create_dir_all(&dir).unwrap();
        let path=dir.join("settings.json"); let token=seal("persist@example.com","Long-Private-Password-2027").unwrap();
        let prefs=crate::prefs::RustPrefs{protected_credentials:Some(token.clone()),..Default::default()}; prefs.save_to(&path).unwrap();
        let disk=std::fs::read_to_string(&path).unwrap(); assert!(!disk.contains("persist@example.com")); assert!(!disk.contains("Long-Private-Password-2027")); assert!(!disk.contains("\"password\"")); assert!(disk.contains("protected_credentials"));
        let loaded=crate::prefs::RustPrefs::load_from(&path).unwrap(); assert_eq!(loaded.protected_credentials.as_deref(),Some(token.as_str()));
        assert_eq!(unseal(&loaded.protected_credentials.unwrap()).unwrap(),("persist@example.com".into(),"Long-Private-Password-2027".into()));
        let _=std::fs::remove_dir_all(&dir);
    }
}
