//! HTTP receiver (protocol v1, see protocol/SPEC.md). Same wire format as the Python
//! companion, so the existing Android app talks to it unchanged.

use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Instant;

use axum::body::{Body, Bytes};
use axum::extract::{ConnectInfo, DefaultBodyLimit, Extension, Path, Query, Request, State};
use axum::http::{HeaderMap, HeaderValue, StatusCode};
use axum::middleware::{self, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, head, post};
use axum::{Json, Router};
use futures_util::StreamExt;
use rand::RngCore;
use serde::Deserialize;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use tokio::io::{AsyncSeekExt, AsyncWriteExt, BufWriter};
use tokio::net::TcpListener;
use tokio::sync::oneshot;

use crate::archive_parts::basename;
use crate::pairing::{free_space_bytes, pc_name};
use crate::state::{now_ms, Batch, PartRecord, ReceiverState};
use crate::usb::round2;

type St = Arc<ReceiverState>;

fn is_loopback(addr: &SocketAddr) -> bool {
    addr.ip().is_loopback()
}

fn transport_of(addr: &SocketAddr) -> &'static str {
    if is_loopback(addr) { "USB" } else { "LAN" }
}

/// Room left over on the drive after a new game's parts, so Windows itself keeps breathing.
const SPACE_MARGIN: u64 = 256 * 1024 * 1024;

fn err(code: StatusCode, msg: &str) -> Response {
    (code, Json(json!({ "error": msg }))).into_response()
}

/// Who is calling, when the phone says so (or is known by its own key).
#[derive(Clone, Default)]
struct Caller {
    device_id: Option<String>,
    device_name: Option<String>,
}

async fn auth(State(st): State<St>, ConnectInfo(addr): ConnectInfo<SocketAddr>, mut req: Request, next: Next) -> Response {
    let expected = st.token.read().unwrap().clone();
    // Read the headers up front: nothing borrowed from the request may live across the await below.
    let (provided, header_id, device_name) = {
        let text = |k: &str| req.headers().get(k).and_then(|v| v.to_str().ok()).map(str::trim).filter(|v| !v.is_empty()).map(str::to_string);
        // An empty token header counts as no token (the first Android app sends it empty over USB).
        (text("X-Tessura-Token"), text("X-Tessura-Device-Id"), text("X-Tessura-Device"))
    };
    let by_key = provided.as_deref().and_then(|t| st.device_by_key(t));
    // Accepted: the shared pairing code, a phone's own key, or loopback without a token
    // (the USB `adb reverse` tunnel, already authorized by USB debugging, or a probe from this PC).
    let ok = expected.is_empty()
        || (is_loopback(&addr) && provided.is_none())
        || provided.as_deref() == Some(expected.as_str())
        || by_key.is_some();
    if !ok {
        return err(StatusCode::UNAUTHORIZED, "invalid_pairing_token");
    }
    let device_id = by_key.or(header_id);
    if let Some(id) = &device_id {
        st.touch_device(id, device_name.as_deref(), transport_of(&addr));
    }
    req.extensions_mut().insert(Caller { device_id, device_name });
    next.run(req).await
}

pub fn router(state: St) -> Router {
    Router::new()
        .route("/api/v1/status", get(status))
        .route("/api/v1/speedtest/download", get(speed_download))
        .route("/api/v1/speedtest/upload", post(speed_upload))
        .route("/api/v1/batches", get(list_batches).post(create_batch))
        .route("/api/v1/pair", post(pair))
        .route("/api/v1/batches/{batch_id}", get(get_batch).delete(cancel_batch))
        .route("/api/v1/batches/{batch_id}/extract", post(extract))
        .route("/api/v1/batches/{batch_id}/parts/{part_name}", head(head_part).put(put_part).delete(delete_part))
        .fallback(|| async { err(StatusCode::NOT_FOUND, "not_found") })
        .layer(middleware::from_fn_with_state(state.clone(), auth))
        .layer(DefaultBodyLimit::disable())
        .with_state(state)
}

