//! Notifications, decided here in Rust so they still arrive with the window closed to the tray.
//! Each receiver event is turned into at most one toast (a small card above the tray).

use std::time::{Duration, Instant};

use serde_json::{json, Value};
use tauri::{Emitter, Manager};

use crate::{Ctx, Prefs};

pub const TOAST_W: f64 = 300.0; // 280 px card + 10 px margin each side for its shadow

fn esc(s: &str) -> String {
    s.replace('&', "&amp;").replace('<', "&lt;").replace('>', "&gt;").replace('"', "&quot;")
}

fn open_action(label: &str, solid: bool) -> Value {
    json!({ "label": label, "cmd": "open_main_from_tray", "solid": solid })
}

/// One letter per part for the little tile row: f = verified, x = broken, "" = not here yet.
fn tiles(batch: &Value) -> Vec<&'static str> {
    let extracted = batch["status"] == "EXTRACTED";
    batch["parts"]
        .as_array()
        .map(|parts| {
            parts
                .iter()
                .map(|p| match p["status"].as_str() {
                    Some("CORRUPT") => "x",
                    Some("VERIFIED") => "f",
                    _ if extracted => "f",
                    _ => "",
                })
                .collect()
        })
        .unwrap_or_default()
}

fn part_no(batch: &Value, part_name: &str) -> String {
    let n = batch["parts"]
        .as_array()
        .and_then(|ps| ps.iter().find(|p| p["part_name"] == part_name))
        .and_then(|p| p["part_index"].as_u64())
        .unwrap_or(0);
    format!("{n:02}")
}

/// (which preference gates it, the toast, optional "at most once per" throttle)
type Planned = (fn(&Prefs) -> bool, Value, Option<(String, Duration)>);

fn plan(ctx: &Ctx, kind: &str, p: &Value) -> Option<Planned> {
    let game = |v: &Value| esc(v["group_name"].as_str().unwrap_or("A game"));
    let minute = Duration::from_secs(60);
    Some(match kind {
        "extraction_finished" => {
            let g = game(p);
            match p["status"].as_str().unwrap_or("") {
                "EXTRACTED" => (
                    |f| f.extracted,
                    json!({
                        "tone": "ok", "title": format!("<strong>{g}</strong> is extracted and ready to play"), "tiles": tiles(p),
                        "actions": [{ "label": "Open folder", "cmd": "reveal", "args": { "path": p["extract_dir"] }, "solid": true }, open_action("Open Tessura", false)],
                    }),
                    None,
                ),
                "PASSWORD_REQUIRED" | "WRONG_PASSWORD" => (
                    |f| f.password,
                    json!({ "tone": "warn", "title": format!("<strong>{g}</strong> needs its password"), "actions": [open_action("Type password", true)] }),
                    None,
                ),
                // Low space mode failed partway: the parts it had freed must come again.
                "CORRUPT_PARTS" if p["error_detail"].as_str().is_some_and(|d| d.contains("Low space mode")) => (
                    |f| f.failed,
                    json!({
                        "tone": "bad", "title": format!("<strong>{g}</strong> has to be sent again"),
                        "sub": "Unpacking failed after its parts were already freed.", "tiles": tiles(p),
                        "actions": [{ "label": "Get it again", "cmd": "resend_corrupt", "args": { "batchId": p["batch_id"] }, "solid": true }, open_action("Open Tessura", false)],
                    }),
                    None,
                ),
                "CORRUPT_PARTS" => {
                    let bad: Vec<&str> = p["corrupt_parts"].as_array().map(|a| a.iter().filter_map(Value::as_str).collect()).unwrap_or_default();
                    let title = match bad.as_slice() {
                        [one] => format!("<strong>Part {}</strong> of {g} failed its checksum", part_no(p, one)),
                        _ => format!("<strong>{} parts</strong> of {g} failed their checksum", bad.len().max(1)),
                    };
                    (
                        |f| f.failed,
                        json!({
                            "tone": "bad", "title": title, "tiles": tiles(p),
                            "actions": [{ "label": "Get it again", "cmd": "resend_corrupt", "args": { "batchId": p["batch_id"] }, "solid": true }, open_action("Open Tessura", false)],
                        }),
                        None,
                    )
                }
                "STOPPED" => return None, // the user pressed Stop; they know
                _ => (
                    |f| f.failed,
                    json!({
                        "tone": "bad", "title": format!("<strong>{g}</strong> could not be extracted"),
                        "sub": p["error_detail"].as_str().unwrap_or(""), "actions": [open_action("Open Tessura", true)],
                    }),
                    None,
                ),
            }
        }
        "part_corrupt" => (
            |f| f.failed,
            json!({ "tone": "bad", "title": format!("A part of <strong>{}</strong> arrived damaged", game(p)), "sub": "The phone can send it again.", "tiles": tiles(p) }),
            Some((format!("corrupt:{}", p["batch_id"]), minute)),
        ),
        "part_verified" => {
            let batch = ctx.state.batch_json(p["batch_id"].as_str()?)?;
            let g = game(&batch);
            if batch["status"] == "COMPLETED" && batch["plain_files"] == true {
                (
                    |f| f.extracted,
                    json!({
                        "tone": "ok", "title": format!("<strong>{g}</strong> is saved on this PC"), "tiles": tiles(&batch),
                        "actions": [{ "label": "Open folder", "cmd": "reveal", "args": { "path": batch["extract_dir"] }, "solid": true }, open_action("Open Tessura", false)],
                    }),
                    None,
                )
            } else if batch["status"] == "COMPLETED" {
                (|f| f.extracted, json!({ "tone": "ok", "title": format!("All parts of <strong>{g}</strong> arrived"), "tiles": tiles(&batch), "actions": [open_action("Open Tessura", true)] }), None)
            } else {
                let no = part_no(&batch, p["part_name"].as_str().unwrap_or(""));
                (|f| f.part, json!({ "tone": "ok", "title": format!("Part <strong>{no}</strong> of {g} is in"), "tiles": tiles(&batch) }), None)
            }
        }
        "part_interrupted" => (
            |f| f.stopped,
            json!({
                "tone": "warn", "title": format!("Connection dropped on <strong>{}</strong>", esc(p["part_name"].as_str().unwrap_or("a part"))),
                "sub": "The phone can resume where it left off", "actions": [open_action("Open Tessura", false)],
            }),
            Some((format!("drop:{}", p["batch_id"]), minute)),
        ),
        "space_short" => {
            let gb = |v: &Value| format!("{:.1} GB", v.as_u64().unwrap_or(0) as f64 / 1_073_741_824.0);
            (
                |f| f.failed,
                json!({
                    "tone": "warn", "title": format!("Not enough space for <strong>{}</strong>", game(p)),
                    "sub": format!("It needs {}, this PC has {} free. The phone keeps it and tries again.", gb(&p["needed_bytes"]), gb(&p["free_space_bytes"])),
                    "actions": [open_action("Open Tessura", false)],
                }),
                Some((format!("space:{}", p["group_name"]), Duration::from_secs(1800))),
            )
        }
        "batch_cancelled" => (
            |f| f.stopped,
            json!({
                "tone": "warn", "title": format!("<strong>{}</strong> was cancelled on the phone", game(p)),
                "sub": p["device_name"].as_str().map(|d| format!("From {d}")).unwrap_or_default(),
            }),
            None,
        ),
        "client_connected" => (
            |f| f.phone,
            json!({
                "tone": "ok", "title": format!("<strong>{}</strong> connected", esc(p["device_name"].as_str().unwrap_or("Phone"))),
                "sub": if p["transport"] == "USB" { "Over USB" } else { "Over Wi-Fi" },
            }),
            Some((format!("phone:{}", p["device_id"]), Duration::from_secs(600))),
        ),
        _ => return None,
    })
}

