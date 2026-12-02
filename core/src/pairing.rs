//! LAN address discovery, pairing tokens and the QR payload the Android app scans.

use std::net::{IpAddr, UdpSocket};
use std::path::Path;

use rand::RngCore;
use serde::Serialize;

#[derive(Debug, Clone, Serialize)]
pub struct PairingInfo {
    pub host: String,
    pub port: u16,
    pub pc_name: String,
    pub token: String,
}

impl PairingInfo {
    pub fn new(port: u16, token: Option<String>) -> Self {
        Self { host: detect_lan_ipv4(), port, pc_name: pc_name(), token: token.unwrap_or_else(generate_token) }
    }

    /// Compact JSON scanned by the phone (protocol v1).
    pub fn to_json(&self) -> String {
        serde_json::json!({
            "app": "tessura",
            "version": 1,
            "host": self.host,
            "port": self.port,
            "pc_name": self.pc_name,
            "token": self.token,
        })
        .to_string()
    }

    /// QR module matrix (row-major, `true` = dark), without quiet zone.
    pub fn qr_matrix(&self) -> Vec<Vec<bool>> {
        qr_matrix(&self.to_json())
    }
}

pub fn qr_matrix(payload: &str) -> Vec<Vec<bool>> {
    let code = qrcode::QrCode::with_error_correction_level(payload.as_bytes(), qrcode::EcLevel::M)
        .expect("pairing payload fits in a QR code");
    let w = code.width();
    let colors = code.to_colors();
    colors.chunks(w).map(|row| row.iter().map(|c| *c == qrcode::Color::Dark).collect()).collect()
}

/// 128-bit random hex token.
pub fn generate_token() -> String {
    let mut b = [0u8; 16];
    rand::thread_rng().fill_bytes(&mut b);
    hex::encode(b)
}

pub fn pc_name() -> String {
    std::env::var("COMPUTERNAME")
        .or_else(|_| std::env::var("HOSTNAME"))
        .ok()
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "TESSURA-PC".into())
}

/// Primary LAN IPv4: the address of the interface that carries the default route.
/// Probing a public address first skips virtual adapters (WSL, Hyper-V, Docker) that can
/// claim private ranges. No packets are sent.
pub fn detect_lan_ipv4() -> String {
    for probe in ["8.8.8.8:80", "1.1.1.1:80", "192.168.1.1:80", "10.0.0.1:80"] {
        if let Ok(sock) = UdpSocket::bind("0.0.0.0:0") {
            if sock.connect(probe).is_ok() {
                if let Ok(addr) = sock.local_addr() {
                    if let IpAddr::V4(v4) = addr.ip() {
                        if !v4.is_loopback() && !v4.is_unspecified() && !v4.is_link_local() {
                            return v4.to_string();
                        }
                    }
                }
            }
        }
    }
    "127.0.0.1".into()
}

/// Free bytes on the volume holding `path`.
pub fn free_space_bytes(path: &Path) -> u64 {
    #[cfg(windows)]
    {
        use std::os::windows::ffi::OsStrExt;
        #[link(name = "kernel32")]
        extern "system" {
            fn GetDiskFreeSpaceExW(dir: *const u16, avail: *mut u64, total: *mut u64, free: *mut u64) -> i32;
        }
        let wide: Vec<u16> = path.as_os_str().encode_wide().chain(std::iter::once(0)).collect();
        let (mut avail, mut total, mut free) = (0u64, 0u64, 0u64);
        // SAFETY: `wide` is a NUL-terminated UTF-16 path and the out-pointers are valid u64s.
        let ok = unsafe { GetDiskFreeSpaceExW(wide.as_ptr(), &mut avail, &mut total, &mut free) };
        if ok != 0 {
            return avail;
        }
        0
    }
    #[cfg(not(windows))]
    {
        let _ = path;
        0
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn qr_matrix_is_square_and_large_enough() {
        let p = PairingInfo::new(54820, Some("testtoken1234567890abcdef".into()));
        let m = p.qr_matrix();
        assert!(m.len() > 25);
        assert_eq!(m.len(), m[0].len());
        assert!(p.to_json().contains("\"app\":\"tessura\""));
    }

    #[test]
    fn token_is_32_hex_chars() {
        let t = generate_token();
        assert_eq!(t.len(), 32);
        assert!(t.chars().all(|c| c.is_ascii_hexdigit()));
    }
}
