use super::*;
use anyhow::Context;
use rustls::pki_types::{CertificateDer, PrivateKeyDer, pem::PemObject};
use rustls::{
    ClientConfig, ClientConnection, RootCertStore, ServerConfig, ServerConnection, StreamOwned,
};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::sync::Arc;

fn job(fixture: &Fixture) -> PathBuf {
    if cfg!(target_os = "macos") {
        fixture
            .root()
            .join("Library/LaunchAgents/dev.synanc.dashboard.plist")
    } else {
        fixture
            .root()
            .join(".config/systemd/user/synanc-dashboard.service")
    }
}

fn browser_code(output: &str) -> Result<&str> {
    output
        .lines()
        .find(|s| s.starts_with("One-time browser code"))
        .and_then(|s| s.split_once(": "))
        .map(|(_, code)| code)
        .context("missing browser code")
}

struct Pinned {
    _service: Running,
    address: SocketAddr,
    tls: Arc<ClientConfig>,
}

impl Pinned {
    fn connected(fixture: &Fixture) -> Result<(Self, String)> {
        let (ui, code) = Self::setup(fixture)?;
        let access: Value = serde_json::from_str(&ui.post("authorize", &code, 200)?)?;
        let token = access["token"].as_str().context("missing browser token")?;
        Ok((ui, token.to_owned()))
    }

    fn setup(fixture: &Fixture) -> Result<(Self, String)> {
        let mut setup = Running(
            fixture
                .process()?
                .args(["ui", "--pin", "--no-open"])
                .stdout(Stdio::piped())
                .spawn()?,
        );
        let deadline = Instant::now() + Duration::from_secs(5);
        while !job(fixture).exists() {
            ensure!(
                setup.0.try_wait()?.is_none() && Instant::now() < deadline,
                "setup failed"
            );
            std::thread::sleep(Duration::from_millis(10));
        }
        let dashboard = Self::launch(fixture)?;
        let mut out = String::new();
        setup.0.stdout.take().unwrap().read_to_string(&mut out)?;
        ensure!(setup.0.wait()?.success());
        let url = format!("https://{}/", dashboard.address);
        ensure!(out.lines().next() == Some(url.as_str()));
        Ok((dashboard, browser_code(&out)?.to_owned()))
    }

    fn launch(fixture: &Fixture) -> Result<Self> {
        let state = fixture.state();
        let profile = state.join("dashboard.json");
        assert_eq!(profile.metadata()?.mode() & 0o077, 0);
        let settings: Value = serde_json::from_slice(&fs::read(profile)?)?;
        let address = ([127, 0, 0, 1], settings["port"].as_u64().unwrap() as u16).into();
        let mut roots = RootCertStore::empty();
        roots.add(CertificateDer::from_pem_slice(
            settings["certificate"].as_str().unwrap().as_bytes(),
        )?)?;
        let tls = Arc::new(
            ClientConfig::builder()
                .with_root_certificates(roots)
                .with_no_client_auth(),
        );
        let mut command = fixture.process()?;
        // A login job may not inherit a shell override of XDG_STATE_HOME.
        command
            .env("XDG_STATE_HOME", fixture.root().join("other"))
            .arg("run-dashboard")
            .arg(&state);
        let service = Running(command.spawn()?);
        Ok(Self {
            _service: service,
            address,
            tls,
        })
    }

    fn post(&self, path: &str, key: &str, status: u16) -> Result<String> {
        let host = self.address.to_string();
        let headers =
            format!("Host: {host}\r\nOrigin: https://{host}\r\nAuthorization: Bearer {key}\r\n");
        self.request(path, &headers, status)
    }

    fn connect(&self) -> Result<StreamOwned<ClientConnection, TcpStream>> {
        let tls = ClientConnection::new(self.tls.clone(), self.address.ip().into())?;
        let socket = TcpStream::connect(self.address)?;
        socket.set_read_timeout(Some(Duration::from_secs(5)))?;
        Ok(StreamOwned::new(tls, socket))
    }

    fn request(&self, path: &str, headers: &str, status: u16) -> Result<String> {
        let mut stream = self.connect()?;
        write!(
            stream,
            "POST /api/{path} HTTP/1.1\r\n{headers}Content-Length: 0\r\nConnection: close\r\n\r\n"
        )?;
        let mut response = String::new();
        stream.read_to_string(&mut response)?;
        ensure!(
            response.starts_with(&format!("HTTP/1.1 {status} ")),
            "unexpected status for {path}"
        );
        let (head, body) = response.split_once("\r\n\r\n").unwrap();
        assert!(head.contains("cache-control: no-store"));
        assert!(!head.contains("set-cookie") && !head.contains("access-control-allow-origin"));
        Ok(body.to_owned())
    }
}