/// Pairing: a phone that scanned the code trades it for a key of its own.
async fn pair(State(st): State<St>, ConnectInfo(addr): ConnectInfo<SocketAddr>, Extension(caller): Extension<Caller>, body: Bytes) -> Response {
    let data: Value = serde_json::from_slice(&body).unwrap_or(json!({}));
    let field = |k: &str| data.get(k).and_then(Value::as_str).map(str::trim).filter(|v| !v.is_empty()).map(str::to_string);
    let Some(id) = field("device_id").or(caller.device_id) else { return err(StatusCode::BAD_REQUEST, "device_id_required") };
    let name = field("device_name").or(caller.device_name).unwrap_or_else(|| "Phone".into());
    let key = st.pair_device(&id, &name, transport_of(&addr));
    Json(json!({ "device_id": id, "device_key": key, "pc_name": pc_name() })).into_response()
}

async fn cancel_batch(State(st): State<St>, Path(id): Path<String>) -> Response {
    if !st.cancel_batch(&id) {
        return err(StatusCode::NOT_FOUND, "batch_not_found");
    }
    Json(json!({ "cancelled": true, "batch_id": id })).into_response()
}

/// A folder name for one phone's incoming parts, so two phones sending the same game never collide.
fn device_folder(name: &str, id: &str) -> String {
    let clean: String = name.chars().filter(|c| c.is_alphanumeric() || matches!(c, ' ' | '-' | '_')).collect();
    let short: String = id.chars().filter(|c| c.is_ascii_alphanumeric()).take(4).collect();
    format!("{} ({short})", if clean.trim().is_empty() { "Phone" } else { clean.trim() })
}

async fn status(State(st): State<St>, ConnectInfo(addr): ConnectInfo<SocketAddr>, Extension(caller): Extension<Caller>) -> Response {
    let transport = transport_of(&addr);
    let device_name = caller.device_name.or_else(|| caller.device_id.as_deref().and_then(|id| st.device_name(id)));
    st.emit(
        "client_connected",
        json!({ "client_ip": addr.ip().to_string(), "transport": transport, "device_id": caller.device_id, "device_name": device_name }),
    );
    let staging = st.staging_root();
    let extract = st.extract_root();
    let free = free_space_bytes(&staging);
    Json(json!({
        "app": "tessura-pc",
        "version": env!("CARGO_PKG_VERSION"),
        "pc_name": pc_name(),
        "transport_detected": transport,
        "free_space_bytes": free,
        "staging_dir": staging,
        "extract_dir": extract,
        "extractors": st.extractor.available().names(),
    }))
    .into_response()
}

#[derive(Deserialize)]
struct SpeedQuery {
    bytes: Option<u64>,
}

async fn speed_download(State(st): State<St>, Query(q): Query<SpeedQuery>) -> Response {
    let total = q.bytes.unwrap_or(16 * 1_048_576).clamp(65_536, 134_217_728);
    let mut chunk = vec![0u8; 262_144];
    rand::thread_rng().fill_bytes(&mut chunk);
    let chunk = Bytes::from(chunk);
    let start = Instant::now();
    let stream = futures_util::stream::unfold(0u64, move |sent| {
        let chunk = chunk.clone();
        let st = st.clone();
        async move {
            if sent >= total {
                let mb_s = round2(total as f64 / 1_048_576.0 / start.elapsed().as_secs_f64().max(0.001));
                *st.last_speed_mb_s.lock().unwrap() = Some(mb_s);
                st.emit("speedtest_completed", json!({ "direction": "download", "megabytes_per_sec": mb_s }));
                return None;
            }
            let step = (total - sent).min(chunk.len() as u64);
            Some((Ok::<_, std::io::Error>(chunk.slice(..step as usize)), sent + step))
        }
    });
    Response::builder()
        .header("Content-Type", "application/octet-stream")
        .header("Content-Length", total.to_string())
        .body(Body::from_stream(stream))
        .unwrap()
}

async fn speed_upload(State(st): State<St>, ConnectInfo(addr): ConnectInfo<SocketAddr>, body: Body) -> Response {
    let start = Instant::now();
    let mut received: u64 = 0;
    let mut s = body.into_data_stream();
    while let Some(Ok(c)) = s.next().await {
        received += c.len() as u64;
    }
    let secs = start.elapsed().as_secs_f64().max(0.0005);
    let mb_s = round2(received as f64 / 1_048_576.0 / secs);
    *st.last_speed_mb_s.lock().unwrap() = Some(mb_s);
    let result = json!({
        "transport": transport_of(&addr),
        "bytes_received": received,
        "elapsed_ms": (secs * 10_000.0).round() / 10.0,
        "megabytes_per_sec": mb_s,
        "megabits_per_sec": round2(received as f64 * 8.0 / 1_000_000.0 / secs),
    });
    st.emit("speedtest_completed", result.clone());
    Json(result).into_response()
}

