mod ignore_file;

pub use ignore_file::{IgnoreFile, SaveOutcome};

use anyhow::{Context, Result, ensure};
use ignore::gitignore::Gitignore;
use rusqlite::backup::{Backup, StepResult};
use rusqlite::{Connection, Transaction, params};
use rustix::fs::{Mode, OFlags, openat};
use serde::Serialize;
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet};
use std::fs::{self, File, Metadata};
use std::io::{self, Read};
use std::os::unix::fs::MetadataExt;
use std::path::{Component, Path, PathBuf};
use unicode_normalization::UnicodeNormalization;
use walkdir::WalkDir;

pub const SYNC_PROTOCOL: u8 = 1;

#[derive(Serialize)]
pub struct Manifest {
    pub version: u8,
    pub server_version: &'static str,
    pub library: String,
    pub files: Vec<Entry>,
    pub ignored: Vec<String>,
}

#[derive(Serialize)]
pub struct Entry {
    pub path: String,
    pub size: u64,
    pub sha256: String,
}

#[derive(Clone, Copy, Default)]
pub struct ScanStats {
    pub hashed_files: usize,
    pub hashed_bytes: u64,
}

pub struct Preview {
    pub files: Vec<Entry>,
    pub added: Vec<String>,
    pub changed: Vec<String>,
    pub missing: Vec<String>,
}

struct ScanInput {
    relative: PathBuf,
    stamp: String,
}

impl ScanInput {
    fn observe(relative: &Path, metadata: &Metadata) -> Result<Self> {
        #[cfg(target_os = "linux")]
        wait_for_stable_ctime(metadata)?;
        Ok(Self {
            relative: relative.to_owned(),
            stamp: file_stamp(metadata),
        })
    }

    fn check(&self, root: &Path) -> Result<()> {
        let path = root.join(&self.relative);
        let current = fs::symlink_metadata(&path)
            .with_context(|| format!("rechecking {} after scan", path.display()))?;
        ensure!(
            file_stamp(&current) == self.stamp,
            "library changed during scan at {}, try again",
            path.display()
        );
        Ok(())
    }
}

struct CachedDigest {
    stamp: String,
    sha256: String,
}

pub struct Catalog {
    root: PathBuf,
    directory: File,
    db: Connection,
    library: String,
    by_digest: HashMap<String, ScanInput>,
}

impl Catalog {
    /// Verify the installed library binding using a private copy of its catalog.
    pub fn snapshot(root: &Path, source: &Connection) -> Result<Self> {
        let mut snapshot = Connection::open_in_memory()?;
        let result = Backup::new(source, &mut snapshot)?.step(-1)?;
        ensure!(result == StepResult::Done, "catalog is busy, try again");
        // Catalog::open can initialize empty databases. Management needs an existing binding.
        snapshot
            .query_row("SELECT id FROM library WHERE slot = 1", [], |_| Ok(()))
            .context("no installed library in the catalog")?;
        Self::open(root, snapshot)
    }

    /// Compare the current directory with cached content without updating the server's
    /// index. A path with cached content can also be protected by an ignore rule.
    /// A failed checkpoint stops the walk, including partway through a large file.
    pub fn preview(
        root: &Path,
        source: &Connection,
        checkpoint: impl Fn() -> Result<()>,
    ) -> Result<Preview> {
        checkpoint()?;
        let mut catalog = Self::snapshot(root, source)?;
        let mut cached = catalog
            .db
            .prepare("SELECT path, sha256 FROM digests WHERE stamp <> ''")?
            .query_map([], |row| {
                Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
            })?
            .collect::<rusqlite::Result<HashMap<_, _>>>()?;
        let (manifest, _) = catalog.scan_with_progress(|_| checkpoint())?;
        let mut added = Vec::new();
        let mut changed = Vec::new();
        for entry in &manifest.files {
            match cached.remove(&entry.path) {
                None => added.push(entry.path.clone()),
                Some(old) if old != entry.sha256 => changed.push(entry.path.clone()),
                Some(_) => {}
            }
        }
        for path in manifest.ignored {
            cached.remove(&path);
        }
        let mut missing: Vec<_> = cached.into_keys().collect();
        missing.sort_unstable();
        Ok(Preview {
            files: manifest.files,
            added,
            changed,
            missing,
        })
    }

