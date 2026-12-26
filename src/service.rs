pub(crate) mod dashboard;
mod manager;
mod versions;

pub use versions::{LiveVersions, Report};

use crate::identity::{Identity, Pairing};
use crate::{default_state_dir, index_library, open_private_file, pairing};
use anyhow::{Context, Result, ensure};
use manager::{Job, Manager};
use rustix::fs::{Mode, OFlags, open};
use serde::{Deserialize, Serialize};
use std::env;
use std::fs::TryLockError;
use std::fs::{self, DirBuilder, File, Permissions};
use std::io::{self, Write};
use std::net::SocketAddr;
use std::os::unix::fs::{DirBuilderExt, MetadataExt, PermissionsExt};
use std::path::{Path, PathBuf};
use tempfile::NamedTempFile;

const CONFIG: &str = "service.json";
const BINARY: &str = "server";

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Settings {
    pub library: PathBuf,
    pub listen: SocketAddr,
}

pub fn private_directory(state: &Path) -> Result<()> {
    let metadata = fs::symlink_metadata(state)?;
    ensure!(
        metadata.is_dir()
            && metadata.uid() == rustix::process::geteuid().as_raw()
            && metadata.mode() & 0o077 == 0,
        "{} must be a private directory owned by the current user (mode 700)",
        state.display()
    );
    Ok(())
}

pub fn settings(state: &Path) -> Result<Settings> {
    private_directory(state)?;
    let path = state.join(CONFIG);
    let file = File::open(&path).with_context(|| format!("opening {}", path.display()))?;
    let config: Settings = serde_json::from_reader(file).context("reading service settings")?;
    ensure!(
        config.library.is_absolute(),
        "the service needs an absolute library path"
    );
    ensure!(config.listen.port() != 0, "choose a fixed service port");
    Ok(config)
}

// Install replaces the executable by atomic rename, even when its address is unchanged.
// Capture the running file before indexing, which can take longer than an update.
pub struct Executable(String);

impl Executable {
    fn at(path: impl AsRef<Path>) -> io::Result<Self> {
        let metadata = fs::metadata(path)?;
        Ok(Self(format!("{}:{}", metadata.dev(), metadata.ino())))
    }

    pub fn running() -> Result<Self> {
        #[cfg(target_os = "linux")]
        let path = Path::new("/proc/self/exe");
        #[cfg(target_os = "macos")]
        let path = env::current_exe()?;
        Self::at(path).context("identifying the running server")
    }
}

pub enum Readiness {
    Stopped,
    Ready,
    RestartRequired(SocketAddr),
}

fn open_status_file(path: &Path, access: OFlags) -> io::Result<File> {
    let flags = access | OFlags::NOFOLLOW | OFlags::CLOEXEC | OFlags::NONBLOCK;
    let file = File::from(open(path, flags, Mode::RUSR | Mode::WUSR)?);
    check_status_file(path, &file)?;
    Ok(file)
}

// A version report can reuse a descriptor long after startup. Check that
// the status path still names this file and no other name shares its bytes.
fn check_status_file(path: &Path, file: &File) -> io::Result<()> {
    let opened = file.metadata()?;
    let named = path.symlink_metadata()?;
    if !opened.is_file()
        || opened.nlink() != 1
        || (opened.dev(), opened.ino()) != (named.dev(), named.ino())
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("Refusing linked or replaced status file {}", path.display()),
        ));
    }
    Ok(())
}

pub fn mark_ready(state: &Path, address: SocketAddr, executable: &Executable) -> Result<File> {
    let mut file = open_status_file(&state.join("ready.lock"), OFlags::RDWR | OFlags::CREATE)
        .context("opening ready.lock")?;
    file.try_lock()
        .context("another managed server is running")?;
    file.set_len(0)?;
    let record = format!("{address} {}", executable.0);
    file.write_all(record.as_bytes())?;
    Ok(file)
}

