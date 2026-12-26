#[path = "service/dashboard.rs"]
mod dashboard;
#[path = "service/pinned.rs"]
mod pinned;

use anyhow::{Result, ensure};
use std::fs::{self, File, Permissions};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::os::unix::fs::{MetadataExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Output, Stdio};
use std::time::{Duration, Instant};
use tempfile::{TempDir, tempdir};

struct Fixture {
    home: TempDir,
}

impl Fixture {
    fn new() -> Result<Self> {
        let home = tempdir()?;
        let bin = home.path().join("bin");
        fs::create_dir(&bin)?;
        // No access to the account's service manager. Record only this command's arguments.
        for name in ["systemctl", "launchctl"] {
            let script = bin.join(name);
            fs::write(
                &script,
                "#!/bin/sh\necho \"$@\" >> \"$HOME/actions\"\n\
                if [ \"$1\" = print ]; then exit 0; fi\n\
                if [ -e \"$HOME/fail\" ]; then exit 1; fi\n",
            )?;
            fs::set_permissions(script, Permissions::from_mode(0o700))?;
        }
        fs::create_dir(home.path().join("Reader's books & notes"))?;
        fs::write(home.path().join("Reader's books & notes/Book"), "book")?;
        Ok(Self { home })
    }

    fn root(&self) -> &Path {
        self.home.path()
    }

    fn state(&self) -> PathBuf {
        if cfg!(target_os = "macos") {
            self.root().join("Library/Application Support/synanc")
        } else {
            self.root().join(".local/state/synanc")
        }
    }

    fn process(&self) -> Result<Command> {
        let home = self.root();
        let mut command = Command::new(env!("CARGO_BIN_EXE_synanc"));
        command
            .env_clear()
            .env("HOME", home)
            .env(
                "PATH",
                std::env::join_paths([
                    home.join("bin"),
                    Path::new("/usr/bin").to_owned(),
                    Path::new("/bin").to_owned(),
                ])?,
            )
            .current_dir(home);
        Ok(command)
    }

    fn command(&self, args: &[&str]) -> Result<Output> {
        Ok(self.process()?.args(args).output()?)
    }

