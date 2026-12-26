use super::{BINARY, write_file};
use anyhow::{Context, Result, ensure};
use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;

pub(super) struct Manager {
    pub path: PathBuf,
    definition: Vec<u8>,
    kind: Supervisor,
}

enum Supervisor {
    #[cfg(any(test, target_os = "macos"))]
    Launchd {
        domain: String,
        target: String,
        executable: PathBuf,
        legacy_definition: Vec<u8>,
    },
    #[cfg(any(test, target_os = "linux"))]
    Systemd { unit: &'static str },
}

#[derive(Clone, Copy)]
pub(super) enum Job {
    Reader,
    Dashboard,
}

impl Job {
    fn command(self) -> &'static str {
        match self {
            Self::Reader => "run-service",
            Self::Dashboard => "run-dashboard",
        }
    }
}

fn run(command: &mut Command) -> Result<()> {
    let status = command
        .status()
        .with_context(|| format!("running {command:?}"))?;
    ensure!(status.success(), "{command:?} failed with {status}");
    Ok(())
}

#[cfg(any(test, target_os = "linux"))]
fn systemctl() -> Command {
    let mut command = Command::new("systemctl");
    command.arg("--user");
    command
}

#[cfg(any(test, target_os = "macos"))]
fn check_new_name(executable: &Path) -> Result<()> {
    use std::os::unix::fs::MetadataExt;

    let alias = match executable.symlink_metadata() {
        Ok(file) => file,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(()),
        Err(e) => return Err(e.into()),
    };
    let server = executable.with_file_name(BINARY).symlink_metadata();
    ensure!(
        alias.is_file() && server.is_ok_and(|s| (s.dev(), s.ino()) == (alias.dev(), alias.ino())),
        "refusing to replace {}",
        executable.display()
    );
    Ok(())
}

impl Manager {
    pub fn new(state: &Path, job: Job) -> Result<Self> {
        let home = PathBuf::from(env::var_os("HOME").context("missing HOME for user service")?);
        ensure!(home.is_absolute(), "HOME must be absolute");
        #[cfg(target_os = "macos")]
        {
            Self::launchd(&home, state, job)
        }
        #[cfg(target_os = "linux")]
        {
            let config = env::var_os("XDG_CONFIG_HOME")
                .map(PathBuf::from)
                .unwrap_or_else(|| home.join(".config"));
            Self::systemd(&config, state, job)
        }
    }

    #[cfg(any(test, target_os = "macos"))]
    fn launchd(home: &Path, state: &Path, job: Job) -> Result<Self> {
        ensure!(state.to_str().is_some(), "service path must be UTF-8");
        let (label, name, log) = match job {
            Job::Reader => ("dev.synanc.server", "synanc server", "service.log"),
            Job::Dashboard => ("dev.synanc.dashboard", "synanc dashboard", "dashboard.log"),
        };
        let executable = state.join(name);
        let domain = format!("gui/{}", rustix::process::getuid().as_raw());
        let target = format!("{domain}/{label}");
        let mut job = serde_json::json!({
            "Label": label,
            "ProgramArguments": [executable, job.command(), state],
            "RunAtLoad": true,
            "KeepAlive": true,
            "ThrottleInterval": 15,
            "Umask": 0o077,
            "StandardErrorPath": state.join(log),
        });
        let mut definition = Vec::new();
        plist::to_writer_xml(&mut definition, &job)?;
        // Earlier installations used the same executable name for both jobs.
        // Only accept that exact previous definition when upgrading in place.
        job["ProgramArguments"][0] = serde_json::json!(state.join(BINARY));
        let mut legacy_definition = Vec::new();
        plist::to_writer_xml(&mut legacy_definition, &job)?;
        Ok(Self {
            path: home
                .join("Library/LaunchAgents")
                .join(format!("{label}.plist")),
            definition,
            kind: Supervisor::Launchd {
                domain,
                target,
                executable,
                legacy_definition,
            },
        })
    }

