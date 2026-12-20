use anyhow::{Context, Result, ensure};
use rusqlite::Connection;
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, BTreeSet};
use std::env;
use std::fs::{self, File};
use std::io::Read;
use std::os::unix::fs::symlink;
use std::path::Path;
use synanc::{Catalog, Manifest};
use tempfile::tempdir;

type Files = BTreeMap<&'static str, &'static str>;

const NAMES: [&str; 6] = [
    "A.epub",
    "B.epub",
    "Author/Book.epub",
    "Author/Part 2/C.pdf",
    "Notes #1.txt",
    ".hidden",
];
const EDITIONS: [&str; 4] = ["", "one", "two", "revised"];

#[derive(Debug)]
enum Edit {
    Write(&'static str, &'static str),
    Move(&'static str, &'static str),
    Remove(&'static str),
}

#[derive(Debug)]
enum Ignore {
    None,
    Author,
    EpubsExceptA,
}

impl Ignore {
    fn rules(&self) -> &'static str {
        match self {
            Self::None => "",
            Self::Author => "Author/\n!Author/Book.epub\n",
            Self::EpubsExceptA => "*.epub\n!A.epub\n",
        }
    }

    fn excludes(&self, path: &str) -> bool {
        match self {
            Self::None => false,
            Self::Author => path.starts_with("Author/"),
            Self::EpubsExceptA => path.ends_with(".epub") && path != "A.epub",
        }
    }
}

#[derive(Debug)]
struct Batch {
    edits: Vec<Edit>,
    ignore: Ignore,
    fail_scan: bool,
    restart: bool,
}

fn batch(seed: u32, step: u32) -> Batch {
    // Draw reproducible choices from the seed without depending on a platform RNG.
    let bytes = Sha256::digest([seed.to_le_bytes(), step.to_le_bytes()].concat());
    let count = 1 + usize::from(bytes[0] % 4);
    let mut edits = Vec::new();
    let (draws, _) = bytes[4..].as_chunks::<3>();
    for &[name, choice, operation] in &draws[..count] {
        let path = NAMES[usize::from(name) % NAMES.len()];
        let choice = usize::from(choice);
        let edit = match operation % 4 {
            0 => Edit::Remove(path),
            1 => Edit::Move(path, NAMES[choice % NAMES.len()]),
            _ => Edit::Write(path, EDITIONS[choice % EDITIONS.len()]),
        };
        edits.push(edit);
    }
    let ignore = match bytes[1] % 4 {
        0 => Ignore::Author,
        1 => Ignore::EpubsExceptA,
        _ => Ignore::None,
    };
    Batch {
        edits,
        ignore,
        fail_scan: bytes[2] % 4 == 0,
        restart: bytes[3] % 3 == 0,
    }
}

#[derive(Debug, Default)]
struct Coverage {
    moves: usize,
    same_size_replacements: usize,
    failed_scans: usize,
    restarts: usize,
    protected_names: usize,
}

fn apply(root: &Path, files: &mut Files, edit: &Edit, coverage: &mut Coverage) -> Result<()> {
    match *edit {
        Edit::Write(name, text) => {
            let path = root.join(name);
            let previous = files.insert(name, text);
            if previous.is_some_and(|old| old != text && old.len() == text.len()) {
                // Publish a different inode with the original size and modification time.
                let modified = path.metadata()?.modified()?;
                let new = root.join("incoming");
                fs::write(&new, text)?;
                File::open(&new)?.set_modified(modified)?;
                fs::rename(new, path)?;
                coverage.same_size_replacements += 1;
            } else {
                fs::write(path, text)?;
            }
        }
        Edit::Move(from, to) => {
            if from != to
                && let Some(text) = files.remove(from)
            {
                fs::rename(root.join(from), root.join(to))?;
                files.insert(to, text);
                coverage.moves += 1;
            }
        }
        Edit::Remove(name) => {
            if files.remove(name).is_some() {
                fs::remove_file(root.join(name))?;
            }
        }
    }
    Ok(())
}

fn check_files(catalog: &Catalog, manifest: &Manifest, expected: &Files) -> Result<()> {
    let mut remaining = expected.clone();
    for entry in &manifest.files {
        let path = entry.path.as_str();
        let text = remaining
            .remove(path)
            .with_context(|| format!("unexpected path {path}"))?;
        ensure!(entry.size == text.len() as u64, "wrong size for {path}");
        let digest = format!("{:x}", Sha256::digest(text));
        ensure!(entry.sha256 == digest, "wrong digest for {path}");
        let mut file = catalog.open_blob(&digest)?.context("missing blob")?;
        let mut bytes = Vec::new();
        file.read_to_end(&mut bytes)?;
        ensure!(bytes == text.as_bytes(), "wrong blob for {path}");
    }
    ensure!(remaining.is_empty(), "missing files {remaining:?}");
    for text in EDITIONS {
        if !expected.values().any(|&value| value == text) {
            let digest = format!("{:x}", Sha256::digest(text));
            ensure!(
                catalog.open_blob(&digest)?.is_none(),
                "stale blob for {text:?}"
            );
        }
    }
    Ok(())
}