async fn list_batches(State(st): State<St>) -> Response {
    Json(json!({ "batches": st.snapshot() })).into_response()
}

async fn get_batch(State(st): State<St>, Path(id): Path<String>) -> Response {
    match st.batch_json(&id) {
        Some(b) => Json(b).into_response(),
        None => err(StatusCode::NOT_FOUND, "batch_not_found"),
    }
}

async fn create_batch(State(st): State<St>, ConnectInfo(addr): ConnectInfo<SocketAddr>, Extension(caller): Extension<Caller>, body: Bytes) -> Response {
    let data: Value = if body.is_empty() {
        json!({})
    } else {
        match serde_json::from_slice(&body) {
            Ok(v) => v,
            Err(e) => return err(StatusCode::BAD_REQUEST, &format!("invalid_json: {e}")),
        }
    };
    let s = |k: &str| data.get(k).and_then(Value::as_str).map(str::to_string);
    let b = |k: &str, d: bool| data.get(k).and_then(Value::as_bool).unwrap_or(d);

    let batch_id = s("batch_id").filter(|x| !x.is_empty()).unwrap_or_else(|| format!("batch-{}", now_ms()));
    let group_name = s("group_name")
        .map(|g| basename(&g).trim().to_string())
        .filter(|g| !g.is_empty() && g != "." && g != "..")
        .unwrap_or_else(|| "archive".into());
    let action = s("transfer_action").unwrap_or_default().to_uppercase();
    let transfer_action = if action == "CUT" { "CUT" } else { "COPY" }.to_string();

    let device_id = caller.device_id;
    let device_name = s("device_name")
        .filter(|n| !n.trim().is_empty())
        .or(caller.device_name)
        .or_else(|| device_id.as_deref().and_then(|id| st.device_name(id)));
    // Phones that identify themselves get their own incoming folder.
    let staging_dir = match &device_id {
        Some(id) => st.staging_root().join(device_folder(device_name.as_deref().unwrap_or(""), id)).join(&group_name),
        None => st.staging_root().join(&group_name),
    };
    let extract_dir = st.extract_root().join(&group_name);

    let mut parts = indexmap::IndexMap::new();
    for (i, item) in data.get("parts").and_then(Value::as_array).into_iter().flatten().enumerate() {
        let Some(raw) = item.get("part_name").and_then(Value::as_str) else { continue };
        let name = basename(raw).to_string();
        let idx = item.get("part_index").and_then(Value::as_u64).unwrap_or(i as u64 + 1) as u32;
        let size = item.get("size_bytes").and_then(Value::as_u64).unwrap_or(0);
        let sha = item.get("sha256").and_then(Value::as_str).filter(|x| !x.is_empty()).map(str::to_string);
        parts.insert(name.clone(), PartRecord::new(&name, idx, size, sha));
    }

    // A new game is only taken on when its parts fit next to whatever is still arriving.
    // The phone keeps the game and asks again later.
    let need: u64 = parts.values().map(|p: &PartRecord| p.size_bytes).sum();
    let (known, arriving) = {
        let b = st.batches.lock().unwrap();
        let arriving: u64 = b
            .values()
            .filter(|x| x.status == "RECEIVING")
            .flat_map(|x| x.parts.values())
            .map(|p| p.size_bytes.saturating_sub(p.received_bytes))
            .sum();
        (b.contains_key(&batch_id), arriving)
    };
    let free = free_space_bytes(&st.staging_root());
    if !known && free > 0 && need + arriving + SPACE_MARGIN > free {
        let short = json!({
            "error": "not_enough_space",
            "group_name": group_name,
            "needed_bytes": need + arriving,
            "free_space_bytes": free,
            "device_name": device_name,
        });
        st.emit("space_short", short.clone());
        return (StatusCode::INSUFFICIENT_STORAGE, Json(short)).into_response();
    }
    if let Err(e) = tokio::fs::create_dir_all(&staging_dir).await {
        return err(StatusCode::INTERNAL_SERVER_ERROR, &format!("cannot_create_staging_dir: {e}"));
    }

    let batch = Batch {
        batch_id: batch_id.clone(),
        group_name,
        transfer_action,
        // plain files are saved as they are: there is nothing to extract
        auto_extract: b("auto_extract", true) && !b("plain_files", false),
        delete_parts_on_pc_after_extract: b("delete_parts_on_pc_after_extract", false),
        archive_password: s("archive_password").filter(|p| !p.is_empty()),
        transport: s("transport").unwrap_or_else(|| transport_of(&addr).into()),
        staging_dir,
        extract_dir,
        parts,
        status: "RECEIVING".into(),
        corrupt_parts: vec![],
        error_detail: String::new(),
        created_at: now_ms(),
        device_id,
        device_name,
        low_space: false,
        files_checked: 0,
        plain_files: b("plain_files", false),
    };
    let out = batch.to_json();
    st.batches.lock().unwrap().insert(batch_id, batch);
    st.emit("batch_created", out.clone());
    (StatusCode::CREATED, Json(out)).into_response()
}