    #[cfg(any(test, target_os = "linux"))]
    fn systemd(config: &Path, state: &Path, job: Job) -> Result<Self> {
        ensure!(config.is_absolute(), "XDG_CONFIG_HOME must be absolute");
        // ':' disables environment expansion. Unit specifiers still expand.
        fn argument(path: &Path) -> Result<String> {
            let s = path.to_str().context("service path must be UTF-8")?;
            ensure!(
                !s.contains(char::is_control),
                "control character in service path"
            );
            Ok(s.replace('\\', "\\\\")
                .replace('"', "\\\"")
                .replace('%', "%%"))
        }
        let (name, description) = match job {
            Job::Reader => ("synanc.service", "synanc book server"),
            Job::Dashboard => ("synanc-dashboard.service", "synanc local dashboard"),
        };
        let command = job.command();
        let executable = argument(&state.join(BINARY))?;
        let state = argument(state)?;
        let unit = format!(
            "[Unit]\nDescription={description}\n\n\
             [Service]\nType=exec\nExecStart=:\"{executable}\" {command} \"{state}\"\n\
             UMask=0077\nNoNewPrivileges=yes\nRestart=on-failure\nRestartSec=15\n\n\
             [Install]\nWantedBy=default.target\n"
        );
        Ok(Self {
            path: config.join("systemd/user").join(name),
            definition: unit.into_bytes(),
            kind: Supervisor::Systemd { unit: name },
        })
    }

    pub fn check_ownership(&self, installed: bool) -> Result<()> {
        let foreign = || {
            anyhow::anyhow!(
                "refusing to replace a different service definition at {}",
                self.path.display()
            )
        };
        let existing = match self.path.symlink_metadata() {
            Ok(metadata) if installed && metadata.is_file() => Some(fs::read(&self.path)?),
            Ok(_) => return Err(foreign()),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => None,
            Err(e) => return Err(e.into()),
        };
        if existing.as_ref() == Some(&self.definition) {
            return Ok(());
        }
        match &self.kind {
            #[cfg(any(test, target_os = "macos"))]
            Supervisor::Launchd {
                executable,
                legacy_definition,
                ..
            } => {
                if existing
                    .as_ref()
                    .is_some_and(|bytes| bytes != legacy_definition)
                {
                    return Err(foreign());
                }
                // An old or missing plist doesn't establish ownership of the
                // new name. A retry may already have created the hard link.
                check_new_name(executable)
            }
            #[cfg(any(test, target_os = "linux"))]
            Supervisor::Systemd { .. } => {
                if existing.is_none() {
                    Ok(())
                } else {
                    Err(foreign())
                }
            }
        }
    }

    pub fn write_definition(&self) -> Result<()> {
        match &self.kind {
            #[cfg(any(test, target_os = "macos"))]
            Supervisor::Launchd { executable, .. } => {
                // System Settings uses the executable's filename. Refresh the hard
                // link atomically because each install replaces the server inode.
                let state = executable.parent().context("missing service directory")?;
                let staging = tempfile::tempdir_in(state)?;
                let next = staging.path().join(BINARY);
                fs::hard_link(state.join(BINARY), &next)?;
                fs::rename(next, executable)?;
            }
            #[cfg(any(test, target_os = "linux"))]
            Supervisor::Systemd { .. } => {}
        }
        write_file(&self.path, &self.definition)
    }

    // Reissuing a browser code should also repair a failed enable, without
    // stopping a dashboard that may be pairing a reader or scanning books.
    pub fn ensure_enabled(&self) -> Result<()> {
        match &self.kind {
            #[cfg(any(test, target_os = "macos"))]
            Supervisor::Launchd { .. } => self.start(),
            #[cfg(any(test, target_os = "linux"))]
            Supervisor::Systemd { unit } => run(systemctl().args(["enable", "--now", unit])),
        }
    }

    pub fn activate(&self) -> Result<()> {
        match &self.kind {
            #[cfg(any(test, target_os = "macos"))]
            Supervisor::Launchd { .. } => {
                self.stop()?;
                self.start()
            }
            #[cfg(any(test, target_os = "linux"))]
            Supervisor::Systemd { unit } => {
                self.reload()?;
                run(systemctl().args(["enable", unit]))?;
                run(systemctl().args(["restart", unit]))
            }
        }
    }

