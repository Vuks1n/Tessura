//! End-to-end receiver tests, ported from the Python companion's suite:
//! resumable upload, SHA-256 verify, corrupt-volume detection, delete + resend + re-extract,
//! speed test, and the PC-side stop/remove/delete controls.

use std::io::Write;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use reqwest::{Client, Method, StatusCode};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use tessura_core::server::ReceiverServer;
use tessura_core::state::ReceiverState;

const TOKEN: &str = "testtoken1234567890abcdef";

struct Harness {
    _tmp: tempfile::TempDir,
    staging: PathBuf,
    extracted: PathBuf,
    state: Arc<ReceiverState>,
    _server: ReceiverServer,
    base: String,
    http: Client,
}

impl Harness {
    async fn new() -> Self {
        let tmp = tempfile::tempdir().unwrap();
        let staging = tmp.path().join("staging");
        let extracted = tmp.path().join("extracted");
        let state = ReceiverState::new(staging.clone(), extracted.clone(), TOKEN.into(), None, None, None);
        let server = ReceiverServer::start(state.clone(), "127.0.0.1", 0).await.unwrap();
        let base = format!("http://{}", server.addr);
        Self { _tmp: tmp, staging, extracted, state, _server: server, base, http: Client::new() }
    }

    async fn req(&self, method: Method, path: &str, body: Option<Vec<u8>>, headers: &[(&str, String)]) -> (StatusCode, reqwest::header::HeaderMap, Vec<u8>) {
        let mut r = self.http.request(method, format!("{}{}", self.base, path)).header("X-Tessura-Token", TOKEN);
        for (k, v) in headers {
            r = r.header(*k, v);
        }
        if let Some(b) = body {
            r = r.body(b);
        }
        let resp = r.send().await.unwrap();
        let status = resp.status();
        let h = resp.headers().clone();
        (status, h, resp.bytes().await.unwrap().to_vec())
    }

    async fn put(&self, path: &str, data: &[u8], extra: &[(&str, String)]) -> (StatusCode, Value) {
        let (s, _, b) = self.req(Method::PUT, path, Some(data.to_vec()), extra).await;
        (s, serde_json::from_slice(&b).unwrap_or(Value::Null))
    }

    async fn create(&self, manifest: Value) -> StatusCode {
        self.req(Method::POST, "/api/v1/batches", Some(manifest.to_string().into_bytes()), &[("Content-Type", "application/json".into())])
            .await
            .0
    }

