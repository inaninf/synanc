use anyhow::{Result, ensure};
use std::fs::{self, File, Permissions};
use std::os::unix::fs::{MetadataExt, PermissionsExt};
use std::path::Path;
use std::process::{Command, Output};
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

    fn command(&self, args: &[&str]) -> Result<Output> {
        let home = self.root();
        Ok(Command::new(env!("CARGO_BIN_EXE_synanc"))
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
            .current_dir(home)
            .args(args)
            .output()?)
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
}

#[test]
fn update_and_removal_preserve_pairing_and_catalog() -> Result<()> {
    let fixture = Fixture::new()?;
    let home = fixture.root();
    let state = if cfg!(target_os = "macos") {
        home.join("Library/Application Support/synanc")
    } else {
        home.join(".local/state/synanc")
    };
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
    let original = fixture.success(&["pairing"])?;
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
    assert!(!fixture.command(&["pairing", "--rotate"])?.status.success());
    assert!(fixture.success(&["pairing"])? == original);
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
    assert!(fixture.success(&["pairing"])? == original);
    fixture.success(&args)?;
    assert!(fixture.success(&["pairing"])? == original);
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
