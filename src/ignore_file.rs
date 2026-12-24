use super::{Catalog, ScanInput, check_root, file_stamp, open_relative};
use anyhow::{Context, Result, ensure};
use ignore::gitignore::{Gitignore, GitignoreBuilder};
use rustix::fs::{
    AtFlags, Gid, Mode, OFlags, RenameFlags, fchown, mkdirat, open, openat, renameat_with, unlinkat,
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::fs::{self, File, Permissions};
use std::io::{self, Read, Write};
use std::os::unix::fs::{MetadataExt, PermissionsExt};
use std::path::{Path, PathBuf};
use unicode_normalization::UnicodeNormalization;

const NAME: &str = ".synancignore";
const EDIT_LIMIT: usize = 256 * 1024;

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct IgnoreFile {
    pub text: String,
    pub revision: String,
}

#[derive(Debug, PartialEq)]
pub enum SaveOutcome {
    Saved,
    SavedWithBackup(PathBuf),
}

fn parse(text: &str) -> Result<Gitignore> {
    let mut rules = GitignoreBuilder::new("");
    for (i, line) in text.lines().enumerate() {
        rules
            .add_line(None, &line.nfc().collect::<String>())
            .with_context(|| format!(".synancignore line {}", i + 1))?;
    }
    Ok(rules.build()?)
}

fn check_size(size: usize) -> Result<()> {
    ensure!(
        size <= EDIT_LIMIT,
        "Edit .synancignore files over 256 KiB in a text editor."
    );
    Ok(())
}

struct Staging {
    parent: File,
    directory: File,
    path: PathBuf,
    remove_file: bool,
}

impl Staging {
    fn new(parent: &Path) -> Result<Self> {
        let flags = OFlags::DIRECTORY | OFlags::RDONLY | OFlags::CLOEXEC | OFlags::NOFOLLOW;
        let base = File::from(open(parent, flags, Mode::empty())?);
        let owner = rustix::process::geteuid().as_raw();
        let metadata = base.metadata()?;
        ensure!(
            metadata.uid() == owner && metadata.mode() & 0o022 == 0,
            "Cannot stage rules under a shared directory. Edit .synancignore in a text editor."
        );
        let random = getrandom::u64().map_err(|error| anyhow::anyhow!("{error}"))?;
        let name = format!(".synanc-{random:016x}");
        mkdirat(&base, &name, Mode::RWXU)
            .context("creating a private directory for .synancignore")?;
        let directory = match openat(&base, &name, flags, Mode::empty()) {
            Ok(fd) => File::from(fd),
            Err(error) => {
                let _ = unlinkat(&base, &name, AtFlags::REMOVEDIR);
                return Err(error.into());
            }
        };
        let scratch = Self {
            parent: base,
            directory,
            path: parent.join(name),
            remove_file: false,
        };
        let metadata = scratch.directory.metadata()?;
        ensure!(
            metadata.mode() & 0o077 == 0 && metadata.uid() == owner,
            "Cannot stage .synancignore privately on this volume. Use a text editor."
        );
        Ok(scratch)
    }

    fn create_draft(&mut self) -> Result<File> {
        let flags = OFlags::WRONLY | OFlags::CREATE | OFlags::EXCL | OFlags::CLOEXEC;
        let draft = openat(&self.directory, NAME, flags, Mode::RUSR | Mode::WUSR)?;
        self.remove_file = true;
        Ok(draft.into())
    }
}

impl Drop for Staging {
    fn drop(&mut self) {
        // Remove only our own file. Never recursively delete a replacement directory.
        if self.remove_file {
            let _ = unlinkat(&self.directory, NAME, AtFlags::empty());
        }
        if check_root(&self.path, &self.directory).is_ok() {
            let name = self.path.file_name().expect("staging directory has a name");
            let _ = unlinkat(&self.parent, name, AtFlags::REMOVEDIR);
        }
    }
}

impl Catalog {
    fn open_ignore(&self) -> Result<Option<File>> {
        match fs::symlink_metadata(self.root.join(NAME)) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
            metadata => ensure!(metadata?.is_file(), ".synancignore must be a regular file"),
        }
        Ok(Some(open_relative(&self.directory, Path::new(NAME))?))
    }

    pub(super) fn load_ignore(&self) -> Result<(Gitignore, Option<ScanInput>)> {
        let Some(file) = self.open_ignore()? else {
            return Ok((Gitignore::empty(), None));
        };
        let input = ScanInput::observe(Path::new(NAME), &file.metadata()?)?;
        let rules = parse(&io::read_to_string(file).context("reading .synancignore")?)?;
        Ok((rules, Some(input)))
    }

    /// Return the original text even when a malformed rule prevents scanning.
    pub fn ignore_file(&self) -> Result<IgnoreFile> {
        check_root(&self.root, &self.directory)?;
        let mut revision = Sha256::new();
        revision.update(self.library.as_bytes());
        let mut text = String::new();
        if let Some(file) = self.open_ignore()? {
            let metadata = file.metadata()?;
            ensure!(
                metadata.uid() == rustix::process::geteuid().as_raw()
                    && metadata.nlink() == 1
                    && metadata.mode() & 0o200 != 0,
                "Edit shared or read-only .synancignore files in a text editor."
            );
            file.take(EDIT_LIMIT as u64 + 1)
                .read_to_string(&mut text)
                .context("reading .synancignore")?;
            check_size(text.len())?;
            revision.update(file_stamp(&metadata));
            revision.update(text.as_bytes());
        }
        Ok(IgnoreFile {
            revision: format!("{:x}", revision.finalize()),
            text,
        })
    }

    /// Hold the installation lock while saving. An error leaves the draft uncommitted.
    /// Both success variants install the draft. If an external save races the exchange,
    /// report the backup path to the user so they can recover the displaced edit.
    pub fn save_ignore_file(&self, state: &Path, edit: &IgnoreFile) -> Result<SaveOutcome> {
        check_size(edit.text.len())?;
        parse(&edit.text)?;
        check_root(&self.root, &self.directory)?;
        // Never expose drafts to the scanner, even after an interrupted write.
        let device = self.directory.metadata()?.dev();
        let staging = if state.metadata()?.dev() == device {
            state
        } else {
            let parent = self
                .root
                .parent()
                .context("missing library parent directory")?;
            ensure!(
                parent.metadata()?.dev() == device,
                "Cannot stage the edit outside this mount. Edit .synancignore in a text editor."
            );
            parent
        };
        let mut scratch = Staging::new(staging)?;
        let mut temp = scratch.create_draft()?;
        temp.write_all(edit.text.as_bytes())?;
        let existing = self.open_ignore()?;
        if let Some(file) = &existing {
            let old = file.metadata()?;
            if temp.metadata()?.gid() != old.gid() {
                fchown(&temp, None, Some(Gid::from_raw(old.gid())))?;
            }
            temp.set_permissions(Permissions::from_mode(old.mode() & 0o777))?;
        } else {
            temp.set_permissions(Permissions::from_mode(0o600))?;
        }
        temp.sync_all()?;
        let current = self.ignore_file()?;
        ensure!(
            current.revision == edit.revision,
            ".synancignore changed on disk. Copy your edits and reopen the editor."
        );
        if let Some(file) = existing {
            return replace_rules(&self.directory, scratch, file, &current.text);
        }
        renameat_with(
            &scratch.directory,
            NAME,
            &self.directory,
            NAME,
            RenameFlags::NOREPLACE,
        )?;
        scratch.remove_file = false;
        Ok(SaveOutcome::Saved)
    }
}

