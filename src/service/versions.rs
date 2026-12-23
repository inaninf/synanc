//! The dashboard can be newer than the running service. Keep the diagnostic
//! record separate so older CLIs can still parse ready.lock unchanged.

use super::{check_status_file, open_status_file};
use anyhow::{Context, Result};
use rustix::fs::OFlags;
use serde::{Deserialize, Serialize};
use std::fs::{File, TryLockError};
use std::io::{Seek, Write};
use std::path::{Path, PathBuf};
use std::sync::Mutex;

const RECORD: &str = "versions.lock";

#[derive(Serialize, Deserialize)]
pub struct Versions {
    server: String,
    protocol: u8,
    reader: Option<String>,
}

pub struct LiveVersions {
    path: PathBuf,
    record: Mutex<Option<VersionRecord>>,
}

struct VersionRecord {
    file: File,
    saved: Versions,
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
    pub fn observe(&self, reader: Option<&str>) {
        let reader = reader.filter(|s| {
            s.len() <= 32
                && s.split('.')
                    .all(|n| !n.is_empty() && n.bytes().all(|b| b.is_ascii_digit()))
        });
        let Ok(mut record) = self.record.lock() else {
            return;
        };
        if let Some(current) = record.as_ref()
            && current.saved.reader.as_deref() == reader
        {
            return;
        }
        // Drop the lock on failure so stale bytes are never presented as a live
        // report. The next observation retries, even if startup was the failed write.
        let file = record.take().map(|current| current.file);
        *record = write(&self.path, file, reader)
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
        serde_json::from_reader(file).ok()
    }
}

fn write(path: &Path, file: Option<File>, reader: Option<&str>) -> Result<VersionRecord> {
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
    let versions = Versions {
        server: env!("CARGO_PKG_VERSION").to_owned(),
        protocol: synanc::SYNC_PROTOCOL,
        reader: reader.map(str::to_owned),
    };
    let bytes = serde_json::to_vec(&versions)?;
    file.rewind()?;
    file.set_len(0)?;
    file.write_all(&bytes)?;
    Ok(VersionRecord {
        file,
        saved: versions,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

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
