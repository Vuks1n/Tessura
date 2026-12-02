//! Password-aware multi-volume extraction with per-volume corruption detection.
//!
//! Backends, in order of preference:
//! 1. UnRAR (for `.rar`; its "Extracting from <volume>" lines pinpoint the broken volume)
//! 2. 7-Zip CLI (rar, 7z, zip, .001, .z01)
//! 3. Built-in zip reader (single `.zip`, standalone `partNN.zip` sets, concatenated `.zip.001`)
//! 4. Built-in 7z reader (single `.7z`, concatenated `.7z.001`), where 7-Zip is missing
//!
//! Low space mode (`free_early`) gives the archive's disk space back while it is still being
//! unpacked, so a game needs about its own size instead of twice that: RAR volumes are deleted
//! the moment UnRAR moves past them, and zips, 7z archives and one big `.rar` have the bytes
//! that are done with punched out of the file. The price: a failure halfway means a resend.

use std::collections::BTreeMap;
use std::fs::{self, File};
use std::io::{self, BufRead, BufReader, Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, LazyLock, Mutex};
use std::time::Duration;

use regex::Regex;
use serde::Serialize;

use crate::archive_parts::{basename, group_archive_files, resolve_first_volume_path, RE_LINKED_ZIP};

#[derive(Debug, Clone, Serialize)]
pub struct ExtractionOutcome {
    pub success: bool,
    /// EXTRACTED | CORRUPT_PARTS | PASSWORD_REQUIRED | WRONG_PASSWORD | MISSING_PARTS | EXTRACTOR_MISSING | ERROR | STOPPED
    pub status: String,
    pub extracted_dir: Option<PathBuf>,
    pub corrupt_parts: Vec<String>,
    pub missing_part_numbers: Vec<u32>,
    pub error_detail: String,
    /// Low space mode: parts whose disk space is already gone. They cannot be read again.
    pub freed_parts: Vec<String>,
    /// Files written to disk whose checksum matched the archive's.
    pub files_checked: u64,
    #[serde(skip)]
    pub raw_output: String,
}

impl ExtractionOutcome {
    fn ok(dir: &Path, raw: String) -> Self {
        Self { success: true, status: "EXTRACTED".into(), extracted_dir: Some(dir.to_path_buf()), raw_output: raw, ..Self::fail("EXTRACTED", "") }
    }
    fn fail(status: &str, detail: impl Into<String>) -> Self {
        Self {
            success: false,
            status: status.into(),
            extracted_dir: None,
            corrupt_parts: Vec::new(),
            missing_part_numbers: Vec::new(),
            error_detail: detail.into(),
            freed_parts: Vec::new(),
            files_checked: 0,
            raw_output: String::new(),
        }
    }
    fn corrupt(parts: Vec<String>, detail: impl Into<String>, raw: String) -> Self {
        Self { corrupt_parts: parts, raw_output: raw, ..Self::fail("CORRUPT_PARTS", detail) }
    }
    fn password(had_password: bool, detail: impl Into<String>, raw: String) -> Self {
        let status = if had_password { "WRONG_PASSWORD" } else { "PASSWORD_REQUIRED" };
        Self { raw_output: raw, ..Self::fail(status, detail) }
    }
}

const VOL: &str = r#"[^\s"'\\/]+\.(?:rar|zip|7z|r\d{2,4}|z\d{2,4}|\d{3,5})"#;

static RE_PASSWORD: LazyLock<Vec<Regex>> = LazyLock::new(|| {
    [
        r"(?i)Wrong password",
        r"(?i)Incorrect password",
        r"(?i)password is incorrect",
        r"(?i)Checksum error in the encrypted file.*?\(wrong password\s*\?\)",
        r"(?i)Enter password",
        r"(?i)Cannot open encrypted archive\. Wrong password",
        r"(?i)Data error in encrypted file.*?Wrong password",
        r"(?i)encrypted.*?password required",
    ]
    .iter()
    .map(|p| Regex::new(p).unwrap())
    .collect()
});

static RE_VOLUME_CORRUPT: LazyLock<Vec<Regex>> = LazyLock::new(|| {
    vec![
        // WinRAR / UnRAR: "!   C:\...\eldenringpart05.rar: Checksum error in ..."
        Regex::new(&format!(
            r"(?i)({VOL})\s*:\s*(?:Checksum error|CRC failed|Packed data CRC|Corrupt header|Unexpected end of archive|Read error)"
        ))
        .unwrap(),
        // UnRAR: "... (volume eldenringpart05.rar)"
        Regex::new(&format!(r#"(?i)(?:volume|file)\s+["']?(?:.*[\\/])?({VOL})["']?"#)).unwrap(),
        // 7-Zip: "ERROR: Data Error : ... eldenringpart05.rar"
        Regex::new(&format!(
            r"(?i)(?:ERROR|CRC Failed|Data Error|Headers Error|Unavailable data|Unexpected end of data)[^\r\n]*?(?:[\\/]|[\s:])({VOL})"
        ))
        .unwrap(),
    ]
});

static RE_EXTRACTING_FROM: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)(?:Extracting from|Testing archive)\s+(?:.*[\\/])?([^\s\r\n]+)").unwrap());

const ERROR_KEYWORDS: &[&str] = &[
    "checksum error", "crc failed", "data error", "corrupt", "unexpected end", "packed data crc",
    "unavailable data", "headers error", "bad archive", "read error",
];

pub fn is_password_error(output: &str) -> bool {
    RE_PASSWORD.iter().any(|r| r.is_match(output))
}

/// Pinpoint the exact broken volumes named in WinRAR / UnRAR / 7-Zip output.
pub fn parse_corrupt_volumes_from_output<S: AsRef<str>>(output: &str, known_parts: &[S]) -> Vec<String> {
    let known: BTreeMap<String, String> = known_parts
        .iter()
        .map(|k| {
            let b = basename(k.as_ref()).to_string();
            (b.to_lowercase(), b)
        })
        .collect();
    let mut corrupt: Vec<String> = Vec::new();
    let add = |cand: &str, corrupt: &mut Vec<String>| {
        let trimmed = cand.trim_matches(|c: char| " :.,;()[]\"'".contains(c));
        if let Some(canon) = known.get(&basename(trimmed).to_lowercase()) {
            if !corrupt.contains(canon) {
                corrupt.push(canon.clone());
            }
        }
    };

    for re in RE_VOLUME_CORRUPT.iter() {
        for c in re.captures_iter(output) {
            add(&c[1], &mut corrupt);
        }
    }

    // Stateful pass: "Extracting from partNN.rar" followed by an error line without a filename.
    let mut current: Option<String> = None;
    for raw in output.lines() {
        let line = raw.trim();
        if line.is_empty() {
            continue;
        }
        if let Some(c) = RE_EXTRACTING_FROM.captures(line) {
            let cand = basename(c[1].trim_matches(|ch| ch == '"' || ch == '\'')).to_lowercase();
            if let Some(canon) = known.get(&cand) {
                current = Some(canon.clone());
            }
        }
        let lower = line.to_lowercase();
        if ERROR_KEYWORDS.iter().any(|k| lower.contains(k)) {
            let mut matched = false;
            for (lk, canon) in &known {
                if lower.contains(lk.as_str()) {
                    add(canon, &mut corrupt);
                    matched = true;
                }
            }
            if !matched {
                if let Some(cv) = &current {
                    add(cv, &mut corrupt);
                }
            }
        }
    }
    corrupt
}

#[derive(Debug, Clone, Default, Serialize)]
pub struct Extractors {
    pub seven_zip: Option<PathBuf>,
    pub unrar: Option<PathBuf>,
}

impl Extractors {
    pub fn names(&self) -> Vec<&'static str> {
        let mut v = Vec::new();
        if self.seven_zip.is_some() {
            v.push("7z");
        }
        if self.unrar.is_some() {
            v.push("unrar");
        }
        v.push("zipfile");
        v
    }
}

/// Look up an executable on PATH.
pub fn which(cmd: &str) -> Option<PathBuf> {
    let exts: Vec<String> = if cfg!(windows) {
        std::env::var("PATHEXT")
            .unwrap_or_else(|_| ".EXE;.CMD;.BAT".into())
            .split(';')
            .map(|s| s.to_lowercase())
            .chain(std::iter::once(String::new()))
            .collect()
    } else {
        vec![String::new()]
    };
    std::env::split_paths(&std::env::var_os("PATH")?).find_map(|dir| {
        exts.iter().map(|e| dir.join(format!("{cmd}{e}"))).find(|p| p.is_file())
    })
}

fn first_file(cands: impl IntoIterator<Item = Option<PathBuf>>) -> Option<PathBuf> {
    cands.into_iter().flatten().find(|p| p.is_file())
}

pub fn discover_extractors(tools_dir: Option<&Path>) -> Extractors {
    let t = |n: &str| tools_dir.map(|d| d.join(n));
    let seven_zip = first_file([
        t("7z.exe"), t("7z"), t("7za.exe"),
        which("7z"), which("7za"), which("7zz"),
        Some(r"C:\Program Files\7-Zip\7z.exe".into()),
        Some(r"C:\Program Files (x86)\7-Zip\7z.exe".into()),
    ]);
    let unrar = first_file([
        t("UnRAR.exe"), t("unrar"),
        which("unrar"), which("UnRAR"),
        Some(r"C:\Program Files\WinRAR\UnRAR.exe".into()),
        Some(r"C:\Program Files (x86)\WinRAR\UnRAR.exe".into()),
    ]);
    Extractors { seven_zip, unrar }
}

pub(crate) fn hidden_command(program: &Path) -> Command {
    #[allow(unused_mut)]
    let mut cmd = Command::new(program);
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    cmd
}

pub type LogFn<'a> = &'a (dyn Fn(&str) + Send + Sync);

