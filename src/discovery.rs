use std::net::SocketAddr;
use std::process::{Command, Stdio};
use tokio::process::Child;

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

fn publisher(listen: SocketAddr, pairing_port: u16, hostname: Option<&str>) -> Command {
    let name = match hostname {
        Some(label) if label.len() <= 53 => format!("synanc on {label}"),
        _ => "synanc".to_owned(),
    };
    let port = listen.port().to_string();
    let pairing = format!("pair={pairing_port}");
    #[cfg(target_os = "macos")]
    {
        let mut command = Command::new("dns-sd");
        command.args(["-R", &name, SERVICE, "local.", &port, &pairing]);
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
        command.args(["--domain=local", &name, SERVICE, &port, &pairing]);
        command
    }
}

pub fn advertise(listen: SocketAddr, pairing_port: u16) -> Option<Child> {
    let hostname = hostname();
    #[cfg(target_os = "macos")]
    if listen.ip().is_unspecified()
        && let Some(label) = &hostname
    {
        eprintln!("Pairing address: {label}.local:{pairing_port}");
    }
    let command = publisher(listen, pairing_port, hostname.as_deref());
    match tokio::process::Command::from(command)
        .stdout(Stdio::null())
        .kill_on_drop(true)
        .spawn()
    {
        Ok(child) => Some(child),
        Err(e) => {
            eprintln!("Discovery unavailable ({e}). Enter the pairing address manually.");
            None
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_publish_the_address_and_service_name() {
        let command = publisher(([0, 0, 0, 0], 9832).into(), 51357, Some("Study"));
        let args: Vec<_> = command.get_args().collect();
        #[cfg(target_os = "linux")]
        assert_eq!(
            args,
            [
                "--domain=local",
                "synanc on Study",
                SERVICE,
                "9832",
                "pair=51357"
            ]
        );
        #[cfg(target_os = "macos")]
        assert_eq!(
            args,
            [
                "-R",
                "synanc on Study",
                SERVICE,
                "local.",
                "9832",
                "pair=51357",
                "host=Study.local"
            ]
        );
    }
}
