//! Password-aware multi-volume extraction with per-volume corruption detection.
//!
//! Backends, in order of preference:
//! 1. UnRAR (for `.rar`; its "Extracting from <volume>" lines pinpoint the broken volume)
//! 2. 7-Zip CLI (rar, 7z, zip, .001, .z01)
//! 3. Built-in zip reader (single `.zip`, standalone `partNN.zip` sets, concatenated `.zip.001`)

use std::collections::BTreeMap;
use std::fs::{self, File};
use std::io::{self, BufRead, BufReader, Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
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

pub struct ArchiveExtractor {
    tools_dir: Option<PathBuf>,
    active: Arc<Mutex<Option<Child>>>,
    cancel: AtomicBool,
}

impl ArchiveExtractor {
    pub fn new(tools_dir: Option<PathBuf>) -> Self {
        Self { tools_dir, active: Arc::new(Mutex::new(None)), cancel: AtomicBool::new(false) }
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
        on_log: LogFn,
    ) -> ExtractionOutcome {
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
                let args = vec!["x".into(), "-o+".into(), "-y".into(), pw.into(), first_vol.into_os_string(), out];
                return self.run_cli(unrar, args, output_dir, part_filenames, password.is_some(), on_log);
            }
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

        if fmt == "zip" || fmt == "split" {
            let names = groups.first().map(|g| g.ordered_filenames()).unwrap_or_else(|| part_filenames.to_vec());
            return builtin_zip(staging_dir, &names, output_dir, password, on_log, &self.cancel);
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
        if is_password_error(&combined) {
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
                    let line = String::from_utf8_lossy(&chunk).trim_end_matches('\r').to_string();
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
                let child = guard.as_mut().expect("child registered");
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

/// Extract every entry of an open archive. Returns per-entry failures as (entry, start, end, message).
fn extract_entries<R: Read + Seek>(
    zf: &mut zip::ZipArchive<R>,
    output_dir: &Path,
    password: Option<&str>,
    on_log: LogFn,
    cancel: &AtomicBool,
) -> Result<Vec<(String, u64, u64, String)>, ExtractionOutcome> {
    let mut failures = Vec::new();
    let encrypted = (0..zf.len()).any(|i| zf.by_index_raw(i).map(|f| f.encrypted()).unwrap_or(false));
    if encrypted && password.is_none() {
        return Err(ExtractionOutcome::password(false, "This zip is password-protected.", String::new()));
    }
    for i in 0..zf.len() {
        if cancel.load(Ordering::SeqCst) {
            return Err(ExtractionOutcome::fail("STOPPED", "Extraction stopped on PC."));
        }
        let (start, end, label) = match zf.by_index_raw(i) {
            Ok(f) => (f.header_start(), f.header_start() + f.compressed_size().max(1) + 128, f.name().to_string()),
            Err(e) => {
                failures.push((format!("entry {i}"), 0, 0, e.to_string()));
                continue;
            }
        };
        let entry = match password {
            Some(p) if encrypted => zf.by_index_decrypt(i, p.as_bytes()),
            _ => zf.by_index(i),
        };
        let mut entry = match entry {
            Ok(e) => e,
            Err(e) if is_password_zip_error(&e) => {
                return Err(ExtractionOutcome::password(password.is_some(), format!("{label}: {e}"), String::new()))
            }
            Err(e) => {
                failures.push((label, start, end, e.to_string()));
                continue;
            }
        };
        let Some(rel) = entry.enclosed_name() else {
            failures.push((label, start, end, "unsafe path in archive".into()));
            continue;
        };
        let target = output_dir.join(rel);
        on_log(&format!("Extracting {label}"));
        let res: io::Result<()> = (|| {
            if entry.is_dir() {
                return fs::create_dir_all(&target);
            }
            if let Some(parent) = target.parent() {
                fs::create_dir_all(parent)?;
            }
            let mut out = File::create(&target)?;
            io::copy(&mut entry, &mut out)?;
            Ok(())
        })();
        if let Err(e) = res {
            let _ = fs::remove_file(&target);
            failures.push((label, start, end, e.to_string()));
        }
    }
    Ok(failures)
}

fn builtin_zip(
    staging_dir: &Path,
    ordered_names: &[String],
    output_dir: &Path,
    password: Option<&str>,
    on_log: LogFn,
    cancel: &AtomicBool,
) -> ExtractionOutcome {
    let concat = ordered_names.len() > 1
        && ordered_names.iter().all(|n| Regex::new(r"(?i)\.zip\.\d{2,5}$").unwrap().is_match(n));

    if concat {
        let paths: Vec<PathBuf> = ordered_names.iter().map(|n| staging_dir.join(n)).collect();
        let reader = match MultiVolumeReader::open(&paths) {
            Ok(r) => r,
            Err(e) => return ExtractionOutcome::fail("ERROR", e.to_string()),
        };
        let spans = reader.spans.clone();
        let last = ordered_names.last().cloned().unwrap_or_default();
        let mut zf = match zip::ZipArchive::new(reader) {
            Ok(z) => z,
            Err(e) => {
                // The central directory lives at the end, i.e. in the final volume.
                return ExtractionOutcome::corrupt(
                    vec![last.clone()],
                    format!("Corrupt central directory in {last}: {e}"),
                    String::new(),
                );
            }
        };
        return match extract_entries(&mut zf, output_dir, password, on_log, cancel) {
            Err(o) => o,
            Ok(f) if f.is_empty() => ExtractionOutcome::ok(output_dir, String::new()),
            Ok(failures) => {
                let mut bad: Vec<String> = Vec::new();
                for (_, s, e, _) in &failures {
                    for (vs, ve, name) in &spans {
                        if (*vs).max(*s) < (*ve).min((*e).max(s + 1)) && !bad.contains(name) {
                            bad.push(name.clone());
                        }
                    }
                }
                let detail = failures.iter().map(|(n, _, _, m)| format!("{n}: {m}")).collect::<Vec<_>>().join("; ");
                ExtractionOutcome::corrupt(bad, detail, String::new())
            }
        };
    }

    let (mut bad, mut details) = (Vec::new(), Vec::new());
    for name in ordered_names {
        on_log(&format!("Verifying and extracting {name}"));
        let file = match File::open(staging_dir.join(name)) {
            Ok(f) => f,
            Err(e) => {
                bad.push(name.clone());
                details.push(format!("{name}: {e}"));
                continue;
            }
        };
        match zip::ZipArchive::new(BufReader::new(file)) {
            Err(e) => {
                bad.push(name.clone());
                details.push(format!("{name}: {e}"));
            }
            Ok(mut zf) => match extract_entries(&mut zf, output_dir, password, on_log, cancel) {
                Err(o) => return o,
                Ok(f) if f.is_empty() => {}
                Ok(f) => {
                    bad.push(name.clone());
                    details.push(format!("{name}: {} ({})", f[0].3, f[0].0));
                }
            },
        }
    }
    if bad.is_empty() {
        ExtractionOutcome::ok(output_dir, String::new())
    } else {
        ExtractionOutcome::corrupt(bad, details.join("; "), String::new())
    }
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
        assert!(!is_password_error("Everything is Ok"));
    }
}
