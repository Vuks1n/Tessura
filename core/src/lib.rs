//! Tessura PC core: the receiver, verifier and extractor behind the desktop app and the
//! headless CLI. Wire-compatible with the Android app (protocol v1).

pub mod archive_parts;
pub mod extractor;
pub mod pairing;
pub mod server;
pub mod state;
pub mod usb;

use std::path::PathBuf;

pub const DEFAULT_PORT: u16 = 54820;

/// `~/Downloads/Tessura`
pub fn default_base_dir() -> PathBuf {
    let home = std::env::var_os("USERPROFILE")
        .or_else(|| std::env::var_os("HOME"))
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("."));
    home.join("Downloads").join("Tessura")
}

/// `tools/` next to the executable (holds optional adb.exe, 7z.exe, UnRAR.exe).
pub fn resolve_tools_dir() -> Option<PathBuf> {
    let exe = std::env::current_exe().ok()?;
    let dir = exe.parent()?.join("tools");
    Some(dir)
}
