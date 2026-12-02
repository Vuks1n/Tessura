//! Receiver state: batches, parts, extraction orchestration and the event feed.

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{SystemTime, UNIX_EPOCH};

use indexmap::IndexMap;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use crate::archive_parts::basename;
use crate::extractor::{ArchiveExtractor, ExtractionOutcome};
use crate::pairing::{free_space_bytes, generate_token};

pub type EventSink = Arc<dyn Fn(&str, Value) + Send + Sync>;

/// `dir/name`, or `dir/name (2).ext`, `(3)`... when that is taken.
fn free_name(dir: &Path, name: &str) -> PathBuf {
    let first = dir.join(name);
    if !first.exists() {
        return first;
    }
    let (stem, ext) = match name.rsplit_once('.') {
        Some((s, e)) if !s.is_empty() => (s, format!(".{e}")),
        _ => (name, String::new()),
    };
    (2..).map(|n| dir.join(format!("{stem} ({n}){ext}"))).find(|p| !p.exists()).unwrap_or(first)
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PartRecord {
    pub part_name: String,
    pub part_index: u32,
    pub size_bytes: u64,
    pub expected_sha256: Option<String>,
    pub received_bytes: u64,
    pub actual_sha256: Option<String>,
    /// PENDING | RECEIVING | VERIFIED | CORRUPT | STOPPED
    pub status: String,
    pub error_detail: String,
    pub resend_count: u32,
}

impl PartRecord {
    pub fn new(name: &str, index: u32, size: u64, sha: Option<String>) -> Self {
        Self {
            part_name: name.into(),
            part_index: index,
            size_bytes: size,
            expected_sha256: sha.map(|s| s.to_lowercase()),
            received_bytes: 0,
            actual_sha256: None,
            status: "PENDING".into(),
            error_detail: String::new(),
            resend_count: 0,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Batch {
    pub batch_id: String,
    pub group_name: String,
    /// COPY | CUT
    pub transfer_action: String,
    pub auto_extract: bool,
    pub delete_parts_on_pc_after_extract: bool,
    /// Never written to disk: after a restart an encrypted game asks for its password again.
    #[serde(skip)]
    pub archive_password: Option<String>,
    /// LAN | USB
    pub transport: String,
    pub staging_dir: PathBuf,
    pub extract_dir: PathBuf,
    pub parts: IndexMap<String, PartRecord>,
    /// RECEIVING | READY_TO_EXTRACT | EXTRACTING | EXTRACTED | COMPLETED | CORRUPT_PARTS |
    /// PASSWORD_REQUIRED | WRONG_PASSWORD | MISSING_PARTS | EXTRACTOR_MISSING | STOPPED | ERROR
    pub status: String,
    pub corrupt_parts: Vec<String>,
    pub error_detail: String,
    pub created_at: u64,
    /// Which phone sent it (None for apps that do not identify themselves).
    #[serde(default)]
    pub device_id: Option<String>,
    #[serde(default)]
    pub device_name: Option<String>,
    /// The last extraction ran in low space mode (the parts were given back as it went).
    #[serde(default)]
    pub low_space: bool,
    /// Files the last extraction wrote and checked against the archive's checksums.
    #[serde(default)]
    pub files_checked: u64,
    /// Not an archive (a video, an app, a script): nothing to unpack, the files are just saved.
    #[serde(default)]
    pub plain_files: bool,
}

/// A phone this PC knows. `key` is that phone's own secret; removing the phone kills only its key.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Device {
    pub id: String,
    pub name: String,
    #[serde(default)]
    pub key: String,
    pub paired_at: u64,
    pub last_seen: u64,
    /// LAN | USB
    pub transport: String,
}

#[derive(Default, Serialize, Deserialize)]
struct Persisted {
    #[serde(default)]
    devices: Vec<Device>,
    #[serde(default)]
    batches: Vec<Batch>,
}

impl Batch {
    pub fn all_verified(&self) -> bool {
        !self.parts.is_empty() && self.parts.values().all(|p| p.status == "VERIFIED")
    }

    /// CUT safety: the phone may delete its copies only after every part verified
    /// (and, when auto-extract was requested, extraction finished cleanly).
    pub fn can_delete_mobile_source(&self) -> bool {
        if !self.all_verified() {
            return false;
        }
        if self.auto_extract {
            self.status == "EXTRACTED"
        } else {
            matches!(self.status.as_str(), "COMPLETED" | "EXTRACTED")
        }
    }

    pub fn ordered_parts(&self) -> Vec<&PartRecord> {
        let mut v: Vec<&PartRecord> = self.parts.values().collect();
        v.sort_by_key(|p| (p.part_index, p.part_name.to_lowercase()));
        v
    }

    pub fn to_json(&self) -> Value {
        let ordered = self.ordered_parts();
        json!({
            "batch_id": self.batch_id,
            "group_name": self.group_name,
            "transfer_action": self.transfer_action,
            "auto_extract": self.auto_extract,
            "delete_parts_on_pc_after_extract": self.delete_parts_on_pc_after_extract,
            "has_password": self.archive_password.as_deref().is_some_and(|p| !p.is_empty()),
            "transport": self.transport,
            "status": self.status,
            "corrupt_parts": self.corrupt_parts,
            "error_detail": self.error_detail,
            "staging_dir": self.staging_dir,
            "extract_dir": self.extract_dir,
            "total_bytes": ordered.iter().map(|p| p.size_bytes).sum::<u64>(),
            "received_bytes": ordered.iter().map(|p| p.received_bytes).sum::<u64>(),
            "can_delete_mobile_source": self.can_delete_mobile_source(),
            "created_at": self.created_at,
            "low_space": self.low_space,
            "files_checked": self.files_checked,
            "plain_files": self.plain_files,
            "device_id": self.device_id,
            "device_name": self.device_name,
            "parts": ordered,
        })
    }
}

pub fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

pub struct ReceiverState {
    pub staging_root: RwLock<PathBuf>,
    pub extract_root: RwLock<PathBuf>,
    pub token: RwLock<String>,
    pub tools_dir: Option<PathBuf>,
    pub extractor: ArchiveExtractor,
    pub batches: Mutex<IndexMap<String, Batch>>,
    pub last_speed_mb_s: Mutex<Option<f64>>,
    pub devices: Mutex<IndexMap<String, Device>>,
    /// Low space mode for every extraction (it also switches itself on when a game would not fit).
    pub low_space: AtomicBool,
    /// Where batches and phones are remembered between launches (None = memory only).
    persist_path: Option<PathBuf>,
    events: EventSink,
}

impl ReceiverState {
    pub fn new(
        staging_root: PathBuf,
        extract_root: PathBuf,
        token: String,
        tools_dir: Option<PathBuf>,
        events: Option<EventSink>,
        persist_path: Option<PathBuf>,
    ) -> Arc<Self> {
        let _ = std::fs::create_dir_all(&staging_root);
        let _ = std::fs::create_dir_all(&extract_root);
        let saved: Persisted = persist_path
            .as_ref()
            .and_then(|p| std::fs::read(p).ok())
            .and_then(|b| serde_json::from_slice(&b).ok())
            .unwrap_or_default();
        let mut batches = IndexMap::new();
        for mut b in saved.batches {
            // Whatever was mid-flight when the app closed continues from what is on disk.
            for p in b.parts.values_mut().filter(|p| p.status != "VERIFIED" && p.status != "CORRUPT") {
                p.status = "PENDING".into();
                p.received_bytes = std::fs::metadata(b.staging_dir.join(&p.part_name)).map(|m| m.len()).unwrap_or(0);
            }
            if b.status == "EXTRACTING" {
                b.status = "READY_TO_EXTRACT".into();
            }
            batches.insert(b.batch_id.clone(), b);
        }
        Arc::new(Self {
            staging_root: RwLock::new(staging_root),
            extract_root: RwLock::new(extract_root),
            token: RwLock::new(token),
            extractor: ArchiveExtractor::new(tools_dir.clone()),
            tools_dir,
            batches: Mutex::new(batches),
            last_speed_mb_s: Mutex::new(None),
            devices: Mutex::new(saved.devices.into_iter().map(|d| (d.id.clone(), d)).collect()),
            low_space: AtomicBool::new(false),
            persist_path,
            events: events.unwrap_or_else(|| Arc::new(|_, _| {})),
        })
    }

    pub fn emit(&self, kind: &str, payload: Value) {
        // Every state change announces itself, so this is the one place that saves.
        if !matches!(kind, "extraction_log" | "part_progress" | "client_connected" | "speedtest_completed" | "space_short") {
            self.save();
        }
        (self.events)(kind, payload);
    }

    fn save(&self) {
        let Some(path) = &self.persist_path else { return };
        let data = Persisted {
            devices: self.devices.lock().unwrap().values().cloned().collect(),
            batches: self.batches.lock().unwrap().values().cloned().collect(),
        };
        let Ok(bytes) = serde_json::to_vec_pretty(&data) else { return };
        if let Some(dir) = path.parent() {
            let _ = std::fs::create_dir_all(dir);
        }
        // write-then-rename, so a crash mid-save cannot leave a half-written file
        let tmp = path.with_extension("tmp");
        if std::fs::write(&tmp, bytes).is_ok() {
            let _ = std::fs::rename(&tmp, path);
        }
    }

    /// After a restart: finish extractions that were cut off. Call once at startup.
    pub fn resume_interrupted(self: &Arc<Self>) {
        let ids: Vec<String> = self
            .batches
            .lock()
            .unwrap()
            .values()
            .filter(|b| b.status == "READY_TO_EXTRACT" && b.all_verified())
            .map(|b| b.batch_id.clone())
            .collect();
        for id in ids {
            self.spawn_extraction(id, None);
        }
    }

    // ----------------------------------------------------------------- phones

    /// Give a phone its own key (pairing). Pairing again replaces the old key.
    pub fn pair_device(&self, id: &str, name: &str, transport: &str) -> String {
        let key = generate_token();
        let now = now_ms();
        {
            let mut d = self.devices.lock().unwrap();
            let paired_at = d.get(id).map(|x| x.paired_at).filter(|t| *t > 0).unwrap_or(now);
            d.insert(
                id.to_string(),
                Device { id: id.into(), name: name.into(), key: key.clone(), paired_at, last_seen: now, transport: transport.into() },
            );
        }
        self.emit("devices_changed", json!({ "device_id": id }));
        key
    }

    pub fn device_by_key(&self, key: &str) -> Option<String> {
        if key.is_empty() {
            return None;
        }
        self.devices.lock().unwrap().values().find(|d| d.key == key).map(|d| d.id.clone())
    }

    /// Note that a phone was just here. Phones seen over USB or with the shared code are listed too.
    pub fn touch_device(&self, id: &str, name: Option<&str>, transport: &str) {
        let is_new = {
            let mut d = self.devices.lock().unwrap();
            let is_new = !d.contains_key(id);
            let e = d.entry(id.to_string()).or_insert_with(|| Device {
                id: id.into(),
                name: String::new(),
                key: String::new(),
                paired_at: 0,
                last_seen: 0,
                transport: transport.into(),
            });
            e.last_seen = now_ms();
            e.transport = transport.into();
            if let Some(n) = name.filter(|n| !n.is_empty()) {
                e.name = n.into();
            }
            is_new
        };
        if is_new {
            self.emit("devices_changed", json!({ "device_id": id }));
        }
    }

    pub fn device_name(&self, id: &str) -> Option<String> {
        self.devices.lock().unwrap().get(id).map(|d| d.name.clone()).filter(|n| !n.is_empty())
    }

    /// Remove one phone: its key stops working, the others are untouched.
    pub fn forget_device(&self, id: &str) -> bool {
        let removed = self.devices.lock().unwrap().shift_remove(id).is_some();
        if removed {
            self.emit("devices_changed", json!({ "device_id": id }));
        }
        removed
    }

    /// For the UI: never includes the keys.
    pub fn devices_json(&self) -> Vec<Value> {
        self.devices
            .lock()
            .unwrap()
            .values()
            .map(|d| json!({
                "id": d.id, "name": d.name, "paired": !d.key.is_empty(),
                "paired_at": d.paired_at, "last_seen": d.last_seen, "transport": d.transport,
            }))
            .collect()
    }

    /// The phone cancelled: drop the batch and what it staged (extracted files are kept).
    pub fn cancel_batch(&self, batch_id: &str) -> bool {
        let Some(batch) = self.batches.lock().unwrap().shift_remove(batch_id) else { return false };
        if batch.status == "EXTRACTING" {
            self.extractor.cancel_active();
        }
        for name in batch.parts.keys() {
            let _ = std::fs::remove_file(batch.staging_dir.join(name));
        }
        let _ = std::fs::remove_dir(&batch.staging_dir);
        self.emit(
            "batch_cancelled",
            json!({ "batch_id": batch_id, "group_name": batch.group_name, "device_name": batch.device_name }),
        );
        true
    }

    pub fn staging_root(&self) -> PathBuf {
        self.staging_root.read().unwrap().clone()
    }
    pub fn extract_root(&self) -> PathBuf {
        self.extract_root.read().unwrap().clone()
    }
    pub fn set_extract_root(&self, p: PathBuf) {
        let _ = std::fs::create_dir_all(&p);
        *self.extract_root.write().unwrap() = p;
        self.emit("settings_changed", json!({}));
    }

    pub fn snapshot(&self) -> Vec<Value> {
        self.batches.lock().unwrap().values().map(Batch::to_json).collect()
    }

    pub fn batch_json(&self, id: &str) -> Option<Value> {
        self.batches.lock().unwrap().get(id).map(Batch::to_json)
    }

    pub fn latest_batch_id(&self) -> Option<String> {
        self.batches.lock().unwrap().keys().last().cloned()
    }

    pub fn set_password(&self, batch_id: &str, password: &str) -> bool {
        let mut b = self.batches.lock().unwrap();
        let Some(batch) = b.get_mut(batch_id) else { return false };
        batch.archive_password = Some(password.to_string());
        drop(b);
        self.emit("password_updated", json!({ "batch_id": batch_id }));
        true
    }

    /// Delete a broken volume on PC so the phone can resend a clean copy.
    pub fn delete_corrupt_part(&self, batch_id: &str, part_name: &str) -> bool {
        let name = basename(part_name).to_string();
        {
            let mut b = self.batches.lock().unwrap();
            let Some(batch) = b.get_mut(batch_id) else { return false };
            let target = batch.staging_dir.join(&name);
            let Some(rec) = batch.parts.get_mut(&name) else { return false };
            if target.exists() && std::fs::remove_file(&target).is_err() {
                return false;
            }
            rec.received_bytes = 0;
            rec.actual_sha256 = None;
            rec.status = "PENDING".into();
            rec.error_detail = "Deleted on PC. Waiting for a clean copy from the phone.".into();
            rec.resend_count += 1;
            batch.corrupt_parts.retain(|p| p != &name);
            batch.status = "RECEIVING".into();
        }
        self.emit("part_deleted_for_resend", json!({ "batch_id": batch_id, "part_name": name }));
        true
    }

    pub fn delete_all_corrupt(&self, batch_id: &str) -> Vec<String> {
        let names = self
            .batches
            .lock()
            .unwrap()
            .get(batch_id)
            .map(|b| b.corrupt_parts.clone())
            .unwrap_or_default();
        names.into_iter().filter(|n| self.delete_corrupt_part(batch_id, n)).collect()
    }

    /// Stop extraction and mark in-flight batches as stopped.
    pub fn stop(&self, batch_id: Option<&str>) -> bool {
        let killed = self.extractor.cancel_active();
        {
            let mut b = self.batches.lock().unwrap();
            for (id, batch) in b.iter_mut() {
                if batch_id.is_some_and(|w| w != id) {
                    continue;
                }
                if matches!(batch.status.as_str(), "RECEIVING" | "READY_TO_EXTRACT" | "EXTRACTING") {
                    batch.status = "STOPPED".into();
                    batch.error_detail = "Stopped on PC.".into();
                    for p in batch.parts.values_mut().filter(|p| p.status == "RECEIVING") {
                        p.status = "STOPPED".into();
                    }
                }
            }
        }
        self.emit("batch_stopped", json!({ "batch_id": batch_id, "stopped_extractor": killed }));
        true
    }

    /// Remove a part from the list, optionally deleting the staged file.
    pub fn remove_part(&self, batch_id: &str, part_name: &str, delete_file: bool) -> bool {
        let name = basename(part_name).to_string();
        {
            let mut b = self.batches.lock().unwrap();
            let Some(batch) = b.get_mut(batch_id) else { return false };
            if batch.parts.shift_remove(&name).is_none() {
                return false;
            }
            batch.corrupt_parts.retain(|p| p != &name);
            if delete_file {
                let _ = std::fs::remove_file(batch.staging_dir.join(&name));
            }
            if batch.parts.is_empty() {
                let dir = batch.staging_dir.clone();
                b.shift_remove(batch_id);
                if delete_file {
                    let _ = std::fs::remove_dir(dir);
                }
            }
        }
        self.emit("part_removed", json!({ "batch_id": batch_id, "part_name": name, "deleted_file": delete_file }));
        true
    }

    pub fn clear_all(&self, delete_files: bool) -> usize {
        self.extractor.cancel_active();
        let all: Vec<Batch> = self.batches.lock().unwrap().drain(..).map(|(_, b)| b).collect();
        let mut count = 0;
        for b in all {
            for name in b.parts.keys() {
                count += 1;
                if delete_files {
                    let _ = std::fs::remove_file(b.staging_dir.join(name));
                }
            }
            if delete_files {
                let _ = std::fs::remove_dir(&b.staging_dir);
            }
        }
        self.emit("batches_cleared", json!({ "count": count, "deleted_files": delete_files }));
        count
    }

    /// Mark a batch as extracting. Returns false if it does not exist.
    pub fn mark_extracting(&self, batch_id: &str) -> bool {
        let mut b = self.batches.lock().unwrap();
        match b.get_mut(batch_id) {
            Some(batch) => {
                batch.status = "EXTRACTING".into();
                true
            }
            None => false,
        }
    }

    /// Run extraction synchronously (call from a worker thread).
    pub fn run_extraction(&self, batch_id: &str, password_override: Option<String>) -> ExtractionOutcome {
        let extract_root = self.extract_root();
        let (pwd, names, staging, extract_dir, group, packed) = {
            let mut b = self.batches.lock().unwrap();
            let Some(batch) = b.get_mut(batch_id) else {
                return ExtractionOutcome {
                    success: false,
                    status: "ERROR".into(),
                    extracted_dir: None,
                    corrupt_parts: vec![],
                    missing_part_numbers: vec![],
                    error_detail: format!("Unknown batch '{batch_id}'."),
                    freed_parts: vec![],
                    files_checked: 0,
                    raw_output: String::new(),
                };
            };
            if let Some(p) = password_override.filter(|p| !p.is_empty()) {
                batch.archive_password = Some(p);
            }
            // The extract folder follows the current setting, so changing it in Settings applies to retries.
            batch.extract_dir = extract_root.join(&batch.group_name);
            batch.status = "EXTRACTING".into();
            batch.error_detail.clear();
            batch.corrupt_parts.clear();
            let names: Vec<String> = batch.ordered_parts().iter().map(|p| p.part_name.clone()).collect();
            (
                batch.archive_password.clone().filter(|p| !p.is_empty()),
                names,
                batch.staging_dir.clone(),
                batch.extract_dir.clone(),
                batch.group_name.clone(),
                batch.parts.values().map(|p| p.size_bytes).sum::<u64>(),
            )
        };
        // Low space mode: always when switched on; by itself when the unpacked game would not
        // fit next to its archive (only helps when both live on the same drive).
        let same_drive = staging.components().next() == extract_dir.components().next();
        let free = free_space_bytes(&staging);
        let tight = same_drive && free > 0 && free < packed + packed / 10;
        let free_early = self.low_space.load(Ordering::Relaxed) || tight;
        self.emit("extraction_started", json!({ "batch_id": batch_id, "group_name": group, "low_space": free_early }));

        let bid = batch_id.to_string();
        let log = |line: &str| self.emit("extraction_log", json!({ "batch_id": bid, "line": line }));
        if tight && !self.low_space.load(Ordering::Relaxed) {
            log("Not enough room to keep the archive next to the game, so low space mode is on for this one.");
        }
        let mut outcome = self.extractor.extract_batch(&staging, &extract_dir, &names, pwd.as_deref(), free_early, &log);
        if !outcome.success && !outcome.freed_parts.is_empty() {
            // Parts that already gave their space back cannot be read again: the phone has to
            // send them once more, whatever went wrong.
            for name in &outcome.freed_parts {
                if !outcome.corrupt_parts.contains(name) {
                    outcome.corrupt_parts.push(name.clone());
                }
            }
            outcome.status = "CORRUPT_PARTS".into();
            outcome.error_detail = format!(
                "{} Low space mode had already freed {} part(s), so they have to be sent again.",
                outcome.error_detail,
                outcome.freed_parts.len()
            )
            .trim()
            .to_string();
        }

        let payload = {
            let mut b = self.batches.lock().unwrap();
            let Some(batch) = b.get_mut(batch_id) else { return outcome };
            if outcome.success {
                batch.status = "EXTRACTED".into();
                batch.corrupt_parts.clear();
                batch.error_detail.clear();
                batch.low_space = free_early;
                batch.files_checked = outcome.files_checked;
                if batch.delete_parts_on_pc_after_extract || free_early {
                    for n in &names {
                        let _ = std::fs::remove_file(staging.join(n));
                    }
                }
            } else {
                batch.status = outcome.status.clone();
                batch.corrupt_parts = outcome.corrupt_parts.clone();
                batch.error_detail = outcome.error_detail.clone();
                for bad in &outcome.corrupt_parts {
                    if let Some(p) = batch.parts.get_mut(bad) {
                        p.status = "CORRUPT".into();
                        p.error_detail = outcome.error_detail.clone();
                    }
                }
                for gone in &outcome.freed_parts {
                    let _ = std::fs::remove_file(staging.join(gone));
                    if let Some(p) = batch.parts.get_mut(gone) {
                        p.received_bytes = 0;
                        p.actual_sha256 = None;
                    }
                }
            }
            batch.to_json()
        };
        self.emit("extraction_finished", payload);
        outcome
    }

    /// Plain files have nothing to unpack: once they are all verified, move them out of the
    /// incoming folder to where the user looks for things. A name that is taken gets " (2)".
    pub fn save_plain_files(&self, batch_id: &str) {
        let dest = self.extract_root();
        let _ = std::fs::create_dir_all(&dest);
        let (staging, names) = {
            let b = self.batches.lock().unwrap();
            let Some(batch) = b.get(batch_id) else { return };
            (batch.staging_dir.clone(), batch.parts.keys().cloned().collect::<Vec<_>>())
        };
        let mut saved = 0u64;
        for name in &names {
            let from = staging.join(name);
            let to = free_name(&dest, name);
            // rename is instant on one drive; across drives it has to be a copy
            let moved = std::fs::rename(&from, &to).is_ok()
                || (std::fs::copy(&from, &to).is_ok() && std::fs::remove_file(&from).is_ok());
            if moved {
                saved += 1;
            }
        }
        let _ = std::fs::remove_dir(&staging); // only goes if it is empty
        let payload = {
            let mut b = self.batches.lock().unwrap();
            let Some(batch) = b.get_mut(batch_id) else { return };
            if saved as usize == names.len() {
                batch.extract_dir = dest;
            }
            batch.files_checked = saved;
            batch.to_json()
        };
        self.emit("files_saved", payload);
    }

    /// Spawn extraction on a background thread so long extractions never block HTTP handlers.
    pub fn spawn_extraction(self: &Arc<Self>, batch_id: String, password: Option<String>) {
        let me = Arc::clone(self);
        std::thread::Builder::new()
            .name(format!("extract-{batch_id}"))
            .spawn(move || {
                me.run_extraction(&batch_id, password);
            })
            .expect("spawn extraction thread");
    }

    pub fn group_dir(root: &Path, group: &str) -> PathBuf {
        root.join(group)
    }
}