/// One line of extractor output as a person would see it in a console: UnRAR redraws its
/// percentage by printing backspaces, which otherwise show up as boxes in the app.
fn clean_line(raw: &str) -> String {
    // A redraw is a run of backspaces with the counter ("99%") right before or after it.
    static REDRAW: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"\x08+\s*\d{1,3}%|\s*\d{1,3}%\x08+|\x08+").unwrap());
    REDRAW.replace_all(raw, "").chars().filter(|c| !c.is_control()).collect::<String>().trim_end().to_string()
}

pub struct ArchiveExtractor {
    tools_dir: Option<PathBuf>,
    active: Arc<Mutex<Option<Child>>>,
    cancel: AtomicBool,
    /// Held for the whole of one extraction. There is one slot for "the extractor that is
    /// running" and one Stop flag, so a second archive waits its turn instead of sharing them.
    busy: Mutex<()>,
}

impl ArchiveExtractor {
    pub fn new(tools_dir: Option<PathBuf>) -> Self {
        Self { tools_dir, active: Arc::new(Mutex::new(None)), cancel: AtomicBool::new(false), busy: Mutex::new(()) }
    }

    pub fn available(&self) -> Extractors {
        discover_extractors(self.tools_dir.as_deref())
    }

    /// Kill the running 7-Zip / UnRAR process, if any.
    pub fn cancel_active(&self) -> bool {
        self.cancel.store(true, Ordering::SeqCst);
        let mut guard = self.active.lock().unwrap();
        match guard.as_mut() {
            Some(child) => matches!(child.try_wait(), Ok(None)) && child.kill().is_ok(),
            None => false,
        }
    }

    pub fn extract_batch(
        &self,
        staging_dir: &Path,
        output_dir: &Path,
        part_filenames: &[String],
        password: Option<&str>,
        free_early: bool,
        on_log: LogFn,
    ) -> ExtractionOutcome {
        let _one_at_a_time = self.busy.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        self.cancel.store(false, Ordering::SeqCst);
        if part_filenames.is_empty() {
            return ExtractionOutcome::fail("ERROR", "No archive parts specified for extraction.");
        }
        let missing: Vec<String> =
            part_filenames.iter().filter(|f| !staging_dir.join(f).is_file()).cloned().collect();
        if !missing.is_empty() {
            let d = format!("Missing part files on PC: {}", missing.join(", "));
            return ExtractionOutcome::corrupt(missing, d, String::new());
        }

        let groups = group_archive_files(part_filenames);
        let fmt = groups.first().map(|g| g.archive_format.clone()).unwrap_or_else(|| "zip".into());
        let linked_zip = part_filenames.iter().any(|f| RE_LINKED_ZIP.is_match(f));

        if !groups.is_empty() && (matches!(fmt.as_str(), "rar" | "7z" | "split") || linked_zip) {
            let nums = groups[0].missing_part_numbers();
            if !nums.is_empty() {
                let mut o = ExtractionOutcome::fail(
                    "MISSING_PARTS",
                    format!("Archive sequence is missing volume number(s): {nums:?}"),
                );
                o.missing_part_numbers = nums;
                return o;
            }
        }

        let Some(first_vol) = resolve_first_volume_path(staging_dir, part_filenames) else {
            return ExtractionOutcome::fail("ERROR", "Could not identify the entry volume among the parts.");
        };
        if let Err(e) = fs::create_dir_all(output_dir) {
            return ExtractionOutcome::fail("ERROR", format!("Cannot create {}: {e}", output_dir.display()));
        }
        let tools = self.available();

        if fmt == "rar" {
            if let Some(unrar) = &tools.unrar {
                let pw = password.map(|p| format!("-p{p}")).unwrap_or_else(|| "-p-".into());
                let mut out = output_dir.as_os_str().to_owned();
                out.push(std::path::MAIN_SEPARATOR_STR);
                let order = groups[0].ordered_filenames();
                // One big .rar has no earlier volume to delete. Its file list says how many
                // packed bytes each file takes and UnRAR reports every file it finishes, so the
                // bytes of finished files can be punched out behind it. -dh lets us hold the
                // archive open for that while UnRAR reads it.
                let hole = (free_early && order.len() == 1)
                    .then(|| rar_packed_sizes(unrar, &first_vol, &pw))
                    .flatten()
                    .and_then(|sizes| Some((Reclaim::open(std::slice::from_ref(&first_vol))?, sizes.into_iter(), 0u64)));
                if free_early && order.len() == 1 && hole.is_none() {
                    on_log("This .rar cannot give its space back early; unpacking it the normal way.");
                }
                let mut args: Vec<std::ffi::OsString> = vec!["x".into(), "-o+".into(), "-y".into()];
                if hole.is_some() {
                    args.push("-dh".into());
                }
                args.extend([pw.into(), first_vol.into_os_string(), out]);
                let hole = Mutex::new(hole);
                // UnRAR reads volumes strictly in order and announces each one it opens, so
                // everything before the volume it just opened can go.
                let freed: Mutex<Vec<String>> = Mutex::new(Vec::new());
                let watch = |line: &str| {
                    on_log(line);
                    if !free_early {
                        return;
                    }
                    if line.trim_start().starts_with("Extracting  ") && is_unrar_ok_line(line) {
                        if let Some((reclaim, sizes, upto)) = hole.lock().unwrap().as_mut() {
                            // Headers sit between the files, so this sum always trails the
                            // place UnRAR has really reached.
                            *upto += sizes.next().unwrap_or(0);
                            reclaim.free_upto(*upto);
                        }
                    }
                    let lower = line.trim().to_lowercase();
                    if !lower.starts_with("extracting from ") {
                        return;
                    }
                    let Some(now) = order.iter().position(|n| lower.ends_with(&n.to_lowercase())) else { return };
                    let mut freed = freed.lock().unwrap();
                    for name in &order[..now] {
                        if !freed.contains(name) && fs::remove_file(staging_dir.join(name)).is_ok() {
                            on_log(&format!("Freed {name}"));
                            freed.push(name.clone());
                        }
                    }
                };
                let mut o = self.run_cli(unrar, args, output_dir, part_filenames, password.is_some(), &watch);
                o.files_checked = o.raw_output.lines().filter(|l| is_unrar_ok_line(l)).count() as u64;
                o.freed_parts = freed.into_inner().unwrap();
                if let Some((reclaim, ..)) = hole.into_inner().unwrap() {
                    o.freed_parts.extend(reclaim.freed);
                }
                return o;
            }
        }

        // Low space mode reads zips itself: an outside tool cannot tell us how far it has read.
        let zip_names = groups.first().map(|g| g.ordered_filenames()).unwrap_or_else(|| part_filenames.to_vec());
        let seven_z = part_filenames.iter().all(|n| RE_7Z_NAME.is_match(n));
        if free_early {
            let ours = !linked_zip && part_filenames.iter().all(|n| RE_ZIP_NAME.is_match(n));
            if ours && (tools.seven_zip.is_none() || builtin_can_read(staging_dir, &zip_names)) {
                return builtin_zip(staging_dir, &zip_names, output_dir, password, true, on_log, &self.cancel);
            }
            if seven_z {
                if let Some(o) = builtin_7z(staging_dir, &zip_names, output_dir, password, true, on_log, &self.cancel) {
                    return o;
                }
            }
            on_log("Low space mode does not cover this kind of archive; unpacking it the normal way.");
        }

        let standalone_zips = fmt == "zip" && part_filenames.len() > 1 && !linked_zip;
        if let Some(sz) = &tools.seven_zip {
            let run7 = |vol: PathBuf, parts: &[String]| {
                let pw = password.map(|p| format!("-p{p}")).unwrap_or_else(|| "-p-".into());
                let mut o = std::ffi::OsString::from("-o");
                o.push(output_dir);
                let args = vec!["x".into(), "-y".into(), "-bb1".into(), pw.into(), o, vol.into_os_string()];
                self.run_cli(sz, args, output_dir, parts, password.is_some(), on_log)
            };
            if standalone_zips {
                let names = groups[0].ordered_filenames();
                let (mut bad, mut details, mut raws) = (Vec::new(), Vec::new(), Vec::new());
                for name in names {
                    let sub = run7(staging_dir.join(&name), std::slice::from_ref(&name));
                    raws.push(sub.raw_output.clone());
                    if !sub.success {
                        if matches!(sub.status.as_str(), "PASSWORD_REQUIRED" | "WRONG_PASSWORD" | "STOPPED") {
                            return sub;
                        }
                        details.push(format!("{name}: {}", sub.error_detail));
                        bad.push(name);
                    }
                }
                return if bad.is_empty() {
                    ExtractionOutcome::ok(output_dir, raws.join("\n"))
                } else {
                    ExtractionOutcome::corrupt(bad, details.join("; "), raws.join("\n"))
                };
            }
            return run7(first_vol, part_filenames);
        }

        // No 7-Zip on this PC: the built-in readers do what they can.
        if seven_z {
            if let Some(o) = builtin_7z(staging_dir, &zip_names, output_dir, password, false, on_log, &self.cancel) {
                return o;
            }
        } else if fmt == "zip" || fmt == "split" {
            return builtin_zip(staging_dir, &zip_names, output_dir, password, false, on_log, &self.cancel);
        }

        ExtractionOutcome::fail(
            "EXTRACTOR_MISSING",
            format!(
                "'.{fmt}' archives need 7-Zip (7z.exe) or UnRAR (UnRAR.exe) on this PC. \
                 Install 7-Zip, or put 7z.exe in Tessura's tools folder."
            ),
        )
    }

