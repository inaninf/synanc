//! The dashboard can be newer than the running service. Keep the diagnostic
//! record separate so older CLIs can still parse ready.lock unchanged.

use crate::open_private_file;
use anyhow::Result;
use serde::{Deserialize, Serialize};
use std::fs::{File, TryLockError};
use std::io::{Seek, Write};
use std::path::Path;
use std::sync::Mutex;

const RECORD: &str = "versions.lock";

#[derive(Serialize, Deserialize)]
pub struct Versions {
    server: String,
    protocol: u8,
    reader: Option<String>,
}

pub struct LiveVersions {
    record: Mutex<VersionRecord>,
}

struct VersionRecord {
    file: File,
    saved: Option<Versions>,
}

impl LiveVersions {
    pub fn start(state: &Path) -> Option<Self> {
        Self::open(state)
            .map_err(|error| {
                eprintln!("Version details unavailable: {error}");
            })
            .ok()
    }

    fn open(state: &Path) -> Result<Self> {
        let mut file = open_private_file(&state.join(RECORD))?;
        file.try_lock()?;
        let versions = write(&mut file, None)?;
        Ok(Self {
            record: Mutex::new(VersionRecord {
                file,
                saved: Some(versions),
            }),
        })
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
        if let Some(saved) = &record.saved
            && saved.reader.as_deref() == reader
        {
            return;
        }
        // A failed write may have truncated the previous record. Retry even if that reader returns.
        record.saved = write(&mut record.file, reader)
            .inspect_err(|error| eprintln!("Could not report reader version: {error}"))
            .ok();
    }

    // Only display the record while its writer is alive. A concurrent
    // rewrite can leave one poll without details and must not break status.
    pub fn read(state: &Path) -> Option<Versions> {
        let file = File::open(state.join(RECORD)).ok()?;
        if !matches!(file.try_lock_shared(), Err(TryLockError::WouldBlock)) {
            return None;
        }
        serde_json::from_reader(file).ok()
    }
}

fn write(file: &mut File, reader: Option<&str>) -> Result<Versions> {
    let versions = Versions {
        server: env!("CARGO_PKG_VERSION").to_owned(),
        protocol: synanc::SYNC_PROTOCOL,
        reader: reader.map(str::to_owned),
    };
    let bytes = serde_json::to_vec(&versions)?;
    file.rewind()?;
    file.set_len(0)?;
    file.write_all(&bytes)?;
    Ok(versions)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn retry_reader_reports_after_a_failed_rewrite() -> Result<()> {
        let _guard = crate::TEST_DESCRIPTORS.blocking_lock();
        let dir = tempfile::tempdir()?;
        let path = dir.path();
        let live = LiveVersions::open(path)?;
        let read = || LiveVersions::read(path).unwrap().reader;
        for (retry, truncated) in [
            (Some("1.2.1"), false),
            (Some("1.2.1"), true),
            (Some("1.2.0"), true),
            (None, true),
        ] {
            live.observe(Some("1.2.0"));
            assert_eq!(read().as_deref(), Some("1.2.0"));

            // Keep the lock while making the next rewrite fail on a read-only descriptor.
            let read_only = File::open(path.join(RECORD))?;
            let original = std::mem::replace(&mut live.record.lock().unwrap().file, read_only);
            live.observe(Some("1.2.1"));
            assert_eq!(read().as_deref(), Some("1.2.0"));
            if truncated {
                // A later failure can leave the file empty, invalidating the previous value too.
                original.set_len(0)?;
                assert!(LiveVersions::read(path).is_none());
            }
            live.record.lock().unwrap().file = original;

            live.observe(retry);
            assert_eq!(read().as_deref(), retry);

            // Once saved, repeated observations should leave the file untouched.
            live.record.lock().unwrap().file.rewind()?;
            live.observe(retry);
            assert_eq!(live.record.lock().unwrap().file.stream_position()?, 0);
        }
        Ok(())
    }

    #[test]
    fn show_the_latest_reader_observation_only_while_the_server_runs() -> Result<()> {
        let _guard = crate::TEST_DESCRIPTORS.blocking_lock();
        let dir = tempfile::tempdir()?;
        let path = dir.path();
        let live = LiveVersions::open(path)?;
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