    pub fn start(&self) -> Result<()> {
        match &self.kind {
            #[cfg(any(test, target_os = "macos"))]
            Supervisor::Launchd { domain, target, .. } => {
                if !Self::loaded(target)? {
                    run(Command::new("launchctl")
                        .args(["bootstrap", domain])
                        .arg(&self.path))?;
                }
                run(Command::new("launchctl").args(["kickstart", target]))
            }
            #[cfg(any(test, target_os = "linux"))]
            Supervisor::Systemd { unit } => run(systemctl().args(["start", unit])),
        }
    }

    #[cfg(any(test, target_os = "macos"))]
    fn loaded(target: &str) -> Result<bool> {
        let output = Command::new("launchctl").args(["print", target]).output()?;
        // Only a missing service (ENOSERVICE) makes bootout unnecessary.
        match output.status.code() {
            Some(0) => Ok(true),
            Some(113) => Ok(false),
            _ => anyhow::bail!(
                "launchctl print {target} failed ({}): {}",
                output.status,
                String::from_utf8_lossy(&output.stderr).trim()
            ),
        }
    }

    pub fn stop(&self) -> Result<()> {
        match &self.kind {
            #[cfg(any(test, target_os = "macos"))]
            Supervisor::Launchd { target, .. } => {
                if Self::loaded(target)? {
                    run(Command::new("launchctl").args(["bootout", target]))?;
                }
                Ok(())
            }
            #[cfg(any(test, target_os = "linux"))]
            Supervisor::Systemd { unit } => run(systemctl().args(["stop", unit])),
        }
    }

    pub fn remove(&self) -> Result<()> {
        let registered = self.path.try_exists()?;
        match &self.kind {
            #[cfg(any(test, target_os = "macos"))]
            Supervisor::Launchd { executable, .. } => {
                if registered {
                    self.stop()?;
                }
                if executable.try_exists()? {
                    fs::remove_file(executable)?;
                }
            }
            #[cfg(any(test, target_os = "linux"))]
            Supervisor::Systemd { unit } => {
                if registered {
                    run(systemctl().args(["disable", "--now", unit]))?;
                }
            }
        }
        if registered {
            fs::remove_file(&self.path)?;
        }
        Ok(())
    }

    pub fn reload(&self) -> Result<()> {
        #[cfg(any(test, target_os = "linux"))]
        if matches!(self.kind, Supervisor::Systemd { .. }) {
            run(systemctl().arg("daemon-reload"))?;
        }
        Ok(())
    }

