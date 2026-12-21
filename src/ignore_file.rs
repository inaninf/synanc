use super::{Catalog, check_root, file_stamp, open_relative};
use anyhow::{Context, Result, ensure};
use ignore::gitignore::{Gitignore, GitignoreBuilder};
use rustix::fs::{CWD, Gid, RenameFlags, fchown, renameat_with};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::fs::{self, File, Permissions};
use std::io::{self, Read, Write};
use std::os::unix::fs::{MetadataExt, PermissionsExt};
use std::path::Path;
use tempfile::TempDir;
use unicode_normalization::UnicodeNormalization;

const NAME: &str = ".synancignore";
const EDIT_LIMIT: usize = 256 * 1024;

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct IgnoreFile {
    pub text: String,
    pub revision: String,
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

fn private_staging(parent: &Path) -> Result<TempDir> {
    let dir = tempfile::Builder::new()
        .permissions(Permissions::from_mode(0o700))
        .tempdir_in(parent)
        .context("creating a private directory for .synancignore")?;
    let metadata = dir.path().symlink_metadata()?;
    ensure!(
        metadata.is_dir()
            && metadata.mode() & 0o077 == 0
            && metadata.uid() == rustix::process::geteuid().as_raw(),
        "Cannot stage .synancignore privately on this volume. Use a text editor."
    );
    Ok(dir)
}

impl Catalog {
    fn open_ignore(&self) -> Result<Option<File>> {
        match fs::symlink_metadata(self.root.join(NAME)) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
            metadata => ensure!(metadata?.is_file(), ".synancignore must be a regular file"),
        }
        Ok(Some(open_relative(&self.directory, Path::new(NAME))?))
    }

    pub(super) fn load_ignore(&self) -> Result<Gitignore> {
        let Some(file) = self.open_ignore()? else {
            return Ok(Gitignore::empty());
        };
        parse(&io::read_to_string(file).context("reading .synancignore")?)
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

    /// Caller serializes dashboard writes under the installation lock. Recheck the revision
    /// just before replacement to catch edits made in another window or an external editor.
    pub fn save_ignore_file(&self, state: &Path, edit: &IgnoreFile) -> Result<()> {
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
        let scratch = private_staging(staging)?;
        let draft = scratch.path().join(NAME);
        let mut temp = File::create_new(&draft)?;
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
            replace_rules(&self.directory, scratch, file, &current.text)?;
        } else {
            renameat_with(CWD, &draft, &self.directory, NAME, RenameFlags::NOREPLACE)?;
        }
        Ok(())
    }
}

// External editors do not take the installation lock. Keep the displaced version if
// someone saved between the revision check and the exchange.
fn replace_rules(directory: &File, scratch: TempDir, old: File, expected: &str) -> Result<()> {
    let draft = scratch.path().join(NAME);
    let before = old.metadata()?;
    renameat_with(CWD, &draft, directory, NAME, RenameFlags::EXCHANGE).context(
        "exchanging .synancignore files, use a text editor if this volume lacks support",
    )?;
    let unchanged = draft.symlink_metadata().is_ok_and(|after| {
        after.dev() == before.dev()
            && after.ino() == before.ino()
            && io::read_to_string(old.take(EDIT_LIMIT as u64 + 1))
                .is_ok_and(|text| text == expected)
    });
    if !unchanged {
        let preserved = scratch.keep().join(NAME);
        anyhow::bail!(
            "Rules saved. Another edit arrived during the save and was preserved at {}",
            preserved.display()
        );
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn drafts_stay_private_under_a_shared_parent() -> Result<()> {
        let parent = tempfile::tempdir()?;
        fs::set_permissions(parent.path(), Permissions::from_mode(0o755))?;
        let scratch = private_staging(parent.path())?;
        assert_eq!(scratch.path().metadata()?.mode() & 0o777, 0o700);
        Ok(())
    }

    #[test]
    fn a_last_moment_external_save_is_preserved() -> Result<()> {
        let parent = tempfile::tempdir()?;
        let root = parent.path().join("Books");
        fs::create_dir(&root)?;
        let path = root.join(NAME);
        fs::write(&path, "original")?;
        let old = File::open(&path)?;
        let scratch = private_staging(parent.path())?;
        let displaced = scratch.path().join(NAME);
        fs::write(&displaced, "dashboard")?;
        let other = parent.path().join("external");
        fs::write(&other, "concurrent")?;
        fs::rename(other, &path)?;
        let error = replace_rules(&File::open(root)?, scratch, old, "original").unwrap_err();
        assert!(error.to_string().contains(displaced.to_str().unwrap()));
        assert_eq!(fs::read_to_string(displaced)?, "concurrent");
        assert_eq!(fs::read_to_string(path)?, "dashboard");
        Ok(())
    }
}