    /// Bind the database to this directory, rejecting a different root on subsequent opens.
    pub fn open(root: &Path, mut db: Connection) -> Result<Self> {
        let root = root.canonicalize().context("opening library directory")?;
        let directory = File::open(&root)?;
        let metadata = directory.metadata()?;
        ensure!(metadata.is_dir(), "library must be a directory");
        let tx = db.transaction()?;
        initialize_schema(&tx)?;

        let root_bytes = root.as_os_str().as_encoded_bytes();
        let inode = metadata.ino().to_string();
        let device = metadata.dev().to_string();
        // A newly created directory can immediately reuse the old inode.
        let created = metadata
            .created()
            .ok()
            .and_then(|time| time.duration_since(std::time::UNIX_EPOCH).ok())
            .map(|time| time.as_nanos().to_string());

        let identity = params![root_bytes, inode, device, created];
        tx.execute(
            "INSERT OR IGNORE INTO library VALUES (1, lower(hex(randomblob(16))), ?1, ?2, ?3, ?4)",
            identity,
        )?;
        let library = tx
            .query_row(
                "SELECT id FROM library WHERE root = ?1 AND inode = ?2
                    AND (device IS NULL OR device = ?3) AND (created IS NULL OR created = ?4)",
                identity,
                |row| row.get(0),
            )
            .context("catalog belongs to a different library directory")?;
        tx.execute(
            "UPDATE library SET device = ?1, created = ?2
                WHERE device IS NULL OR (created IS NULL AND ?2 IS NOT NULL)",
            params![device, created],
        )?;
        tx.commit()?;

        Ok(Self {
            root,
            directory,
            db,
            library,
            by_digest: HashMap::new(),
        })
    }

    /// Build a manifest and update the files available through `open_blob`.
    /// A failed scan leaves the previous digest cache and blob index in place.
    pub fn scan(&mut self) -> Result<(Manifest, ScanStats)> {
        self.scan_with_progress(|_| Ok(()))
    }

    /// Like `scan`, with checkpoints during traversal, hashing and revalidation.
    /// Byte counts include the file in progress. Only completed hashes count as files.
    /// Returning an error cancels the scan without publishing partial results.
    pub fn scan_with_progress(
        &mut self,
        mut checkpoint: impl FnMut(ScanStats) -> Result<()>,
    ) -> Result<(Manifest, ScanStats)> {
        let mut stats = ScanStats::default();
        checkpoint(stats)?;
        check_root(&self.root, &self.directory)?;
        // Observe the root before opening the rules, including when the file is absent.
        let root = ScanInput::observe(Path::new(""), &self.directory.metadata()?)?;
        let (rules, rule_file) = self.load_ignore()?;
        let mut directories = vec![root];
        let tx = self.db.transaction()?;
        let mut unseen = cached_digests(&tx)?;
        let mut manifest_paths = HashSet::new();
        let mut books = Vec::new();

        let mut walker = WalkDir::new(&self.root)
            .follow_root_links(false)
            .into_iter();
        while let Some(entry) = walker.next() {
            checkpoint(stats)?;
            let entry = entry.context("reading library tree")?;
            if entry.depth() == 0 {
                continue;
            }
            let relative = entry.path().strip_prefix(&self.root)?;
            let logical: String = relative.to_string_lossy().nfc().collect();
            let is_dir = entry.file_type().is_dir();
            if logical == ".synancignore" || rules.matched(&logical, is_dir).is_ignore() {
                if is_dir {
                    walker.skip_current_dir();
                }
                continue;
            }
            if is_dir {
                directories.push(ScanInput::observe(relative, &entry.metadata()?)?);
                continue;
            }
            if !entry.file_type().is_file() {
                continue;
            }
            ensure!(
                relative.to_str().is_some(),
                "non-UTF-8 library path: {}",
                relative.display()
            );
            ensure!(
                manifest_paths.insert(logical.clone()),
                "duplicate book path: {logical}"
            );

            let metadata = entry.metadata()?;
            let size = metadata.len();
            let input = ScanInput::observe(relative, &metadata)?;
            let sha256 = match unseen.remove(&logical) {
                Some(cached) if cached.stamp == input.stamp => cached.sha256,
                _ => {
                    let source = open_relative(&self.directory, relative)?;
                    let digest = hash_file(source, &logical, size, &input.stamp, |offset| {
                        checkpoint(ScanStats {
                            hashed_bytes: stats.hashed_bytes + offset,
                            ..stats
                        })
                    })?;
                    tx.execute(
                        "INSERT OR REPLACE INTO digests VALUES (?1, ?2, ?3)",
                        params![logical, input.stamp, digest],
                    )?;
                    stats.hashed_files += 1;
                    stats.hashed_bytes += size;
                    digest
                }
            };

            let book = Entry {
                path: logical,
                size,
                sha256,
            };
            books.push((book, input));
        }

        let ignored = reconcile_missing_paths(&tx, &rules, unseen, || checkpoint(stats))?;
        // A move into an already visited directory can evade both listings.
        // Check every input after the walk, before deduplicating identical books.
        for input in rule_file.into_iter().chain(directories) {
            checkpoint(stats)?;
            input.check(&self.root)?;
        }
        let mut by_digest = HashMap::new();
        let mut files = Vec::with_capacity(books.len());
        for (book, input) in books {
            checkpoint(stats)?;
            input.check(&self.root)?;
            by_digest.entry(book.sha256.clone()).or_insert(input);
            files.push(book);
        }
        check_root(&self.root, &self.directory)?;
        tx.commit()?;

        self.by_digest = by_digest;
        files.sort_unstable_by(|a, b| a.path.cmp(&b.path));
        let manifest = Manifest {
            version: SYNC_PROTOCOL,
            server_version: env!("CARGO_PKG_VERSION"),
            library: self.library.clone(),
            files,
            ignored,
        };
        Ok((manifest, stats))
    }