    pub fn diagnostics(&self, _state: &Path) {
        match self.kind {
            #[cfg(any(test, target_os = "macos"))]
            Supervisor::Launchd { .. } => {
                println!("Check {}", _state.join("service.log").display())
            }
            #[cfg(any(test, target_os = "linux"))]
            Supervisor::Systemd { unit } => println!("Check 'journalctl --user -u {unit}'"),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn launch_agent_uses_literal_paths_and_no_credentials() -> Result<()> {
        let home = Path::new("/Users/Books & Notes");
        let state = home.join("Library/Application Support/synanc");
        let manager = Manager::launchd(home, &state, Job::Reader)?;
        let data = plist::Value::from_reader_xml(manager.definition.as_slice())?;
        let job = data.as_dictionary().unwrap();
        assert_eq!(job["Label"].as_string(), Some("dev.synanc.server"));
        assert_eq!(job["RunAtLoad"].as_boolean(), Some(true));
        assert_eq!(job["KeepAlive"].as_boolean(), Some(true));
        let args: Vec<_> = job["ProgramArguments"]
            .as_array()
            .unwrap()
            .iter()
            .map(|arg| arg.as_string().unwrap())
            .collect();
        assert_eq!(
            args,
            [
                state.join("synanc server").to_str().unwrap(),
                "run-service",
                state.to_str().unwrap()
            ]
        );
        assert_eq!(
            job["StandardErrorPath"].as_string(),
            state.join("service.log").to_str()
        );
        assert_eq!(
            manager.path,
            home.join("Library/LaunchAgents/dev.synanc.server.plist")
        );
        Ok(())
    }

    #[test]
    fn dashboard_has_its_own_login_job_on_both_platforms() -> Result<()> {
        let home = Path::new("/Users/Books & Notes");
        let state = home.join("private");
        let mac = Manager::launchd(home, &state, Job::Dashboard)?;
        let job = plist::Value::from_reader_xml(mac.definition.as_slice())?;
        let fields = job.as_dictionary().unwrap();
        assert!(
            mac.path
                .ends_with("Library/LaunchAgents/dev.synanc.dashboard.plist")
        );
        assert_eq!(fields["Label"].as_string(), Some("dev.synanc.dashboard"));
        let args = fields["ProgramArguments"].as_array().unwrap();
        assert_eq!(args[0].as_string(), state.join("synanc dashboard").to_str());
        assert_eq!(args[1].as_string(), Some("run-dashboard"));
        assert_eq!(args[2].as_string(), state.to_str());
        assert_eq!(
            fields["StandardErrorPath"].as_string(),
            state.join("dashboard.log").to_str()
        );

        let linux = Manager::systemd(home, &state, Job::Dashboard)?;
        assert!(
            linux
                .path
                .ends_with("systemd/user/synanc-dashboard.service")
        );
        let unit = String::from_utf8(linux.definition)?;
        assert!(unit.contains(
            r#""/Users/Books & Notes/private/server" run-dashboard "/Users/Books & Notes/private""#
        ));
        Ok(())
    }

    #[test]
    fn launch_agents_upgrade_in_place_and_follow_binary_replacements() -> Result<()> {
        use std::os::unix::fs::MetadataExt;

        let home = tempfile::tempdir()?;
        let state = home.path().join("Library/Application Support/synanc");
        fs::create_dir_all(&state)?;
        let binary = state.join("server");
        fs::write(&binary, "first")?;
        let jobs = [
            (Job::Reader, "synanc server"),
            (Job::Dashboard, "synanc dashboard"),
        ];
        for (job, name) in jobs {
            let manager = Manager::launchd(home.path(), &state, job)?;
            // Recreate the prior release's plist at the same path.
            let xml = std::str::from_utf8(&manager.definition)?;
            let legacy = xml.replace(&format!("/{name}</string>"), "/server</string>");
            assert_ne!(legacy, xml);
            write_file(&manager.path, legacy.as_bytes())?;
            assert!(manager.check_ownership(false).is_err());
            manager.check_ownership(true)?;
            let alias = state.join(name);
            fs::write(&alias, "unrelated")?;
            assert!(manager.check_ownership(true).is_err());
            assert_eq!(fs::read_to_string(&alias)?, "unrelated");
            fs::remove_file(&alias)?;

            // A previous attempt stopped after creating the link.
            fs::hard_link(&binary, &alias)?;
            manager.check_ownership(true)?;
            manager.write_definition()?;
            assert_eq!(fs::read(&manager.path)?, manager.definition);
        }

        write_file(&binary, b"second")?;
        for (job, name) in jobs {
            let manager = Manager::launchd(home.path(), &state, job)?;
            manager.check_ownership(true)?;
            manager.write_definition()?;
            let alias = state.join(name);
            assert_eq!(alias.symlink_metadata()?.ino(), binary.metadata()?.ino());
            assert_eq!(fs::read_to_string(alias)?, "second");
        }
        assert_eq!(
            fs::read_dir(home.path().join("Library/LaunchAgents"))?.count(),
            2
        );
        Ok(())
    }

    #[test]
    fn systemd_treats_paths_as_literal_arguments() -> Result<()> {
        let config = Path::new("/home/reader/.config");
        let state = Path::new("/home/reader/Books %n \"$HOME\"");
        let manager = Manager::systemd(config, state, Job::Reader)?;
        let unit = String::from_utf8(manager.definition)?;
        assert!(unit.contains(r#"ExecStart=:"/home/reader/Books %%n \"$HOME\"/server" run-service "/home/reader/Books %%n \"$HOME\"""#));
        assert!(
            Manager::systemd(config, Path::new("/home/reader/\nExecStart=x"), Job::Reader).is_err()
        );
        Ok(())
    }
}