// External editors do not take the installation lock. Keep the displaced version if
// someone saved between the revision check and the exchange.
fn replace_rules(
    directory: &File,
    mut scratch: Staging,
    old: File,
    expected: &str,
) -> Result<SaveOutcome> {
    let before = old.metadata()?;
    renameat_with(
        &scratch.directory,
        NAME,
        directory,
        NAME,
        RenameFlags::EXCHANGE,
    )
    .context("exchanging .synancignore files, use a text editor if this volume lacks support")?;
    scratch.remove_file = false;
    let unchanged = open_relative(&scratch.directory, Path::new(NAME))
        .and_then(|file| Ok(file.metadata()?))
        .is_ok_and(|after| {
            after.dev() == before.dev()
                && after.ino() == before.ino()
                && io::read_to_string(old.take(EDIT_LIMIT as u64 + 1))
                    .is_ok_and(|text| text == expected)
        });
    if unchanged {
        scratch.remove_file = true;
        Ok(SaveOutcome::Saved)
    } else {
        Ok(SaveOutcome::SavedWithBackup(scratch.path.join(NAME)))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn drafts_allow_shared_read_access_to_the_parent_but_reject_shared_writes() -> Result<()> {
        let parent = tempfile::tempdir()?;
        fs::set_permissions(parent.path(), Permissions::from_mode(0o755))?;
        let scratch = Staging::new(parent.path())?;
        assert_eq!(scratch.path.metadata()?.mode() & 0o777, 0o700);
        fs::set_permissions(parent.path(), Permissions::from_mode(0o777))?;
        assert!(Staging::new(parent.path()).is_err());
        Ok(())
    }

    #[test]
    fn replacement_of_the_staging_path_cannot_redirect_writes_or_cleanup() -> Result<()> {
        let parent = tempfile::tempdir()?;
        fs::set_permissions(parent.path(), Permissions::from_mode(0o700))?;
        let mut scratch = Staging::new(parent.path())?;
        let moved = parent.path().join("moved");
        fs::rename(&scratch.path, &moved)?;
        fs::create_dir(&scratch.path)?;
        let unrelated = scratch.path.join(NAME);
        fs::write(&unrelated, "unrelated")?;
        scratch.create_draft()?.write_all(b"draft")?;
        assert_eq!(fs::read_to_string(moved.join(NAME))?, "draft");
        drop(scratch);
        assert!(!moved.join(NAME).exists());
        assert_eq!(fs::read_to_string(unrelated)?, "unrelated");
        Ok(())
    }

    #[test]
    fn a_last_moment_external_save_is_preserved() -> Result<()> {
        let parent = tempfile::tempdir()?;
        fs::set_permissions(parent.path(), Permissions::from_mode(0o700))?;
        let root = parent.path().join("Books");
        fs::create_dir(&root)?;
        let path = root.join(NAME);
        fs::write(&path, "original")?;
        let old = File::open(&path)?;
        let mut scratch = Staging::new(parent.path())?;
        let displaced = scratch.path.join(NAME);
        scratch.create_draft()?.write_all(b"dashboard")?;
        let other = parent.path().join("external");
        fs::write(&other, "concurrent")?;
        fs::rename(other, &path)?;
        let result = replace_rules(&File::open(root)?, scratch, old, "original")?;
        assert_eq!(result, SaveOutcome::SavedWithBackup(displaced.clone()));
        assert_eq!(fs::read_to_string(displaced)?, "concurrent");
        assert_eq!(fs::read_to_string(path)?, "dashboard");
        Ok(())
    }
}