    /// Open a file from the last successful scan. An unknown digest returns `None`.
    /// Return an error if the file cannot be opened or its metadata no longer matches.
    pub fn open_blob(&self, digest: &str) -> Result<Option<File>> {
        let Some(source) = self.by_digest.get(digest) else {
            return Ok(None);
        };
        let file = open_relative(&self.directory, &source.relative)?;
        ensure!(
            file_stamp(&file.metadata()?) == source.stamp,
            "metadata changed since the scan for {:?}",
            source.relative
        );
        Ok(Some(file))
    }
}

fn initialize_schema(tx: &Transaction<'_>) -> Result<()> {
    tx.execute_batch(
        "CREATE TABLE IF NOT EXISTS library (
            slot INTEGER PRIMARY KEY CHECK (slot = 1),
            id TEXT NOT NULL, root BLOB NOT NULL, inode TEXT NOT NULL, device TEXT, created TEXT
        );
        CREATE TABLE IF NOT EXISTS digests (
            path TEXT PRIMARY KEY, stamp TEXT NOT NULL, sha256 TEXT NOT NULL
        ) WITHOUT ROWID;",
    )?;
    for column in ["device", "created"] {
        let present = tx
            .prepare("SELECT * FROM library")?
            .column_names()
            .contains(&column);
        if !present {
            tx.execute(&format!("ALTER TABLE library ADD COLUMN {column} TEXT"), [])?;
        }
    }
    Ok(())
}

fn check_root(root: &Path, directory: &File) -> Result<()> {
    let pinned = directory.metadata()?;
    let live = fs::symlink_metadata(root)?;
    ensure!(
        (live.dev(), live.ino()) == (pinned.dev(), pinned.ino()),
        "library directory has moved or was unmounted"
    );
    Ok(())
}

fn cached_digests(tx: &Transaction<'_>) -> Result<HashMap<String, CachedDigest>> {
    let mut query = tx.prepare("SELECT path, stamp, sha256 FROM digests")?;
    let rows = query.query_map([], |row| {
        let path = row.get(0)?;
        let cached = CachedDigest {
            stamp: row.get(1)?,
            sha256: row.get(2)?,
        };
        Ok((path, cached))
    })?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
}

