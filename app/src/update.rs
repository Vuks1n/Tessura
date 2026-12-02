//! Looks at the project's GitHub releases for a newer version. It only looks: nothing is
//! downloaded or installed by itself. The user decides, from the notice or from Settings.

use serde_json::{json, Value};
use std::process::Command;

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
    let tag = release["tag_name"].as_str().unwrap_or("");
    if !newer(tag, env!("CARGO_PKG_VERSION")) {
        return Ok(None);
    }
    // Prefer the installer itself; fall back to the release page.
    let installer = release["assets"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|a| a["browser_download_url"].as_str())
        .find(|u| u.to_lowercase().ends_with(".exe"));
    Ok(Some(json!({
        "version": tag.trim_start_matches(['v', 'V']),
        "url": installer.or(release["html_url"].as_str()).unwrap_or(REPO_URL),
    })))
}
