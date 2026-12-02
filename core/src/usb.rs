//! ADB bridge: device detection, USB-debugging guidance, `adb reverse` tunnel and
//! an on-demand USB throughput probe.

use std::io::Write;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::{Duration, Instant};

use rand::RngCore;
use serde::Serialize;

use crate::extractor::{hidden_command, which};

#[derive(Debug, Clone, Serialize)]
pub struct UsbStatus {
    pub adb_available: bool,
    pub connected: bool,
    pub authorized: bool,
    pub serial: Option<String>,
    pub model: Option<String>,
    /// ready | unauthorized | offline | no_device | no_adb
    pub state: String,
    pub message: String,
    pub tunnel_active: bool,
}

impl UsbStatus {
    fn simple(state: &str, adb: bool, message: impl Into<String>) -> Self {
        Self {
            adb_available: adb,
            connected: false,
            authorized: false,
            serial: None,
            model: None,
            state: state.into(),
            message: message.into(),
            tunnel_active: false,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct SpeedResult {
    pub success: bool,
    pub transport: String,
    pub bytes: u64,
    pub elapsed_ms: f64,
    pub megabytes_per_sec: f64,
    pub megabits_per_sec: f64,
    pub error: String,
}

impl SpeedResult {
    pub fn failed(transport: &str, err: impl Into<String>) -> Self {
        Self {
            success: false,
            transport: transport.into(),
            bytes: 0,
            elapsed_ms: 0.0,
            megabytes_per_sec: 0.0,
            megabits_per_sec: 0.0,
            error: err.into(),
        }
    }
    pub fn measured(transport: &str, bytes: u64, elapsed: Duration) -> Self {
        let secs = elapsed.as_secs_f64().max(0.001);
        Self {
            success: true,
            transport: transport.into(),
            bytes,
            elapsed_ms: round2(secs * 1000.0),
            megabytes_per_sec: round2(bytes as f64 / 1_048_576.0 / secs),
            megabits_per_sec: round2(bytes as f64 * 8.0 / 1_000_000.0 / secs),
            error: String::new(),
        }
    }
}

pub fn round2(v: f64) -> f64 {
    (v * 100.0).round() / 100.0
}

pub struct UsbBridge {
    tools_dir: Option<PathBuf>,
    pub port: u16,
}

impl UsbBridge {
    pub fn new(tools_dir: Option<PathBuf>, port: u16) -> Self {
        Self { tools_dir, port }
    }

    pub fn find_adb(&self) -> Option<PathBuf> {
        let mut c: Vec<PathBuf> = Vec::new();
        if let Some(t) = &self.tools_dir {
            for n in ["adb.exe", "platform-tools/adb.exe", "adb", "platform-tools/adb"] {
                c.push(t.join(n));
            }
        }
        if let Some(p) = which("adb") {
            c.push(p);
        }
        if let Ok(lad) = std::env::var("LOCALAPPDATA") {
            c.push(Path::new(&lad).join("Android/Sdk/platform-tools/adb.exe"));
        }
        c.into_iter().find(|p| p.is_file())
    }

    pub fn check_status(&self, setup_reverse: bool) -> UsbStatus {
        let Some(adb) = self.find_adb() else {
            return UsbStatus::simple(
                "no_adb",
                false,
                "ADB isn't installed. Put adb.exe in Tessura's tools folder or install Android Platform Tools.",
            );
        };
        let (code, out) = run_adb(&adb, &["devices", "-l"], Duration::from_secs(15));
        if code != 0 {
            return UsbStatus::simple("no_device", true, format!("Couldn't ask ADB for devices: {}", out.trim()));
        }
        let line = out
            .lines()
            .map(str::trim)
            .find(|l| !l.is_empty() && !l.starts_with("List of devices") && !l.starts_with('*'));
        let Some(line) = line else {
            return UsbStatus::simple(
                "no_device",
                true,
                "No phone on USB. Plug in the cable and turn on USB debugging in Developer options.",
            );
        };
        let mut tok = line.split_whitespace();
        let serial = tok.next().unwrap_or_default().to_string();
        let raw_state = tok.next().unwrap_or("unknown").to_string();
        let model = tok.find_map(|t| t.strip_prefix("model:")).map(|m| m.replace('_', " "));
        let base = UsbStatus {
            adb_available: true,
            connected: true,
            authorized: false,
            serial: Some(serial.clone()),
            model: model.clone(),
            state: String::new(),
            message: String::new(),
            tunnel_active: false,
        };
        if raw_state == "unauthorized" {
            return UsbStatus {
                state: "unauthorized".into(),
                message: "Phone found. Unlock it and tap Allow on the \u{201c}Allow USB debugging?\u{201d} prompt.".into(),
                ..base
            };
        }
        if raw_state != "device" {
            return UsbStatus {
                state: "offline".into(),
                message: format!("Phone is \u{201c}{raw_state}\u{201d}. Replug the cable or toggle USB debugging off and on."),
                ..base
            };
        }
        let tunnel = setup_reverse && {
            let port = format!("tcp:{}", self.port);
            run_adb(&adb, &["-s", &serial, "reverse", &port, &port], Duration::from_secs(15)).0 == 0
        };
        let label = model.clone().unwrap_or_else(|| serial.clone());
        UsbStatus {
            authorized: true,
            state: "ready".into(),
            tunnel_active: tunnel,
            message: if tunnel {
                format!("{label} connected over USB. Tunnel open on port {}.", self.port)
            } else {
                format!("{label} connected over USB.")
            },
            ..base
        }
    }

    /// Push then pull a random probe over ADB and time the phone -> PC direction.
    pub fn run_speed_test(&self, probe_mb: u64) -> SpeedResult {
        let st = self.check_status(true);
        let (Some(adb), true, Some(serial)) = (self.find_adb(), st.authorized, st.serial.clone()) else {
            return SpeedResult::failed("USB", st.message);
        };
        let bytes = probe_mb.clamp(4, 128) * 1_048_576;
        let remote = "/data/local/tmp/.tessura_usb_speed_probe.bin";
        let dir = std::env::temp_dir();
        let local = dir.join(format!("tessura_usb_{}.bin", std::process::id()));
        let pulled = dir.join(format!("tessura_usb_{}.pull", std::process::id()));

        let result = (|| {
            let mut f = std::fs::File::create(&local).map_err(|e| e.to_string())?;
            let mut chunk = vec![0u8; 1_048_576];
            rand::thread_rng().fill_bytes(&mut chunk);
            for _ in 0..(bytes / 1_048_576) {
                f.write_all(&chunk).map_err(|e| e.to_string())?;
            }
            drop(f);
            let ls = local.to_string_lossy().to_string();
            let (rc, out) = run_adb(&adb, &["-s", &serial, "push", &ls, remote], Duration::from_secs(60));
            if rc != 0 {
                return Err(format!("USB probe push failed: {}", out.trim()));
            }
            let ps = pulled.to_string_lossy().to_string();
            let t = Instant::now();
            let (rc, out) = run_adb(&adb, &["-s", &serial, "pull", remote, &ps], Duration::from_secs(60));
            let el = t.elapsed();
            if rc != 0 {
                return Err(format!("USB probe pull failed: {}", out.trim()));
            }
            Ok(SpeedResult::measured("USB", bytes, el))
        })();

        let _ = std::fs::remove_file(&local);
        let _ = std::fs::remove_file(&pulled);
        run_adb(&adb, &["-s", &serial, "shell", "rm", "-f", remote], Duration::from_secs(10));
        result.unwrap_or_else(|e| SpeedResult::failed("USB", e))
    }
}

fn run_adb(adb: &Path, args: &[&str], timeout: Duration) -> (i32, String) {
    let child = hidden_command(adb)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn();
    let mut child = match child {
        Ok(c) => c,
        Err(e) => return (127, e.to_string()),
    };
    // Drain both pipes on their own threads so a chatty adb can never block on a full pipe.
    fn drain<R: std::io::Read + Send + 'static>(r: Option<R>) -> std::thread::JoinHandle<String> {
        std::thread::spawn(move || {
            let mut s = Vec::new();
            if let Some(mut r) = r {
                let _ = r.read_to_end(&mut s);
            }
            String::from_utf8_lossy(&s).into_owned()
        })
    }
    let out = drain(child.stdout.take());
    let err = drain(child.stderr.take());
    let start = Instant::now();
    let code = loop {
        match child.try_wait() {
            Ok(Some(s)) => break s.code().unwrap_or(1),
            Ok(None) if start.elapsed() > timeout => {
                let _ = child.kill();
                let _ = child.wait();
                return (124, "ADB command timed out.".into());
            }
            Ok(None) => std::thread::sleep(Duration::from_millis(30)),
            Err(e) => return (127, e.to_string()),
        }
    };
    let mut s = out.join().unwrap_or_default();
    s.push_str(&err.join().unwrap_or_default());
    (code, s)
}
