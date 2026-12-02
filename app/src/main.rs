// GUI app: never open a console window, in debug or release builds.
#![windows_subsystem = "windows"]

use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::Instant;

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tauri::{Emitter, Manager, State};
use tessura_core::extractor::discover_extractors;
use tessura_core::pairing::{generate_token, PairingInfo};
use tessura_core::server::ReceiverServer;
use tessura_core::state::{EventSink, ReceiverState};
use tessura_core::usb::{round2, SpeedResult, UsbBridge, UsbStatus};
use tessura_core::{default_base_dir, resolve_tools_dir, DEFAULT_PORT};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

/// Settings kept between launches, so the phone stays paired and the extract folder sticks.
#[derive(Serialize, Deserialize, Default)]
struct Settings {
    token: Option<String>,
    extract_dir: Option<PathBuf>,
}

struct Ctx {
    state: Arc<ReceiverState>,
    pairing: RwLock<PairingInfo>,
    usb: UsbBridge,
    settings_path: PathBuf,
    _server: Mutex<ReceiverServer>,
    toasts: Mutex<Vec<Value>>,
}

impl Ctx {
    fn save_settings(&self) {
        let s = Settings {
            token: Some(self.pairing.read().unwrap().token.clone()),
            extract_dir: Some(self.state.extract_root()),
        };
        if let Some(dir) = self.settings_path.parent() {
            let _ = std::fs::create_dir_all(dir);
        }
        let _ = std::fs::write(&self.settings_path, serde_json::to_vec_pretty(&s).unwrap_or_default());
    }
}

#[tauri::command]
fn snapshot(ctx: State<Ctx>) -> Value {
    let pairing = ctx.pairing.read().unwrap().clone();
    let tools = discover_extractors(ctx.state.tools_dir.as_deref());
    json!({
        "version": env!("CARGO_PKG_VERSION"),
        "user_name": std::env::var("USERNAME").or_else(|_| std::env::var("USER")).unwrap_or_default(),
        "pairing": pairing,
        "qr": pairing.qr_matrix(),
        "batches": ctx.state.snapshot(),
        "staging_dir": ctx.state.staging_root(),
        "extract_dir": ctx.state.extract_root(),
        "tools": {
            "seven_zip": tools.seven_zip,
            "unrar": tools.unrar,
            "adb": ctx.usb.find_adb(),
            "dir": ctx.state.tools_dir,
        },
        "last_speed_mb_s": *ctx.state.last_speed_mb_s.lock().unwrap(),
    })
}

#[tauri::command]
async fn check_usb(app: tauri::AppHandle) -> UsbStatus {
    tauri::async_runtime::spawn_blocking(move || app.state::<Ctx>().usb.check_status(true))
        .await
        .unwrap_or_else(|e| panic!("usb check: {e}"))
}

#[tauri::command]
async fn usb_speed_test(app: tauri::AppHandle) -> SpeedResult {
    tauri::async_runtime::spawn_blocking(move || app.state::<Ctx>().usb.run_speed_test(24))
        .await
        .unwrap_or_else(|e| SpeedResult::failed("USB", e.to_string()))
}

/// Report the phone-measured Wi-Fi speed if the phone has run its test; otherwise measure
/// this PC's receive ceiling over loopback so the user knows the PC is not the bottleneck.
#[tauri::command]
async fn lan_speed_check(ctx: State<'_, Ctx>) -> Result<Value, String> {
    if let Some(mb) = *ctx.state.last_speed_mb_s.lock().unwrap() {
        return Ok(json!({ "source": "phone", "megabytes_per_sec": mb, "megabits_per_sec": round2(mb * 8.388608) }));
    }
    let port = ctx.pairing.read().unwrap().port;
    let total: u64 = 16 * 1_048_576;
    let start = Instant::now();
    let mut s = tokio::net::TcpStream::connect(("127.0.0.1", port)).await.map_err(|e| e.to_string())?;
    let req = format!("GET /api/v1/speedtest/download?bytes={total} HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n");
    s.write_all(req.as_bytes()).await.map_err(|e| e.to_string())?;
    let mut buf = vec![0u8; 262_144];
    let mut got = 0u64;
    loop {
        let n = s.read(&mut buf).await.map_err(|e| e.to_string())?;
        if n == 0 {
            break;
        }
        got += n as u64;
    }
    let secs = start.elapsed().as_secs_f64().max(0.001);
    // The loopback probe also records itself as the "last speed"; clear it so only phone runs count.
    *ctx.state.last_speed_mb_s.lock().unwrap() = None;
    Ok(json!({ "source": "loopback", "megabytes_per_sec": round2(got as f64 / 1_048_576.0 / secs) }))
}