    async fn await_batch(&self, id: &str) -> Value {
        for _ in 0..100 {
            let (s, _, raw) = self.req(Method::GET, &format!("/api/v1/batches/{id}"), None, &[]).await;
            assert_eq!(s, StatusCode::OK);
            let v: Value = serde_json::from_slice(&raw).unwrap();
            if !matches!(v["status"].as_str(), Some("RECEIVING" | "READY_TO_EXTRACT" | "EXTRACTING")) {
                return v;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        panic!("batch {id} did not settle");
    }
}

fn make_zip(name: &str, content: &[u8]) -> Vec<u8> {
    let mut buf = std::io::Cursor::new(Vec::new());
    {
        let mut zw = zip::ZipWriter::new(&mut buf);
        let opts = zip::write::SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated);
        zw.start_file(name, opts).unwrap();
        zw.write_all(content).unwrap();
        zw.finish().unwrap();
    }
    buf.into_inner()
}

/// Flip a byte inside the first entry's compressed data (deterministic CRC/inflate failure).
fn corrupt_zip_data(zip: &[u8]) -> Vec<u8> {
    let mut v = zip.to_vec();
    let name_len = u16::from_le_bytes([v[26], v[27]]) as usize;
    let extra_len = u16::from_le_bytes([v[28], v[29]]) as usize;
    let comp_size = u32::from_le_bytes([v[18], v[19], v[20], v[21]]) as usize;
    let at = 30 + name_len + extra_len + comp_size / 2;
    v[at] ^= 0xFF;
    v
}

fn sha(b: &[u8]) -> String {
    hex::encode(Sha256::digest(b))
}

#[tokio::test(flavor = "multi_thread")]
async fn corrupt_part_delete_resend_and_reextract_workflow() {
    let h = Harness::new().await;
    let part1 = make_zip("part1.txt", &b"Hello from Elden Ring Part 01! ".repeat(200));
    let part5_good = make_zip("part5.txt", &b"Clean data inside Elden Ring Part 05! ".repeat(200));
    let part5_bad = corrupt_zip_data(&part5_good);

    let st = h
        .create(json!({
            "batch_id": "elden-batch-1",
            "group_name": "eldenring",
            "transfer_action": "CUT",
            "auto_extract": true,
            "parts": [
                { "part_name": "eldenringpart01.zip", "part_index": 1, "size_bytes": part1.len(), "sha256": sha(&part1) },
                // The archive itself is broken on the phone, so its transport hash matches the broken bytes.
                { "part_name": "eldenringpart05.zip", "part_index": 5, "size_bytes": part5_bad.len(), "sha256": sha(&part5_bad) },
            ]
        }))
        .await;
    assert_eq!(st, StatusCode::CREATED);

    // Upload part 1 in two resumed chunks.
    let half = part1.len() / 2;
    let p1 = "/api/v1/batches/elden-batch-1/parts/eldenringpart01.zip";
    let (s1, _) = h.put(p1, &part1[..half], &[("X-Offset", "0".into())]).await;
    assert_eq!(s1, StatusCode::UNPROCESSABLE_ENTITY, "half a part cannot match the full hash");

    let (sh, hh, _) = h.req(Method::HEAD, p1, None, &[]).await;
    assert_eq!(sh, StatusCode::OK);
    assert_eq!(hh["X-Received-Bytes"].to_str().unwrap().parse::<usize>().unwrap(), half);

    let (s2, j2) = h.put(p1, &part1[half..], &[("X-Offset", half.to_string())]).await;
    assert_eq!(s2, StatusCode::OK);
    assert_eq!(j2["verified"], true);

    // Broken part 5 passes transport verify, then extraction catches it.
    let p5 = "/api/v1/batches/elden-batch-1/parts/eldenringpart05.zip";
    let (s5, _) = h.put(p5, &part5_bad, &[("X-Offset", "0".into())]).await;
    assert_eq!(s5, StatusCode::OK);
    let settled = h.await_batch("elden-batch-1").await;
    assert_eq!(settled["status"], "CORRUPT_PARTS", "{settled}");
    assert_eq!(settled["corrupt_parts"], json!(["eldenringpart05.zip"]));
    assert_eq!(settled["can_delete_mobile_source"], false, "CUT must not delete phone copies yet");

    // Delete the broken volume on PC.
    let (sd, _, _) = h.req(Method::DELETE, p5, None, &[]).await;
    assert_eq!(sd, StatusCode::OK);
    assert!(!h.staging.join("eldenring/eldenringpart05.zip").exists());

    // Resend a clean copy: auto re-extract succeeds.
    let (sr, _) = h
        .put(p5, &part5_good, &[("X-Offset", "0".into()), ("X-Overwrite", "true".into()), ("X-Expected-SHA256", sha(&part5_good))])
        .await;
    assert_eq!(sr, StatusCode::OK);
    let ok = h.await_batch("elden-batch-1").await;
    assert_eq!(ok["status"], "EXTRACTED", "{ok}");
    assert_eq!(ok["can_delete_mobile_source"], true);
    assert!(h.extracted.join("eldenring/part1.txt").is_file());
    assert!(h.extracted.join("eldenring/part5.txt").is_file());
}

#[tokio::test(flavor = "multi_thread")]
async fn sha_mismatch_is_rejected_with_422() {
    let h = Harness::new().await;
    h.create(json!({ "batch_id": "b", "group_name": "g", "auto_extract": false,
        "parts": [{ "part_name": "g.zip", "size_bytes": 3, "sha256": sha(b"abc") }] }))
        .await;
    let (s, j) = h.put("/api/v1/batches/b/parts/g.zip", b"abd", &[("X-Offset", "0".into())]).await;
    assert_eq!(s, StatusCode::UNPROCESSABLE_ENTITY);
    assert_eq!(j["reason"], "sha256_mismatch");
    assert_eq!(h.state.batch_json("b").unwrap()["status"], "CORRUPT_PARTS");
}

#[tokio::test(flavor = "multi_thread")]
async fn wrong_token_is_rejected_but_loopback_without_token_is_allowed() {
    let h = Harness::new().await;
    let r = h.http.get(format!("{}/api/v1/batches", h.base)).header("X-Tessura-Token", "nope").send().await.unwrap();
    assert_eq!(r.status(), StatusCode::UNAUTHORIZED);
    let r = h.http.get(format!("{}/api/v1/status", h.base)).send().await.unwrap();
    assert_eq!(r.status(), StatusCode::OK);
    let v: Value = r.json().await.unwrap();
    assert_eq!(v["app"], "tessura-pc");
    assert_eq!(v["transport_detected"], "USB");
}

#[tokio::test(flavor = "multi_thread")]
async fn speedtest_upload_and_download() {
    let h = Harness::new().await;
    let probe = vec![b'x'; 512 * 1024];
    let (s, _, raw) = h.req(Method::POST, "/api/v1/speedtest/upload", Some(probe.clone()), &[]).await;
    assert_eq!(s, StatusCode::OK);
    let v: Value = serde_json::from_slice(&raw).unwrap();
    assert_eq!(v["bytes_received"], probe.len());
    assert!(v["megabytes_per_sec"].as_f64().unwrap() > 0.0);

    let (s, _, raw) = h.req(Method::GET, "/api/v1/speedtest/download?bytes=1048576", None, &[]).await;
    assert_eq!(s, StatusCode::OK);
    assert_eq!(raw.len(), 1_048_576);
}

#[tokio::test(flavor = "multi_thread")]
async fn stop_remove_and_delete_controls_on_pc() {
    let h = Harness::new().await;
    let p1 = make_zip("a.txt", b"aaa");
    let p2 = make_zip("b.txt", b"bbb");
    let st = h
        .create(json!({
            "batch_id": "ctrl-batch", "group_name": "roblox", "transfer_action": "COPY", "auto_extract": false,
            "parts": [
                { "part_name": "robloxpart01.zip", "part_index": 1, "size_bytes": p1.len() },
                { "part_name": "robloxpart02.zip", "part_index": 2, "size_bytes": p2.len() },
            ]
        }))
        .await;
    assert_eq!(st, StatusCode::CREATED);
    h.put("/api/v1/batches/ctrl-batch/parts/robloxpart01.zip", &p1, &[("X-Offset", "0".into())]).await;
    h.put("/api/v1/batches/ctrl-batch/parts/robloxpart02.zip", &p2, &[("X-Offset", "0".into())]).await;
    let f1 = h.staging.join("roblox/robloxpart01.zip");
    let f2 = h.staging.join("roblox/robloxpart02.zip");
    assert!(f1.is_file() && f2.is_file());
    assert_eq!(h.state.batch_json("ctrl-batch").unwrap()["status"], "COMPLETED");

    assert!(h.state.stop(Some("ctrl-batch")));
    assert!(h.state.remove_part("ctrl-batch", "robloxpart01.zip", false));
    assert!(f1.is_file(), "remove-from-list keeps the file");
    assert!(h.state.remove_part("ctrl-batch", "robloxpart02.zip", true));
    assert!(!f2.exists(), "delete removes the file");
    assert!(h.state.batch_json("ctrl-batch").is_none());
}

#[tokio::test(flavor = "multi_thread")]
async fn resume_past_received_bytes_returns_409() {
    let h = Harness::new().await;
    h.create(json!({ "batch_id": "r", "group_name": "r", "auto_extract": false,
        "parts": [{ "part_name": "r.zip", "size_bytes": 10 }] }))
        .await;
    let (s, _, _) = h.req(Method::PUT, "/api/v1/batches/r/parts/r.zip", Some(b"12345".to_vec()), &[("X-Offset", "100".into())]).await;
    assert_eq!(s, StatusCode::CONFLICT);
}

#[tokio::test(flavor = "multi_thread")]
async fn usb_loopback_with_an_empty_token_header_is_allowed() {
    // The first Android app sends the header empty over USB; that must count as "no token".
    let h = Harness::new().await;
    let r = h.http.get(format!("{}/api/v1/status", h.base)).header("X-Tessura-Token", "").send().await.unwrap();
    assert_eq!(r.status(), StatusCode::OK);
}

#[tokio::test(flavor = "multi_thread")]
async fn each_phone_gets_its_own_key_and_can_be_removed_alone() {
    let h = Harness::new().await;
    let pair = |id: &'static str, name: &'static str| {
        let (http, base) = (h.http.clone(), h.base.clone());
        async move {
            let r = http.post(format!("{base}/api/v1/pair")).header("X-Tessura-Token", TOKEN)
                .body(json!({ "device_id": id, "device_name": name }).to_string()).send().await.unwrap();
            assert_eq!(r.status(), StatusCode::OK);
            r.json::<Value>().await.unwrap()["device_key"].as_str().unwrap().to_string()
        }
    };
    let pixel = pair("dev-pixel", "Pixel 8").await;
    let galaxy = pair("dev-galaxy", "Galaxy S24").await;
    assert_ne!(pixel, galaxy);

    let get = |key: String| {
        let (http, base) = (h.http.clone(), h.base.clone());
        async move { http.get(format!("{base}/api/v1/batches")).header("X-Tessura-Token", key).send().await.unwrap().status() }
    };
    assert_eq!(get(pixel.clone()).await, StatusCode::OK);
    assert_eq!(h.state.devices_json().len(), 2);
    assert!(h.state.devices_json().iter().all(|d| d.get("key").is_none()), "keys never leave the PC");

    assert!(h.state.forget_device("dev-pixel"));
    assert_eq!(get(pixel).await, StatusCode::UNAUTHORIZED, "the removed phone is locked out");
    assert_eq!(get(galaxy).await, StatusCode::OK, "the other phone is untouched");
}

#[tokio::test(flavor = "multi_thread")]
async fn phone_cancel_removes_the_batch_and_its_files_and_phones_get_their_own_folder() {
    let h = Harness::new().await;
    let zip = make_zip("a.txt", b"aaa");
    let dev = [("X-Tessura-Device-Id", "abcd1234".to_string()), ("X-Tessura-Device", "Pixel 8".to_string())];
    let (s, _, _) = h.req(Method::POST, "/api/v1/batches", Some(json!({
        "batch_id": "c1", "group_name": "sekiro", "auto_extract": false,
        "parts": [{ "part_name": "sekiro.part1.rar", "size_bytes": zip.len() }, { "part_name": "sekiro.part2.rar", "size_bytes": 9 }]
    }).to_string().into_bytes()), &dev).await;
    assert_eq!(s, StatusCode::CREATED);
    h.put("/api/v1/batches/c1/parts/sekiro.part1.rar", &zip, &[("X-Offset", "0".into())]).await;

    let batch = h.state.batch_json("c1").unwrap();
    assert_eq!(batch["device_name"], "Pixel 8");
    let staged = h.staging.join("Pixel 8 (abcd)/sekiro/sekiro.part1.rar");
    assert!(staged.is_file(), "{}", batch["staging_dir"]);

    let (s, _, _) = h.req(Method::DELETE, "/api/v1/batches/c1", None, &[]).await;
    assert_eq!(s, StatusCode::OK);
    assert!(!staged.exists());
    assert!(h.state.batch_json("c1").is_none());
    let (s, _, _) = h.req(Method::DELETE, "/api/v1/batches/c1", None, &[]).await;
    assert_eq!(s, StatusCode::NOT_FOUND);
}

#[tokio::test(flavor = "multi_thread")]
async fn transfers_and_phones_survive_a_restart() {
    let tmp = tempfile::tempdir().unwrap();
    let (staging, extracted, saved) = (tmp.path().join("s"), tmp.path().join("e"), tmp.path().join("state.json"));
    let zip = make_zip("a.txt", b"aaa");
    {
        let state = ReceiverState::new(staging.clone(), extracted.clone(), TOKEN.into(), None, None, Some(saved.clone()));
        let _server = ReceiverServer::start(state.clone(), "127.0.0.1", 0).await.unwrap();
        let base = format!("http://{}", _server.addr);
        let http = Client::new();
        state.pair_device("dev-1", "Pixel 8", "LAN");
        let r = http.post(format!("{base}/api/v1/batches")).header("X-Tessura-Token", TOKEN).body(json!({
            "batch_id": "keep", "group_name": "roblox", "auto_extract": false, "archive_password": "hunter2",
            "parts": [{ "part_name": "robloxpart1.zip", "size_bytes": zip.len(), "sha256": sha(&zip) }, { "part_name": "robloxpart2.zip", "size_bytes": 5 }]
        }).to_string()).send().await.unwrap();
        assert_eq!(r.status(), StatusCode::CREATED);
        let r = http.put(format!("{base}/api/v1/batches/keep/parts/robloxpart1.zip")).header("X-Tessura-Token", TOKEN).body(zip.clone()).send().await.unwrap();
        assert_eq!(r.status(), StatusCode::OK);
    }
    assert!(!std::fs::read_to_string(&saved).unwrap().contains("hunter2"), "archive passwords are never written to disk");

    let again = ReceiverState::new(staging, extracted, TOKEN.into(), None, None, Some(saved));
    let batch = again.batch_json("keep").expect("batch restored");
    assert_eq!(batch["status"], "RECEIVING");
    assert_eq!(batch["parts"][0]["status"], "VERIFIED");
    assert_eq!(batch["parts"][1]["status"], "PENDING");
    assert_eq!(again.devices_json()[0]["name"], "Pixel 8");
    assert!(again.device_by_key("nope").is_none());
}

#[tokio::test(flavor = "multi_thread")]
async fn low_space_mode_removes_the_parts_and_reports_what_it_checked() {
    let h = Harness::new().await;
    h.state.low_space.store(true, std::sync::atomic::Ordering::Relaxed);
    let (p1, p2) = (make_zip("a.txt", &b"alpha ".repeat(500)), make_zip("b.txt", &b"beta ".repeat(500)));
    let st = h
        .create(json!({
            "batch_id": "low-1", "group_name": "hades", "auto_extract": true,
            "parts": [
                { "part_name": "hadespart1.zip", "part_index": 1, "size_bytes": p1.len(), "sha256": sha(&p1) },
                { "part_name": "hadespart2.zip", "part_index": 2, "size_bytes": p2.len(), "sha256": sha(&p2) },
            ]
        }))
        .await;
    assert_eq!(st, StatusCode::CREATED);
    for (name, data) in [("hadespart1.zip", &p1), ("hadespart2.zip", &p2)] {
        let (s, _) = h.put(&format!("/api/v1/batches/low-1/parts/{name}"), data, &[("X-Offset", "0".into())]).await;
        assert_eq!(s, StatusCode::OK);
    }
    let b = h.await_batch("low-1").await;
    assert_eq!(b["status"], "EXTRACTED", "{b}");
    assert_eq!(b["low_space"], true);
    assert_eq!(b["files_checked"], 2);
    assert_eq!(b["can_delete_mobile_source"], true);
    assert_eq!(std::fs::read(h.extracted.join("hades/a.txt")).unwrap(), b"alpha ".repeat(500));
    assert!(!h.staging.join("hades/hadespart1.zip").exists(), "parts are gone once the game is out");
    assert!(!h.staging.join("hades/hadespart2.zip").exists());
}

#[tokio::test(flavor = "multi_thread")]
async fn low_space_failure_asks_the_phone_to_send_the_freed_part_again() {
    let h = Harness::new().await;
    h.state.low_space.store(true, std::sync::atomic::Ordering::Relaxed);
    // Two files: the first unpacks fine and its space is given back, then the second turns
    // out to be damaged. By then the zip has a hole in it.
    let mut buf = std::io::Cursor::new(Vec::new());
    {
        let mut zw = zip::ZipWriter::new(&mut buf);
        let opts = zip::write::SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated);
        for name in ["intro.txt", "world.txt"] {
            zw.start_file(name, opts).unwrap();
            zw.write_all(&b"Subnautica world data. ".repeat(9000)).unwrap();
        }
        zw.finish().unwrap();
    }
    let mut bad = buf.into_inner();
    let second = bad.windows(4).rposition(|w| w == b"PK").unwrap();
    let damaged = corrupt_zip_data(&bad[second..]);
    bad.truncate(second);
    bad.extend(damaged);
    let manifest = |bytes: &[u8]| {
        json!({
            "batch_id": "low-2", "group_name": "subnautica", "auto_extract": true,
            "parts": [{ "part_name": "subnautica.zip", "part_index": 1, "size_bytes": bytes.len(), "sha256": sha(bytes) }]
        })
    };
    assert_eq!(h.create(manifest(&bad)).await, StatusCode::CREATED);
    let path = "/api/v1/batches/low-2/parts/subnautica.zip";
    assert_eq!(h.put(path, &bad, &[("X-Offset", "0".into())]).await.0, StatusCode::OK);