#[test]
fn a_code_authorizes_one_browser_independently_of_the_reader() -> Result<()> {
    let fixture = Fixture::new()?;
    fixture.success(&["install", "Reader's books & notes"])?;
    assert!(!job(&fixture).exists());
    let reader = fixture.success(&["pairing", "--print-only"])?;
    let (ui, code) = Pinned::setup(&fixture)?;
    ui.post("status", &code, 401)?;
    ui.post("authorize", reader.trim(), 401)?;
    let host = ui.address.to_string();
    for (path, credential) in [("authorize", code.as_str()), ("stop", reader.trim())] {
        for headers in [
            format!("Host: {host}\r\nOrigin: http://{host}\r\n"),
            format!("Host: other.example\r\nOrigin: https://{host}\r\n"),
            format!("Host: {host}\r\nOrigin: null\r\n"),
            format!("Host: {host}\r\nOrigin: https://{host}\r\nOrigin: https://{host}\r\n"),
        ] {
            ui.request(
                path,
                &format!("{headers}Authorization: Bearer {credential}\r\n"),
                403,
            )?;
        }
    }
    let body = ui.post("authorize", &code, 200)?;
    let access: Value = serde_json::from_str(&body)?;
    let token = access["token"].as_str().unwrap();
    ui.post("authorize", &code, 401)?;
    ui.post("status", reader.trim(), 401)?;
    ui.post("stop", "", 401)?;
    assert!(ui.post("status", token, 200)?.contains("waiting"));
    let file = fs::read_to_string(fixture.state().join("dashboard-access.json"))?;
    assert!(!file.contains(token) && !file.contains(&code));
    let before = fs::read_to_string(fixture.root().join("actions"))?;
    let setup = fixture.success(&["ui", "--pin", "--no-open"])?;
    let commands = fs::read_to_string(fixture.root().join("actions"))?;
    let additional = commands.strip_prefix(&before).unwrap();
    assert!(!additional.contains("bootout") && !additional.contains("restart"));
    let replacement = browser_code(&setup)?;
    ui.post("status", token, 200)?;
    let next: Value = serde_json::from_str(&ui.post("authorize", replacement, 200)?)?;
    ui.post("status", token, 401)?;
    let current = next["token"].as_str().unwrap();
    ui.post("status", current, 200)?;
    fixture.success(&["ui", "--revoke"])?;
    ui.post("status", current, 401)?;
    assert_eq!(reader, fixture.success(&["pairing", "--print-only"])?);
    Ok(())
}

#[test]
fn issuing_a_code_against_an_older_job_preserves_the_working_browser() -> Result<()> {
    let fixture = Fixture::new()?;
    fixture.success(&["install", "Reader's books & notes"])?;
    let (ui, token) = Pinned::connected(&fixture)?;
    let address = ui.address;
    drop(ui);

    // After a failed update the old job can still have the correct certificate
    // and a working grant, but no support for the new credential format.
    let state = fixture.state();
    let path = state.join("dashboard-access.json");
    let digest: [u8; 32] = Sha256::digest(token.as_bytes()).into();
    let previous = serde_json::to_vec(&serde_json::json!({"browser": digest, "offer": null}))?;
    fs::write(&path, &previous)?;
    let profile: Value = serde_json::from_slice(&fs::read(state.join("dashboard.json"))?)?;
    let cert = CertificateDer::from_pem_slice(profile["certificate"].as_str().unwrap().as_bytes())?;
    let key = PrivateKeyDer::from_pem_slice(profile["key"].as_str().unwrap().as_bytes())?;
    let tls = ServerConfig::builder()
        .with_no_client_auth()
        .with_single_cert(vec![cert], key)?;
    let listener = TcpListener::bind(address)?;
    let old = std::thread::spawn(move || -> Result<()> {
        let (socket, _) = listener.accept()?;
        socket.set_read_timeout(Some(Duration::from_secs(5)))?;
        let mut stream = StreamOwned::new(ServerConnection::new(Arc::new(tls))?, socket);
        let mut request = String::new();
        BufReader::new(&mut stream).read_line(&mut request)?;
        ensure!(request.starts_with("HEAD "));
        stream.write_all(b"HTTP/1.1 405 Method Not Allowed\r\nConnection: close\r\n\r\n")?;
        Ok(())
    });
    let result = fixture.command(&["ui", "--pin", "--no-open"])?;
    let served = old.join().unwrap();
    ensure!(!result.status.success() && result.stdout.is_empty());
    served?;
    assert!(String::from_utf8_lossy(&result.stderr).contains("synanc install"));
    assert!(fs::read(path)? == previous);
    Ok(())
}

