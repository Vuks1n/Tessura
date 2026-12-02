// GUI app: never open a console window, in debug or release builds.
#![windows_subsystem = "windows"]

mod notify;
mod update;

use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::Instant;

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tauri::{Emitter, Manager, State};
use tessura_core::extractor::discover_extractors;
use tessura_core::pairing::{free_space_bytes, generate_token, PairingInfo};
use tessura_core::server::ReceiverServer;
use tessura_core::state::{EventSink, ReceiverState};
use tessura_core::usb::{round2, SpeedResult, UsbBridge, UsbStatus};
use tessura_core::{default_base_dir, resolve_tools_dir, DEFAULT_PORT};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

/// Which notifications the user wants. Lives here (not in the window) so they still arrive
/// when the window is closed to the tray.
#[derive(Serialize, Deserialize, Clone)]
#[serde(default)]
pub struct Prefs {
    pub on: bool,
    pub extracted: bool,
    pub failed: bool,
    pub password: bool,
    pub stopped: bool,
    pub part: bool,
    pub phone: bool,
    /// Skip notifications while the Tessura window is in front.
    pub away: bool,
}

impl Default for Prefs {
    fn default() -> Self {
        Self { on: true, extracted: true, failed: true, password: true, stopped: true, part: false, phone: false, away: true }
    }
}

/// Settings kept between launches, so the phone stays paired and the extract folder sticks.
#[derive(Serialize, Deserialize, Default)]
struct Settings {
    token: Option<String>,
    extract_dir: Option<PathBuf>,
    #[serde(default)]
    notify: Prefs,
    #[serde(default)]
    low_space: bool,
    /// Off = look for a newer Tessura on GitHub at start (the default).
    #[serde(default)]
    no_update_check: bool,
}

pub struct Ctx {
    pub state: Arc<ReceiverState>,
    pairing: RwLock<PairingInfo>,
    usb: UsbBridge,
    settings_path: PathBuf,
    _server: Mutex<ReceiverServer>,
    pub toasts: Mutex<Vec<Value>>,
    pub prefs: RwLock<Prefs>,
    pub throttle: Mutex<HashMap<String, Instant>>,
    /// The newer release found on GitHub, if any: {version, url}.
    update: Mutex<Option<Value>>,
    no_update_check: AtomicBool,
}