fn check_scans(
    root: &Path,
    catalog: &mut Catalog,
    library: &str,
    expected: &Files,
    ignored: &[&str],
    untouched: &BTreeSet<&str>,
) -> Result<()> {
    let (mut manifest, stats) = catalog.scan()?;
    ensure!(manifest.library == library, "library identity changed");
    check_files(catalog, &manifest, expected)?;
    manifest.ignored.sort();
    ensure!(
        manifest.ignored == ignored,
        "expected {ignored:?}, got {:?}",
        manifest.ignored
    );

    // A previously ignored book can still be cached. Only bound the work from above.
    let changed: Vec<_> = expected
        .iter()
        .filter(|(name, _)| !untouched.contains(**name))
        .map(|(_, text)| text.len() as u64)
        .collect();
    ensure!(
        stats.hashed_files <= changed.len() && stats.hashed_bytes <= changed.iter().sum::<u64>(),
        "hashed {} files ({} bytes) for changes of sizes {changed:?}",
        stats.hashed_files,
        stats.hashed_bytes
    );

    // A new catalog has never seen previously removed or ignored names.
    let mut fresh = Catalog::open(root, Connection::open_in_memory()?)?;
    let (cold, full) = fresh.scan()?;
    check_files(&fresh, &cold, expected)?;
    ensure!(full.hashed_files == expected.len(), "incomplete cold scan");

    let (mut again, warm) = catalog.scan()?;
    ensure!(
        warm.hashed_files == 0 && warm.hashed_bytes == 0,
        "rehashed unchanged files"
    );
    check_files(catalog, &again, expected)?;
    again.ignored.sort();
    ensure!(again.ignored == ignored, "ignored names changed on rescan");
    Ok(())
}

fn history(seed: u32, coverage: &mut Coverage) -> Result<()> {
    let workspace = tempdir()?;
    let root = workspace.path().join("Books");
    fs::create_dir_all(root.join("Author/Part 2"))?;
    fs::write(workspace.path().join("outside"), "outside")?;
    symlink("../outside", root.join("link"))?;
    fs::write(root.join("fixed"), "unchanged")?;
    let fixed = format!("{:x}", Sha256::digest("unchanged"));
    let db = workspace.path().join("catalog.sqlite");
    let mut catalog = Catalog::open(&root, Connection::open(&db)?)?;
    let library = catalog.scan()?.0.library;
    let mut source = Files::from([("fixed", "unchanged")]);
    let mut known = BTreeSet::new();
    let mut trace = Vec::new();
    let mut untouched = BTreeSet::from(["fixed"]);

    for step in 0..12 {
        let batch = batch(seed, step);
        trace.push(format!("{batch:?}"));
        for edit in &batch.edits {
            apply(&root, &mut source, edit, coverage)?;
            match *edit {
                Edit::Write(name, _) | Edit::Move(_, name) | Edit::Remove(name) => {
                    untouched.remove(name);
                }
            }
        }
        let ignore_file = root.join(".synancignore");
        if batch.fail_scan {
            fs::write(&ignore_file, [0xff])?;
            ensure!(catalog.scan().is_err(), "published an invalid scan");
            ensure!(
                catalog.open_blob(&fixed)?.is_some(),
                "lost the previous blob index"
            );
            coverage.failed_scans += 1;
        }
        fs::write(ignore_file, batch.ignore.rules())?;
        if batch.restart {
            drop(catalog);
            catalog = Catalog::open(&root, Connection::open(&db)?)?;
            coverage.restarts += 1;
        }

        let mut expected = source.clone();
        expected.retain(|path, _| !batch.ignore.excludes(path));
        known.extend(expected.keys().copied());
        let ignored: Vec<_> = known
            .iter()
            .copied()
            .filter(|p| batch.ignore.excludes(p))
            .collect();

        check_scans(
            &root,
            &mut catalog,
            &library,
            &expected,
            &ignored,
            &untouched,
        )
        .with_context(|| format!("step {step}\n{}", trace.join("\n")))?;
        coverage.protected_names += ignored.len();
        untouched = expected.keys().copied().collect();
    }
    Ok(())
}

#[test]
fn incremental_scans_match_the_library_after_each_batch() -> Result<()> {
    let seed = env::var("SYNANC_TEST_SEED")
        .ok()
        .map(|s| s.parse::<u32>())
        .transpose()?;
    let first = seed.unwrap_or(0);
    let count = match env::var("SYNANC_TEST_CASES") {
        Ok(s) => s.parse()?,
        Err(_) if seed.is_some() => 1,
        Err(_) => 32,
    };
    let end = first.checked_add(count).context("history range overflow")?;
    ensure!(count > 0 && end <= i32::MAX as u32, "invalid history range");
    let mut coverage = Coverage::default();
    for seed in first..end {
        history(seed, &mut coverage).with_context(|| format!("SYNANC_TEST_SEED={seed}"))?;
    }
    println!("Checked {count} catalog histories from seed {first} with {coverage:?}");
    Ok(())
}