    fn run_cli(
        &self,
        program: &Path,
        args: Vec<std::ffi::OsString>,
        output_dir: &Path,
        parts: &[String],
        had_password: bool,
        on_log: LogFn,
    ) -> ExtractionOutcome {
        let (code, combined) = match self.exec_stream(program, &args, on_log) {
            Ok(r) => r,
            Err(e) => return ExtractionOutcome::fail("ERROR", format!("Could not start {}: {e}", program.display())),
        };
        if self.cancel.load(Ordering::SeqCst) {
            return ExtractionOutcome::fail("STOPPED", "Extraction stopped on PC.");
        }
        if code == 0 {
            return ExtractionOutcome::ok(output_dir, combined);
        }
        // UnRAR leaves with code 11 for a missing or wrong password, whatever it printed.
        let unrar = program.file_name().is_some_and(|n| n.to_string_lossy().to_lowercase().contains("unrar"));
        if is_password_error(&combined) || (unrar && code == 11) {
            return ExtractionOutcome::password(
                had_password,
                "This archive is encrypted. The password is missing or wrong.",
                combined,
            );
        }
        let mut corrupt = parse_corrupt_volumes_from_output(&combined, parts);
        if corrupt.is_empty() && parts.len() == 1 && code == 2 {
            corrupt.push(basename(&parts[0]).to_string());
        }
        if !corrupt.is_empty() {
            let d = format!("Checksum/CRC error in volume(s): {}", corrupt.join(", "));
            return ExtractionOutcome::corrupt(corrupt, d, combined);
        }
        let tail: Vec<&str> = combined.lines().map(str::trim).filter(|l| !l.is_empty()).collect();
        let tail = &tail[tail.len().saturating_sub(4)..];
        let detail = if tail.is_empty() {
            format!("Extractor exited with code {code}")
        } else {
            format!("Extractor exited with code {code}: {}", tail.join(" | "))
        };
        ExtractionOutcome { raw_output: combined, ..ExtractionOutcome::fail("ERROR", detail) }
    }

    fn exec_stream(&self, program: &Path, args: &[std::ffi::OsString], on_log: LogFn) -> io::Result<(i32, String)> {
        let mut child = hidden_command(program)
            .args(args)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()?;
        let stdout = child.stdout.take();
        let stderr = child.stderr.take();
        *self.active.lock().unwrap() = Some(child);

        let lines: Arc<Mutex<Vec<String>>> = Arc::new(Mutex::new(Vec::new()));
        std::thread::scope(|s| {
            fn pump<R: Read>(r: R, lines: &Mutex<Vec<String>>, on_log: LogFn) {
                for chunk in BufReader::new(r).split(b'\n').map_while(Result::ok) {
                    let line = clean_line(&String::from_utf8_lossy(&chunk));
                    on_log(&line);
                    lines.lock().unwrap().push(line);
                }
            }
            let l: &Mutex<Vec<String>> = &lines;
            if let Some(o) = stdout {
                s.spawn(move || pump(o, l, on_log));
            }
            if let Some(e) = stderr {
                s.spawn(move || pump(e, l, on_log));
            }
        });

        let code = loop {
            {
                let mut guard = self.active.lock().unwrap();
                // Stop may have taken the process away already; that is an ending, not a crash.
                let Some(child) = guard.as_mut() else { break 255 };
                if let Some(status) = child.try_wait()? {
                    *guard = None;
                    break status.code().unwrap_or(255);
                }
            }
            std::thread::sleep(Duration::from_millis(40));
        };
        let out = lines.lock().unwrap().join("\n");
        Ok((code, out))
    }
}

// ---------------------------------------------------------------------------
// Built-in zip fallback
// ---------------------------------------------------------------------------

fn is_password_zip_error(e: &zip::result::ZipError) -> bool {
    matches!(e, zip::result::ZipError::InvalidPassword)
        || e.to_string().to_lowercase().contains("password")
}

static RE_ZIP_NAME: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)\.zip(\.\d{2,5})?$").unwrap());
static RE_ZIP_VOLUME: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)\.zip\.\d{2,5}$").unwrap());

/// UnRAR prints "Extracting  path  OK" (or "...  path  OK" for a file that crossed volumes)
/// once a file is written and its checksum matched.
fn is_unrar_ok_line(line: &str) -> bool {
    let l = line.trim();
    (l.starts_with("Extracting  ") || l.starts_with("...")) && l.ends_with("OK")
}

/// `.zip.001` pieces are one archive cut up; anything else is a set of whole zips.
fn zip_sets(ordered_names: &[String]) -> Vec<Vec<String>> {
    if ordered_names.len() > 1 && ordered_names.iter().all(|n| RE_ZIP_VOLUME.is_match(n)) {
        vec![ordered_names.to_vec()]
    } else {
        ordered_names.iter().map(|n| vec![n.clone()]).collect()
    }
}

/// True when the built-in reader can unpack every entry (it knows Stored, Deflate, Deflate64,
/// ZipCrypto and AES). Asked before low space mode picks it over 7-Zip.
fn builtin_can_read(staging_dir: &Path, ordered_names: &[String]) -> bool {
    zip_sets(ordered_names).iter().all(|set| {
        let paths: Vec<PathBuf> = set.iter().map(|n| staging_dir.join(n)).collect();
        let Ok(reader) = MultiVolumeReader::open(&paths) else { return false };
        let Ok(mut zf) = zip::ZipArchive::new(BufReader::new(reader)) else { return false };
        (0..zf.len()).all(|i| {
            zf.by_index_raw(i).is_ok_and(|f| zip::SUPPORTED_COMPRESSION_METHODS.contains(&f.compression()))
        })
    })
}

// ---------------------------------------------------------------------------
// Low space mode: give disk space back behind the read position
// ---------------------------------------------------------------------------

/// Mark a file sparse so zeroed ranges stop taking up disk space (NTFS; fails on FAT/exFAT).
#[cfg(windows)]
fn fsctl(file: &File, code: u32, input: &[i64]) -> bool {
    use std::os::windows::io::AsRawHandle;
    #[link(name = "kernel32")]
    extern "system" {
        fn DeviceIoControl(
            handle: *mut std::ffi::c_void, code: u32,
            input: *const std::ffi::c_void, input_len: u32,
            output: *mut std::ffi::c_void, output_len: u32,
            returned: *mut u32, overlapped: *mut std::ffi::c_void,
        ) -> i32;
    }
    let mut returned = 0u32;
    let (ptr, len) = if input.is_empty() { (std::ptr::null(), 0) } else { (input.as_ptr().cast(), (input.len() * 8) as u32) };
    // SAFETY: the handle is an open file, `input` outlives the call and its length is passed in bytes.
    unsafe { DeviceIoControl(file.as_raw_handle().cast(), code, ptr, len, std::ptr::null_mut(), 0, &mut returned, std::ptr::null_mut()) != 0 }
}

#[cfg(windows)]
fn make_sparse(file: &File) -> bool {
    fsctl(file, 0x0009_00C4, &[]) // FSCTL_SET_SPARSE
}

/// Zero `from..to` of a sparse file; NTFS hands the whole clusters inside it back at once.
#[cfg(windows)]
fn punch_hole(file: &File, from: u64, to: u64) -> bool {
    fsctl(file, 0x0009_80C8, &[from as i64, to as i64]) // FSCTL_SET_ZERO_DATA
}

#[cfg(not(windows))]
fn make_sparse(_: &File) -> bool {
    false
}
#[cfg(not(windows))]
fn punch_hole(_: &File, _: u64, _: u64) -> bool {
    false
}

/// Gives back the disk space of archive bytes that have been read and will not be read again.
struct Reclaim {
    /// (archive offset where the file starts, where it ends, name, handle to punch through)
    vols: Vec<(u64, u64, String, File)>,
    done: u64,
    freed: Vec<String>,
}

impl Reclaim {
    /// None when a file cannot give space back early (not NTFS, or not writable).
    fn open(paths: &[PathBuf]) -> Option<Self> {
        let mut vols = Vec::new();
        let mut at = 0;
        for p in paths {
            let f = fs::OpenOptions::new().write(true).open(p).ok()?;
            if !make_sparse(&f) {
                return None;
            }
            let len = f.metadata().ok()?.len();
            vols.push((at, at + len, basename(&p.to_string_lossy()).to_string(), f));
            at += len;
        }
        Some(Self { vols, done: 0, freed: Vec::new() })
    }

    /// Everything before `pos` has been unpacked.
    fn free_upto(&mut self, pos: u64) {
        if pos <= self.done {
            return;
        }
        for (start, end, name, file) in &self.vols {
            let (from, to) = (self.done.max(*start), pos.min(*end));
            // Back up to a 64 KB boundary: space only comes back in whole units, and the
            // bytes before `from` are already used up anyway.
            if from < to && punch_hole(file, (from - start) & !0xFFFF, to - start) && !self.freed.contains(name) {
                self.freed.push(name.clone());
            }
        }
        self.done = pos;
    }
}

/// Reports how far into the archive the reader underneath has got.
struct Tracked<R> {
    inner: R,
    pos: Arc<AtomicU64>,
}

impl<R: Read> Read for Tracked<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        self.pos.fetch_add(n as u64, Ordering::Relaxed);
        Ok(n)
    }
}

impl<R: Seek> Seek for Tracked<R> {
    fn seek(&mut self, to: SeekFrom) -> io::Result<u64> {
        let at = self.inner.seek(to)?;
        self.pos.store(at, Ordering::Relaxed);
        Ok(at)
    }
}

/// How often a large file being unpacked stops to free space and look for a Stop request.
const FREE_EVERY: u64 = 32 * 1024 * 1024;
/// The password is proven on a whole small file before anything is freed, if one this small exists.
const PROOF_MAX: u64 = 256 * 1024 * 1024;