pub fn readiness(state: &Path, configured: SocketAddr) -> Result<Readiness> {
    let file = match open_status_file(&state.join("ready.lock"), OFlags::RDONLY) {
        Ok(file) => file,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Readiness::Stopped),
        Err(e) => return Err(e.into()),
    };
    match file.try_lock_shared() {
        Ok(()) => return Ok(Readiness::Stopped),
        Err(TryLockError::WouldBlock) => {}
        Err(e) => return Err(e.into()),
    }
    let record = io::read_to_string(file)?;
    // mark_ready takes the lock before writing the address. A poll can land in between.
    if record.is_empty() {
        return Ok(Readiness::Stopped);
    }
    // Earlier servers wrote only the address. Still report where they are listening.
    let (address, running) = record.split_once(' ').unwrap_or((&record, ""));
    let address = address.parse().context("reading live server address")?;
    if address == configured
        && Executable::at(state.join(BINARY)).is_ok_and(|file| file.0 == running)
    {
        Ok(Readiness::Ready)
    } else {
        Ok(Readiness::RestartRequired(address))
    }
}

pub fn management_lock(state: &Path) -> Result<File> {
    private_directory(state)?;
    let file = open_private_file(&state.join("install.lock"))?;
    file.try_lock()
        .context("another service command is in progress")?;
    Ok(file)
}

fn write_file(path: &Path, bytes: &[u8]) -> Result<()> {
    let parent = path.parent().context("missing parent directory")?;
    fs::create_dir_all(parent)?;
    let mut temp = NamedTempFile::new_in(parent)?;
    temp.write_all(bytes)?;
    temp.as_file().sync_all()?;
    temp.persist(path)?;
    Ok(())
}

pub fn install(library: Option<PathBuf>, listen: Option<SocketAddr>) -> Result<()> {
    let state = default_state_dir()?;
    ensure!(state.is_absolute(), "the state directory must be absolute");
    DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(&state)?;
    let _lock = management_lock(&state)?;
    let _session = pairing::session_lock(&state)?;
    let existing = state.join(CONFIG).try_exists()?;
    let previous = if existing {
        Some(settings(&state)?)
    } else {
        None
    };
    let library = library
        .or_else(|| previous.as_ref().map(|old| old.library.clone()))
        .context("first install requires a library, e.g. synanc install ~/Books")?;
    let library = library
        .canonicalize()
        .context("opening library directory")?;
    ensure!(library.is_dir(), "library must be a directory");
    let listen = listen
        .or_else(|| previous.map(|old| old.listen))
        .unwrap_or(([0, 0, 0, 0], 8787).into());
    ensure!(listen.port() != 0, "choose a fixed service port");
    let config = Settings { library, listen };
    let json = serde_json::to_vec_pretty(&config)?;
    let manager = Manager::new(&state, Job::Reader)?;
    let binary = state.join(BINARY);
    if !existing {
        ensure!(
            !binary.try_exists()?,
            "refusing to replace {}",
            binary.display()
        );
    }
    manager.check_ownership(existing)?;
    let dashboard = dashboard::prepare_update(&state, listen)?;

    // Check the root binding and ignore rules before replacing a working server.
    // Index in the terminal so a large first scan isn't hidden behind a login job.
    let mut indexed = index_library(&state, &config.library, Pairing::Reuse)?;
    Identity::load(&mut indexed.identity, &state, Pairing::Reuse)?;
    drop(indexed);

    let mut next = NamedTempFile::new_in(&state)?;
    io::copy(&mut File::open(env::current_exe()?)?, &mut next)?;
    next.as_file()
        .set_permissions(Permissions::from_mode(0o700))?;
    next.as_file().sync_all()?;
    write_file(&state.join(CONFIG), &json)?;
    next.persist(&binary)?;
    manager.write_definition()?;
    // Keep both executable names current even if the first restart fails.
    if let Some(dashboard) = &dashboard {
        dashboard.write_definition()?;
    }
    manager
        .activate()
        .context("service files saved, rerun synanc install to retry activation")?;
    if let Some(dashboard) = dashboard {
        dashboard::activate(&dashboard)?;
    }
    println!(
        "Installed synanc for {} on {listen}.",
        config.library.display()
    );
    println!("Check readiness with 'synanc status', then run 'synanc pairing'.");
    Ok(())
}