#[tauri::command]
fn extract(ctx: State<Ctx>, batch_id: Option<String>, password: Option<String>) -> Result<String, String> {
    let id = batch_id.or_else(|| ctx.state.latest_batch_id()).ok_or("Nothing received yet.")?;
    if !ctx.state.mark_extracting(&id) {
        return Err("That transfer is no longer in the list.".into());
    }
    ctx.state.spawn_extraction(id.clone(), password.filter(|p| !p.is_empty()));
    Ok(id)
}

#[tauri::command]
fn resend_corrupt(ctx: State<Ctx>, batch_id: String) -> Vec<String> {
    ctx.state.delete_all_corrupt(&batch_id)
}

#[tauri::command]
fn stop(ctx: State<Ctx>, batch_id: Option<String>) -> bool {
    ctx.state.stop(batch_id.as_deref())
}

#[derive(Deserialize)]
struct PartRef {
    batch_id: String,
    part_name: String,
}

#[tauri::command]
fn remove_parts(ctx: State<Ctx>, parts: Vec<PartRef>, delete_files: bool) -> usize {
    parts.iter().filter(|p| ctx.state.remove_part(&p.batch_id, &p.part_name, delete_files)).count()
}

#[tauri::command]
fn clear_all(ctx: State<Ctx>, delete_files: bool) -> usize {
    ctx.state.clear_all(delete_files)
}

#[tauri::command]
fn set_extract_dir(ctx: State<Ctx>, path: PathBuf) {
    ctx.state.set_extract_root(path);
    ctx.save_settings();
}

#[tauri::command]
fn new_pair_key(ctx: State<Ctx>) -> PairingInfo {
    let token = generate_token();
    *ctx.state.token.write().unwrap() = token.clone();
    let p = {
        let mut w = ctx.pairing.write().unwrap();
        *w = PairingInfo::new(w.port, Some(token));
        w.clone()
    };
    ctx.save_settings();
    ctx.state.emit("pairing_changed", json!({}));
    p
}

#[tauri::command]
fn reveal(path: PathBuf) -> Result<(), String> {
    let _ = std::fs::create_dir_all(&path);
    std::process::Command::new("explorer").arg(&path).spawn().map(|_| ()).map_err(|e| e.to_string())
}

/// Really quit (the window's close button only hides to the tray).
#[tauri::command]
fn quit_app(app: tauri::AppHandle) {
    app.exit(0);
}

/// Bring the main window back from the tray (or from behind other windows).
fn show_main(app: &tauri::AppHandle) {
    if let Some(w) = app.get_webview_window("main") {
        let _ = w.show();
        let _ = w.unminimize();
        let _ = w.set_focus();
        let _ = app.emit("tessura", json!({ "type": "window_shown", "payload": {} }));
    }
}

// ---------------------------------------------------------------------------
// Tray: a small status card pops up above the icon (instead of the stock Windows menu).
// ---------------------------------------------------------------------------

/// Popup size in logical pixels; the card inside leaves a 10 px margin for its shadow.
const TRAY_W: f64 = 320.0;
const TRAY_H: f64 = 262.0;
/// When the popup last hid itself on losing focus, so the click on the tray icon that
/// caused that blur doesn't immediately reopen it.
static TRAY_HIDDEN_AT: AtomicU64 = AtomicU64::new(0);

fn now_ms() -> u64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

/// The popup is created on first use only, so it costs nothing until someone clicks the icon.
fn tray_popup(app: &tauri::AppHandle) -> tauri::Result<tauri::WebviewWindow> {
    if let Some(w) = app.get_webview_window("tray") {
        return Ok(w);
    }
    tauri::WebviewWindowBuilder::new(app, "tray", tauri::WebviewUrl::App("tray.html".into()))
        .title("Tessura")
        .inner_size(TRAY_W, TRAY_H)
        .resizable(false)
        .decorations(false)
        .transparent(true)
        .shadow(false)
        .always_on_top(true)
        .skip_taskbar(true)
        .visible(false)
        .build()
}