#[test]
fn revoking_a_browser_during_upload_prevents_the_pending_edit() -> Result<()> {
    let fixture = Fixture::new()?;
    let library = "Reader's books & notes";
    fixture.success(&["install", library])?;
    let (ui, token) = Pinned::connected(&fixture)?;
    let mut rules: Value = serde_json::from_str(&ui.post("rules", &token, 200)?)?;
    rules["text"] = "*.epub\n".into();
    let body = rules.to_string();

    // Wait until the server accepts the headers, then revoke before
    // the browser finishes submitting the edit.
    let host = ui.address;
    let mut stream = ui.connect()?;
    write!(
        stream,
        "POST /api/save-rules HTTP/1.1\r\nHost: {host}\r\nOrigin: https://{host}\r\n\
         Authorization: Bearer {token}\r\nContent-Type: application/json\r\n\
         Expect: 100-continue\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        body.len()
    )?;
    const CONTINUE: &[u8] = b"HTTP/1.1 100 Continue\r\n\r\n";
    let mut ack = [0; CONTINUE.len()];
    stream.read_exact(&mut ack)?;
    assert_eq!(&ack, CONTINUE);
    fixture.success(&["ui", "--revoke"])?;
    stream.write_all(body.as_bytes())?;
    let mut response = String::new();
    stream.read_to_string(&mut response)?;
    assert!(!fixture.root().join(library).join(".synancignore").exists());
    assert!(response.starts_with("HTTP/1.1 401 "));
    Ok(())
}

#[test]
fn dashboard_survives_updates_and_refuses_another_listener() -> Result<()> {
    let fixture = Fixture::new()?;
    fixture.success(&["install", "Reader's books & notes"])?;
    let (ui, code) = Pinned::setup(&fixture)?;
    let url = fixture.success(&["ui", "--no-open"])?;
    let access: Value = serde_json::from_str(&ui.post("authorize", &code, 200)?)?;
    let token = access["token"].as_str().unwrap();
    let address = ui.address;
    drop(ui);
    let other = TcpListener::bind(address)?;
    let fake = std::thread::spawn(move || -> Result<()> {
        let (mut client, _) = other.accept()?;
        let mut hello = [0; 16];
        client.read_exact(&mut hello)?;
        ensure!(hello[0] == 22, "expected a TLS handshake");
        Ok(())
    });
    let failed = fixture.command(&["ui", "--pin", "--no-open"])?;
    ensure!(failed.stdout.is_empty() && !failed.status.success());
    fake.join().unwrap()?;

    fixture.success(&["install"])?;
    if cfg!(target_os = "macos") {
        let state = fixture.state();
        for name in ["synanc server", "synanc dashboard"] {
            assert_eq!(
                state.join(name).metadata()?.ino(),
                state.join("server").metadata()?.ino()
            );
        }
    }
    let ui = Pinned::launch(&fixture)?;
    assert_eq!(url, fixture.success(&["ui", "--no-open"])?);
    ui.post("status", token, 200)?;
    fixture.success(&["stop"])?;
    ui.post("start", token, 200)?;
    ui.post("stop", token, 200)?;
    let commands = fs::read_to_string(fixture.root().join("actions"))?;
    let restarts = if cfg!(target_os = "macos") {
        "bootout gui/"
    } else {
        "restart synanc-dashboard.service"
    };
    assert!(commands.matches(restarts).count() >= 2);
    fixture.success(&["ui", "--unpin"])?;
    assert!(!job(&fixture).exists());
    assert!(!fixture.state().join("synanc dashboard").exists());
    assert!(!fixture.state().join("dashboard.json").exists());
    ui.post("status", token, 401)?;
    assert!(fixture.state().join("service.json").exists());
    drop(ui);
    let (ui, _) = Pinned::setup(&fixture)?;
    fixture.success(&["uninstall"])?;
    assert!(!job(&fixture).exists());
    assert!(!fixture.state().join("synanc server").exists());
    assert!(!fixture.state().join("synanc dashboard").exists());
    assert!(!fixture.state().join("dashboard-access.json").exists());
    assert!(!fixture.state().join("dashboard.json").exists());
    drop(ui);
    Ok(())
}

