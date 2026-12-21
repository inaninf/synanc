use anyhow::Result;
use std::fs::{self, Permissions};
use std::os::unix::fs::PermissionsExt;
use std::process::{Command, Stdio};
use std::time::Duration;
use tempfile::tempdir;
use tokio::io::{AsyncBufReadExt, BufReader};
use tokio::time::timeout;

#[tokio::test]
async fn publisher_stops_on_normal_shutdown_and_abrupt_owner_death() -> Result<()> {
    let bin = tempdir()?;
    // No real service discovery. Holding stderr open makes a surviving publisher observable.
    for name in ["avahi-publish-service", "dns-sd"] {
        let script = bin.path().join(name);
        fs::write(
            &script,
            "#!/bin/sh\necho publishing >&2\nexec /bin/sleep 15\n",
        )?;
        fs::set_permissions(script, Permissions::from_mode(0o700))?;
    }

    for abrupt in [false, true] {
        let mut helper = tokio::process::Command::new(env!("CARGO_BIN_EXE_synanc"));
        helper
            .env_clear()
            .env("PATH", bin.path())
            .args(["run-discovery", "0.0.0.0:8787", "51234", "Study"])
            .stderr(Stdio::piped())
            .kill_on_drop(true);
        let mut owner = if abrupt {
            // A separate process holds the only writer and cannot run cleanup on SIGKILL.
            let mut owner = Command::new("/bin/sleep")
                .arg("15")
                .stdout(Stdio::piped())
                .spawn()?;
            helper.stdin(owner.stdout.take().unwrap());
            Some(owner)
        } else {
            helper.stdin(Stdio::piped());
            None
        };

        let mut child = helper.spawn()?;
        let mut lines = BufReader::new(child.stderr.take().unwrap()).lines();
        let limit = Duration::from_secs(3);
        let started = timeout(limit, lines.next_line()).await;
        if let Some(owner) = &mut owner {
            owner.kill()?;
            owner.wait()?;
        }
        assert_eq!(started??.as_deref(), Some("publishing"));
        assert!(timeout(limit, child.wait()).await??.success());
        assert_eq!(timeout(limit, lines.next_line()).await??, None);
    }
    Ok(())
}
