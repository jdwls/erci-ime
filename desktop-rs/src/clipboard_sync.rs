//! Pure Windows system-clipboard auto-sync state machine, unit-testable without touching OS clipboard.
/// GUI performs actual arboard read/write; this coordinator decides when a read should be sent and when remote text should be written.
#[derive(Debug,Clone)]
pub struct ClipboardSyncState {
    enabled: bool,
    last_clipboard: String,
    last_incoming: String,
}
impl ClipboardSyncState {
    /// Baseline must be the clipboard content present when auto-sync is enabled, so old content is never broadcast.
    pub fn new(enabled: bool, baseline: Option<&str>) -> Self { Self { enabled, last_clipboard: baseline.unwrap_or("").to_string(), last_incoming: String::new() } }
    pub fn enabled(&self) -> bool { self.enabled }
    pub fn set_enabled(&mut self, enabled: bool, current_baseline: Option<&str>) {
        self.enabled = enabled;
        if enabled { self.last_clipboard = current_baseline.unwrap_or("").to_string(); }
    }
    /// A newly received remote text. Returns `Some(text)` only when auto-sync is enabled and it is a new incoming value.
    pub fn remote_to_write(&mut self, incoming: &str) -> Option<String> {
        if incoming.is_empty() || incoming == self.last_incoming { return None; }
        self.last_incoming = incoming.to_string();
        if self.enabled { Some(incoming.to_string()) } else { None }
    }
    /// Call only after the OS clipboard write succeeded with exactly `incoming`; sets loop-prevention baseline.
    pub fn confirm_remote_written(&mut self, incoming: &str) { self.last_clipboard = incoming.to_string(); }
    pub fn remember_recalled(&mut self, text: &str) { self.last_clipboard = text.to_string(); }
    /// Given current OS clipboard text, decide whether to encrypt-send it. Baseline/caps/loop suppression enforced here.
    pub fn local_to_send(&mut self, current: &str) -> Option<String> {
        if !self.enabled || current.is_empty() || current.len() > 64*1024 || current == self.last_clipboard { return None; }
        self.last_clipboard = current.to_string();
        if current.replace("\r\n", "\n") == self.last_incoming { return None; }
        Some(current.to_string())
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn existing_clipboard_is_baseline_and_new_local_text_sends_once() {
        let mut s=ClipboardSyncState::new(true,Some("old clipboard"));
        assert_eq!(s.local_to_send("old clipboard"),None);
        assert_eq!(s.local_to_send("new secret"),Some("new secret".into()));
        assert_eq!(s.local_to_send("new secret"),None,"同一剪贴板轮询不能重复广播");
        assert_eq!(s.local_to_send("another"),Some("another".into()));
    }
    #[test] fn remote_is_written_once_and_normalized_return_is_not_sent_back() {
        let mut s=ClipboardSyncState::new(true,Some("before"));
        assert_eq!(s.remote_to_write("来自对方\n第二行"),Some("来自对方\n第二行".into()));
        assert_eq!(s.remote_to_write("来自对方\n第二行"),None);
        s.confirm_remote_written("来自对方\r\n第二行");
        assert_eq!(s.local_to_send("来自对方\r\n第二行"),None,"Windows CRLF规范化后也不能回环");
        assert_eq!(s.local_to_send("外面新复制的内容"),Some("外面新复制的内容".into()));
    }
    #[test] fn disabled_never_reads_or_writes_and_reenable_uses_fresh_baseline() {
        let mut s=ClipboardSyncState::new(false,Some("initial"));
        assert_eq!(s.remote_to_write("incoming while off"),None);
        assert_eq!(s.local_to_send("copied while off"),None);
        s.set_enabled(true,Some("new baseline on enable"));
        assert_eq!(s.local_to_send("new baseline on enable"),None);
        assert_eq!(s.local_to_send("copied after on"),Some("copied after on".into()));
        assert_eq!(s.remote_to_write("incoming while off"),None,"关闭期间已收到的旧入站不因重新开启而自动写出");
        assert_eq!(s.remote_to_write("fresh incoming after on"),Some("fresh incoming after on".into()),"重新开启后新到的远端文字可以写入");
        assert_eq!(s.remote_to_write("fresh incoming after on"),None);
    }
    #[test] fn empty_and_oversize_local_text_never_auto_sends() {
        let mut s=ClipboardSyncState::new(true,None);
        assert_eq!(s.local_to_send(""),None);
        let huge="x".repeat(64*1024+1); assert_eq!(s.local_to_send(&huge),None);
        let ok="x".repeat(64*1024); assert_eq!(s.local_to_send(&ok).unwrap().len(),64*1024);
    }
    #[test] fn recalled_old_history_text_is_baseline_and_not_rebroadcast() {
        let mut s=ClipboardSyncState::new(true,None);
        s.remember_recalled("old inbound text");
        assert_eq!(s.local_to_send("old inbound text"),None);
    }
}