/// Extract every entry of an open archive, checking each file against its checksum.
/// Returns per-entry failures as (entry, start, end, message).
#[allow(clippy::too_many_arguments)]
fn extract_entries<R: Read + Seek>(
    zf: &mut zip::ZipArchive<R>,
    output_dir: &Path,
    password: Option<&str>,
    on_log: LogFn,
    cancel: &AtomicBool,
    mut space: Option<(&mut Reclaim, &AtomicU64)>,
    checked: &mut u64,
) -> Result<Vec<(String, u64, u64, String)>, ExtractionOutcome> {
    let stopped = || ExtractionOutcome::fail("STOPPED", "Extraction stopped on PC.");
    let mut failures = Vec::new();
    // (index, header offset, packed size, unpacked size, encrypted, is a file), in archive order
    let mut entries: Vec<(usize, u64, u64, u64, bool, bool)> = Vec::new();
    for i in 0..zf.len() {
        match zf.by_index_raw(i) {
            Ok(f) => entries.push((i, f.header_start(), f.compressed_size(), f.size(), f.encrypted(), !f.is_dir())),
            Err(e) => failures.push((format!("entry {i}"), 0, 0, e.to_string())),
        }
    }
    entries.sort_by_key(|e| e.1);
    let encrypted = entries.iter().any(|e| e.4);
    if encrypted && password.is_none() {
        return Err(ExtractionOutcome::password(false, "This zip is password-protected.", String::new()));
    }

    if space.is_some() {
        // Freeing behind the reader is only safe when entries sit one after another.
        let overlapping = entries.windows(2).any(|w| w[0].1 + 30 + w[0].2 > w[1].1);
        if overlapping || !failures.is_empty() {
            on_log("This zip is laid out unusually; keeping it whole while unpacking.");
            space = None;
        }
    }
    if let (Some(_), true, Some(pw)) = (&space, encrypted, password) {
        // A wrong password must be caught while the archive is still whole.
        let proof = entries.iter().filter(|e| e.4 && e.5 && e.3 > 0 && e.3 <= PROOF_MAX).min_by_key(|e| e.3);
        if let Some(&(i, ..)) = proof {
            let read = zf.by_index_decrypt(i, pw.as_bytes()).map_err(|e| e.to_string()).and_then(|mut f| {
                io::copy(&mut f, &mut io::sink()).map_err(|e| e.to_string())
            });
            if let Err(e) = read {
                return Err(ExtractionOutcome::password(true, format!("The password did not open this zip ({e})."), String::new()));
            }
        }
    }

    let mut buf = vec![0u8; 1024 * 1024];
    for (i, start, packed, _, _, _) in entries {
        if cancel.load(Ordering::SeqCst) {
            return Err(stopped());
        }
        let end = start + packed.max(1) + 128;
        let entry = match password {
            Some(p) if encrypted => zf.by_index_decrypt(i, p.as_bytes()),
            _ => zf.by_index(i),
        };
        let mut entry = match entry {
            Ok(e) => e,
            Err(e) if is_password_zip_error(&e) => {
                return Err(ExtractionOutcome::password(password.is_some(), e.to_string(), String::new()))
            }
            Err(e) => {
                failures.push((format!("entry {i}"), start, end, e.to_string()));
                continue;
            }
        };
        let label = entry.name().to_string();
        let Some(rel) = entry.enclosed_name() else {
            failures.push((label, start, end, "unsafe path in archive".into()));
            continue;
        };
        let target = output_dir.join(rel);
        let data_end = entry.data_start() + packed;
        on_log(&format!("Extracting {label}"));
        let is_dir = entry.is_dir();
        // Ok(false) = stopped by the user partway through this file.
        let res: io::Result<bool> = (|| {
            if is_dir {
                return fs::create_dir_all(&target).map(|_| true);
            }
            if let Some(parent) = target.parent() {
                fs::create_dir_all(parent)?;
            }
            let mut out = File::create(&target)?;
            let mut since = 0u64;
            loop {
                // The reader checks the file's checksum when it reaches the end and fails if it is off.
                let n = match entry.read(&mut buf) {
                    Ok(0) => break,
                    Ok(n) => n,
                    Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                    Err(e) => return Err(e),
                };
                io::Write::write_all(&mut out, &buf[..n])?;
                since += n as u64;
                if since >= FREE_EVERY {
                    since = 0;
                    if cancel.load(Ordering::SeqCst) {
                        return Ok(false);
                    }
                    if let Some((reclaim, pos)) = space.as_mut() {
                        // Bytes the reader has already pulled off disk, but never past this file.
                        reclaim.free_upto(pos.load(Ordering::Relaxed).min(data_end));
                    }
                }
            }
            Ok(true)
        })();
        drop(entry);
        match res {
            Ok(true) => {
                *checked += u64::from(!is_dir);
                if let Some((reclaim, _)) = space.as_mut() {
                    reclaim.free_upto(data_end);
                }
            }
            Ok(false) => {
                let _ = fs::remove_file(&target);
                return Err(stopped());
            }
            Err(e) => {
                let _ = fs::remove_file(&target);
                failures.push((label, start, end, e.to_string()));
            }
        }
    }
    Ok(failures)
}

fn builtin_zip(
    staging_dir: &Path,
    ordered_names: &[String],
    output_dir: &Path,
    password: Option<&str>,
    free_early: bool,
    on_log: LogFn,
    cancel: &AtomicBool,
) -> ExtractionOutcome {
    let (mut bad, mut details, mut freed, mut checked) = (Vec::new(), Vec::new(), Vec::new(), 0u64);
    let mut stop: Option<ExtractionOutcome> = None;
    for set in zip_sets(ordered_names) {
        let last = set.last().cloned().unwrap_or_default();
        on_log(&format!("Verifying and extracting {}", set[0]));
        let paths: Vec<PathBuf> = set.iter().map(|n| staging_dir.join(n)).collect();
        let reader = match MultiVolumeReader::open(&paths) {
            Ok(r) => r,
            Err(e) => {
                bad.push(last.clone());
                details.push(format!("{last}: {e}"));
                continue;
            }
        };
        let spans = reader.spans.clone();
        let pos = Arc::new(AtomicU64::new(0));
        let tracked = Tracked { inner: reader, pos: Arc::clone(&pos) };
        // The list of files lives at the very end, i.e. in the last piece. It is read once, here.
        let mut zf = match zip::ZipArchive::new(BufReader::with_capacity(1024 * 1024, tracked)) {
            Ok(z) => z,
            Err(e) => {
                bad.push(last.clone());
                details.push(format!("Cannot read the file list in {last}: {e}"));
                continue;
            }
        };
        let mut reclaim = if free_early { Reclaim::open(&paths) } else { None };
        if free_early && reclaim.is_none() {
            on_log("This drive cannot give space back early (it needs NTFS); keeping the zip whole while unpacking.");
        }
        let space = reclaim.as_mut().map(|r| (r, &*pos));
        let result = extract_entries(&mut zf, output_dir, password, on_log, cancel, space, &mut checked);
        if let Some(r) = reclaim {
            freed.extend(r.freed);
        }
        match result {
            Err(o) => {
                stop = Some(o);
                break;
            }
            Ok(failures) if failures.is_empty() => {}
            Ok(failures) => {
                let before = bad.len();
                for (_, s, e, _) in &failures {
                    for (vs, ve, name) in &spans {
                        if (*vs).max(*s) < (*ve).min((*e).max(s + 1)) && !bad.contains(name) {
                            bad.push(name.clone());
                        }
                    }
                }
                if bad.len() == before {
                    bad.push(last.clone());
                }
                details.push(failures.iter().map(|(n, _, _, m)| format!("{n}: {m}")).collect::<Vec<_>>().join("; "));
            }
        }
    }
    let mut outcome = match stop {
        Some(o) => o,
        None if bad.is_empty() => ExtractionOutcome::ok(output_dir, String::new()),
        None => ExtractionOutcome::corrupt(bad, details.join("; "), String::new()),
    };
    outcome.freed_parts = freed;
    outcome.files_checked = checked;
    outcome
}

// ---------------------------------------------------------------------------
// Low space mode for .rar and .7z
// ---------------------------------------------------------------------------

/// The first bytes of a `.rar` or `.7z` say what the file is; they are never given back.
const KEEP_HEAD: u64 = 64 * 1024;

static RE_7Z_NAME: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)\.7z(\.\d{2,5})?$").unwrap());

/// Packed size of every file in a `.rar`, in the order UnRAR unpacks them. None if the list
/// cannot be read (a wrong password, say) or holds anything but plain files and folders.
fn rar_packed_sizes(unrar: &Path, archive: &Path, pw_arg: &str) -> Option<Vec<u64>> {
    let out = hidden_command(unrar).args(["lt", "-y", pw_arg]).arg(archive).stdin(Stdio::null()).output().ok()?;
    if !out.status.success() {
        return None;
    }
    parse_rar_list(&String::from_utf8_lossy(&out.stdout))
}

/// Reads the output of `unrar lt`.
fn parse_rar_list(text: &str) -> Option<Vec<u64>> {
    let mut sizes = Vec::new();
    let mut in_file = false;
    for line in text.lines() {
        let Some((key, value)) = line.split_once(':') else { continue };
        match (key.trim(), value.trim()) {
            ("Type", kind) => {
                in_file = kind == "File";
                // "Service" is the archive's own bookkeeping (newer UnRARs list it): it is not
                // unpacked and only pushes the files further along. Links are not worth the risk.
                if !in_file && !matches!(kind, "Directory" | "Service") {
                    return None;
                }
            }
            ("Packed size", n) if in_file => sizes.push(n.parse().ok()?),
            _ => {}
        }
    }
    Some(sizes)
}

/// Read-ahead for a reader that is asked for one byte at a time and told to seek before every
/// read, which is how the 7z decoders treat theirs. A seek that lands inside what is already
/// in memory costs nothing.
struct Window<R> {
    inner: R,
    buf: Vec<u8>,
    /// Archive offset of `buf[0]`, and how much of `buf` holds data.
    at: u64,
    filled: usize,
    pos: u64,
}

impl<R> Window<R> {
    fn new(inner: R) -> Self {
        Self { inner, buf: vec![0; 256 * 1024], at: 0, filled: 0, pos: 0 }
    }
}