async fn extract(State(st): State<St>, Path(id): Path<String>, body: Bytes) -> Response {
    let pw = serde_json::from_slice::<Value>(&body)
        .ok()
        .and_then(|v| v.get("password").and_then(Value::as_str).map(str::to_string));
    if !st.mark_extracting(&id) {
        return err(StatusCode::NOT_FOUND, "batch_not_found");
    }
    st.spawn_extraction(id.clone(), pw);
    (StatusCode::ACCEPTED, Json(st.batch_json(&id).unwrap_or(json!({})))).into_response()
}

async fn head_part(State(st): State<St>, Path((id, part)): Path<(String, String)>) -> Response {
    let name = basename(&part).to_string();
    let (target, status) = {
        let b = st.batches.lock().unwrap();
        let Some(batch) = b.get(&id) else { return StatusCode::NOT_FOUND.into_response() };
        let status = batch.parts.get(&name).map(|p| p.status.clone()).unwrap_or_else(|| "UNKNOWN".into());
        (batch.staging_dir.join(&name), status)
    };
    let on_disk = tokio::fs::metadata(&target).await.map(|m| m.len()).unwrap_or(0);
    let mut h = HeaderMap::new();
    h.insert("X-Received-Bytes", HeaderValue::from(on_disk));
    h.insert("X-Part-Status", HeaderValue::from_str(&status).unwrap_or(HeaderValue::from_static("UNKNOWN")));
    (StatusCode::OK, h).into_response()
}

fn header<'a>(h: &'a HeaderMap, k: &str) -> Option<&'a str> {
    h.get(k).and_then(|v| v.to_str().ok())
}

