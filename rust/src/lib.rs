//! Native core of the rust-shell Android terminal.

#[cfg(target_os = "android")]
mod android;
pub mod input;
pub mod keys;
pub mod pty;
pub mod session;
pub mod ssh;
pub mod ssh_config;
pub mod terminal;