impl<R: Read + Seek> Read for Window<R> {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        if self.pos < self.at || self.pos >= self.at + self.filled as u64 {
            self.inner.seek(SeekFrom::Start(self.pos))?;
            self.filled = 0;
            if out.len() >= self.buf.len() {
                let n = self.inner.read(out)?;
                self.pos += n as u64;
                return Ok(n);
            }
            self.at = self.pos;
            while self.filled < self.buf.len() {
                match self.inner.read(&mut self.buf[self.filled..]) {
                    Ok(0) => break,
                    Ok(n) => self.filled += n,
                    Err(e) if e.kind() == io::ErrorKind::Interrupted => {}
                    Err(e) => return Err(e),
                }
            }
            if self.filled == 0 {
                return Ok(0);
            }
        }
        let from = (self.pos - self.at) as usize;
        let n = out.len().min(self.filled - from);
        out[..n].copy_from_slice(&self.buf[from..from + n]);
        self.pos += n as u64;
        Ok(n)
    }
}

impl<R: Seek> Seek for Window<R> {
    fn seek(&mut self, to: SeekFrom) -> io::Result<u64> {
        self.pos = match to {
            SeekFrom::Start(p) => p,
            SeekFrom::Current(by) => {
                self.pos.checked_add_signed(by).ok_or_else(|| io::Error::other("seek before the start"))?
            }
            SeekFrom::End(_) => self.inner.seek(to)?,
        };
        Ok(self.pos)
    }
}

/// Where an archive entry goes on disk. None for a name that would land outside `base`.
fn enclosed(base: &Path, name: &str) -> Option<PathBuf> {
    let mut out = base.to_path_buf();
    for part in name.split(['/', '\\']) {
        match part {
            "" | "." => {}
            p if p == ".." || p.contains(':') => return None,
            p => out.push(p),
        }
    }
    (out != base).then_some(out)
}

/// Unpack a `.7z` (one file, or `.7z.001` pieces) with the built-in reader, which can give the
/// archive's space back as it goes. None = it uses something this reader does not know;
/// nothing was touched, so 7-Zip can take it.
fn builtin_7z(
    staging_dir: &Path,
    ordered_names: &[String],
    output_dir: &Path,
    password: Option<&str>,
    free_early: bool,
    on_log: LogFn,
    cancel: &AtomicBool,
) -> Option<ExtractionOutcome> {
    use sevenz_rust2::{Archive, BlockDecoder, EncoderMethod as M, Error as E7, Password};
    const KNOWN: [&[u8]; 14] = [
        M::ID_COPY, M::ID_LZMA, M::ID_LZMA2, M::ID_DELTA, M::ID_BCJ_X86, M::ID_BCJ2, M::ID_BCJ_ARM,
        M::ID_BCJ_ARM64, M::ID_BCJ_ARM_THUMB, M::ID_BCJ_PPC, M::ID_BCJ_IA64, M::ID_BCJ_SPARC,
        M::ID_BCJ_RISCV, M::ID_AES256_SHA256,
    ];
    let wrong = |had: bool| ExtractionOutcome::password(had, "This archive is encrypted. The password is missing or wrong.", String::new());

    let paths: Vec<PathBuf> = ordered_names.iter().map(|n| staging_dir.join(n)).collect();
    let reader = MultiVolumeReader::open(&paths).ok()?;
    let spans = reader.spans.clone();
    let pos = Arc::new(AtomicU64::new(0));
    let mut source = Window::new(Tracked { inner: reader, pos: Arc::clone(&pos) });
    let pw = password.map(Password::from).unwrap_or_else(Password::empty);
    // The list of files sits at the very end of a .7z. It is read once, here.
    let archive = match Archive::read(&mut source, &pw) {
        Ok(a) => a,
        Err(E7::PasswordRequired) => return Some(wrong(false)),
        Err(E7::MaybeBadPassword(_)) => return Some(wrong(password.is_some())),
        Err(_) => return None,
    };
    let methods = || archive.blocks.iter().flat_map(|b| b.coders.iter()).map(|c| c.encoder_method_id());
    if !methods().all(|id| KNOWN.contains(&id)) {
        return None;
    }
    let encrypted = methods().any(|id| id == M::ID_AES256_SHA256);
    if encrypted && password.is_none() {
        return Some(wrong(false));
    }

    let mut reclaim = if free_early { Reclaim::open(&paths) } else { None };
    if free_early && reclaim.is_none() {
        on_log("This drive cannot give space back early (it needs NTFS); keeping the archive whole while unpacking.");
    }
    if let Some(r) = reclaim.as_mut() {
        r.done = KEEP_HEAD;
    }

    // Where each block's packed bytes lie in the archive. Blocks follow one another.
    let base = 32 + archive.pack_pos();
    let first = archive.stream_map.block_first_pack_stream_index();
    let (offsets, sizes) = (archive.stream_map.pack_stream_offsets(), archive.pack_sizes());
    let threads = std::thread::available_parallelism().map_or(1, |n| n.get().min(4)) as u32;

    // With a password, nothing is freed until one file has come out with the right checksum:
    // a wrong password must be caught while the archive is still whole.
    let mut proved = !encrypted;
    let (mut checked, mut good_pos) = (0u64, 0u64);
    let mut stopped = false;
    let mut local: Option<String> = None; // this PC could not write a file: not the archive's fault
    let mut broken: Option<String> = None;
    let mut buf = vec![0u8; 1024 * 1024];

    for b in 0..archive.blocks.len() {
        let (lo, hi) = (first[b], first.get(b + 1).copied().unwrap_or(sizes.len()).min(sizes.len()));
        let end = (lo < hi && hi <= offsets.len()).then(|| base + offsets[hi - 1] + sizes[hi - 1]);
        // A block read from one packed stream is read front to back, so space can go while it
        // is still being unpacked. One fed by several streams at once is freed when it is done.
        let one_stream = hi == lo + 1;
        let result = BlockDecoder::new(threads, b, &archive, &pw, &mut source).for_each_entries(&mut |entry, data| {
            if cancel.load(Ordering::SeqCst) {
                stopped = true;
                return Ok(false);
            }
            if entry.is_anti_item() {
                return Ok(true);
            }
            let Some(target) = enclosed(output_dir, entry.name()) else {
                on_log(&format!("Skipped {}: its path points outside the folder", entry.name()));
                return Ok(true);
            };
            if entry.is_directory() {
                let _ = fs::create_dir_all(&target);
                return Ok(true);
            }
            on_log(&format!("Extracting {}", entry.name()));
            let made = target.parent().map_or(Ok(()), fs::create_dir_all).and_then(|_| File::create(&target));
            let mut out = match made {
                Ok(f) => f,
                Err(e) => {
                    local = Some(format!("Cannot write {}: {e}", target.display()));
                    return Ok(false);
                }
            };
            let mut since = 0u64;
            loop {
                // The reader checks the file's checksum when it reaches the end and fails if it is off.
                let n = match data.read(&mut buf) {
                    Ok(0) => break,
                    Ok(n) => n,
                    Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                    Err(e) => {
                        drop(out);
                        let _ = fs::remove_file(&target);
                        return Err(e.into());
                    }
                };
                if let Err(e) = io::Write::write_all(&mut out, &buf[..n]) {
                    local = Some(format!("Cannot write {}: {e}", target.display()));
                    drop(out);
                    let _ = fs::remove_file(&target);
                    return Ok(false);
                }
                since += n as u64;
                if since >= FREE_EVERY {
                    since = 0;
                    if cancel.load(Ordering::SeqCst) {
                        stopped = true;
                        drop(out);
                        let _ = fs::remove_file(&target);
                        return Ok(false);
                    }
                    if let (true, true, Some(r), Some(end)) = (proved, one_stream, reclaim.as_mut(), end) {
                        r.free_upto(pos.load(Ordering::Relaxed).min(end));
                    }
                }
            }
            if entry.has_crc {
                checked += 1;
                proved = true;
            }
            if entry.has_stream {
                good_pos = pos.load(Ordering::Relaxed);
            }
            Ok(true)
        });
        if stopped || local.is_some() {
            break;
        }
        match result {
            Ok(_) => {
                if let (true, Some(r), Some(end)) = (proved, reclaim.as_mut(), end) {
                    r.free_upto(end);
                }
            }
            Err(e) => {
                broken = Some(e.to_string());
                break;
            }
        }
    }

    let mut outcome = if stopped {
        ExtractionOutcome::fail("STOPPED", "Extraction stopped on PC.")
    } else if let Some(detail) = local {
        ExtractionOutcome::fail("ERROR", detail)
    } else if let Some(detail) = broken {
        if encrypted && !proved {
            wrong(true)
        } else {
            // The damage is somewhere between the last file that came out right and the place
            // the reader had got to (it reads ahead, hence the margin).
            let (from, to) = (good_pos.saturating_sub(64 * 1024 * 1024), pos.load(Ordering::Relaxed).max(1));
            let mut bad: Vec<String> =
                spans.iter().filter(|(s, e, _)| *s < to && from < *e).map(|(_, _, n)| n.clone()).collect();
            if bad.is_empty() {
                bad.extend(ordered_names.last().cloned());
            }
            ExtractionOutcome::corrupt(bad, detail, String::new())
        }
    } else {
        // Folders and empty files have no data, so no block brought them along.
        for (i, f) in archive.files.iter().enumerate() {
            if archive.stream_map.file_block_index[i].is_some() || f.is_anti_item() {
                continue;
            }
            let Some(target) = enclosed(output_dir, f.name()) else { continue };
            if f.is_directory() {
                let _ = fs::create_dir_all(&target);
            } else if !target.exists() {
                let _ = target.parent().map_or(Ok(()), fs::create_dir_all).and_then(|_| File::create(&target));
            }
        }
        ExtractionOutcome::ok(output_dir, String::new())
    };
    outcome.freed_parts = reclaim.map(|r| r.freed).unwrap_or_default();
    outcome.files_checked = checked;
    Some(outcome)
}

