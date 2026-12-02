//! Multi-part archive filename detection, grouping and ordering.
//!
//! Handles the naming schemes seen in the wild:
//! `robloxpart01.rar`, `robloxpart1.zip`, `game.part01.rar`, `game_part_02.7z`,
//! `archive.zip.001`, `archive.7z.001`, `archive.r00` + `archive.rar`,
//! `archive.z01` + `archive.zip`, and raw `archive.001`.

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::sync::LazyLock;

use regex::Regex;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ArchivePartInfo {
    pub filename: String,
    pub group_name: String,
    /// "rar" | "zip" | "7z" | "split"
    pub archive_format: String,
    pub part_number: u32,
    pub is_multipart: bool,
    pub is_first_volume: bool,
}

#[derive(Debug, Clone)]
pub struct ArchiveGroup {
    pub group_name: String,
    pub archive_format: String,
    pub parts: Vec<ArchivePartInfo>,
}

impl ArchiveGroup {
    pub fn first_volume_filename(&self) -> Option<&str> {
        self.parts
            .iter()
            .min_by_key(|p| (!p.is_first_volume, p.part_number, p.filename.to_lowercase()))
            .map(|p| p.filename.as_str())
    }

    pub fn ordered_filenames(&self) -> Vec<String> {
        let mut parts: Vec<&ArchivePartInfo> = self.parts.iter().collect();
        parts.sort_by_key(|p| (p.part_number, p.filename.to_lowercase()));
        parts.into_iter().map(|p| p.filename.clone()).collect()
    }

    pub fn missing_part_numbers(&self) -> Vec<u32> {
        if self.parts.len() <= 1 && !self.parts.iter().any(|p| p.is_multipart) {
            return Vec::new();
        }
        let mut nums: Vec<u32> = self.parts.iter().map(|p| p.part_number).filter(|n| *n > 0).collect();
        nums.sort_unstable();
        nums.dedup();
        let Some(&highest) = nums.last() else { return Vec::new() };
        (1..=highest).filter(|n| nums.binary_search(n).is_err()).collect()
    }
}

static RE_EXT_NUMERIC: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)^(?P<base>.+?)\.(?P<fmt>zip|7z|rar)\.(?P<num>\d{2,5})$").unwrap());
static RE_PART_ARCHIVE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)^(?P<base>.+?)[._\-\s]*part[._\-\s]*(?P<num>\d{1,5})\.(?P<fmt>rar|zip|7z)$").unwrap()
});
static RE_SPLIT_Z: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)^(?P<base>.+?)\.z(?P<num>\d{2,4})$").unwrap());
static RE_SPLIT_R: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)^(?P<base>.+?)\.r(?P<num>\d{2,4})$").unwrap());
static RE_RAW_SPLIT: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)^(?P<base>.+?)\.(?P<num>\d{3,5})$").unwrap());
static RE_SINGLE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)^(?P<base>.+?)\.(?P<fmt>rar|zip|7z)$").unwrap());

/// Regex for linked (spanned) zip volumes: `.zip.001` or `.z01`.
pub static RE_LINKED_ZIP: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)(?:\.zip\.\d{2,5}|\.z\d{2,4})$").unwrap());

/// Strip any directory component, accepting both `/` and `\` separators.
pub fn basename(name: &str) -> &str {
    name.rsplit(['/', '\\']).next().unwrap_or(name)
}

fn clean_group_name(raw: &str) -> String {
    let cleaned = raw.trim_matches(|c| c == ' ' || c == '.' || c == '_' || c == '-');
    if cleaned.is_empty() { raw.to_string() } else { cleaned.to_string() }
}

fn info(name: &str, base: &str, fmt: &str, num: u32, multi: bool, first: bool) -> ArchivePartInfo {
    ArchivePartInfo {
        filename: name.to_string(),
        group_name: clean_group_name(base),
        archive_format: fmt.to_lowercase(),
        part_number: num,
        is_multipart: multi,
        is_first_volume: first,
    }
}

/// Inspect a filename and return its multi-part info, or `None` if it is not an archive volume.
pub fn parse_archive_part(filename: &str) -> Option<ArchivePartInfo> {
    let name = basename(filename.trim());
    if name.is_empty() {
        return None;
    }
    let num = |c: &regex::Captures| c["num"].parse::<u32>().unwrap_or(0);

    if let Some(c) = RE_EXT_NUMERIC.captures(name) {
        let n = num(&c);
        return Some(info(name, &c["base"], &c["fmt"], n, true, n == 1));
    }
    if let Some(c) = RE_PART_ARCHIVE.captures(name) {
        let n = num(&c);
        return Some(info(name, &c["base"], &c["fmt"], n, true, n == 1));
    }
    if let Some(c) = RE_SPLIT_Z.captures(name) {
        return Some(info(name, &c["base"], "zip", num(&c), true, false));
    }
    if let Some(c) = RE_SPLIT_R.captures(name) {
        // Old RAR naming: .rar is volume 1, .r00 is volume 2, .r01 is volume 3 ...
        return Some(info(name, &c["base"], "rar", num(&c) + 2, true, false));
    }
    if let Some(c) = RE_SINGLE.captures(name) {
        return Some(info(name, &c["base"], &c["fmt"], 1, false, true));
    }
    if let Some(c) = RE_RAW_SPLIT.captures(name) {
        let n = num(&c);
        return Some(info(name, &c["base"], "split", n, true, n == 1));
    }
    None
}