async fn put_part(
    State(st): State<St>,
    Path((id, part)): Path<(String, String)>,
    headers: HeaderMap,
    body: Body,
) -> Response {
    let name = basename(&part).to_string();
    let content_len: u64 = header(&headers, "Content-Length").and_then(|v| v.parse().ok()).unwrap_or(0);
    let mut offset: u64 = header(&headers, "X-Offset").and_then(|v| v.parse().ok()).unwrap_or(0);
    let overwrite = header(&headers, "X-Overwrite").is_some_and(|v| v.eq_ignore_ascii_case("true"));
    let header_sha = header(&headers, "X-Expected-SHA256").filter(|s| !s.is_empty()).map(str::to_lowercase);

    let target = {
        let mut b = st.batches.lock().unwrap();
        let Some(batch) = b.get_mut(&id) else { return err(StatusCode::NOT_FOUND, "batch_not_found") };
        let next_index = batch.parts.len() as u32 + 1;
        let rec = batch
            .parts
            .entry(name.clone())
            .or_insert_with(|| PartRecord::new(&name, next_index, offset + content_len, None));
        if header_sha.is_some() {
            rec.expected_sha256 = header_sha;
        }
        rec.status = "RECEIVING".into();
        rec.error_detail.clear();
        batch.staging_dir.join(&name)
    };
    if let Some(dir) = target.parent() {
        let _ = tokio::fs::create_dir_all(dir).await;
    }
    if overwrite || offset == 0 {
        let _ = tokio::fs::remove_file(&target).await;
        offset = 0;
    }

    let existing = tokio::fs::metadata(&target).await.map(|m| m.len()).unwrap_or(0);
    if offset > existing {
        // The phone asked to resume past what we actually have; tell it where to restart.
        set_part(&st, &id, &name, |r| {
            r.status = "PENDING".into();
            r.received_bytes = existing;
        });
        let mut resp = (
            StatusCode::CONFLICT,
            Json(json!({ "error": "offset_beyond_received", "received_bytes": existing })),
        )
            .into_response();
        resp.headers_mut().insert("X-Received-Bytes", HeaderValue::from(existing));
        return resp;
    }

    let file = if offset > 0 {
        let f = tokio::fs::OpenOptions::new().write(true).open(&target).await;
        match f {
            Ok(mut f) => {
                // Drop any stale tail beyond the resume point, then append.
                if f.set_len(offset).await.is_err() || f.seek(std::io::SeekFrom::Start(offset)).await.is_err() {
                    return err(StatusCode::INTERNAL_SERVER_ERROR, "cannot_seek_part");
                }
                f
            }
            Err(e) => return err(StatusCode::INTERNAL_SERVER_ERROR, &format!("cannot_open_part: {e}")),
        }
    } else {
        match tokio::fs::File::create(&target).await {
            Ok(f) => f,
            Err(e) => return err(StatusCode::INTERNAL_SERVER_ERROR, &format!("cannot_create_part: {e}")),
        }
    };

    let mut out = BufWriter::with_capacity(4 * 1_048_576, file);
    let mut hasher = (offset == 0).then(Sha256::new);
    let mut written: u64 = 0;
    let mut dropped = false;
    let mut stream = body.into_data_stream();
    let mut last_report = Instant::now();
    while let Some(chunk) = stream.next().await {
        match chunk {
            Ok(c) => {
                if out.write_all(&c).await.is_err() {
                    dropped = true;
                    break;
                }
                if let Some(h) = hasher.as_mut() {
                    h.update(&c);
                }
                written += c.len() as u64;
                if last_report.elapsed().as_millis() >= 200 {
                    last_report = Instant::now();
                    let now = offset + written;
                    set_part(&st, &id, &name, |r| r.received_bytes = now);
                    st.emit("part_progress", json!({ "batch_id": id, "part_name": name, "received_bytes": now }));
                }
            }
            Err(_) => {
                dropped = true;
                break;
            }
        }
    }
    let _ = out.flush().await;
    drop(out);
    let final_size = tokio::fs::metadata(&target).await.map(|m| m.len()).unwrap_or(offset + written);

    if dropped {
        set_part(&st, &id, &name, |r| {
            r.received_bytes = final_size;
            r.status = "PENDING".into();
            r.error_detail = format!("Connection dropped at {final_size} bytes. The phone can resume from here.");
        });
        st.emit("part_interrupted", json!({ "batch_id": id, "part_name": name, "received_bytes": final_size }));
        return err(StatusCode::BAD_REQUEST, "upload_interrupted");
    }

    let digest = match hasher {
        Some(h) => hex::encode(h.finalize()),
        None => {
            let t = target.clone();
            tokio::task::spawn_blocking(move || sha256_file(&t)).await.ok().flatten().unwrap_or_default()
        }
    };

    let mut auto_extract = false;
    let mut save_plain = false;
    let (code, body) = {
        let mut b = st.batches.lock().unwrap();
        let Some(batch) = b.get_mut(&id) else { return err(StatusCode::NOT_FOUND, "batch_not_found") };
        let Some(rec) = batch.parts.get_mut(&name) else { return err(StatusCode::NOT_FOUND, "part_not_found") };
        rec.received_bytes = final_size;
        rec.actual_sha256 = Some(digest.clone());
        let expected = rec.expected_sha256.clone();
        if let Some(exp) = expected.filter(|e| !e.eq_ignore_ascii_case(&digest)) {
            rec.status = "CORRUPT".into();
            let short = |s: &str| s.chars().take(12).collect::<String>();
            rec.error_detail = format!("SHA-256 mismatch (expected {}…, got {}…)", short(&exp), short(&digest));
            if !batch.corrupt_parts.contains(&name) {
                batch.corrupt_parts.push(name.clone());
            }
            batch.status = "CORRUPT_PARTS".into();
            let snapshot = batch.to_json();
            drop(b);
            st.emit("part_corrupt", snapshot);
            return (
                StatusCode::UNPROCESSABLE_ENTITY,
                Json(json!({
                    "part_name": name, "received_bytes": final_size, "sha256": digest,
                    "verified": false, "reason": "sha256_mismatch",
                })),
            )
                .into_response();
        }
        rec.status = "VERIFIED".into();
        batch.corrupt_parts.retain(|p| p != &name);
        if batch.all_verified() {
            if batch.auto_extract {
                batch.status = "READY_TO_EXTRACT".into();
                auto_extract = true;
            } else {
                batch.status = "COMPLETED".into();
                save_plain = batch.plain_files;
            }
        }
        (
            StatusCode::OK,
            json!({
                "part_name": name, "received_bytes": final_size, "sha256": digest, "verified": true,
                "batch_status": batch.status, "can_delete_mobile_source": batch.can_delete_mobile_source(),
                "extraction": Value::Null,
            }),
        )
    };
    if save_plain {
        st.save_plain_files(&id);
    }
    st.emit("part_verified", json!({ "batch_id": id, "part_name": name, "sha256": digest }));
    if auto_extract {
        // Extraction runs off the request so multi-hour jobs never time out the phone's upload socket.
        st.spawn_extraction(id, None);
    }
    (code, Json(body)).into_response()
}