impl Ctx {
    fn save_settings(&self) {
        let s = Settings {
            token: Some(self.pairing.read().unwrap().token.clone()),
            extract_dir: Some(self.state.extract_root()),
            notify: self.prefs.read().unwrap().clone(),
            low_space: self.state.low_space.load(Ordering::Relaxed),
            no_update_check: self.no_update_check.load(Ordering::Relaxed),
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
        "devices": ctx.state.devices_json(),
        "notify": *ctx.prefs.read().unwrap(),
        "low_space": ctx.state.low_space.load(Ordering::Relaxed),
        "update": ctx.update.lock().unwrap().clone(),
        "update_check": !ctx.no_update_check.load(Ordering::Relaxed),
        "repo_url": update::REPO_URL,
        "made_by": update::MADE_BY,
        "free_space_bytes": free_space_bytes(&ctx.state.staging_root()),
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

/// A new shared code for pairing. Phones that already have their own key keep working.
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
fn forget_device(ctx: State<Ctx>, device_id: String) -> bool {
    ctx.state.forget_device(&device_id)
}

#[tauri::command]
fn set_pref(ctx: State<Ctx>, key: String, value: bool) {
    {
        let mut p = ctx.prefs.write().unwrap();
        match key.as_str() {
            "on" => p.on = value,
            "extracted" => p.extracted = value,
            "failed" => p.failed = value,
            "password" => p.password = value,
            "stopped" => p.stopped = value,
            "part" => p.part = value,
            "phone" => p.phone = value,
            "away" => p.away = value,
            _ => return,
        }
    }
    ctx.save_settings();
}

/// Look for a newer release right now. Null when this is the latest.
#[tauri::command]
async fn check_update_now(app: tauri::AppHandle) -> Result<Value, String> {
    let found = tauri::async_runtime::spawn_blocking(update::check).await.map_err(|e| e.to_string())??;
    *app.state::<Ctx>().update.lock().unwrap() = found.clone();
    Ok(found.unwrap_or(Value::Null))
}

/// Download and install the update that was found, then let its installer restart Tessura.
#[tauri::command]
async fn install_update(app: tauri::AppHandle) -> Result<(), String> {
    let found = {
        let ctx = app.state::<Ctx>();
        // Closing in the middle of unpacking would throw that work away.
        if ctx.state.snapshot().iter().any(|b| b["status"] == "EXTRACTING") {
            return Err("A game is being unpacked. Install the update when it is done.".into());
        }
        let found = ctx.update.lock().unwrap().clone();
        found.ok_or("There is no update to install.")?
    };
    tauri::async_runtime::spawn_blocking(move || update::install(&found)).await.map_err(|e| e.to_string())??;
    app.exit(0);
    Ok(())
}

/// Switch the look-for-updates-at-start check, and the notice that comes with it, on or off.
#[tauri::command]
fn set_update_check(ctx: State<Ctx>, value: bool) {
    ctx.no_update_check.store(!value, Ordering::Relaxed);
    if !value {
        *ctx.update.lock().unwrap() = None;
    }
    ctx.save_settings();
}

/// Open one of the project's GitHub pages (a release, the repo) in the browser. Nothing else.
#[tauri::command]
fn open_url(url: String) -> Result<(), String> {
    if !url.starts_with("https://github.com/") {
        return Err("Only the project's GitHub pages can be opened from here.".into());
    }
    std::process::Command::new("explorer").arg(&url).spawn().map(|_| ()).map_err(|e| e.to_string())
}

#[tauri::command]
fn set_low_space(ctx: State<Ctx>, value: bool) {
    ctx.state.low_space.store(value, Ordering::Relaxed);
    ctx.save_settings();
}

#[tauri::command]
fn test_toast(app: tauri::AppHandle) {
    notify::push_toast(
        &app,
        json!({ "tone": "ok", "title": "<strong>Test</strong>: this is how a finished transfer looks", "tiles": ["f", "f", "f"] }),
    );
}

#[tauri::command]
fn reveal(path: PathBuf) -> Result<(), String> {
    let _ = std::fs::create_dir_all(&path);
    std::process::Command::new("explorer").arg(&path).spawn().map(|_| ()).map_err(|e| e.to_string())
}

/// Really quit (closing the window only goes to the tray).
#[tauri::command]
fn quit_app(app: tauri::AppHandle) {
    app.exit(0);
}

// ---------------------------------------------------------------------------
// Windows. Closing the main window destroys it, and the hidden helper windows with it, so
// WebView2 unloads and tray mode costs a few MB. The receiver keeps running in Rust.
// ---------------------------------------------------------------------------

/// Open the main window: bring it forward, or build it again if it was closed to the tray.
pub fn show_main(app: &tauri::AppHandle) {
    if let Some(w) = app.get_webview_window("main") {
        let _ = w.show();
        let _ = w.unminimize();
        let _ = w.set_focus();
        return;
    }
    if let Some(cfg) = app.config().app.windows.iter().find(|w| w.label == "main") {
        // The config keeps the window hidden at launch (see `--tray` in setup), so ask for it here.
        if let Ok(builder) = tauri::WebviewWindowBuilder::from_config(app, cfg) {
            let _ = builder.visible(true).build();
        }
    }
}

/// With the main window gone, a hidden helper window only holds WebView2 in memory.
fn release_if_tray_only(app: &tauri::AppHandle, label: &str) {
    if app.get_webview_window("main").is_some() {
        return;
    }
    if let Some(w) = app.get_webview_window(label) {
        if !w.is_visible().unwrap_or(false) {
            let _ = w.destroy();
        }
    }
}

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
    release_if_tray_only(app, "tray");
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

// async on purpose: on Windows a sync command must not create or destroy windows.
#[tauri::command]
async fn open_main_from_tray(app: tauri::AppHandle) {
    hide_popup(&app);
    show_main(&app);
}

#[tauri::command]
async fn close_tray_popup(app: tauri::AppHandle) {
    hide_popup(&app);
}

#[tauri::command]
fn take_toasts(ctx: State<Ctx>) -> Vec<Value> {
    std::mem::take(&mut *ctx.toasts.lock().unwrap())
}

/// The toast page reports its height; 0 means nothing left to show.
#[tauri::command]
async fn toast_resize(app: tauri::AppHandle, height: f64) {
    let Some(w) = app.get_webview_window("toast") else { return };
    if height < 1.0 {
        let _ = w.hide();
        release_if_tray_only(&app, "toast");
        return;
    }
    let _ = w.set_size(tauri::LogicalSize::new(notify::TOAST_W, height));
    if let Ok(Some(m)) = w.primary_monitor() {
        let sf = m.scale_factor();
        let wa = m.work_area(); // screen minus the taskbar
        let x = wa.position.x as f64 + wa.size.width as f64 - (notify::TOAST_W + 6.0) * sf;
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
        .on_window_event(|window, event| match (window.label(), event) {
            // The main window really closes; Rust keeps receiving. Let go of hidden helpers too.
            ("main", tauri::WindowEvent::Destroyed) => {
                let app = window.app_handle().clone();
                tauri::async_runtime::spawn(async move {
                    release_if_tray_only(&app, "tray");
                    release_if_tray_only(&app, "toast");
                });
            }
            ("main", _) => {}
            // Tray card and toasts are hidden, not closed, by Alt+F4 and the like. Click-away
            // closing of the tray card lives in tray.js (Focused(false) fires spuriously on show).
            (label, tauri::WindowEvent::CloseRequested { api, .. }) => {
                api.prevent_close();
                if label == "tray" {
                    hide_popup(window.app_handle());
                } else {
                    let _ = window.hide();
                }
            }
            _ => {}
        })
        .setup(|app| {
            build_tray(app)?;
            let config_dir = app.path().app_config_dir().unwrap_or_else(|_| default_base_dir());
            let settings_path = config_dir.join("settings.json");
            let settings: Settings = std::fs::read(&settings_path)
                .ok()
                .and_then(|b| serde_json::from_slice(&b).ok())
                .unwrap_or_default();

            let handle = app.handle().clone();
            let sink: EventSink = Arc::new(move |kind: &str, payload: Value| notify::on_core_event(&handle, kind, &payload));

            let token = settings.token.filter(|t| t.len() >= 16).unwrap_or_else(generate_token);
            let base = default_base_dir();
            let state = ReceiverState::new(
                base.join("Staging"),
                settings.extract_dir.unwrap_or_else(|| base.join("Extracted")),
                token.clone(),
                resolve_tools_dir(),
                Some(sink),
                Some(config_dir.join("state.json")), // transfers and paired phones survive a restart
            );
            state.low_space.store(settings.low_space, Ordering::Relaxed);
            let server = tauri::async_runtime::block_on(ReceiverServer::start_with_fallback(
                state.clone(),
                "0.0.0.0",
                DEFAULT_PORT,
            ))?;
            let port = server.addr.port();

            let look_for_update = !settings.no_update_check;
            let ctx = Ctx {
                update: Mutex::new(None),
                no_update_check: AtomicBool::new(settings.no_update_check),
                pairing: RwLock::new(PairingInfo::new(port, Some(token))),
                usb: UsbBridge::new(state.tools_dir.clone(), port),
                state: state.clone(),
                settings_path,
                _server: Mutex::new(server),
                toasts: Mutex::new(Vec::new()),
                prefs: RwLock::new(settings.notify),
                throttle: Mutex::new(HashMap::new()),
            };
            ctx.save_settings();
            app.manage(ctx);
            if look_for_update {
                // A little after start, off the main thread: a slow network must not hold the window up.
                let handle = app.handle().clone();
                std::thread::spawn(move || {
                    std::thread::sleep(std::time::Duration::from_secs(8));
                    let Ok(Some(found)) = update::check() else { return };
                    if let Some(ctx) = handle.try_state::<Ctx>() {
                        *ctx.update.lock().unwrap() = Some(found.clone());
                    }
                    let _ = handle.emit("tessura", json!({ "type": "update_available", "payload": found }));
                    notify::push_toast(
                        &handle,
                        json!({
                            "tone": "warn",
                            "title": format!("<strong>Tessura {}</strong> is out", found["version"].as_str().unwrap_or("")),
                            "sub": format!("You have {}. Switch this notice off in Settings.", env!("CARGO_PKG_VERSION")),
                            "actions": [if found["installer"].is_string() {
                                json!({ "label": "Install", "cmd": "install_update", "solid": true })
                            } else {
                                json!({ "label": "Get it", "cmd": "open_url", "args": { "url": found["url"] }, "solid": true })
                            }],
                        }),
                    );
                });
            }
            state.resume_interrupted();
            // `--tray` is how Windows starts Tessura at sign-in: receive in the background, no
            // window. Opening it from the Start menu or the tray icon shows the window as usual.
            if std::env::args().any(|a| a == "--tray") {
                if let Some(w) = app.get_webview_window("main") {
                    let _ = w.destroy();
                }
            } else {
                show_main(app.handle());
            }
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
            forget_device,
            set_pref,
            set_low_space,
            check_update_now,
            install_update,
            set_update_check,
            open_url,
            test_toast,
            reveal,
            quit_app,
            open_main_from_tray,
            close_tray_popup,
            take_toasts,
            toast_resize,
        ])
        .build(tauri::generate_context!())
        .expect("failed to start Tessura")
        .run(|_app, event| {
            // No windows is normal here (tray mode). Only an explicit Quit ends the app.
            if let tauri::RunEvent::ExitRequested { api, code, .. } = event {
                if code.is_none() {
                    api.prevent_exit();
                }
            }
        });
}