fn hide_popup(app: &tauri::AppHandle) {
    if let Some(w) = app.get_webview_window("tray") {
        if w.is_visible().unwrap_or(false) {
            let _ = w.hide();
            TRAY_HIDDEN_AT.store(now_ms(), Ordering::SeqCst);
            let _ = app.emit("tessura", json!({ "type": "tray_hidden", "payload": {} }));
        }
    }
}

fn toggle_popup(app: &tauri::AppHandle, cursor: tauri::PhysicalPosition<f64>) {
    if app.get_webview_window("tray").is_some_and(|w| w.is_visible().unwrap_or(false)) {
        hide_popup(app);
        return;
    }
    if now_ms().saturating_sub(TRAY_HIDDEN_AT.load(Ordering::SeqCst)) < 300 {
        return; // this click is the one that just closed it
    }
    let Ok(w) = tray_popup(app) else { return };
    let sf = w.scale_factor().unwrap_or(1.0);
    let (pw, ph) = (TRAY_W * sf, TRAY_H * sf);
    // Sit just above the cursor, right edge near the icon, kept on screen.
    let mut x = cursor.x - pw + 28.0 * sf;
    let mut y = cursor.y - ph - 2.0 * sf;
    if let Ok(Some(m)) = w.monitor_from_point(cursor.x, cursor.y) {
        let (mx, my) = (m.position().x as f64, m.position().y as f64);
        let (mw, mh) = (m.size().width as f64, m.size().height as f64);
        x = x.clamp(mx + 4.0, (mx + mw - pw - 4.0).max(mx + 4.0));
        if y < my {
            y = cursor.y + 8.0 * sf; // taskbar at the top of the screen
        }
        y = y.min(my + mh - ph);
    }
    let _ = w.set_position(tauri::PhysicalPosition::new(x, y));
    let _ = w.show();
    let _ = w.set_focus();
    let _ = app.emit("tessura", json!({ "type": "tray_shown", "payload": {} }));
}

#[tauri::command]
fn open_main_from_tray(app: tauri::AppHandle) {
    hide_popup(&app);
    show_main(&app);
}

#[tauri::command]
fn close_tray_popup(app: tauri::AppHandle) {
    hide_popup(&app);
}

// ---------------------------------------------------------------------------
// Notifications: small Tessura cards stacked above the tray. The main window decides what
// to notify (it knows the user's choices); this side only queues, sizes and places them.
// ---------------------------------------------------------------------------

const TOAST_W: f64 = 300.0; // 280 px card + 10 px margin each side for its shadow

// async on purpose: on Windows a sync command that creates a window deadlocks / does nothing.
#[tauri::command]
async fn show_toast(app: tauri::AppHandle, toast: Value) -> Result<(), String> {
    app.state::<Ctx>().toasts.lock().unwrap().push(toast);
    if app.get_webview_window("toast").is_none() {
        // First toast: the page pulls the queue once it has loaded.
        tauri::WebviewWindowBuilder::new(&app, "toast", tauri::WebviewUrl::App("toast.html".into()))
            .title("Tessura")
            .inner_size(TOAST_W, 10.0)
            .resizable(false)
            .decorations(false)
            .transparent(true)
            .shadow(false)
            .always_on_top(true)
            .skip_taskbar(true)
            .focused(false)
            .visible(false)
            .build()
            .map_err(|e| e.to_string())?;
    } else {
        let _ = app.emit("tessura", json!({ "type": "toast_ping", "payload": {} }));
    }
    Ok(())
}

#[tauri::command]
fn take_toasts(ctx: State<Ctx>) -> Vec<Value> {
    std::mem::take(&mut *ctx.toasts.lock().unwrap())
}