    let b = h.await_batch("low-2").await;
    assert_eq!(b["status"], "CORRUPT_PARTS", "{b}");
    assert_eq!(b["corrupt_parts"], json!(["subnautica.zip"]));
    assert_eq!(b["can_delete_mobile_source"], false, "the phone must keep its copy");
    assert!(!h.staging.join("subnautica/subnautica.zip").exists(), "a half-freed zip is useless, so it is removed");
}

#[tokio::test(flavor = "multi_thread")]
async fn a_game_that_does_not_fit_is_refused_until_there_is_room() {
    let h = Harness::new().await;
    let st = h
        .req(
            Method::POST,
            "/api/v1/batches",
            Some(json!({
                "batch_id": "huge-1", "group_name": "sekiro",
                "parts": [{ "part_name": "sekiro.zip", "part_index": 1, "size_bytes": 1u64 << 55, "sha256": "00" }]
            }).to_string().into_bytes()),
            &[],
        )
        .await;
    assert_eq!(st.0, StatusCode::INSUFFICIENT_STORAGE);
    let body: Value = serde_json::from_slice(&st.2).unwrap();
    assert_eq!(body["error"], "not_enough_space");
    assert!(body["free_space_bytes"].as_u64().unwrap() > 0);
    assert_eq!(h.req(Method::GET, "/api/v1/batches/huge-1", None, &[]).await.0, StatusCode::NOT_FOUND);
}