    fn success(&self, args: &[&str]) -> Result<String> {
        let output = self.command(args)?;
        ensure!(
            output.status.success(),
            "{args:?}: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        Ok(String::from_utf8(output.stdout)?)
    }

    fn start_installed(&self) -> Result<Running> {
        let program = if cfg!(target_os = "macos") {
            "synanc server"
        } else {
            "server"
        };
        let child = Command::new(self.state().join(program))
            .arg("run-service")
            .arg(self.state())
            .env_clear()
            .env("HOME", self.root())
            .stdin(Stdio::null())
            .spawn()?;
        let mut running = Running(child);
        let deadline = Instant::now() + Duration::from_secs(5);
        while Instant::now() < deadline {
            ensure!(
                running.0.try_wait()?.is_none(),
                "server exited during startup"
            );
            if self
                .success(&["status"])?
                .lines()
                .any(|line| line == "Ready")
            {
                return Ok(running);
            }
            std::thread::sleep(Duration::from_millis(20));
        }
        anyhow::bail!("installed server did not become ready")
    }
}

struct Running(Child);

impl Drop for Running {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

#[test]
fn first_install_needs_no_system_openssl_config() -> Result<()> {
    let fixture = Fixture::new()?;
    // A fresh installation must supply the X.509 extensions that rustls needs
    // even when the host has no certificate request defaults.
    let output = fixture
        .process()?
        .env("OPENSSL_CONF", fixture.root().join("missing.cnf"))
        .args(["install", "Reader's books & notes"])
        .output()?;
    ensure!(
        output.status.success(),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
    let original = fixture.success(&["pairing", "--print-only"])?;
    fixture.success(&["install"])?;
    assert!(fixture.success(&["pairing", "--print-only"])? == original);
    Ok(())
}

#[test]
fn update_and_removal_preserve_pairing_and_catalog() -> Result<()> {
    let fixture = Fixture::new()?;
    let home = fixture.root();
    let state = fixture.state();
    let unit = if cfg!(target_os = "macos") {
        home.join("Library/LaunchAgents/dev.synanc.server.plist")
    } else {
        home.join(".config/systemd/user/synanc.service")
    };
    let binary = state.join("server");
    let config = state.join("service.json");
    let args = [
        "install",
        "Reader's books & notes",
        "--listen",
        "127.0.0.1:9876",
    ];
    let output = fixture.success(&args)?;
    let stopped = fixture.command(&["pairing"])?;
    assert!(!stopped.status.success() && stopped.stdout.is_empty());
    let original = fixture.success(&["pairing", "--print-only"])?;
    assert_eq!(original.trim().len(), 64);
    assert!(!output.contains(original.trim()));
    assert!(!fs::read_to_string(&unit)?.contains(original.trim()));
    assert_eq!(binary.metadata()?.mode() & 0o777, 0o700);
    assert_eq!(state.metadata()?.mode() & 0o077, 0);
    let settings = fs::read(&config)?;
    let before = binary.metadata()?.ino();
    fs::create_dir(home.join("unrelated"))?;
    assert!(!fixture.command(&["install", "unrelated"])?.status.success());
    assert_eq!(binary.metadata()?.ino(), before);
    assert_eq!(fs::read(&config)?, settings);
    let update = fixture.command(&["install"])?;
    assert!(update.status.success());
    assert!(String::from_utf8_lossy(&update.stderr).contains("hashed 0 (0 bytes)"));
    assert_ne!(binary.metadata()?.ino(), before);
    assert_eq!(fs::read(&config)?, settings);
    assert!(fixture.success(&["status"])?.contains("127.0.0.1:9876"));
    fixture.success(&["stop"])?;
    fixture.success(&["start"])?;
    let actions = fs::read_to_string(home.join("actions"))?;
    assert_eq!(
        actions
            .matches(if cfg!(target_os = "macos") {
                "kickstart"
            } else {
                "--user restart synanc.service"
            })
            .count(),
        if cfg!(target_os = "macos") { 3 } else { 2 }
    );
    let legacy = File::create(state.join("server.lock"))?;
    legacy.lock_shared()?;
    assert!(
        !fixture
            .command(&["pairing", "--rotate", "--print-only"])?
            .status
            .success()
    );
    assert!(fixture.success(&["pairing", "--print-only"])? == original);
    drop(legacy);
    fs::write(home.join("fail"), "")?;
    assert!(!fixture.command(&["uninstall"])?.status.success());
    assert!(unit.exists() && binary.exists() && config.exists());
    fs::remove_file(home.join("fail"))?;
    fixture.success(&["uninstall"])?;
    assert!(!unit.exists() && !binary.exists() && !config.exists());
    assert_eq!(
        fs::read_to_string(home.join("Reader's books & notes/Book"))?,
        "book"
    );
    assert!(fixture.success(&["pairing", "--print-only"])? == original);
    fixture.success(&args)?;
    assert!(fixture.success(&["pairing", "--print-only"])? == original);
    Ok(())
}

#[test]
fn failed_restart_cannot_hide_a_live_wildcard_listener() -> Result<()> {
    let fixture = Fixture::new()?;
    fixture.success(&["install", "Reader's books & notes"])?;
    // Stand in for the running server without opening a port on the test machine.
    let mut live = File::create(fixture.state().join("ready.lock"))?;
    live.lock()?;
    write!(live, "0.0.0.0:8787")?;
    let before = fixture.success(&["status"])?;
    // A legacy address-only record cannot identify the running executable.
    assert!(before.contains("Still serving on 0.0.0.0:8787") && !before.contains("Ready"));

    fs::write(fixture.root().join("fail"), "")?;
    let update = fixture.command(&["install", "--listen", "127.0.0.1:9876"])?;
    assert!(!update.status.success());
    let after = fixture.success(&["status"])?;
    assert!(after.contains("127.0.0.1:9876"));
    assert!(after.contains("Still serving on 0.0.0.0:8787"));
    assert!(!after.contains("Ready"));
    drop(live);
    assert!(fixture.success(&["status"])?.contains("Not ready"));
    Ok(())
}

#[test]
fn same_address_update_requires_the_new_executable_to_start() -> Result<()> {
    let fixture = Fixture::new()?;
    let address = TcpListener::bind("127.0.0.1:0")?.local_addr()?.to_string();
    fixture.success(&["install", "Reader's books & notes", "--listen", &address])?;
    let old = fixture.start_installed()?;
    let original = fixture.success(&["pairing", "--print-only"])?;
    fs::write(fixture.root().join("fail"), "")?;
    assert!(!fixture.command(&["install"])?.status.success());
    let status = fixture.success(&["status"])?;
    assert!(
        status.contains(&format!("Still serving on {address}")),
        "{status}"
    );
    assert!(!status.contains("Ready"));
    let pairing = fixture.command(&["pairing", "--rotate"])?;
    assert!(!pairing.status.success() && pairing.stdout.is_empty());
    assert!(fixture.success(&["pairing", "--print-only"])? == original);
    drop(old);
    fs::remove_file(fixture.root().join("fail"))?;
    fixture.success(&["install"])?;
    let _updated = fixture.start_installed()?;
    Ok(())
}

#[test]
fn refuse_to_overwrite_an_unrelated_job() -> Result<()> {
    let fixture = Fixture::new()?;
    let home = fixture.root();
    let unit = if cfg!(target_os = "macos") {
        home.join("Library/LaunchAgents/dev.synanc.server.plist")
    } else {
        home.join(".config/systemd/user/synanc.service")
    };
    fs::create_dir_all(unit.parent().unwrap())?;
    fs::write(&unit, "existing job")?;
    assert!(
        !fixture
            .command(&["install", "Reader's books & notes"])?
            .status
            .success()
    );
    assert_eq!(fs::read_to_string(unit)?, "existing job");
    assert!(!home.join("actions").exists());
    Ok(())
}
