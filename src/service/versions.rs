//! The dashboard can be newer than the running service. Keep the diagnostic
//! record separate so older CLIs can still parse ready.lock unchanged.

use super::{check_status_file, open_status_file};
use anyhow::{Context, Result};
use rustix::fs::OFlags;
use serde::{Deserialize, Serialize};
use std::fs::{File, TryLockError};
use std::io::{Read, Seek, Write};
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

const RECORD: &str = "versions.lock";

#[derive(Serialize, Deserialize)]
pub struct Versions {
    server: String,
    protocol: u8,
    reader: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    progress: Option<Observation>,
}

#[derive(Serialize, Deserialize)]
struct Observation {
    received_at: u64,
    report: Report,
    overall_percent: Option<u8>,
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
enum Phase {
    Paths,
    Files,
    Moves,
    Cleanup,
    Complete,
    Stopped,
    Failed,
}

// Only numerical observations and known phases cross the reader boundary.
// Never copy book names or exception messages into the dashboard record.
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Report {
    phase: Phase,
    elapsed_ms: u64,
    #[serde(default)]
    position: u32,
    #[serde(default)]
    total: u32,
    remaining_minutes: Option<u32>,
    percent: Option<u8>,
}

impl Report {
    pub fn parse(bytes: &[u8]) -> Option<Self> {
        if bytes.len() > 256 {
            return None;
        }
        // Serde also accepts positional arrays for structs and objects for enum variants.
        // Require the wire shape, then decode the original bytes to catch duplicate keys.
        let fields: serde_json::Map<String, serde_json::Value> =
            serde_json::from_slice(bytes).ok()?;
        if !fields.get("phase")?.is_string() || fields.values().any(serde_json::Value::is_null) {
            return None;
        }
        let report: Self = serde_json::from_slice(bytes).ok()?;
        let valid = if report.finished() {
            fields.len() == 2
        } else {
            (1..=report.total).contains(&report.position)
                && report.percent.is_none_or(|percent| percent <= 100)
        };
        valid.then_some(report)
    }

    pub fn finished(&self) -> bool {
        matches!(self.phase, Phase::Complete | Phase::Stopped | Phase::Failed)
    }
}

pub struct LiveVersions {
    path: PathBuf,
    record: Mutex<Option<VersionRecord>>,
}

struct VersionRecord {
    file: File,
    saved: Versions,
    // In memory only. A new manifest invalidates late reports from the previous sync.
    sync_id: Option<u64>,
}

impl LiveVersions {
    pub fn start(state: &Path) -> Self {
        let live = Self {
            path: state.join(RECORD),
            record: Mutex::new(None),
        };
        live.observe(None);
        live
    }

    // Never use self-reported build numbers for authorization or compatibility.
    pub fn observe(&self, reader: Option<&str>) -> Option<u64> {
        let reader = reader.filter(|s| {
            s.len() <= 32
                && s.split('.')
                    .all(|n| !n.is_empty() && n.bytes().all(|b| b.is_ascii_digit()))
        });
        let sync_id = getrandom::u64().ok();
        let mut record = self.record.lock().ok()?;
        if let Some(current) = record.as_mut()
            && current.saved.reader.as_deref() == reader
            && current.saved.progress.is_none()
        {
            current.sync_id = sync_id;
            return sync_id;
        }
        self.save(&mut record, reader, sync_id, None);
        record.as_ref()?.sync_id
    }

    pub fn report(&self, sync_id: u64, report: Report, overall_percent: Option<u8>) -> bool {
        let Ok(mut record) = self.record.lock() else {
            return false;
        };
        let Some(current) = record.as_ref() else {
            return false;
        };
        if current.sync_id != Some(sync_id) {
            return false;
        }
        if let Some(previous) = &current.saved.progress
            && (report.elapsed_ms < previous.report.elapsed_ms
                || (!report.finished() && overall_percent < previous.overall_percent))
        {
            return false;
        }
        let reader = current.saved.reader.clone();
        let active = (!report.finished()).then_some(sync_id);
        let received_at = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_secs();
        let latest = Observation {
            received_at,
            report,
            overall_percent,
        };
        self.save(&mut record, reader.as_deref(), active, Some(latest));
        record.is_some()
    }

    fn save(
        &self,
        record: &mut Option<VersionRecord>,
        reader: Option<&str>,
        sync_id: Option<u64>,
        progress: Option<Observation>,
    ) {
        let versions = Versions {
            server: env!("CARGO_PKG_VERSION").to_owned(),
            protocol: synanc::SYNC_PROTOCOL,
            reader: reader.map(str::to_owned),
            progress,
        };
        // Drop the lock on failure so stale bytes are never presented as a live
        // report. The next observation retries, even if startup was the failed write.
        let file = record.take().map(|current| current.file);
        *record = write(&self.path, file, versions, sync_id)
            .inspect_err(|error| eprintln!("Version details unavailable: {error}"))
            .ok();
    }