/// The page reports its height; 0 means nothing left to show.
#[tauri::command]
fn toast_resize(app: tauri::AppHandle, height: f64) {
    let Some(w) = app.get_webview_window("toast") else { return };
    if height < 1.0 {
        let _ = w.hide();
        return;
    }
    let _ = w.set_size(tauri::LogicalSize::new(TOAST_W, height));
    if let Ok(Some(m)) = w.primary_monitor() {
        let sf = m.scale_factor();
        let wa = m.work_area(); // screen minus the taskbar
        let x = wa.position.x as f64 + wa.size.width as f64 - (TOAST_W + 6.0) * sf;
        let y = wa.position.y as f64 + wa.size.height as f64 - (height + 6.0) * sf;
        let _ = w.set_position(tauri::PhysicalPosition::new(x, y));
    }
    if !w.is_visible().unwrap_or(false) {
        let _ = w.show();
    }
}

fn build_tray(app: &tauri::App) -> tauri::Result<()> {
    use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};

    let mut tray = TrayIconBuilder::with_id("tessura")
        .tooltip("Tessura")
        .on_tray_icon_event(|tray, e| match e {
            TrayIconEvent::Click { button_state: MouseButtonState::Up, position, button: MouseButton::Left | MouseButton::Right, .. } => {
                toggle_popup(tray.app_handle(), position);
            }
            TrayIconEvent::DoubleClick { button: MouseButton::Left, .. } => {
                hide_popup(tray.app_handle());
                show_main(tray.app_handle());
            }
            _ => {}
        });
    if let Some(icon) = app.default_window_icon() {
        tray = tray.icon(icon.clone());
    }
    tray.build(app)?;
    Ok(())
}

fn main() {
    tauri::Builder::default()
        // Launching Tessura again just brings the running copy forward (it owns the port).
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| show_main(app)))
        .plugin(tauri_plugin_dialog::init())
        .on_window_event(|window, event| {
            if window.label() != "main" {
                // Tray card and toasts are only ever hidden, never destroyed. Click-away closing of
                // the tray card lives in tray.js: Focused(false) also fires as focus moves into the
                // webview right after showing, which made the card flicker.
                if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                    api.prevent_close();
                    if window.label() == "tray" {
                        hide_popup(window.app_handle());
                    } else {
                        let _ = window.hide();
                    }
                }
                return;
            }
            // Closing the main window keeps receiving in the background; Quit is in the tray card.
            if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                api.prevent_close();
                let _ = window.hide();
                let _ = window.emit("tessura", json!({ "type": "window_hidden", "payload": {} }));
            }
        })
        .setup(|app| {
            build_tray(app)?;
            let settings_path = app
                .path()
                .app_config_dir()
                .unwrap_or_else(|_| default_base_dir())
                .join("settings.json");
            let settings: Settings = std::fs::read(&settings_path)
                .ok()
                .and_then(|b| serde_json::from_slice(&b).ok())
                .unwrap_or_default();

            let handle = app.handle().clone();
            let sink: EventSink = Arc::new(move |kind: &str, payload: Value| {
                let _ = handle.emit("tessura", json!({ "type": kind, "payload": payload }));
            });

            let token = settings.token.filter(|t| t.len() >= 16).unwrap_or_else(generate_token);
            let base = default_base_dir();
            let state = ReceiverState::new(
                base.join("Staging"),
                settings.extract_dir.unwrap_or_else(|| base.join("Extracted")),
                token.clone(),
                resolve_tools_dir(),
                Some(sink),
            );
            let server = tauri::async_runtime::block_on(ReceiverServer::start_with_fallback(
                state.clone(),
                "0.0.0.0",
                DEFAULT_PORT,
            ))?;
            let port = server.addr.port();

            let ctx = Ctx {
                pairing: RwLock::new(PairingInfo::new(port, Some(token))),
                usb: UsbBridge::new(state.tools_dir.clone(), port),
                state,
                settings_path,
                _server: Mutex::new(server),
                toasts: Mutex::new(Vec::new()),
            };
            ctx.save_settings();
            app.manage(ctx);
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            snapshot,
            check_usb,
            usb_speed_test,
            lan_speed_check,
            extract,
            resend_corrupt,
            stop,
            remove_parts,
            clear_all,
            set_extract_dir,
            new_pair_key,
            reveal,
            quit_app,
            open_main_from_tray,
            close_tray_popup,
            show_toast,
            take_toasts,
            toast_resize,
        ])
        .run(tauri::generate_context!())
        .expect("failed to start Tessura");
}
