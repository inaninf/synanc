use anyhow::{Context, Result, ensure};
use ignore::gitignore::{Gitignore, GitignoreBuilder};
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

#[derive(Serialize)]
pub struct Manifest {
    pub version: u8,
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

#[derive(Default)]
pub struct ScanStats {
    pub hashed_files: usize,
    pub hashed_bytes: u64,
}

struct SourceFile {
    relative: PathBuf,
    stamp: String,
}

pub struct Catalog {
    root: PathBuf,
    directory: File,
    db: Connection,
    library: String,
    by_digest: HashMap<String, SourceFile>,
}

impl Catalog {
    pub fn open(root: &Path, mut db: Connection) -> Result<Self> {
        let root = root.canonicalize().context("opening library directory")?;
        let directory = File::open(&root)?;
        let metadata = directory.metadata()?;
        ensure!(metadata.is_dir(), "library must be a directory");
        let tx = db.transaction()?;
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
            if !tx
                .prepare("SELECT * FROM library")?
                .column_names()
                .contains(&column)
            {
                tx.execute(&format!("ALTER TABLE library ADD COLUMN {column} TEXT"), [])?;
            }
        }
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

    pub fn scan(&mut self) -> Result<(Manifest, ScanStats)> {
        let check_root = || -> Result<()> {
            let pinned = self.directory.metadata()?;
            let live = fs::symlink_metadata(&self.root)?;
            ensure!(
                (live.dev(), live.ino()) == (pinned.dev(), pinned.ino()),
                "library directory has moved or was unmounted"
            );
            Ok(())
        };
        check_root()?;
        let rules = load_ignore(&self.root, &self.directory)?;
        let tx = self.db.transaction()?;
        let mut previous = cached_digests(&tx)?;
        let mut paths = HashSet::new();
        let mut by_digest = HashMap::new();
        let mut files = Vec::new();
        let mut stats = ScanStats::default();
        let walker = WalkDir::new(&self.root)
            .follow_root_links(false)
            .into_iter()
            .filter_entry(|entry| {
                if entry.depth() == 0 {
                    return true;
                }
                let relative = entry.path().strip_prefix(&self.root).unwrap();
                let logical: String = relative.to_string_lossy().nfc().collect();
                logical != ".synancignore"
                    && !rules
                        .matched(logical, entry.file_type().is_dir())
                        .is_ignore()
            });
        for entry in walker {
            let entry = entry.context("reading library tree")?;
            if !entry.file_type().is_file() {
                continue;
            }
            let relative = entry.path().strip_prefix(&self.root)?;
            let logical: String = relative
                .to_str()
                .with_context(|| format!("non-UTF-8 library path: {}", relative.display()))?
                .nfc()
                .collect();
            ensure!(
                paths.insert(logical.clone()),
                "duplicate book path: {logical}"
            );
            let metadata = entry.metadata()?;
            let stamp = file_stamp(&metadata);
            let sha256 = match previous.remove(&logical) {
                Some((old_stamp, digest)) if old_stamp == stamp => digest,
                _ => {
                    let mut source = open_relative(&self.directory, relative)?;
                    ensure!(
                        file_stamp(&source.metadata()?) == stamp,
                        "file changed: {logical}"
                    );
                    let mut hash = Sha256::new();
                    let size = io::copy(&mut source, &mut hash)?;
                    ensure!(
                        size == metadata.len() && file_stamp(&source.metadata()?) == stamp,
                        "file changed while hashing: {logical}"
                    );
                    let digest = format!("{:x}", hash.finalize());
                    tx.execute(
                        "INSERT OR REPLACE INTO digests VALUES (?1, ?2, ?3)",
                        params![logical, stamp, digest],
                    )?;
                    stats.hashed_files += 1;
                    stats.hashed_bytes += size;
                    digest
                }
            };
            by_digest
                .entry(sha256.clone())
                .or_insert_with(|| SourceFile {
                    relative: relative.to_owned(),
                    stamp,
                });
            files.push(Entry {
                path: logical,
                size: metadata.len(),
                sha256,
            });
        }
        check_root()?;
        let mut ignored = Vec::new();
        // A reader can miss any number of scans. Keep published names so a later
        // ignore rule still protects copies on readers that were offline.
        for (absent, (stamp, _)) in previous {
            let path = Path::new(&absent);
            if path
                .ancestors()
                .take_while(|p| !p.as_os_str().is_empty())
                .any(|p| rules.matched(p, p != path).is_ignore())
            {
                ignored.push(absent);
            } else if !stamp.is_empty() {
                tx.execute(
                    "UPDATE digests SET stamp = '', sha256 = '' WHERE path = ?1",
                    [absent],
                )?;
            }
        }
        tx.commit()?;
        self.by_digest = by_digest;
        files.sort_unstable_by(|a, b| a.path.cmp(&b.path));
        Ok((
            Manifest {
                version: 1,
                library: self.library.clone(),
                files,
                ignored,
            },
            stats,
        ))
    }

    pub fn open_blob(&self, digest: &str) -> Result<Option<File>> {
        let Some(source) = self.by_digest.get(digest) else {
            return Ok(None);
        };
        let file = open_relative(&self.directory, &source.relative)?;
        ensure!(
            file_stamp(&file.metadata()?) == source.stamp,
            "book changed since scan"
        );
        Ok(Some(file))
    }
}

fn load_ignore(root: &Path, directory: &File) -> Result<Gitignore> {
    let name = Path::new(".synancignore");
    match fs::symlink_metadata(root.join(name)) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Gitignore::empty()),
        metadata => ensure!(metadata?.is_file(), ".synancignore must be a regular file"),
    }
    let mut text = String::new();
    open_relative(directory, name)?.read_to_string(&mut text)?;
    let mut rules = GitignoreBuilder::new("");
    for (i, line) in text.lines().enumerate() {
        rules
            .add_line(None, &line.nfc().collect::<String>())
            .with_context(|| format!(".synancignore line {}", i + 1))?;
    }
    Ok(rules.build()?)
}

fn cached_digests(tx: &Transaction<'_>) -> Result<HashMap<String, (String, String)>> {
    let mut query = tx.prepare("SELECT path, stamp, sha256 FROM digests")?;
    let rows = query.query_map([], |r| Ok((r.get(0)?, (r.get(1)?, r.get(2)?))))?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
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
        file = openat(&file, name, flags, Mode::empty())?.into();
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
    use std::io::Read;
    use std::os::unix::fs::symlink;
    use tempfile::tempdir;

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
        fs::write(root.join(".synancignore"), ".stversions/\n.DS_Store\n")?;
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
