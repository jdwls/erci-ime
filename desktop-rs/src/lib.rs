//! ErciLink Rust rewrite. 当前为账号密码自动配对核心；GUI/旧v1业务后续迁移。
pub mod account;
#[cfg(feature = "gui")]
pub mod gui;
