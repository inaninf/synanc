use crate::service;
use anyhow::{Context, Result};
use rusqlite::{Connection, OpenFlags};
use serde_json::{Value, json};
use std::path::Path;
use synanc::Catalog;

fn database(state: &Path) -> Result<Connection> {
    Ok(Connection::open_with_flags(
        state.join("synanc.sqlite3"),
        OpenFlags::SQLITE_OPEN_READ_ONLY,
    )?)
}

pub fn snapshot(state: &Path) -> Result<Catalog> {
    let settings = service::settings(state)?;
    Catalog::snapshot(&settings.library, &database(state)?)
}

pub fn preview(state: &Path) -> Result<Value> {
    let settings = service::settings(state)?;
    let preview =
        Catalog::preview(&settings.library, &database(state)?).context("checking the library")?;
    let mut formats = [0usize; 4];
    let mut bytes = 0u64;
    for file in &preview.files {
        bytes += file.size;
        let extension = Path::new(&file.path)
            .extension()
            .and_then(|s| s.to_str())
            .unwrap_or("");
        let kind = match extension.to_ascii_lowercase().as_str() {
            "epub" => 0,
            "pdf" => 1,
            "cbz" | "cbr" => 2,
            _ => 3,
        };
        formats[kind] += 1;
    }
    Ok(json!({
        "library": settings.library,
        "files": preview.files.len(),
        "bytes": bytes,
        "formats": formats,
        "added": preview.added,
        "changed": preview.changed,
        "missing": preview.missing,
    }))
}
