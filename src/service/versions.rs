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
    record: Mutex<(File, Versions)>,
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
        let versions = Versions {
            server: env!("CARGO_PKG_VERSION").to_owned(),
            protocol: synanc::SYNC_PROTOCOL,
            reader: None,
        };
        write(&mut file, &versions)?;
        Ok(Self {
            record: Mutex::new((file, versions)),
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
        let (file, versions) = &mut *record;
        if versions.reader.as_deref() == reader {
            return;
        }
        versions.reader = reader.map(str::to_owned);
        if let Err(error) = write(file, versions) {
            eprintln!("Could not report reader version: {error}");
        }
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

fn write(file: &mut File, versions: &Versions) -> Result<()> {
    let bytes = serde_json::to_vec(versions)?;
    file.rewind()?;
    file.set_len(0)?;
    file.write_all(&bytes)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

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
