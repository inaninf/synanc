mod manager;

use crate::identity::{Identity, Pairing};
use crate::{default_state_dir, index_library, open_private_file};
use anyhow::{Context, Result, ensure};
use manager::Manager;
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

fn private_directory(state: &Path) -> Result<()> {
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

// Settings can change before the supervisor replaces the running process.
// Only trust this address while the server holds the lock.
pub fn mark_ready(state: &Path, address: SocketAddr) -> Result<File> {
    let mut file = open_private_file(&state.join("ready.lock"))?;
    file.try_lock()
        .context("another managed server is running")?;
    file.set_len(0)?;
    file.write_all(address.to_string().as_bytes())?;
    Ok(file)
}

pub fn live_address(state: &Path) -> Result<Option<SocketAddr>> {
    let file = match File::open(state.join("ready.lock")) {
        Ok(file) => file,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(e.into()),
    };
    match file.try_lock_shared() {
        Ok(()) => Ok(None),
        Err(TryLockError::WouldBlock) => {
            let address = io::read_to_string(file)?
                .parse()
                .context("reading live server address")?;
            Ok(Some(address))
        }
        Err(e) => Err(e.into()),
    }
}

fn management_lock(state: &Path) -> Result<File> {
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
    let manager = Manager::new(&state)?;
    let binary = state.join(BINARY);
    if !existing {
        ensure!(
            !binary.try_exists()?,
            "refusing to replace {}",
            binary.display()
        );
    }
    manager.check_ownership(existing)?;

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
    write_file(&manager.path, &manager.definition)?;
    manager
        .activate()
        .context("service files saved, rerun synanc install to retry activation")?;
    println!(
        "Installed synanc for {} on {listen}.",
        config.library.display()
    );
    println!("Check readiness with 'synanc status', then run 'synanc pairing'.");
    Ok(())
}

pub fn status() -> Result<()> {
    let state = default_state_dir()?;
    if !state.join(CONFIG).try_exists()? {
        println!("Not installed");
        return Ok(());
    }
    let config = settings(&state)?;
    println!("Library: {}", config.library.display());
    println!("Configured address: {}", config.listen);
    match live_address(&state)? {
        Some(address) if address == config.listen => println!("Ready"),
        Some(address) => {
            println!("Still serving on {address}. Rerun 'synanc install' to apply the change.");
        }
        None => {
            println!("Not ready (starting or stopped)");
            Manager::new(&state)?.diagnostics(&state);
        }
    }
    Ok(())
}

fn installed() -> Result<(Manager, File)> {
    let state = default_state_dir()?;
    ensure!(
        state.join(CONFIG).try_exists()?,
        "run 'synanc install <library>' first"
    );
    let lock = management_lock(&state)?;
    let manager = Manager::new(&state)?;
    ensure!(
        manager.path.try_exists()?,
        "missing login job, rerun synanc install"
    );
    manager.check_ownership(true)?;
    Ok((manager, lock))
}

pub fn start() -> Result<()> {
    let (manager, _lock) = installed()?;
    manager.start()?;
    println!("Start requested. Check readiness with 'synanc status'.");
    Ok(())
}

pub fn stop() -> Result<()> {
    let (manager, _lock) = installed()?;
    manager.stop()?;
    println!("Stopped until the next login or 'synanc start'.");
    Ok(())
}

pub fn uninstall() -> Result<()> {
    let state = default_state_dir()?;
    let (manager, _lock) = installed()?;
    manager.disable()?;
    for path in [manager.path.clone(), state.join(BINARY), state.join(CONFIG)] {
        if path.try_exists()? {
            fs::remove_file(&path).with_context(|| format!("removing {}", path.display()))?;
        }
    }
    manager.reload()?;
    println!("Removed the service. Books, pairing and catalog are unchanged.");
    Ok(())
}
