use super::*;
use anyhow::Context;
use serde_json::{Value, json};

struct Dashboard {
    _process: Running,
    address: SocketAddr,
    key: String,
}

impl Dashboard {
    fn open(fixture: &Fixture) -> Result<Self> {
        let mut child = Running(
            fixture
                .process()?
                .args(["ui", "--no-open"])
                .stdout(Stdio::piped())
                .spawn()?,
        );
        let mut link = String::new();
        BufReader::new(child.0.stdout.take().unwrap()).read_line(&mut link)?;
        let (host, key) = link
            .trim()
            .strip_prefix("http://")
            .and_then(|link| link.split_once("/#"))
            .context("missing local link")?;
        let address: SocketAddr = host.parse()?;
        assert!(address.ip().is_loopback());
        ensure!(key.len() >= 32);
        Ok(Self {
            _process: child,
            address,
            key: key.to_owned(),
        })
    }

    fn request(
        &self,
        method: &str,
        path: &str,
        host: &str,
        origin: &str,
        key: &str,
    ) -> Result<String> {
        let mut socket = TcpStream::connect(self.address)?;
        socket.set_read_timeout(Some(Duration::from_secs(6)))?;
        write!(
            socket,
            "{method} {path} HTTP/1.1\r\nHost: {host}\r\nOrigin: {origin}\r\n\
             Authorization: Bearer {key}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        )?;
        let mut response = String::new();
        socket.read_to_string(&mut response)?;
        Ok(response)
    }

    fn action(&self, action: &str, status: u16) -> Result<Value> {
        let host = self.address.to_string();
        let path = format!("/api/{action}");
        let response = self.request("POST", &path, &host, &format!("http://{host}"), &self.key)?;
        ensure!(
            response.starts_with(&format!("HTTP/1.1 {status} ")),
            "unexpected status for {action}"
        );
        let (headers, body) = response.split_once("\r\n\r\n").unwrap();
        assert!(headers.contains("cache-control: no-store"));
        assert!(!headers.contains("access-control-allow-origin"));
        Ok(serde_json::from_str(body)?)
    }
}

#[test]
fn dashboard_requires_its_own_key_host_and_origin_before_any_action() -> Result<()> {
    let fixture = Fixture::new()?;
    let ui = Dashboard::open(&fixture)?;
    assert_eq!(ui.action("status", 200)?["status"], "missing");
    fixture.success(&["install", "Reader's books & notes"])?;
    let reader = fixture.success(&["pairing", "--print-only"])?;
    let host = ui.address.to_string();
    let origin = format!("http://{host}");
    let index = ui.request("GET", "/", &host, "", "")?;
    assert!(index.contains("frame-ancestors 'none'") && index.contains("no-referrer"));
    assert!(!index.contains(&ui.key) && !index.contains(reader.trim()));
    let mut ids = std::collections::HashSet::new();
    for attribute in index.split(" id=\"").skip(1) {
        let id = attribute.split('"').next().unwrap();
        assert!(ids.insert(id), "duplicate dashboard id {id}");
    }
    for action in [
        "status", "scan", "pair", "cancel", "start", "stop", "revoke",
    ] {
        let path = format!("/api/{action}");
        for (method, host, origin, key) in [
            ("GET", host.as_str(), origin.as_str(), ui.key.as_str()),
            ("POST", "other.example", &origin, &ui.key),
            ("POST", &host, "https://other.example", &ui.key),
            ("POST", &host, "null", &ui.key),
            ("POST", &host, &origin, ""),
            ("POST", &host, &origin, reader.trim()),
        ] {
            let response = ui.request(method, &path, host, origin, key)?;
            assert!(response.starts_with("HTTP/1.1 4"));
        }
    }
    let untouched = fixture.success(&["pairing", "--print-only"])?;
    assert!(untouched == reader);
    assert_eq!(ui.action("status", 200)?["status"], "waiting");
    ui.action("pair", 409)?;
    ui.action("start", 200)?;
    ui.action("stop", 200)?;
    fs::write(fixture.root().join("fail"), "")?;
    ui.action("start", 409)?;
    ui.action("stop", 409)?;
    Ok(())
}

#[test]
fn preview_and_pair_against_an_installed_service() -> Result<()> {
    let fixture = Fixture::new()?;
    let address = TcpListener::bind("127.0.0.1:0")?.local_addr()?;
    let library = "Reader's books & notes";
    fixture.success(&["install", library, "--listen", &address.to_string()])?;
    let _server = fixture.start_installed()?;
    let ui = Dashboard::open(&fixture)?;
    let original = fixture.success(&["pairing", "--print-only"])?;
    let status = ui.action("status", 200)?;
    assert_eq!(status["status"], "ready");
    assert_eq!(status["live"], address.to_string());
    assert!(!status.to_string().contains(original.trim()));
    fs::write(fixture.root().join(library).join("First.EPUB"), "abc")?;
    let preview = ui.action("scan", 200)?;
    assert_eq!(preview["formats"], json!([1, 0, 0, 1]));
    assert_eq!(preview["bytes"], 7);
    assert_eq!(preview["added"], json!(["First.EPUB"]));
    assert_eq!(ui.action("scan", 200)?, preview);

    let session = ui.action("pair", 200)?;
    let port = session["port"].as_u64().unwrap() as u16;
    ui.action("pair", 409)?;
    ui.action("revoke", 409)?;
    ui.action("stop", 409)?;
    assert!(!fixture.command(&["pairing", "--rotate"])?.status.success());
    ui.action("cancel", 200)?;
    TcpListener::bind(("127.0.0.1", port))?;
    assert!(original == fixture.success(&["pairing", "--print-only"])?);

    let session = ui.action("pair", 200)?;
    let port = session["port"].as_u64().unwrap() as u16;
    let code = session["code"].as_str().unwrap();
    assert_eq!(code.len(), 8);
    assert!(!session.to_string().contains(original.trim()));
    let mut stream = TcpStream::connect(("127.0.0.1", port))?;
    stream.set_read_timeout(Some(Duration::from_secs(5)))?;
    let credentials = synanc_pairing::pair_reader(code.as_bytes(), |request, size| {
        stream.write_all(request)?;
        let mut bytes = vec![0; size];
        stream.read_exact(&mut bytes)?;
        Ok(bytes)
    })?;
    assert_eq!(credentials[..2], address.port().to_be_bytes());
    assert!(&credentials[2..] == original.trim().as_bytes());
    let deadline = Instant::now() + Duration::from_secs(3);
    loop {
        let state = ui.action("status", 200)?;
        if state["pairing"]["sent"] == true {
            break;
        }
        ensure!(Instant::now() < deadline, "pairing did not finish");
        std::thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(ui.action("revoke", 200)?, Value::Null);
    assert!(original != fixture.success(&["pairing", "--print-only"])?);
    Ok(())
}