#[test]
fn a_missing_login_job_does_not_leave_a_stale_dashboard_executable() -> Result<()> {
    let fixture = Fixture::new()?;
    fixture.success(&["install", "Reader's books & notes"])?;
    let (ui, _) = Pinned::setup(&fixture)?;
    drop(ui);
    fs::remove_file(job(&fixture))?;
    fixture.success(&["ui", "--unpin"])?;
    assert!(!fixture.state().join("synanc dashboard").exists());
    fixture.success(&["install"])?;
    Pinned::setup(&fixture)?;
    Ok(())
}

#[test]
fn removing_a_dashboard_with_a_missing_profile_retires_the_live_browser() -> Result<()> {
    for remove in [&["ui", "--unpin"][..], &["uninstall"][..]] {
        let fixture = Fixture::new()?;
        fixture.success(&["install", "Reader's books & notes"])?;
        let (ui, token) = Pinned::connected(&fixture)?;
        ui.post("status", &token, 200)?;

        // The running process has loaded its key already. Losing the file
        // must not let that process continue accepting the browser's key.
        fs::remove_file(fixture.state().join("dashboard.json"))?;
        fixture.success(remove)?;
        ui.post("status", &token, 401)?;
        assert!(!fixture.state().join("dashboard-access.json").exists());
        assert!(!job(&fixture).exists());
    }
    Ok(())
}

#[test]
fn upgrading_keeps_an_existing_browser_and_binds_subsequent_codes() -> Result<()> {
    let fixture = Fixture::new()?;
    fixture.success(&["install", "Reader's books & notes"])?;
    let (ui, token) = Pinned::connected(&fixture)?;

    // Recreate the access file written by the initial dashboard release.
    let path = fixture.state().join("dashboard-access.json");
    let digest: [u8; 32] = Sha256::digest(token.as_bytes()).into();
    let record = serde_json::json!({"browser": digest, "offer": null});
    fs::write(&path, serde_json::to_vec(&record)?)?;
    drop(ui);
    fixture.success(&["install"])?;
    let ui = Pinned::launch(&fixture)?;
    fixture.success(&["ui", "--no-open"])?;
    ui.post("status", &token, 200)?;
    let setup = fixture.success(&["ui", "--pin", "--no-open"])?;
    ui.post("status", &token, 200)?;
    // The original release ignores unknown fields, including the dashboard
    // identity. It must see neither a usable code nor a browser credential.
    let check_legacy_access_is_empty = || -> Result<()> {
        let record: Value = serde_json::from_slice(&fs::read(&path)?)?;
        ensure!(record["offer"].is_null() && record["browser"].is_null());
        Ok(())
    };
    check_legacy_access_is_empty()?;
    ui.post("authorize", browser_code(&setup)?, 200)?;
    check_legacy_access_is_empty()?;
    ui.post("status", &token, 401)?;
    Ok(())
}

#[test]
fn a_retiring_dashboard_cannot_use_its_replacements_setup_code_or_grant() -> Result<()> {
    let fixture = Fixture::new()?;
    fixture.success(&["install", "Reader's books & notes"])?;
    let (old, _) = Pinned::setup(&fixture)?;
    // The mock job manager leaves the old process alive through removal.
    fixture.success(&["ui", "--unpin"])?;
    let (new, code) = Pinned::setup(&fixture)?;
    old.post("authorize", &code, 401)?;
    let access: Value = serde_json::from_str(&new.post("authorize", &code, 200)?)?;
    let token = access["token"].as_str().unwrap();
    old.post("status", token, 401)?;
    new.post("status", token, 200)?;
    Ok(())
}

#[test]
fn a_new_dashboard_never_inherits_a_previous_browsers_grant() -> Result<()> {
    let fixture = Fixture::new()?;
    fixture.success(&["install", "Reader's books & notes"])?;
    let (ui, token) = Pinned::connected(&fixture)?;
    drop(ui);
    fs::remove_file(fixture.state().join("dashboard.json"))?;
    fs::remove_file(job(&fixture))?;
    let (replacement, _) = Pinned::setup(&fixture)?;
    replacement.post("status", &token, 401)?;
    Ok(())
}
