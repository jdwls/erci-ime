//! Local GUI preferences. Credentials are stored only as Windows DPAPI-protected ciphertext; never plaintext or clipboard contents.
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(default)]
pub struct RustPrefs {
    pub download_dir: Option<String>,
    /// 仅保存用户明确勾选的状态；默认 false。用户可随时清除本机配置恢复默认。
    pub clipboard_auto: Option<bool>,
    /// 加密事件历史开关；未填写默认启用，仅保存事件元数据，从不保存剪贴板明文。
    pub history_enabled: Option<bool>,
    /// 其他设备在配对时看到的本机名称；不改设备ID/KDF身份。
    pub device_name: Option<String>,
    /// 账号与密码整体经 Windows 当前用户 DPAPI 加密后的密文；可长期保存、重启自动恢复。不是明文也不是密码哈希。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub protected_credentials: Option<String>,
    /// 打开剪贴板小窗的全局快捷键；默认 Ctrl+Alt+V，可在系统设置页选择预设。
    pub clipboard_hotkey: Option<String>,
    /// 全局截图OCR热键；空字符串表示禁用，默认 Ctrl+Alt+S。
    #[serde(default)]
    pub screenshot_hotkey: Option<String>,
}
impl RustPrefs {
    pub fn load_default() -> Self {
        // v0.1.64：配置/日志/历史迁到软件目录 information；旧LOCALAPPDATA配置仅作一次性读取迁移，不复制明文秘密。
        Self::load_from(&default_path()).or_else(|| legacy_path().and_then(|p| Self::load_from(&p))).unwrap_or_default()
    }
    pub fn load_from(path: &Path) -> Option<Self> {
        let text=fs::read_to_string(path).ok()?; serde_json::from_str(&text).ok()
    }
    pub fn save_default(&self) -> Result<(), String> { self.save_to(&default_path()) }
    pub fn save_to(&self, path: &Path) -> Result<(), String> {
        let parent=path.parent().ok_or_else(||"配置路径无父目录".to_string())?;
        fs::create_dir_all(parent).map_err(|e|e.to_string())?;
        let tmp=path.with_extension("json.tmp");
        let json=serde_json::to_string_pretty(self).map_err(|e|e.to_string())?;
        fs::write(&tmp,json.as_bytes()).map_err(|e|e.to_string())?;
        fs::rename(&tmp,path).map_err(|e|e.to_string())
    }
    pub fn effective_download_dir(&self)->PathBuf {
        if let Some(s)=self.download_dir.as_ref().map(|s|s.trim()).filter(|s|!s.is_empty()) {return PathBuf::from(s);}
        default_download_dir()
    }
}
/// 去除控制字符，最多保留64个字符；全空则回退Windows主机名，配对有效。
pub fn effective_device_name(preferred:&str)->String {
    let clean:String=preferred.trim().chars().filter(|c|!c.is_control()).take(64).collect::<String>().trim().to_string();
    if !clean.is_empty(){return clean;} std::env::var("COMPUTERNAME").unwrap_or_else(|_|"Windows PC".into())
}
pub fn default_download_dir()->PathBuf {
    std::env::var("USERPROFILE").or_else(|_|std::env::var("HOME")).map(PathBuf::from).unwrap_or_else(|_|std::env::temp_dir()).join("Downloads").join("ErciLink")
}
pub fn default_path()->PathBuf { crate::logging::information_dir().join("config").join("rust-settings.json") }
pub fn legacy_path()->Option<PathBuf> { std::env::var("LOCALAPPDATA").ok().map(|d|PathBuf::from(d).join("ErciLink").join("rust-settings.json")) }

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn prefs_round_trip_without_password_or_clipboard_fields() {
        let dir=std::env::temp_dir().join(format!("erci-rust-prefs-{}",std::process::id())); let _=fs::remove_dir_all(&dir); fs::create_dir_all(&dir).unwrap();
        let path=dir.join("settings.json"); let prefs=RustPrefs{download_dir:Some(dir.join("我的文件").to_string_lossy().into_owned()),clipboard_auto:Some(true),history_enabled:Some(false),device_name:Some("我的 Windows 电脑".into()),protected_credentials:None,clipboard_hotkey:None,screenshot_hotkey:None};
        prefs.save_to(&path).unwrap(); assert_eq!(RustPrefs::load_from(&path),Some(prefs)); let raw=fs::read_to_string(&path).unwrap(); assert!(!raw.contains("password")); assert!(!raw.contains("protected_credentials")); assert_eq!(effective_device_name("  我的\n电脑\0  "),"我的电脑"); assert!(!effective_device_name("").is_empty());
        fs::remove_file(&path).unwrap(); fs::remove_dir_all(&dir).unwrap();
    }
}