async fn delete_part(State(st): State<St>, Path((id, part)): Path<(String, String)>) -> Response {
    let name = basename(&part).to_string();
    if !st.delete_corrupt_part(&id, &name) {
        return err(StatusCode::NOT_FOUND, "part_or_batch_not_found");
    }
    Json(json!({ "deleted": true, "batch_id": id, "part_name": name })).into_response()
}

fn set_part(st: &St, id: &str, name: &str, f: impl FnOnce(&mut PartRecord)) {
    if let Some(p) = st.batches.lock().unwrap().get_mut(id).and_then(|b| b.parts.get_mut(name)) {
        f(p);
    }
}

pub fn sha256_file(path: &std::path::Path) -> Option<String> {
    use std::io::Read;
    let mut f = std::fs::File::open(path).ok()?;
    let mut h = Sha256::new();
    let mut buf = vec![0u8; 1_048_576];
    loop {
        let n = f.read(&mut buf).ok()?;
        if n == 0 {
            break;
        }
        h.update(&buf[..n]);
    }
    Some(hex::encode(h.finalize()))
}

/// Running receiver. Dropping it does not stop the server; call [`ReceiverServer::stop`].
pub struct ReceiverServer {
    pub addr: SocketAddr,
    shutdown: Option<oneshot::Sender<()>>,
}

impl ReceiverServer {
    /// Bind `host:port` and serve in the background on the current tokio runtime.
    pub async fn start(state: St, host: &str, port: u16) -> std::io::Result<Self> {
        let listener = TcpListener::bind((host, port)).await?;
        let addr = listener.local_addr()?;
        let (tx, rx) = oneshot::channel::<()>();
        let app = router(state).into_make_service_with_connect_info::<SocketAddr>();
        tokio::spawn(async move {
            let _ = axum::serve(listener, app)
                .with_graceful_shutdown(async {
                    let _ = rx.await;
                })
                .await;
        });
        Ok(Self { addr, shutdown: Some(tx) })
    }

    /// Bind the preferred port, falling back to any free port if it is taken.
    pub async fn start_with_fallback(state: St, host: &str, port: u16) -> std::io::Result<Self> {
        match Self::start(state.clone(), host, port).await {
            Ok(s) => Ok(s),
            Err(e) if e.kind() == std::io::ErrorKind::AddrInUse => Self::start(state, host, 0).await,
            Err(e) => Err(e),
        }
    }

    pub fn stop(&mut self) {
        if let Some(tx) = self.shutdown.take() {
            let _ = tx.send(());
        }
    }
}