#[tokio::test(flavor = "multi_thread")]
async fn plain_files_are_saved_where_the_user_looks_not_left_in_the_incoming_folder() {
    let h = Harness::new().await;
    let video = b"not really a video, but any file will do ".repeat(300);
    // a file of the same name is already there: the new one must not replace it
    std::fs::create_dir_all(&h.extracted).unwrap();
    std::fs::write(h.extracted.join("clip.mp4"), b"older file").unwrap();
    let st = h
        .create(json!({
            "batch_id": "plain-1", "group_name": "clip.mp4", "transfer_action": "CUT", "auto_extract": true, "plain_files": true,
            "parts": [{ "part_name": "clip.mp4", "part_index": 1, "size_bytes": video.len(), "sha256": sha(&video) }]
        }))
        .await;
    assert_eq!(st, StatusCode::CREATED);
    let (s, body) = h.put("/api/v1/batches/plain-1/parts/clip.mp4", &video, &[("X-Offset", "0".into())]).await;
    assert_eq!(s, StatusCode::OK);
    assert_eq!(body["batch_status"], "COMPLETED", "nothing to extract, so it is done once verified");
    assert_eq!(body["can_delete_mobile_source"], true);

    let b = h.await_batch("plain-1").await;
    assert_eq!(b["status"], "COMPLETED");
    assert_eq!(b["plain_files"], true);
    assert_eq!(b["files_checked"], 1);
    assert_eq!(std::fs::read(h.extracted.join("clip (2).mp4")).unwrap(), video);
    assert_eq!(std::fs::read(h.extracted.join("clip.mp4")).unwrap(), b"older file");
    assert!(!h.staging.join("clip.mp4").exists(), "the emptied incoming folder is removed");
}
