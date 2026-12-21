use crate::service;
use anyhow::{Context, Result};
use std::io::{self, Write};
use std::net::SocketAddr;
use std::os::unix::process::CommandExt;
use std::path::Path;
use std::process::Command;

const SERVICE: &str = "_synanc._tcp";

fn hostname() -> Option<String> {
    #[cfg(target_os = "macos")]
    let output = Command::new("scutil")
        .args(["--get", "LocalHostName"])
        .output()
        .ok()?;
    #[cfg(target_os = "linux")]
    let output = Command::new("hostname").arg("-s").output().ok()?;
    if !output.status.success() {
        return None;
    }
    let name = std::str::from_utf8(&output.stdout).ok()?.trim();
    if name.is_empty()
        || name.len() > 63
        || name.starts_with('-')
        || name.ends_with('-')
        || !name.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
    {
        return None;
    }
    Some(name.to_owned())
}

fn publisher(listen: SocketAddr, hostname: Option<&str>) -> Command {
    let name = match hostname {
        Some(label) if label.len() <= 53 => format!("synanc on {label}"),
        _ => "synanc".to_owned(),
    };
    let port = listen.port().to_string();
    #[cfg(target_os = "macos")]
    {
        let mut command = Command::new("dns-sd");
        command.args(["-R", &name, SERVICE, "local.", &port]);
        if listen.ip().is_unspecified()
            && let Some(label) = hostname
        {
            command.arg(format!("host={label}.local"));
        }
        command
    }
    #[cfg(target_os = "linux")]
    {
        let mut command = Command::new("avahi-publish-service");
        command.args(["--domain=local", &name, SERVICE, &port]);
        command
    }
}

pub fn advertise(state: &Path) -> Result<()> {
    let Some(listen) = service::live_address(state)? else {
        eprintln!("No installed server is ready. Use the laptop address for manual pairing.");
        return Ok(());
    };
    if listen != service::settings(state)?.listen {
        eprintln!("The server is still on {listen}. Check 'synanc status' before advertising.");
        return Ok(());
    }
    if !listen.is_ipv4() || listen.ip().is_loopback() {
        eprintln!("Browsing needs a non-loopback IPv4 listener.");
        return Ok(());
    }
    let hostname = hostname();
    #[cfg(target_os = "macos")]
    if listen.ip().is_unspecified()
        && let Some(label) = &hostname
    {
        eprintln!("Laptop address: {label}.local:{}", listen.port());
    }
    eprintln!(
        "Choose Browse on the reader. Press Ctrl-C to stop advertising. The server will keep running."
    );
    io::stdout().flush()?;
    // Replace this process so the publisher cannot outlive the pairing command.
    let mut command = publisher(listen, hostname.as_deref());
    let error = command.exec();
    Err(error).with_context(|| format!("running {}", command.get_program().to_string_lossy()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_publish_the_address_and_service_name() {
        let command = publisher(([0, 0, 0, 0], 9832).into(), Some("Study"));
        let args: Vec<_> = command.get_args().collect();
        #[cfg(target_os = "linux")]
        assert_eq!(args, ["--domain=local", "synanc on Study", SERVICE, "9832"]);
        #[cfg(target_os = "macos")]
        assert_eq!(
            args,
            [
                "-R",
                "synanc on Study",
                SERVICE,
                "local.",
                "9832",
                "host=Study.local"
            ]
        );
    }
}