/// Group filenames into logical archives, pairing `.z01`+`.zip` and `.r00`+`.rar`.
pub fn group_archive_files<S: AsRef<str>>(filenames: &[S]) -> Vec<ArchiveGroup> {
    let mut by_key: BTreeMap<(String, String), Vec<ArchivePartInfo>> = BTreeMap::new();
    for f in filenames {
        if let Some(p) = parse_archive_part(f.as_ref()) {
            by_key.entry((p.group_name.to_lowercase(), p.archive_format.clone())).or_default().push(p);
        }
    }

    let mut groups: Vec<ArchiveGroup> = by_key
        .into_iter()
        .map(|((_, fmt), items)| {
            let has_split_z = items.iter().any(|i| RE_SPLIT_Z.is_match(&i.filename));
            let has_split_r = items.iter().any(|i| RE_SPLIT_R.is_match(&i.filename));
            let mut adjusted: Vec<ArchivePartInfo> = if has_split_z && fmt == "zip" {
                // Split zip: `.zip` holds the central directory and comes after the last `.zNN`.
                let max_z = items
                    .iter()
                    .filter(|i| RE_SPLIT_Z.is_match(&i.filename))
                    .map(|i| i.part_number)
                    .max()
                    .unwrap_or(0);
                items
                    .into_iter()
                    .map(|mut i| {
                        if i.filename.to_lowercase().ends_with(".zip") {
                            i.part_number = max_z + 1;
                            i.is_multipart = true;
                            i.is_first_volume = true;
                        }
                        i
                    })
                    .collect()
            } else if has_split_r && fmt == "rar" {
                items
                    .into_iter()
                    .map(|mut i| {
                        if i.filename.to_lowercase().ends_with(".rar") {
                            i.part_number = 1;
                            i.is_multipart = true;
                            i.is_first_volume = true;
                        }
                        i
                    })
                    .collect()
            } else {
                items
            };
            adjusted.sort_by_key(|p| (p.part_number, p.filename.to_lowercase()));
            ArchiveGroup { group_name: adjusted[0].group_name.clone(), archive_format: fmt, parts: adjusted }
        })
        .collect();

    groups.sort_by_key(|g| g.group_name.to_lowercase());
    groups
}

/// Return the entry-point volume to hand to 7-Zip / UnRAR.
pub fn resolve_first_volume_path<S: AsRef<str>>(staging_dir: &Path, part_filenames: &[S]) -> Option<PathBuf> {
    let groups = group_archive_files(part_filenames);
    let group = groups.first()?;
    let candidate = staging_dir.join(group.first_volume_filename()?);
    if candidate.exists() {
        return Some(candidate);
    }
    group.ordered_filenames().into_iter().map(|n| staging_dir.join(n)).find(|p| p.exists())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roblox_zero_padded_and_unpadded_parts() {
        let g = group_archive_files(&["robloxpart03.zip", "robloxpart01.zip", "robloxpart02.zip"]);
        assert_eq!(g.len(), 1);
        assert_eq!(g[0].group_name, "roblox");
        assert_eq!(g[0].ordered_filenames(), ["robloxpart01.zip", "robloxpart02.zip", "robloxpart03.zip"]);

        let g2 = group_archive_files(&["robloxpart2.rar", "robloxpart10.rar", "robloxpart1.rar"]);
        assert_eq!(g2.len(), 1);
        assert_eq!(g2[0].ordered_filenames(), ["robloxpart1.rar", "robloxpart2.rar", "robloxpart10.rar"]);
        assert_eq!(g2[0].missing_part_numbers(), vec![3, 4, 5, 6, 7, 8, 9]);
    }

    #[test]
    fn split_zip_and_7z_numeric_volumes() {
        let p = parse_archive_part("eldenring.7z.005").unwrap();
        assert_eq!(p.group_name, "eldenring");
        assert_eq!(p.archive_format, "7z");
        assert_eq!(p.part_number, 5);
        assert!(!p.is_first_volume);

        let z = group_archive_files(&["game.z01", "game.z02", "game.zip"]);
        assert_eq!(z.len(), 1);
        assert_eq!(z[0].first_volume_filename(), Some("game.zip"));
    }

    #[test]
    fn old_style_rar_volumes_start_at_rar() {
        let g = group_archive_files(&["movie.r01", "movie.rar", "movie.r00"]);
        assert_eq!(g.len(), 1);
        assert_eq!(g[0].ordered_filenames(), ["movie.rar", "movie.r00", "movie.r01"]);
        assert!(g[0].missing_part_numbers().is_empty());
    }

    #[test]
    fn dotted_and_underscored_part_names() {
        assert_eq!(parse_archive_part("game.part01.rar").unwrap().group_name, "game");
        let p = parse_archive_part("game_part_02.7z").unwrap();
        assert_eq!((p.group_name.as_str(), p.part_number), ("game", 2));
        assert!(parse_archive_part("notes.txt").is_none());
    }
}