/// Called for every receiver event, on whatever thread raised it.
pub fn on_core_event(app: &tauri::AppHandle, kind: &str, payload: &Value) {
    let _ = app.emit("tessura", json!({ "type": kind, "payload": payload }));
    let Some(ctx) = app.try_state::<Ctx>() else { return };
    let Some((wanted, toast, throttle)) = plan(&ctx, kind, payload) else { return };
    {
        let prefs = ctx.prefs.read().unwrap();
        if !prefs.on || !wanted(&prefs) {
            return;
        }
        // "Only when you're not looking": nothing pops up while the Tessura window is in front.
        let looking = app
            .get_webview_window("main")
            .is_some_and(|w| w.is_visible().unwrap_or(false) && w.is_focused().unwrap_or(false));
        if prefs.away && looking {
            return;
        }
    }
    if let Some((key, every)) = throttle {
        let mut seen = ctx.throttle.lock().unwrap();
        if seen.get(&key).is_some_and(|t| t.elapsed() < every) {
            return;
        }
        seen.insert(key, Instant::now());
    }
    push_toast(app, toast);
}

/// Queue a toast and make sure its window exists; the page pulls the queue and sizes itself.
pub fn push_toast(app: &tauri::AppHandle, toast: Value) {
    let app = app.clone();
    // Off the calling thread: creating a window must not run inside a sync command or a server task.
    tauri::async_runtime::spawn(async move {
        let Some(ctx) = app.try_state::<Ctx>() else { return };
        ctx.toasts.lock().unwrap().push(toast);
        if app.get_webview_window("toast").is_some() {
            let _ = app.emit("tessura", json!({ "type": "toast_ping", "payload": {} }));
            return;
        }
        let _ = tauri::WebviewWindowBuilder::new(&app, "toast", tauri::WebviewUrl::App("toast.html".into()))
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
            .build();
    });
}
