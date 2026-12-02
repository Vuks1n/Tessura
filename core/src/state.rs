//! Receiver state: batches, parts, extraction orchestration and the event feed.

use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{SystemTime, UNIX_EPOCH};

use indexmap::IndexMap;
use serde::Serialize;
use serde_json::{json, Value};

use crate::archive_parts::basename;
use crate::extractor::{ArchiveExtractor, ExtractionOutcome};

pub type EventSink = Arc<dyn Fn(&str, Value) + Send + Sync>;

#[derive(Debug, Clone, Serialize)]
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

#[derive(Debug, Clone)]
pub struct Batch {
    pub batch_id: String,
    pub group_name: String,
    /// COPY | CUT
    pub transfer_action: String,
    pub auto_extract: bool,
    pub delete_parts_on_pc_after_extract: bool,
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
    events: EventSink,
}

impl ReceiverState {
    pub fn new(
        staging_root: PathBuf,
        extract_root: PathBuf,
        token: String,
        tools_dir: Option<PathBuf>,
        events: Option<EventSink>,
    ) -> Arc<Self> {
        let _ = std::fs::create_dir_all(&staging_root);
        let _ = std::fs::create_dir_all(&extract_root);
        Arc::new(Self {
            staging_root: RwLock::new(staging_root),
            extract_root: RwLock::new(extract_root),
            token: RwLock::new(token),
            extractor: ArchiveExtractor::new(tools_dir.clone()),
            tools_dir,
            batches: Mutex::new(IndexMap::new()),
            last_speed_mb_s: Mutex::new(None),
            events: events.unwrap_or_else(|| Arc::new(|_, _| {})),
        })
    }

    pub fn emit(&self, kind: &str, payload: Value) {
        (self.events)(kind, payload);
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
        let (pwd, names, staging, extract_dir, group) = {
            let mut b = self.batches.lock().unwrap();
            let Some(batch) = b.get_mut(batch_id) else {
                return ExtractionOutcome {
                    success: false,
                    status: "ERROR".into(),
                    extracted_dir: None,
                    corrupt_parts: vec![],
                    missing_part_numbers: vec![],
                    error_detail: format!("Unknown batch '{batch_id}'."),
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
            )
        };
        self.emit("extraction_started", json!({ "batch_id": batch_id, "group_name": group }));

        let bid = batch_id.to_string();
        let log = |line: &str| self.emit("extraction_log", json!({ "batch_id": bid, "line": line }));
        let outcome = self.extractor.extract_batch(&staging, &extract_dir, &names, pwd.as_deref(), &log);

        let payload = {
            let mut b = self.batches.lock().unwrap();
            let Some(batch) = b.get_mut(batch_id) else { return outcome };
            if outcome.success {
                batch.status = "EXTRACTED".into();
                batch.corrupt_parts.clear();
                batch.error_detail.clear();
                if batch.delete_parts_on_pc_after_extract {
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
            }
            batch.to_json()
        };
        self.emit("extraction_finished", payload);
        outcome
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