/// Seekable read-only view across `.zip.001`, `.zip.002`, ... without concatenating on disk.
struct MultiVolumeReader {
    spans: Vec<(u64, u64, String)>,
    files: Vec<File>,
    pos: u64,
    total: u64,
}

impl MultiVolumeReader {
    fn open(paths: &[PathBuf]) -> io::Result<Self> {
        let mut spans = Vec::new();
        let mut files = Vec::new();
        let mut cursor = 0;
        for p in paths {
            let f = File::open(p)?;
            let len = f.metadata()?.len();
            let name = p.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
            spans.push((cursor, cursor + len, name));
            files.push(f);
            cursor += len;
        }
        Ok(Self { spans, files, pos: 0, total: cursor })
    }
}

impl Read for MultiVolumeReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.pos >= self.total || buf.is_empty() {
            return Ok(0);
        }
        let idx = self.spans.iter().position(|(s, e, _)| *s <= self.pos && self.pos < *e).unwrap_or(0);
        let (start, end, _) = self.spans[idx];
        let f = &mut self.files[idx];
        f.seek(SeekFrom::Start(self.pos - start))?;
        let want = buf.len().min((end - self.pos) as usize);
        let n = f.read(&mut buf[..want])?;
        self.pos += n as u64;
        Ok(n)
    }
}