    // Only display the record while its writer is alive. A concurrent
    // rewrite can leave one poll without details and must not break status.
    pub fn read(state: &Path) -> Option<Versions> {
        let file = open_status_file(&state.join(RECORD), OFlags::RDONLY).ok()?;
        if !matches!(file.try_lock_shared(), Err(TryLockError::WouldBlock)) {
            return None;
        }
        read_snapshot(file)
    }
}

fn read_snapshot(mut file: impl Read) -> Option<Versions> {
    // The writer can replace the contents between reads. Sample the whole small
    // record in one read and skip this poll if it is incomplete or too large.
    let mut bytes = [0; 4096];
    let len = file.read(&mut bytes).ok()?;
    if len == bytes.len() {
        return None;
    }
    serde_json::from_slice(&bytes[..len]).ok()
}

fn write(
    path: &Path,
    file: Option<File>,
    versions: Versions,
    sync_id: Option<u64>,
) -> Result<VersionRecord> {
    let mut file = match file {
        Some(file) => {
            check_status_file(path, &file)?;
            file
        }
        None => {
            let file = open_status_file(path, OFlags::RDWR | OFlags::CREATE)
                .context("opening versions.lock")?;
            file.try_lock()?;
            file
        }
    };
    let bytes = serde_json::to_vec(&versions)?;
    file.rewind()?;
    file.set_len(0)?;
    file.write_all(&bytes)?;
    Ok(VersionRecord {
        file,
        saved: versions,
        sync_id,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn a_poll_cannot_mix_digits_from_consecutive_updates() {
        let earlier = r#"{"server":"1","protocol":1,"progress":{"received_at":1,"overall_percent":19,
            "report":{"phase":"files","elapsed_ms":5000,"position":199,"total":1000}}}"#;
        let later = earlier.replace("19,", "20,").replace("199,", "201,");
        for (record, expected) in [(earlier, 19), (later.as_str(), 20)] {
            let progress = read_snapshot(record.as_bytes()).unwrap().progress.unwrap();
            assert_eq!(progress.overall_percent, Some(expected));
        }

        // A short read followed by a rewrite could splice the 1 of 19 and the 0 of 20.
        let split = earlier.find("19").unwrap() + 1;
        let changed = earlier.as_bytes()[..split].chain(&later.as_bytes()[split..]);
        assert!(read_snapshot(changed).is_none());
    }

    #[test]
    fn only_the_current_sync_can_update_the_dashboard() -> Result<()> {
        let _guard = crate::TEST_DESCRIPTORS.blocking_lock();
        let dir = tempfile::tempdir()?;
        let live = LiveVersions::start(dir.path());
        let read = || LiveVersions::read(dir.path()).unwrap().progress;
        let update = |elapsed_ms| Report {
            phase: Phase::Paths,
            position: 18,
            total: 375,
            elapsed_ms,
            remaining_minutes: Some(6),
            percent: None,
        };
        let first = live.observe(Some("1.0")).unwrap();
        assert!(live.report(first, update(17_000), Some(2)));
        assert!(!live.report(first, update(5000), Some(3)));
        assert!(!live.report(first, update(18_000), Some(1)));
        assert!(!live.report(first, update(19_000), None));
        assert_eq!(read().unwrap().report.elapsed_ms, 17_000);
        let second = live.observe(Some("1.0")).unwrap();
        assert!(read().is_none());
        assert!(!live.report(first, update(25_000), Some(4)));
        assert!(live.report(second, update(500), None));
        let done = Report::parse(br#"{"phase":"stopped","elapsed_ms":900}"#).unwrap();
        assert!(live.report(second, done, None));
        assert!(!live.report(second, update(30_000), None));
        assert!(matches!(read().unwrap().report.phase, Phase::Stopped));
        drop(live);
        assert!(LiveVersions::read(dir.path()).is_none());
        Ok(())
    }

    #[test]
    fn accept_zero_elapsed_time_and_zero_percent() {
        for valid in [
            r#"{"elapsed_ms":0,"phase":"complete"}"#,
            r#"{"phase":"files","elapsed_ms":900,"position":1,"total":2,"percent":0}"#,
        ] {
            assert!(Report::parse(valid.as_bytes()).is_some(), "{valid}");
        }
    }

    #[test]
    fn reject_malformed_progress_and_extra_reader_data() {
        for invalid in [
            r#"["complete",900,0,0,null,null]"#,
            r#"{"phase":{"complete":null},"elapsed_ms":900}"#,
            r#"{"phase":"complete","elapsed_ms":900,"position":0}"#,
            r#"{"phase":"failed","elapsed_ms":900,"total":0}"#,
            r#"{"phase":"stopped","elapsed_ms":900,"percent":null}"#,
            r#"{"phase":"files","elapsed_ms":900,"position":1,"total":2,"remaining_minutes":null}"#,
            r#"{"phase":"unknown","elapsed_ms":100}"#,
            r#"{"phase":"files","elapsed_ms":100,"position":3,"total":2}"#,
            r#"{"phase":"paths","elapsed_ms":100,"position":0,"total":2}"#,
            r#"{"phase":"files","elapsed_ms":100,"position":1,"total":2,"percent":101}"#,
            r#"{"phase":"paths","elapsed_ms":100,"position":1,"total":2,"overall_percent":20}"#,
            r#"{"phase":"complete","elapsed_ms":100,"remaining_minutes":5}"#,
            r#"{"phase":"failed","elapsed_ms":100,"path":"reader note"}"#,
            r#"{"phase":"complete","elapsed_ms":100,"elapsed_ms":200}"#,
        ] {
            assert!(Report::parse(invalid.as_bytes()).is_none(), "{invalid}");
        }
        let oversized = format!(r#"{{"phase":"complete","elapsed_ms":0}}{:256}"#, "");
        assert!(Report::parse(oversized.as_bytes()).is_none());
    }

    #[test]
    fn a_later_report_leaves_linked_or_moved_records_alone() -> Result<()> {
        let _guard = crate::TEST_DESCRIPTORS.blocking_lock();
        for moved in [false, true] {
            let dir = tempfile::tempdir()?;
            let path = dir.path().join(RECORD);
            let other = dir.path().join("other");
            let live = LiveVersions::start(dir.path());
            if moved {
                fs::rename(&path, &other)?;
                fs::write(&path, "replacement")?;
            } else {
                fs::hard_link(&path, &other)?;
            }
            let original = fs::read(&other)?;
            live.observe(Some("1.2.0"));
            assert_eq!(fs::read(&other)?, original);

            if !moved {
                fs::remove_file(&path)?;
            }
            live.observe(Some("1.2.0"));
            let report = LiveVersions::read(dir.path()).unwrap();
            assert_eq!(report.reader.as_deref(), Some("1.2.0"));
        }
        Ok(())
    }

    #[test]
    fn retry_startup_even_when_the_next_reader_has_no_version() -> Result<()> {
        let _guard = crate::TEST_DESCRIPTORS.blocking_lock();
        let dir = tempfile::tempdir()?;
        let path = dir.path();
        let earlier = LiveVersions::start(path);
        earlier.observe(Some("1.2.0"));
        assert!(LiveVersions::read(path).unwrap().reader.is_some());

        let current = LiveVersions::start(path);
        drop(earlier);
        assert!(LiveVersions::read(path).is_none());

        current.observe(None);
        assert_eq!(LiveVersions::read(path).unwrap().reader, None);
        Ok(())
    }

    #[test]
    fn retry_reader_reports_after_a_failed_rewrite() -> Result<()> {
        let _guard = crate::TEST_DESCRIPTORS.blocking_lock();
        let dir = tempfile::tempdir()?;
        let path = dir.path();
        let live = LiveVersions::start(path);
        let read = || LiveVersions::read(path).unwrap().reader;
        for (retry, truncated) in [
            (Some("1.2.1"), false),
            (Some("1.2.1"), true),
            (Some("1.2.0"), true),
            (None, true),
        ] {
            live.observe(Some("1.2.0"));
            assert_eq!(read().as_deref(), Some("1.2.0"));

            // Simulate a write failure. The next report must reopen the file even
            // if some valid bytes survived or the previous reader returns.
            {
                let mut record = live.record.lock().unwrap();
                let current = record.as_mut().unwrap();
                current.file = File::open(path.join(RECORD))?;
                current.file.try_lock()?;
            }
            assert_eq!(read().as_deref(), Some("1.2.0"));
            live.observe(Some("1.2.1"));
            assert!(LiveVersions::read(path).is_none());
            if truncated {
                File::create(path.join(RECORD))?;
            }

            live.observe(retry);
            assert_eq!(read().as_deref(), retry);

            // Once saved, repeated observations should leave the file untouched.
            let file = File::options().write(true).open(path.join(RECORD))?;
            file.set_modified(std::time::UNIX_EPOCH)?;
            live.observe(retry);
            assert_eq!(file.metadata()?.modified()?, std::time::UNIX_EPOCH);
        }
        Ok(())
    }

    #[test]
    fn show_the_latest_reader_observation_only_while_the_server_runs() -> Result<()> {
        let _guard = crate::TEST_DESCRIPTORS.blocking_lock();
        let dir = tempfile::tempdir()?;
        let path = dir.path();
        let live = LiveVersions::start(path);
        let read = || LiveVersions::read(path).unwrap();
        assert_eq!(read().server, env!("CARGO_PKG_VERSION"));
        assert_eq!(read().protocol, 1);
        assert_eq!(read().reader, None);
        live.observe(Some("4.72.0"));
        assert_eq!(read().reader.as_deref(), Some("4.72.0"));
        live.observe(None);
        assert_eq!(read().reader, None);
        for input in ["", "1..2", "a title", "3.0\n", &"0".repeat(33)] {
            live.observe(Some(input));
            assert_eq!(read().reader, None);
        }
        drop(live);
        assert!(LiveVersions::read(path).is_none());
        Ok(())
    }
}