pub fn status() -> Result<()> {
    let state = default_state_dir()?;
    let Some((config, readiness)) = inspect(&state)? else {
        println!("Not installed");
        return Ok(());
    };
    println!("Library: {}", config.library.display());
    println!("Configured address: {}", config.listen);
    if dashboard::enabled(&state)? {
        let dashboard = dashboard::Profile::load(&state)?;
        println!("Local dashboard: https://{}/", dashboard.address());
    }
    match readiness {
        Readiness::Ready => println!("Ready"),
        Readiness::RestartRequired(address) => {
            println!(
                "Still serving on {address} with an earlier installation. Rerun 'synanc install'."
            );
        }
        Readiness::Stopped => {
            println!("Not ready (starting or stopped)");
            Manager::new(&state, Job::Reader)?.diagnostics(&state);
        }
    }
    Ok(())
}

pub fn inspect(state: &Path) -> Result<Option<(Settings, Readiness)>> {
    if !state.join(CONFIG).try_exists()? {
        return Ok(None);
    }
    let config = settings(state)?;
    let live = readiness(state, config.listen)?;
    Ok(Some((config, live)))
}

fn installed(state: &Path) -> Result<(Manager, File)> {
    ensure!(
        state.join(CONFIG).try_exists()?,
        "run 'synanc install <library>' first"
    );
    let lock = management_lock(state)?;
    let manager = Manager::new(state, Job::Reader)?;
    ensure!(
        manager.path.try_exists()?,
        "missing login job, rerun synanc install"
    );
    manager.check_ownership(true)?;
    Ok((manager, lock))
}

pub fn start(state: &Path) -> Result<()> {
    let (manager, _lock) = installed(state)?;
    manager.start()
}

pub fn stop(state: &Path) -> Result<()> {
    let (manager, _lock) = installed(state)?;
    let _session = pairing::session_lock(state)?;
    manager.stop()
}

pub fn uninstall() -> Result<()> {
    let state = default_state_dir()?;
    let (manager, _lock) = installed(&state)?;
    let _session = pairing::session_lock(&state)?;
    dashboard::disable(&state)?;
    manager.remove()?;
    for path in [state.join(BINARY), state.join(CONFIG)] {
        if path.try_exists()? {
            fs::remove_file(&path).with_context(|| format!("removing {}", path.display()))?;
        }
    }
    manager.reload()?;
    println!("Removed the service. Books, pairing and catalog are unchanged.");
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;

    #[test]
    fn linked_status_files_cannot_overwrite_books_at_startup() -> Result<()> {
        let _guard = crate::TEST_DESCRIPTORS.blocking_lock();
        let address = "127.0.0.1:8787".parse()?;
        let executable = Executable::running()?;
        for hard_link in [false, true] {
            let dir = tempfile::tempdir()?;
            let state = dir.path().join("state");
            fs::create_dir(&state)?;
            let first = dir.path().join("first.epub");
            let second = dir.path().join("second.epub");
            for (book, name) in [(&first, "ready.lock"), (&second, "versions.lock")] {
                fs::write(book, "original")?;
                if hard_link {
                    fs::hard_link(book, state.join(name))?;
                } else {
                    symlink(book, state.join(name))?;
                }
            }

            let ready = mark_ready(&state, address, &executable);
            let versions = LiveVersions::start(&state);
            assert_eq!(fs::read(&first)?, b"original");
            assert!(ready.is_err());
            assert!(readiness(&state, address).is_err());
            versions.observe(Some("1.2.0"));
            assert_eq!(fs::read(&second)?, b"original");
            assert!(LiveVersions::read(&state).is_none());

            fs::remove_file(state.join("ready.lock"))?;
            fs::remove_file(state.join("versions.lock"))?;
            let _ready = mark_ready(&state, address, &executable)?;
            versions.observe(Some("1.2.0"));
            assert!(LiveVersions::read(&state).is_some());
        }
        Ok(())
    }
}
