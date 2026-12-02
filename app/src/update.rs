//! Looks at the project's GitHub releases for a newer version, and installs it when the user
//! says so. Nothing is downloaded or installed by itself.

use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::process::Command;

/// Installers are only ever taken from this project's own releases.
const DOWNLOADS: &str = "https://github.com/Vuks1n/tessura/releases/download/";

pub const REPO: &str = "Vuks1n/tessura";
pub const REPO_URL: &str = "https://github.com/Vuks1n/tessura";
pub const MADE_BY: &str = "Vuks1n";

/// Is `candidate` a later version than `current`? "2.10.1" beats "2.9"; a leading "v" and
/// anything after a "-" are ignored.
pub fn newer(candidate: &str, current: &str) -> bool {
    let parse = |v: &str| -> Vec<u64> {
        v.trim()
            .trim_start_matches(['v', 'V'])
            .split('-')
            .next()
            .unwrap_or("")
            .split('.')
            .map(|p| p.parse().unwrap_or(0))
            .collect()
    };
    let (a, b) = (parse(candidate), parse(current));
    for i in 0..a.len().max(b.len()) {
        let (x, y) = (a.get(i).copied().unwrap_or(0), b.get(i).copied().unwrap_or(0));
        if x != y {
            return x > y;
        }
    }
    false
}

/// `Ok(Some(..))`: a newer release exists (its version, and where to get it).
/// `Ok(None)`: this is the latest. `Err`: could not find out, with the reason in plain words.
pub fn check() -> Result<Option<Value>, String> {
    // curl ships with Windows 10 and later, which saves this app an HTTP library of its own.
    let mut cmd = Command::new("curl.exe");
    cmd.args([
        "-fsSL",
        "--max-time",
        "15",
        "-H",
        "Accept: application/vnd.github+json",
        "-H",
        "User-Agent: tessura-pc",
        &format!("https://api.github.com/repos/{REPO}/releases/latest"),
    ]);
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000); // no console window
    }
    let out = cmd.output().map_err(|e| format!("Could not look for updates: {e}"))?;
    if !out.status.success() {
        return Err("The project page did not answer. It has no release yet, is still private, or this PC is offline.".into());
    }
    let release: Value = serde_json::from_slice(&out.stdout).map_err(|e| format!("The answer could not be read: {e}"))?;
    Ok(offer(&release, env!("CARGO_PKG_VERSION")))
}

/// What GitHub's description of the latest release means for someone running `current`.
fn offer(release: &Value, current: &str) -> Option<Value> {
    let tag = release["tag_name"].as_str().unwrap_or("");
    if !newer(tag, current) {
        return None;
    }
    // The installer, if the release carries one: Tessura can then install it by itself.
    let installer = release["assets"].as_array().into_iter().flatten().find(|a| {
        let name = a["name"].as_str().unwrap_or("").to_lowercase();
        name.starts_with("tessura-setup") && name.ends_with(".exe")
            && a["browser_download_url"].as_str().is_some_and(|u| u.starts_with(DOWNLOADS))
    });
    Some(json!({
        "version": tag.trim_start_matches(['v', 'V']),
        "url": release["html_url"].as_str().unwrap_or(REPO_URL),
        "installer": installer.map(|a| a["browser_download_url"].clone()),
        // GitHub lists each file's SHA-256 as "sha256:<hex>".
        "sha256": installer.and_then(|a| a["digest"].as_str()).and_then(|d| d.strip_prefix("sha256:")),
    }))
}

/// Download the installer `check` found, make sure it is the file GitHub lists, and start it.
/// The installer closes this app, installs over it and opens Tessura again.
pub fn install(found: &Value) -> Result<(), String> {
    let url = found["installer"].as_str().filter(|u| u.starts_with(DOWNLOADS)).ok_or("This release has no installer attached.")?;
    let version: String =
        found["version"].as_str().unwrap_or("").chars().filter(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-')).collect();
    let path = std::env::temp_dir().join(format!("Tessura-Setup-{version}.exe"));

    let mut curl = Command::new("curl.exe");
    curl.args(["-fsSL", "--max-time", "900", "-H", "User-Agent: tessura-pc", "-o"]).arg(&path).arg(url);
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        curl.creation_flags(0x0800_0000); // no console window
    }
    let fetched = curl.status().map_err(|e| format!("Could not download the update: {e}"))?;
    if !fetched.success() {
        let _ = std::fs::remove_file(&path);
        return Err("The update could not be downloaded. Check the internet connection and try again.".into());
    }
    if let Some(want) = found["sha256"].as_str() {
        let mut file = std::fs::File::open(&path).map_err(|e| e.to_string())?;
        let mut hash = Sha256::new();
        std::io::copy(&mut file, &mut hash).map_err(|e| e.to_string())?;
        if !hex::encode(hash.finalize()).eq_ignore_ascii_case(want) {
            drop(file);
            let _ = std::fs::remove_file(&path);
            return Err("The downloaded update is not the file GitHub lists, so it was not installed.".into());
        }
    }
    // /S: no questions. /UPDATE: keep every choice as it is now, then open Tessura again.
    Command::new(&path).args(["/S", "/UPDATE"]).spawn().map(|_| ()).map_err(|e| format!("Could not start the installer: {e}"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_newer_release_offers_its_installer_and_checksum() {
        let release = json!({
            "tag_name": "v2.2.0",
            "html_url": "https://github.com/Vuks1n/tessura/releases/tag/v2.2.0",
            "assets": [
                { "name": "notes.txt", "browser_download_url": "https://github.com/Vuks1n/tessura/releases/download/v2.2.0/notes.txt" },
                { "name": "Tessura-Setup.exe", "digest": "sha256:ab12",
                  "browser_download_url": "https://github.com/Vuks1n/tessura/releases/download/v2.2.0/Tessura-Setup.exe" },
            ],
        });
        let found = offer(&release, "2.1.0").unwrap();
        assert_eq!(found["version"], "2.2.0");
        assert_eq!(found["installer"], "https://github.com/Vuks1n/tessura/releases/download/v2.2.0/Tessura-Setup.exe");
        assert_eq!(found["sha256"], "ab12");
        assert!(offer(&release, "2.2.0").is_none(), "the same version is not an update");
        assert!(offer(&release, "2.10.0").is_none(), "2.10 is later than 2.2");
    }

    #[test]
    fn an_installer_from_anywhere_else_is_not_offered() {
        let release = json!({
            "tag_name": "v9.0.0",
            "assets": [{ "name": "Tessura-Setup.exe", "browser_download_url": "https://example.com/Tessura-Setup.exe" }],
        });
        let found = offer(&release, "2.1.0").unwrap();
        assert!(found["installer"].is_null());
        assert!(install(&found).is_err());
    }
}