fn reconcile_missing_paths(
    tx: &Transaction<'_>,
    rules: &Gitignore,
    unseen: HashMap<String, CachedDigest>,
    mut checkpoint: impl FnMut() -> Result<()>,
) -> Result<Vec<String>> {
    let mut ignored = Vec::new();
    for (name, cached) in unseen {
        checkpoint()?;
        let path = Path::new(&name);
        // The walk skips ignored directories even if a child has an explicit exception.
        let excluded = path
            .ancestors()
            .take_while(|p| !p.as_os_str().is_empty())
            .any(|ancestor| {
                let is_directory = ancestor != path;
                rules.matched(ancestor, is_directory).is_ignore()
            });
        if excluded {
            ignored.push(name);
        } else if !cached.stamp.is_empty() {
            // An offline reader may still have this file. Keep its name so future
            // ignore rules can protect the reader's copy.
            tx.execute(
                "UPDATE digests SET stamp = '', sha256 = '' WHERE path = ?1",
                [name],
            )?;
        }
    }
    Ok(ignored)
}

// Linux can assign the same ctime to two writes within one coarse clock tick.
// Observe contents after that tick so a later edit cannot reuse the stamp.
#[cfg(target_os = "linux")]
fn wait_for_stable_ctime(metadata: &Metadata) -> Result<()> {
    use rustix::time::{ClockId::RealtimeCoarse, clock_getres, clock_gettime};

    let ctime = (metadata.ctime(), metadata.ctime_nsec());
    loop {
        let now = clock_gettime(RealtimeCoarse);
        if ctime != (now.tv_sec, now.tv_nsec) {
            return Ok(());
        }
        std::thread::sleep(clock_getres(RealtimeCoarse).try_into()?);
    }
}

fn hash_file(
    mut file: File,
    path: &str,
    size: u64,
    stamp: &str,
    mut checkpoint: impl FnMut(u64) -> Result<()>,
) -> Result<String> {
    ensure!(
        file_stamp(&file.metadata()?) == stamp,
        "file changed: {path}"
    );
    let mut hash = Sha256::new();
    const CHUNK: u64 = 1024 * 1024;
    let mut bytes_read = 0;
    loop {
        checkpoint(bytes_read)?;
        let count = io::copy(&mut file.by_ref().take(CHUNK), &mut hash)
            .with_context(|| format!("hashing {path:?}"))?;
        bytes_read += count;
        if count < CHUNK {
            break;
        }
    }
    ensure!(
        bytes_read == size && file_stamp(&file.metadata()?) == stamp,
        "file changed while hashing: {path}"
    );
    Ok(format!("{:x}", hash.finalize()))
}

fn file_stamp(m: &Metadata) -> String {
    format!(
        "{}:{}:{}:{}:{}:{}:{}",
        m.dev(),
        m.ino(),
        m.len(),
        m.mtime(),
        m.mtime_nsec(),
        m.ctime(),
        m.ctime_nsec()
    )
}