impl Seek for MultiVolumeReader {
    fn seek(&mut self, to: SeekFrom) -> io::Result<u64> {
        let next = match to {
            SeekFrom::Start(o) => o as i128,
            SeekFrom::Current(o) => self.pos as i128 + o as i128,
            SeekFrom::End(o) => self.total as i128 + o as i128,
        };
        if next < 0 {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "seek before start"));
        }
        self.pos = next as u64;
        Ok(self.pos)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn winrar_checksum_error_identifies_exact_volume() {
        let known: Vec<String> = (1..8).map(|i| format!("eldenringpart0{i}.rar")).collect();
        let out = r"
Extracting from C:\Tessura\Staging\eldenring\eldenringpart04.rar
...         eldenring\Data01.bdt                                    OK
Extracting from C:\Tessura\Staging\eldenring\eldenringpart05.rar
!   C:\Tessura\Staging\eldenring\eldenringpart05.rar: Checksum error in eldenring\Data02.bdt. The file is corrupt
Extracting from C:\Tessura\Staging\eldenring\eldenringpart06.rar
Total errors: 1
";
        assert_eq!(parse_corrupt_volumes_from_output(out, &known), ["eldenringpart05.rar"]);
    }

    #[test]
    fn unrar_stateful_block_identifies_volume_without_filename_on_error_line() {
        let known = ["robloxpart1.rar", "robloxpart2.rar", "robloxpart3.rar"];
        let out = r"
Extracting from robloxpart1.rar
Extracting  roblox\assets.bin                                        OK
Extracting from robloxpart2.rar
Checksum error in the encrypted file roblox\world.bin. Corrupt file or wrong password.
";
        assert_eq!(parse_corrupt_volumes_from_output(out, &known), ["robloxpart2.rar"]);
    }

    #[test]
    fn seven_zip_data_error_line() {
        let known = ["game.7z.001", "game.7z.002"];
        let out = "ERROR: Data Error : C:\\staging\\game.7z.002\n";
        assert_eq!(parse_corrupt_volumes_from_output(out, &known), ["game.7z.002"]);
    }

    #[test]
    fn password_errors() {
        assert!(is_password_error("ERROR: Wrong password : secret.bin"));
        assert!(is_password_error(r"Incorrect password for MAS.3.14\Soft98.iR.url"));
        assert!(is_password_error("The specified password is incorrect."));
        assert!(!is_password_error("Everything is Ok"));
    }

    #[test]
    fn progress_redraws_are_removed_from_log_lines() {
        assert_eq!(clean_line("Skipping MAS.3.14/Activator_AIO.cmd    \u{8}\u{8}\u{8}\u{8} 99%\u{8}\u{8}\u{8}\u{8}\u{8}"), r"Skipping MAS.3.14/Activator_AIO.cmd");
        assert_eq!(clean_line("Extracting  game/data.bin   \u{8}\u{8}\u{8}\u{8} 42%\r"), r"Extracting  game/data.bin");
        assert_eq!(clean_line("Extracting  game/data.bin                OK "), r"Extracting  game/data.bin                OK");
        assert_eq!(clean_line("Total errors: 2"), "Total errors: 2");
    }

    /// Two transfers finishing together used to share one "running extractor" slot, and the
    /// second one took the whole app down. Needs WinRAR installed; skipped otherwise.
    #[test]
    fn two_archives_at_once_take_turns() {
        let rar = Path::new(r"C:\Program Files\WinRAR\Rar.exe");
        if !rar.is_file() || discover_extractors(None).unrar.is_none() {
            eprintln!("skipped: WinRAR is not installed");
            return;
        }
        let tmp = tempfile::tempdir().unwrap();
        for game in ["one", "two"] {
            let dir = tmp.path().join(game);
            fs::create_dir_all(&dir).unwrap();
            fs::write(dir.join("data.bin"), noise(4_000_000)).unwrap();
            let made = Command::new(rar).args(["a", "-m0", "-ep", "-idq"]).arg(dir.join("game.rar")).arg(dir.join("data.bin")).status().unwrap();
            assert!(made.success());
        }
        let x = ArchiveExtractor::new(None);
        let names = vec!["game.rar".to_string()];
        std::thread::scope(|s| {
            let jobs: Vec<_> = ["one", "two"]
                .into_iter()
                .map(|game| {
                    let (x, names, dir) = (&x, &names, tmp.path().join(game));
                    s.spawn(move || x.extract_batch(&dir, &dir.join("out"), names, None, false, &|_| {}))
                })
                .collect();
            for job in jobs {
                let outcome = job.join().expect("an extraction thread panicked");
                assert!(outcome.success, "{} / {}", outcome.error_detail, outcome.raw_output);
            }
        });
        assert!(tmp.path().join("one/out/data.bin").is_file() && tmp.path().join("two/out/data.bin").is_file());
    }

    /// Needs WinRAR installed; skipped otherwise.
    #[test]
    fn a_password_protected_rar_asks_for_its_password_instead_of_failing() {
        let rar = Path::new(r"C:\Program Files\WinRAR\Rar.exe");
        if !rar.is_file() || discover_extractors(None).unrar.is_none() {
            eprintln!("skipped: WinRAR is not installed");
            return;
        }
        let tmp = tempfile::tempdir().unwrap();
        fs::write(tmp.path().join("Activator.cmd"), noise(300_000)).unwrap();
        fs::write(tmp.path().join("Readme.url"), b"[InternetShortcut]").unwrap();
        let made = Command::new(rar)
            .args(["a", "-m0", "-ep", "-idq", "-psekiro-pass"])
            .arg(tmp.path().join("MAS.rar"))
            .arg(tmp.path().join("Activator.cmd"))
            .arg(tmp.path().join("Readme.url"))
            .status()
            .unwrap();
        assert!(made.success());
        let x = ArchiveExtractor::new(None);
        let names = vec!["MAS.rar".to_string()];
        let out = tmp.path().join("out");

        let none = x.extract_batch(tmp.path(), &out, &names, None, false, &|_| {});
        assert_eq!(none.status, "PASSWORD_REQUIRED", "{} / {}", none.error_detail, none.raw_output);
        let wrong = x.extract_batch(tmp.path(), &out, &names, Some("subnautica-pass"), false, &|_| {});
        assert_eq!(wrong.status, "WRONG_PASSWORD", "{} / {}", wrong.error_detail, wrong.raw_output);
        let right = x.extract_batch(tmp.path(), &out, &names, Some("sekiro-pass"), false, &|_| {});
        assert!(right.success, "{} / {}", right.error_detail, right.raw_output);
        assert!(out.join("Activator.cmd").is_file());
    }

    // ---- low space mode ---------------------------------------------------

    use std::io::Write;
    use zip::unstable::write::FileOptionsExt;
    use zip::write::SimpleFileOptions;

    fn noise(len: usize) -> Vec<u8> {
        let mut v = vec![0u8; len];
        rand::RngCore::fill_bytes(&mut rand::thread_rng(), &mut v);
        v
    }

    /// Bytes the file really occupies on disk (holes do not count).
    #[cfg(windows)]
    fn on_disk(path: &Path) -> u64 {
        use std::os::windows::ffi::OsStrExt;
        #[link(name = "kernel32")]
        extern "system" {
            fn GetCompressedFileSizeW(name: *const u16, high: *mut u32) -> u32;
        }
        let wide: Vec<u16> = path.as_os_str().encode_wide().chain(std::iter::once(0)).collect();
        let mut high = 0u32;
        // SAFETY: `wide` is NUL-terminated and `high` is a valid out-pointer.
        let low = unsafe { GetCompressedFileSizeW(wide.as_ptr(), &mut high) };
        (u64::from(high) << 32) | u64::from(low)
    }

    /// A game-shaped zip: one big incompressible file (bigger than FREE_EVERY, so space is
    /// freed in the middle of it), a small compressed one and a folder.
    fn game_zip(path: &Path, opts: SimpleFileOptions) -> (Vec<u8>, Vec<u8>) {
        let (big, small) = (noise(40 * 1024 * 1024), b"save data ".repeat(5000));
        let mut zw = zip::ZipWriter::new(File::create(path).unwrap());
        zw.add_directory("game/empty/", SimpleFileOptions::default()).unwrap();
        zw.start_file("game/data.bin", opts.compression_method(zip::CompressionMethod::Stored)).unwrap();
        zw.write_all(&big).unwrap();
        zw.start_file("game/notes.txt", opts.compression_method(zip::CompressionMethod::Deflated)).unwrap();
        zw.write_all(&small).unwrap();
        zw.finish().unwrap().sync_all().unwrap();
        (big, small)
    }

    fn unzip(dir: &Path, names: &[&str], password: Option<&str>, free_early: bool) -> ExtractionOutcome {
        let names: Vec<String> = names.iter().map(|n| n.to_string()).collect();
        builtin_zip(dir, &names, &dir.join("out"), password, free_early, &|_| {}, &AtomicBool::new(false))
    }

    #[test]
    #[cfg(windows)]
    fn a_big_zip_gives_its_space_back_while_it_unpacks() {
        let tmp = tempfile::tempdir().unwrap();
        let zip_path = tmp.path().join("game.zip");
        let (big, small) = game_zip(&zip_path, SimpleFileOptions::default());
        let before = on_disk(&zip_path);
        assert!(before > 40 * 1024 * 1024);

        let o = unzip(tmp.path(), &["game.zip"], None, true);
        assert!(o.success, "{}", o.error_detail);
        assert_eq!(o.files_checked, 2);
        assert_eq!(o.freed_parts, ["game.zip"]);
        assert_eq!(fs::read(tmp.path().join("out/game/data.bin")).unwrap(), big);
        assert_eq!(fs::read(tmp.path().join("out/game/notes.txt")).unwrap(), small);
        assert!(tmp.path().join("out/game/empty").is_dir());
        // All that is left of the 40 MB zip on disk is its file list and a few edges.
        let after = on_disk(&zip_path);
        assert!(after < 1024 * 1024, "zip still takes {after} of {before} bytes");
    }

    #[test]
    fn normal_mode_leaves_the_zip_untouched() {
        let tmp = tempfile::tempdir().unwrap();
        let zip_path = tmp.path().join("game.zip");
        game_zip(&zip_path, SimpleFileOptions::default());
        let original = fs::read(&zip_path).unwrap();
        let o = unzip(tmp.path(), &["game.zip"], None, false);
        assert!(o.success && o.freed_parts.is_empty() && o.files_checked == 2);
        assert!(fs::read(&zip_path).unwrap() == original);
    }

    #[test]
    #[cfg(windows)]
    fn a_wrong_password_is_caught_before_anything_is_freed() {
        for aes in [false, true] {
            let tmp = tempfile::tempdir().unwrap();
            let zip_path = tmp.path().join("game.zip");
            let opts = if aes {
                SimpleFileOptions::default().with_aes_encryption(zip::AesMode::Aes256, "sekiro-pass")
            } else {
                SimpleFileOptions::default().with_deprecated_encryption(b"sekiro-pass")
            };
            let (big, _) = game_zip(&zip_path, opts);
            let original = fs::read(&zip_path).unwrap();

            let none = unzip(tmp.path(), &["game.zip"], None, true);
            assert_eq!(none.status, "PASSWORD_REQUIRED");
            let wrong = unzip(tmp.path(), &["game.zip"], Some("subnautica-pass"), true);
            assert_eq!(wrong.status, "WRONG_PASSWORD", "aes={aes}: {}", wrong.error_detail);
            assert!(wrong.freed_parts.is_empty());
            assert!(fs::read(&zip_path).unwrap() == original, "aes={aes}: the zip must still be whole");

            let right = unzip(tmp.path(), &["game.zip"], Some("sekiro-pass"), true);
            assert!(right.success, "aes={aes}: {}", right.error_detail);
            assert_eq!(right.files_checked, 2);
            assert!(fs::read(tmp.path().join("out/game/data.bin")).unwrap() == big);
        }
    }

    #[test]
    #[cfg(windows)]
    fn a_damaged_file_is_reported_and_the_freed_zip_is_named() {
        let tmp = tempfile::tempdir().unwrap();
        let zip_path = tmp.path().join("game.zip");
        game_zip(&zip_path, SimpleFileOptions::default());
        let mut bytes = fs::read(&zip_path).unwrap();
        bytes[20 * 1024 * 1024] ^= 0xFF; // inside game/data.bin
        fs::write(&zip_path, bytes).unwrap();

        let o = unzip(tmp.path(), &["game.zip"], None, true);
        assert_eq!(o.status, "CORRUPT_PARTS");
        assert_eq!(o.corrupt_parts, ["game.zip"]);
        assert_eq!(o.freed_parts, ["game.zip"]);
        assert_eq!(o.files_checked, 1, "only the undamaged file counts as checked");
        assert!(!tmp.path().join("out/game/data.bin").exists(), "a file that failed its checksum is not kept");
    }

    #[test]
    #[cfg(windows)]
    fn split_zip_pieces_are_freed_too() {
        let tmp = tempfile::tempdir().unwrap();
        let whole = tmp.path().join("whole.zip");
        let (big, _) = game_zip(&whole, SimpleFileOptions::default());
        let bytes = fs::read(&whole).unwrap();
        fs::remove_file(&whole).unwrap();
        let names = ["game.zip.001", "game.zip.002", "game.zip.003"];
        for (name, piece) in names.iter().zip(bytes.chunks(bytes.len() / 3 + 1)) {
            fs::write(tmp.path().join(name), piece).unwrap();
        }

        let o = unzip(tmp.path(), &names, None, true);
        assert!(o.success, "{}", o.error_detail);
        assert_eq!(o.freed_parts, names);
        assert!(fs::read(tmp.path().join("out/game/data.bin")).unwrap() == big);
        let left: u64 = names.iter().map(|n| on_disk(&tmp.path().join(n))).sum();
        assert!(left < 1024 * 1024, "pieces still take {left} bytes");
    }

    /// Needs WinRAR installed (Rar.exe to make the volumes, UnRAR.exe to read them); skipped otherwise.
    #[test]
    fn rar_volumes_are_deleted_as_unrar_moves_past_them() {
        let rar = Path::new(r"C:\Program Files\WinRAR\Rar.exe");
        if !rar.is_file() || discover_extractors(None).unrar.is_none() {
            eprintln!("skipped: WinRAR is not installed");
            return;
        }
        let tmp = tempfile::tempdir().unwrap();
        let src = tmp.path().join("src");
        fs::create_dir_all(&src).unwrap();
        let files: Vec<(String, Vec<u8>)> = (1..=6).map(|i| (format!("data{i}.bin"), noise(900_000))).collect();
        for (name, bytes) in &files {
            fs::write(src.join(name), bytes).unwrap();
        }
        let made = Command::new(rar)
            .args(["a", "-v1m", "-m0", "-ep", "-idq"])
            .arg(tmp.path().join("game.rar"))
            .arg(src.join("*"))
            .status()
            .unwrap();
        assert!(made.success());
        let mut names: Vec<String> = fs::read_dir(tmp.path())
            .unwrap()
            .filter_map(|e| e.ok().map(|e| e.file_name().to_string_lossy().into_owned()))
            .filter(|n| n.ends_with(".rar"))
            .collect();
        names.sort();
        assert!(names.len() >= 5, "expected several volumes, got {names:?}");

        let x = ArchiveExtractor::new(None);
        let out = tmp.path().join("out");
        let o = x.extract_batch(tmp.path(), &out, &names, None, true, &|_| {});
        assert!(o.success, "{} / {}", o.error_detail, o.raw_output);
        assert_eq!(o.files_checked, 6);
        for (name, bytes) in &files {
            assert!(&fs::read(out.join(name)).unwrap() == bytes, "{name} differs");
        }
        // Every volume but the last one was deleted while UnRAR was still running.
        assert_eq!(o.freed_parts, names[..names.len() - 1]);
        for gone in &o.freed_parts {
            assert!(!tmp.path().join(gone).exists(), "{gone} should be gone");
        }
    }

    #[test]
    fn the_rar_file_list_gives_packed_sizes_of_files_only() {
        // One entry of `unrar lt`, the way UnRAR lays it out.
        let entry = |name: &str, kind: &str, packed: Option<u64>| {
            let mut lines = vec![String::new(), format!("        Name: {name}"), format!("        Type: {kind}")];
            lines.extend(packed.map(|n| format!(" Packed size: {n}")));
            lines.push("       Ratio: 100%".into());
            lines.join("\n") + "\n"
        };
        let head = ["UNRAR 7.30 x64 freeware", "", "Archive: one.rar", "Details: RAR 5", ""].join("\n");
        // UnRAR 7.30 also lists the archive's own "QO" record; older ones leave it out.
        let list = [
            head,
            entry("a: odd name.bin", "File", Some(3_000_000)),
            entry("sub", "Directory", None),
            entry("sub/b.bin", "File", Some(7)),
            entry("QO", "Service", Some(121)),
        ]
        .concat();
        assert_eq!(parse_rar_list(&list), Some(vec![3_000_000, 7]));
        let with_link = list + &entry("shortcut", "Windows symbolic link", Some(0));
        assert_eq!(parse_rar_list(&with_link), None);
    }

    /// One big `.rar` made by the real WinRAR, unpacked in low space mode. `extra` are Rar.exe
    /// switches. Returns None where WinRAR is not installed.
    #[cfg(windows)]
    fn one_rar(extra: &[&str], password: Option<&str>) -> Option<(tempfile::TempDir, Vec<(String, Vec<u8>)>, u64, ExtractionOutcome)> {
        let rar = Path::new("C:/Program Files/WinRAR/Rar.exe");
        if !rar.is_file() || discover_extractors(None).unrar.is_none() {
            eprintln!("skipped: WinRAR is not installed");
            return None;
        }
        let tmp = tempfile::tempdir().unwrap();
        let src = tmp.path().join("src");
        fs::create_dir_all(src.join("deep")).unwrap();
        let mut files: Vec<(String, Vec<u8>)> = (1..=5).map(|i| (format!("data{i}.bin"), noise(6_000_000))).collect();
        files.push(("deep/notes.txt".into(), b"save data ".repeat(40_000)));
        for (name, bytes) in &files {
            fs::write(src.join(name), bytes).unwrap();
        }
        let made = Command::new(rar)
            .current_dir(&src)
            .args(["a", "-r", "-idq"])
            .args(extra)
            .arg(tmp.path().join("game.rar"))
            .arg("*")
            .status()
            .unwrap();
        assert!(made.success());
        let before = on_disk(&tmp.path().join("game.rar"));
        let o = ArchiveExtractor::new(None).extract_batch(tmp.path(), &tmp.path().join("out"), &["game.rar".into()], password, true, &|_| {});
        Some((tmp, files, before, o))
    }

    #[test]
    #[cfg(windows)]
    fn one_big_rar_gives_its_space_back_while_it_unpacks() {
        // stored, compressed, and solid (where each file leans on the ones before it)
        for extra in [&["-m0"][..], &["-m3"], &["-m3", "-s"]] {
            let Some((tmp, files, before, o)) = one_rar(extra, None) else { return };
            assert!(o.success, "{extra:?}: {} / {}", o.error_detail, o.raw_output);
            assert_eq!(o.files_checked, 6, "{extra:?}");
            for (name, bytes) in &files {
                assert!(&fs::read(tmp.path().join("out").join(name)).unwrap() == bytes, "{extra:?}: {name} differs");
            }
            assert_eq!(o.freed_parts, ["game.rar"], "{extra:?}");
            let after = on_disk(&tmp.path().join("game.rar"));
            assert!(before > 30_000_000 && after < 1024 * 1024, "{extra:?}: the rar still takes {after} of {before} bytes");
        }
    }

    #[test]
    #[cfg(windows)]
    fn a_wrong_rar_password_frees_nothing() {
        // -p: the files are encrypted; -hp: the list of files is encrypted too
        for extra in [&["-m0", "-pright"][..], &["-m0", "-hpright"]] {
            let Some((tmp, _, before, o)) = one_rar(extra, Some("wrong")) else { return };
            assert_eq!(o.status, "WRONG_PASSWORD", "{extra:?}: {}", o.raw_output);
            assert!(o.freed_parts.is_empty(), "{extra:?}");
            assert_eq!(on_disk(&tmp.path().join("game.rar")), before, "{extra:?}");
            let x = ArchiveExtractor::new(None);
            let again = x.extract_batch(tmp.path(), &tmp.path().join("out"), &["game.rar".into()], Some("right"), true, &|_| {});
            assert!(again.success, "{extra:?}: {} / {}", again.error_detail, again.raw_output);
            assert_eq!(again.freed_parts, ["game.rar"], "{extra:?}");
        }
    }

    fn seven_zip() -> Option<PathBuf> {
        let found = discover_extractors(None).seven_zip.or_else(|| {
            let ours = PathBuf::from(std::env::var_os("LOCALAPPDATA")?).join("Programs/Tessura/tools/7z.exe");
            ours.is_file().then_some(ours)
        });
        if found.is_none() {
            eprintln!("skipped: 7-Zip is not installed");
        }
        found
    }

    /// A game-shaped `game.7z` made by the real 7-Zip: one big incompressible file (bigger than
    /// FREE_EVERY), a program (7-Zip packs those through four streams at once), text, an empty
    /// file and an empty folder.
    fn game_7z(seven_zip: &Path, dir: &Path, extra: &[&str]) -> Vec<(String, Vec<u8>)> {
        let src = dir.join("src");
        fs::create_dir_all(src.join("game/empty")).unwrap();
        let files = vec![
            ("game/data.bin".to_string(), noise(40 * 1024 * 1024)),
            ("game/run.exe".to_string(), noise(300_000)),
            ("game/notes.txt".to_string(), b"save data ".repeat(5000)),
            ("game/blank.cfg".to_string(), Vec::new()),
        ];
        for (name, bytes) in &files {
            fs::write(src.join(name), bytes).unwrap();
        }
        let made = Command::new(seven_zip)
            .current_dir(&src)
            .args(["a", "-bso0", "-bsp0", "-mx1"])
            .args(extra)
            .arg(dir.join("game.7z"))
            .arg("game")
            .status()
            .unwrap();
        assert!(made.success());
        fs::remove_dir_all(&src).unwrap();
        files
    }

    fn un7z(dir: &Path, names: &[&str], password: Option<&str>, free_early: bool) -> ExtractionOutcome {
        let names: Vec<String> = names.iter().map(|n| n.to_string()).collect();
        builtin_7z(dir, &names, &dir.join("out"), password, free_early, &|_| {}, &AtomicBool::new(false))
            .expect("the built-in reader knows this archive")
    }

    fn same_files(out: &Path, files: &[(String, Vec<u8>)]) {
        for (name, bytes) in files {
            assert!(&fs::read(out.join(name)).unwrap() == bytes, "{name} differs");
        }
        assert!(out.join("game/empty").is_dir());
    }

    #[test]
    #[cfg(windows)]
    fn a_big_7z_gives_its_space_back_while_it_unpacks() {
        let Some(sz) = seven_zip() else { return };
        // the usual kind, and one where every file is packed on its own
        for extra in [&[][..], &["-ms=off"]] {
            let tmp = tempfile::tempdir().unwrap();
            let files = game_7z(&sz, tmp.path(), extra);
            let before = on_disk(&tmp.path().join("game.7z"));
            // Through the front door, so the choice of reader is tested too.
            let o = ArchiveExtractor::new(None).extract_batch(tmp.path(), &tmp.path().join("out"), &["game.7z".into()], None, true, &|_| {});
            assert!(o.success, "{extra:?}: {}", o.error_detail);
            same_files(&tmp.path().join("out"), &files);
            assert_eq!(o.files_checked, 3, "{extra:?}");
            assert_eq!(o.freed_parts, ["game.7z"], "{extra:?}");
            let after = on_disk(&tmp.path().join("game.7z"));
            assert!(before > 40 * 1024 * 1024 && after < 1024 * 1024, "{extra:?}: the 7z still takes {after} of {before} bytes");
        }
    }

    #[test]
    fn normal_mode_leaves_the_7z_untouched() {
        let Some(sz) = seven_zip() else { return };
        let tmp = tempfile::tempdir().unwrap();
        let files = game_7z(&sz, tmp.path(), &[]);
        let original = fs::read(tmp.path().join("game.7z")).unwrap();
        let o = un7z(tmp.path(), &["game.7z"], None, false);
        assert!(o.success && o.freed_parts.is_empty(), "{}", o.error_detail);
        same_files(&tmp.path().join("out"), &files);
        assert!(fs::read(tmp.path().join("game.7z")).unwrap() == original);
    }

    #[test]
    #[cfg(windows)]
    fn a_wrong_7z_password_is_caught_before_anything_is_freed() {
        let Some(sz) = seven_zip() else { return };
        // -p: the files are encrypted; -mhe: the list of files is encrypted too
        for extra in [&["-pright"][..], &["-pright", "-mhe=on"]] {
            let tmp = tempfile::tempdir().unwrap();
            let files = game_7z(&sz, tmp.path(), extra);
            let original = fs::read(tmp.path().join("game.7z")).unwrap();

            assert_eq!(un7z(tmp.path(), &["game.7z"], None, true).status, "PASSWORD_REQUIRED", "{extra:?}");
            let wrong = un7z(tmp.path(), &["game.7z"], Some("wrong"), true);
            assert_eq!(wrong.status, "WRONG_PASSWORD", "{extra:?}: {}", wrong.error_detail);
            assert!(wrong.freed_parts.is_empty(), "{extra:?}");
            assert!(fs::read(tmp.path().join("game.7z")).unwrap() == original, "{extra:?}: the archive was touched");

            let right = un7z(tmp.path(), &["game.7z"], Some("right"), true);
            assert!(right.success, "{extra:?}: {}", right.error_detail);
            same_files(&tmp.path().join("out"), &files);
            assert_eq!(right.freed_parts, ["game.7z"], "{extra:?}");
        }
    }

    #[test]
    #[cfg(windows)]
    fn split_7z_pieces_are_freed_and_a_damaged_one_is_named() {
        let Some(sz) = seven_zip() else { return };
        let tmp = tempfile::tempdir().unwrap();
        let files = game_7z(&sz, tmp.path(), &[]);
        let bytes = fs::read(tmp.path().join("game.7z")).unwrap();
        fs::remove_file(tmp.path().join("game.7z")).unwrap();
        let names = ["game.7z.001", "game.7z.002", "game.7z.003", "game.7z.004"];
        let cut = |dir: &Path| {
            for (name, piece) in names.iter().zip(bytes.chunks(bytes.len() / 4 + 1)) {
                fs::write(dir.join(name), piece).unwrap();
            }
        };

        cut(tmp.path());
        let parts: Vec<String> = names.iter().map(|n| n.to_string()).collect();
        let o = ArchiveExtractor::new(None).extract_batch(tmp.path(), &tmp.path().join("out"), &parts, None, true, &|_| {});
        assert!(o.success, "{}", o.error_detail);
        same_files(&tmp.path().join("out"), &files);
        assert_eq!(o.freed_parts, names);
        let left: u64 = names.iter().map(|n| on_disk(&tmp.path().join(n))).sum();
        assert!(left < 1024 * 1024, "pieces still take {left} bytes");

        // The third piece is damaged. It is among the ones named; which others are depends on
        // where the file it cuts through begins and ends.
        let bad = tempfile::tempdir().unwrap();
        cut(bad.path());
        let third = bad.path().join(names[2]);
        let mut damaged = fs::read(&third).unwrap();
        let middle = damaged.len() / 2;
        for b in &mut damaged[middle..middle + 4096] {
            *b ^= 0x5A;
        }
        fs::write(&third, damaged).unwrap();
        let o = un7z(bad.path(), &names, None, true);
        assert_eq!(o.status, "CORRUPT_PARTS", "{}", o.error_detail);
        assert!(o.corrupt_parts.contains(&names[2].to_string()), "{:?}", o.corrupt_parts);
    }
}
