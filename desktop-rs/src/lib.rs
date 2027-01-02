//! ErciLink Rust rewrite. 当前为账号密码自动配对核心；GUI/旧v1业务后续迁移。
pub mod account;
pub mod prefs;
pub mod secret_store;
pub mod history;
pub mod clipboard_sync;
pub mod clipboard_history;
pub mod logging;
pub mod screenshot;
pub mod global_hotkey;
pub mod context_menu;
#[cfg(windows)]
pub mod instance;
#[cfg(feature = "gui")]
pub mod gui;