fn open_relative(root: &File, relative: &Path) -> Result<File> {
    let mut file = root.try_clone()?;
    let mut components = relative.components().peekable();
    while let Some(component) = components.next() {
        let Component::Normal(name) = component else {
            anyhow::bail!("invalid library path");
        };
        let mut flags = OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::CLOEXEC | OFlags::NONBLOCK;
        if components.peek().is_some() {
            flags |= OFlags::DIRECTORY;
        }
        file = openat(&file, name, flags, Mode::empty())
            .with_context(|| format!("opening {relative:?}"))?
            .into();
    }
    ensure!(
        file.metadata()?.is_file(),
        "book is no longer a regular file"
    );
    Ok(file)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Seek;
    use std::os::unix::fs::symlink;
    use tempfile::tempdir;

    // Inject the same edit at every checkpoint in a warm scan. An error is safe,
    // as is publishing either side of the edit, provided a stable retry succeeds.
    fn edit_during_scan(
        prepare: impl Fn(&Path) -> Result<()>,
        edit: impl Fn(&Path) -> Result<()>,
        check: impl Fn(&Manifest),
    ) -> Result<()> {
        for at in 0.. {
            let root = tempdir()?;
            prepare(root.path())?;
            let mut catalog = Catalog::open(root.path(), Connection::open_in_memory()?)?;
            catalog.scan()?;
            let mut count = 0;
            let result = catalog.scan_with_progress(|_| {
                if count == at {
                    edit(root.path()).unwrap();
                }
                count += 1;
                Ok(())
            });
            if count <= at {
                result?;
                break;
            }
            if let Ok((manifest, _)) = result {
                check(&manifest);
            }
            check(&catalog.scan()?.0);
        }
        Ok(())
    }

    #[test]
    fn moving_between_shelves_during_a_scan_never_loses_or_duplicates_a_book() -> Result<()> {
        for (from, to) in [("a/book", "b/book"), ("b/book", "a/book")] {
            edit_during_scan(
                |root| {
                    fs::create_dir(root.join("a"))?;
                    fs::create_dir(root.join("b"))?;
                    fs::write(root.join(from), b"book")?;
                    Ok(())
                },
                |root| Ok(fs::rename(root.join(from), root.join(to))?),
                |manifest| assert_eq!(manifest.files.len(), 1),
            )?;
        }
        Ok(())
    }

    #[test]
    fn changing_both_copies_during_a_scan_cannot_publish_impossible_editions() -> Result<()> {
        // The two paths initially share a blob. Either one might be visited first.
        for (first, second) in [(0, 1), (1, 0)] {
            let names = ["a", "b"];
            edit_during_scan(
                |root| {
                    for name in names {
                        fs::write(root.join(name), b"old")?;
                    }
                    Ok(())
                },
                |root| {
                    fs::write(root.join(names[first]), b"updated")?;
                    fs::write(root.join(names[second]), b"updated")?;
                    Ok(())
                },
                |manifest| {
                    assert!(manifest.files[first].size >= manifest.files[second].size);
                },
            )?;
        }
        Ok(())
    }

    #[test]
    fn ignoring_then_removing_during_a_scan_never_authorizes_deletion() -> Result<()> {
        edit_during_scan(
            |root| {
                fs::create_dir(root.join("shelf"))?;
                fs::write(root.join("shelf/book"), b"book")?;
                fs::write(root.join(".synancignore"), b"other\n")?;
                Ok(())
            },
            |root| {
                fs::write(root.join(".synancignore"), b"shelf\n")?;
                fs::remove_file(root.join("shelf/book"))?;
                Ok(())
            },
            |manifest| {
                assert!(manifest.files.len() == 1 || manifest.ignored == ["shelf/book"]);
            },
        )
    }

    #[test]
    fn preview_compares_cached_content_without_publishing_changes() -> Result<()> {
        let workspace = tempdir()?;
        let root = workspace.path().join("Books");
        fs::create_dir(&root)?;
        for name in ["same", "changed", "old", "protected", "already gone"] {
            fs::write(root.join(name), b"first")?;
        }
        let db = workspace.path().join("catalog.sqlite");
        let mut catalog = Catalog::open(&root, Connection::open(&db)?)?;
        catalog.scan()?;
        fs::remove_file(root.join("already gone"))?;
        catalog.scan()?;
        let original = fs::read(&db)?;

        fs::create_dir(root.join("Series"))?;
        fs::rename(root.join("old"), root.join("Series/new"))?;
        fs::write(root.join("changed"), b"other")?;
        fs::write(root.join("same"), b"first")?;
        fs::write(root.join(".synancignore"), "protected\n")?;
        fs::remove_file(root.join("protected"))?;
        for _ in 0..2 {
            let preview = Catalog::preview(&root, &catalog.db, || Ok(()))?;
            assert_eq!(preview.files.len(), 3);
            assert_eq!(preview.added, ["Series/new"]);
            assert_eq!(preview.changed, ["changed"]);
            assert_eq!(preview.missing, ["old"]);
        }
        assert!(Catalog::preview(workspace.path(), &catalog.db, || Ok(())).is_err());
        fs::write(root.join(".synancignore"), [0xff])?;
        assert!(Catalog::preview(&root, &catalog.db, || Ok(())).is_err());
        assert!(fs::read(&db)? == original);
        fs::remove_file(root.join(".synancignore"))?;
        catalog.scan()?;
        let current = Catalog::preview(&root, &catalog.db, || Ok(()))?;
        assert!(
            current.added.is_empty() && current.changed.is_empty() && current.missing.is_empty()
        );
        Ok(())
    }

    #[test]
    fn hashes_cover_complete_chunks_and_a_partial_tail() -> Result<()> {
        let root = tempdir()?;
        let mut catalog = Catalog::open(root.path(), Connection::open_in_memory()?)?;
        let mut bytes = vec![1u8; 1024 * 1024];
        for tail in [0, 13] {
            bytes.extend(vec![2; tail]);
            fs::write(root.path().join("large"), &bytes)?;
            let (manifest, _) = catalog.scan()?;
            assert_eq!(
                manifest.files[0].sha256,
                format!("{:x}", Sha256::digest(&bytes))
            );
        }
        Ok(())
    }

    #[test]
    fn progress_counts_partial_reads_and_excludes_cached_files() -> Result<()> {
        let root = tempdir()?;
        let mut catalog = Catalog::open(root.path(), Connection::open_in_memory()?)?;
        let size = 2 * 1024 * 1024 + 7;
        File::create(root.path().join("first"))?.set_len(size)?;
        File::create(root.path().join("second"))?.set_len(size)?;
        let mut updates = Vec::new();
        catalog.scan_with_progress(|stats| {
            updates.push((stats.hashed_files, stats.hashed_bytes));
            Ok(())
        })?;
        assert!(
            updates
                .iter()
                .any(|&(files, bytes)| files == 1 && bytes > size && bytes < 2 * size)
        );
        assert!(updates.windows(2).all(|w| w[0].1 <= w[1].1));
        assert_eq!(updates.last(), Some(&(2, 2 * size)));

        catalog.scan_with_progress(|stats| {
            assert_eq!((stats.hashed_files, stats.hashed_bytes), (0, 0));
            Ok(())
        })?;
        Ok(())
    }

    #[test]
    fn a_preview_can_stop_mid_file() -> Result<()> {
        let mut probe = tempfile::tempfile()?;
        let size = 8 * 1024 * 1024;
        probe.set_len(size)?;
        let stamp = file_stamp(&probe.metadata()?);
        // Cloned descriptors share the read offset. Cancel as soon as a chunk has been read.
        let result = hash_file(probe.try_clone()?, "book", size, &stamp, |_| {
            ensure!((&probe).stream_position()? == 0, "cancelled");
            Ok(())
        });
        assert_eq!(result.unwrap_err().to_string(), "cancelled");
        assert!((1..size).contains(&probe.stream_position()?));
        Ok(())
    }

    #[test]
    fn one_addition_after_restart_reads_only_the_new_book() -> Result<()> {
        let workspace = tempdir()?;
        let root = workspace.path().join("Books");
        fs::create_dir_all(root.join("Author"))?;
        fs::write(root.join("Author/First.epub"), b"first")?;
        let db = workspace.path().join("catalog.sqlite");
        let mut catalog = Catalog::open(&root, Connection::open(&db)?)?;
        let (first, cold) = catalog.scan()?;
        assert_eq!(cold.hashed_files, 1);
        drop(catalog);

        fs::write(root.join("Second #2.epub"), b"second")?;
        let mut catalog = Catalog::open(&root, Connection::open(&db)?)?;
        let (second, warm) = catalog.scan()?;
        assert_eq!(second.library, first.library);
        assert_eq!((warm.hashed_files, warm.hashed_bytes), (1, 6));
        assert_eq!(second.files.len(), 2);
        assert_eq!(second.files[0].path, "Author/First.epub");
        let mut bytes = Vec::new();
        catalog
            .open_blob(&second.files[1].sha256)?
            .unwrap()
            .read_to_end(&mut bytes)?;
        assert_eq!(bytes, b"second");
        assert_eq!(catalog.scan()?.1.hashed_files, 0);
        Ok(())
    }

    #[test]
    fn rapid_same_size_rewrites_are_visible_on_the_next_scan() -> Result<()> {
        let dir = tempdir()?;
        let path = dir.path().join("book.epub");
        let mut catalog = Catalog::open(dir.path(), Connection::open_in_memory()?)?;
        for text in ["one", "two", "one", "two"] {
            fs::write(&path, text)?;
            let (manifest, _) = catalog.scan()?;
            let digest = format!("{:x}", Sha256::digest(text));
            assert_eq!(manifest.files[0].sha256, digest);
            let mut contents = String::new();
            catalog
                .open_blob(&digest)?
                .unwrap()
                .read_to_string(&mut contents)?;
            assert_eq!(contents, text);
            assert_eq!(catalog.scan()?.1.hashed_files, 0);
        }
        Ok(())
    }

    #[test]
    fn changed_and_removed_sources_do_not_serve_stale_bytes() -> Result<()> {
        let dir = tempdir()?;
        let path = dir.path().join("book.epub");
        fs::write(&path, b"first")?;
        let mut catalog = Catalog::open(dir.path(), Connection::open_in_memory()?)?;
        let hash = catalog.scan()?.0.files.pop().unwrap().sha256;
        fs::write(&path, b"other edition")?;
        assert!(catalog.open_blob(&hash).is_err());
        let changed = catalog.scan()?.0.files.pop().unwrap();
        assert_ne!(hash, changed.sha256);
        assert!(catalog.open_blob(&hash)?.is_none());
        fs::remove_file(path)?;
        assert!(catalog.scan()?.0.files.is_empty());
        assert!(catalog.open_blob(&changed.sha256)?.is_none());
        Ok(())
    }

    #[test]
    fn failed_scan_keeps_the_last_blob_index_and_rolls_back_new_digests() -> Result<()> {
        let dir = tempdir()?;
        let root = dir.path();
        fs::write(root.join("old.epub"), b"old")?;
        let mut catalog = Catalog::open(root, Connection::open_in_memory()?)?;
        let (first, _) = catalog.scan()?;
        let old_digest = &first.files[0].sha256;

        fs::remove_file(root.join("old.epub"))?;
        fs::write(root.join("new.epub"), b"new")?;
        // Missing names are processed only after all new files have been hashed.
        catalog.db.execute_batch(
            "CREATE TRIGGER fail_update BEFORE UPDATE ON digests
             BEGIN SELECT RAISE(ABORT, 'simulated write failure'); END;",
        )?;
        let failure = catalog.scan().err().expect("the trigger aborts the scan");
        assert!(failure.to_string().contains("simulated write failure"));
        assert!(catalog.open_blob(old_digest).is_err());
        let new_digest = format!("{:x}", Sha256::digest(b"new"));
        assert!(catalog.open_blob(&new_digest)?.is_none());

        catalog.db.execute_batch("DROP TRIGGER fail_update")?;
        let (next, stats) = catalog.scan()?;
        assert_eq!(stats.hashed_files, 1);
        assert_eq!(next.files[0].sha256, new_digest);
        assert!(catalog.open_blob(old_digest)?.is_none());
        Ok(())
    }

    #[test]
    fn a_replaced_root_cannot_publish_an_empty_library() -> Result<()> {
        let dir = tempdir()?;
        let root = dir.path().join("Books");
        fs::create_dir(&root)?;
        fs::write(root.join("first.epub"), b"first")?;
        let db = dir.path().join("catalog.sqlite");
        let mut catalog = Catalog::open(&root, Connection::open(&db)?)?;
        assert_eq!(catalog.scan()?.0.files.len(), 1);
        fs::rename(&root, dir.path().join("unmounted"))?;
        fs::create_dir(&root)?;
        assert!(catalog.scan().is_err());
        assert!(Catalog::open(&root, Connection::open(db)?).is_err());
        Ok(())
    }

    #[test]
    fn restarting_on_a_different_volume_rejects_a_reused_root_inode() -> Result<()> {
        let dir = tempdir()?;
        let root = dir.path().join("Books");
        fs::create_dir(&root)?;
        let db = dir.path().join("catalog.sqlite");
        let catalog = Catalog::open(&root, Connection::open(&db)?)?;
        let other_device = root.metadata()?.dev() ^ 1;
        catalog
            .db
            .execute("UPDATE library SET device = ?1", [other_device.to_string()])?;
        drop(catalog);
        assert!(Catalog::open(&root, Connection::open(&db)?).is_err());
        Ok(())
    }

    #[test]
    fn restarting_with_a_reused_inode_checks_the_directory_creation_time() -> Result<()> {
        let dir = tempdir()?;
        let root = dir.path().join("Books");
        fs::create_dir(&root)?;
        let db = dir.path().join("catalog.sqlite");
        let catalog = Catalog::open(&root, Connection::open(&db)?)?;
        catalog.db.execute("UPDATE library SET created = '1'", [])?;
        drop(catalog);
        assert!(Catalog::open(&root, Connection::open(&db)?).is_err());
        Ok(())
    }

    #[test]
    fn opening_an_older_catalog_preserves_the_library_id() -> Result<()> {
        let dir = tempdir()?;
        let db = Connection::open_in_memory()?;
        db.execute_batch(
            "CREATE TABLE library (slot INTEGER PRIMARY KEY, id TEXT, root BLOB, inode TEXT);",
        )?;
        let root = dir.path().canonicalize()?;
        db.execute(
            "INSERT INTO library VALUES (1, 'original', ?1, ?2)",
            params![
                root.as_os_str().as_encoded_bytes(),
                root.metadata()?.ino().to_string()
            ],
        )?;
        let catalog = Catalog::open(&root, db)?;
        assert_eq!(catalog.library, "original");
        let (device, created): (String, Option<String>) =
            catalog
                .db
                .query_row("SELECT device, created FROM library", [], |row| {
                    Ok((row.get(0)?, row.get(1)?))
                })?;
        assert_eq!(device, root.metadata()?.dev().to_string());
        assert_eq!(created.is_some(), root.metadata()?.created().is_ok());
        Ok(())
    }

    #[test]
    fn ignore_edits_protect_managed_copies_and_dotfiles_are_ordinary_files() -> Result<()> {
        let dir = tempdir()?;
        let root = dir.path().join("Books");
        fs::create_dir_all(root.join(".stversions"))?;
        fs::write(root.join(".stversions/old.epub"), b"old")?;
        fs::write(dir.path().join("outside"), b"outside")?;
        symlink(dir.path().join("outside"), root.join("link.epub"))?;
        let mut catalog = Catalog::open(&root, Connection::open_in_memory()?)?;
        let first = catalog.scan()?.0;
        assert_eq!(first.files.len(), 1);
        assert_eq!(first.files[0].path, ".stversions/old.epub");
        // The walk skips the entire directory, even with an exception for this file.
        fs::write(
            root.join(".synancignore"),
            ".stversions/\n!.stversions/old.epub\n.DS_Store\n",
        )?;
        let next = catalog.scan()?.0;
        assert!(next.files.is_empty());
        assert_eq!(next.ignored, [".stversions/old.epub"]);
        assert_eq!(catalog.scan()?.0.ignored, next.ignored);
        Ok(())
    }

    #[test]
    fn ignore_rules_cover_names_absent_during_an_intermediate_scan() -> Result<()> {
        let dir = tempdir()?;
        let path = dir.path().join("book.epub");
        fs::write(&path, b"book")?;
        let mut catalog = Catalog::open(dir.path(), Connection::open_in_memory()?)?;
        let digest = catalog.scan()?.0.files.pop().unwrap().sha256;
        fs::remove_file(&path)?;
        assert!(catalog.scan()?.0.ignored.is_empty());
        assert!(catalog.open_blob(&digest)?.is_none());
        fs::write(dir.path().join(".synancignore"), "*.epub\n")?;
        fs::write(&path, b"new edition")?;
        assert_eq!(catalog.scan()?.0.ignored, ["book.epub"]);
        assert!(catalog.open_blob(&digest)?.is_none());
        Ok(())
    }

    #[test]
    fn removed_root_book_is_still_managed_with_an_allowlist() -> Result<()> {
        let dir = tempdir()?;
        let path = dir.path().join("book.epub");
        fs::write(&path, b"book")?;
        fs::write(dir.path().join(".synancignore"), "*\n!*.epub\n")?;
        let mut catalog = Catalog::open(dir.path(), Connection::open_in_memory()?)?;
        assert_eq!(catalog.scan()?.0.files.len(), 1);
        fs::remove_file(path)?;
        assert!(catalog.scan()?.0.ignored.is_empty());
        Ok(())
    }
}
