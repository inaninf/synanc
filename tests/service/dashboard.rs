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
        body: &str,
    ) -> Result<String> {
        let mut socket = TcpStream::connect(self.address)?;
        socket.set_read_timeout(Some(Duration::from_secs(6)))?;
        write!(
            socket,
            "{method} {path} HTTP/1.1\r\nHost: {host}\r\nOrigin: {origin}\r\n\
             Authorization: Bearer {key}\r\nContent-Type: application/json\r\n\
             Content-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        )?;
        let mut response = String::new();
        socket.read_to_string(&mut response)?;
        Ok(response)
    }

    fn action(&self, action: &str, status: u16) -> Result<Value> {
        self.post(action, status, "")
    }

    fn post(&self, action: &str, status: u16, body: &str) -> Result<Value> {
        let host = self.address.to_string();
        let path = format!("/api/{action}");
        let response = self.request(
            "POST",
            &path,
            &host,
            &format!("http://{host}"),
            &self.key,
            body,
        )?;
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
fn the_page_contains_its_own_code_and_revision_before_the_first_poll() -> Result<()> {
    let fixture = Fixture::new()?;
    let ui = Dashboard::open(&fixture)?;
    let response = ui.request("GET", "/", &ui.address.to_string(), "", "", "")?;
    let (headers, page) = response.split_once("\r\n\r\n").unwrap();
    let status = ui.action("status", 200)?;
    assert!(page.contains(&format!("data-revision={}", status["dashboard"])));
    assert!(!page.contains("<script src=") && !page.contains("rel=\"stylesheet\""));
    assert!(headers.contains("script-src 'sha256-") && headers.contains("style-src 'sha256-"));
    assert!(!headers.contains("'unsafe-inline'"));
    Ok(())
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
    let index = ui.request("GET", "/", &host, "", "", "")?;
    assert!(index.contains("frame-ancestors 'none'") && index.contains("no-referrer"));
    assert!(!index.contains(&ui.key) && !index.contains(reader.trim()));
    let mut ids = std::collections::HashSet::new();
    for attribute in index.split(" id=\"").skip(1) {
        let id = attribute.split('"').next().unwrap();
        assert!(ids.insert(id), "duplicate dashboard id {id}");
    }
    for action in [
        "status",
        "scan",
        "pair",
        "pair-status",
        "pair-result",
        "cancel",
        "start",
        "stop",
        "revoke",
        "rules",
        "save-rules",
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
            let response = ui.request(method, &path, host, origin, key, "")?;
            assert!(
                response.starts_with("HTTP/1.1 401")
                    || response.starts_with("HTTP/1.1 403")
                    || (method == "GET" && response.starts_with("HTTP/1.1 404"))
            );
        }
    }
    let untouched = fixture.success(&["pairing", "--print-only"])?;
    assert!(untouched == reader);
    for path in ["/api/cancel", "/api/pair-status", "/api/pair-result"] {
        let missing = ui.request("POST", path, &host, &origin, &ui.key, "")?;
        assert!(missing.starts_with("HTTP/1.1 400"));
    }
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
    assert_eq!(
        preview["formats"],
        json!({"epub": 1, "pdf": 0, "comics": 0, "other": 1})
    );
    assert_eq!(preview["bytes"], 7);
    assert_eq!(preview["added"], json!(["First.EPUB"]));
    assert_eq!(ui.action("scan", 200)?, preview);

    let session = ui.action("pair", 200)?;
    let port = session["port"].as_u64().unwrap() as u16;
    ui.action("pair", 409)?;
    ui.action("revoke", 409)?;
    ui.action("stop", 409)?;
    let other = Dashboard::open(&fixture)?;
    other.action("stop", 409)?;
    other.action("revoke", 409)?;
    for args in [
        &["stop"][..],
        &["install"],
        &["uninstall"],
        &["pairing", "--rotate", "--print-only"],
    ] {
        let output = fixture.command(args)?;
        ensure!(
            !output.status.success() && output.stdout.is_empty(),
            "{args:?} during pairing"
        );
    }
    assert!(!fixture.command(&["pairing", "--rotate"])?.status.success());
    let first = session["id"].to_string();
    assert_eq!(ui.post("cancel", 200, &first)?["cancelled"], true);
    TcpListener::bind(("127.0.0.1", port))?;
    assert!(original == fixture.success(&["pairing", "--print-only"])?);

    let session = ui.action("pair", 200)?;
    let id = session["id"].to_string();
    assert!(session["id"].is_string() && first != id);
    assert_eq!(ui.post("cancel", 200, &first)?["superseded"], true);
    assert_eq!(ui.post("pair-status", 200, &first)?["superseded"], true);
    assert_eq!(ui.post("pair-result", 200, &first)?["superseded"], true);
    assert_eq!(ui.post("pair-status", 200, &id)?["port"], session["port"]);
    assert!(ui.action("status", 200)?.get("pairing").is_none());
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
        let state = ui.post("pair-result", 200, &id)?;
        if state["sent"] == true {
            break;
        }
        assert_eq!(state, json!({"pending": true}));
        ensure!(Instant::now() < deadline, "pairing did not finish");
        std::thread::sleep(Duration::from_millis(10));
    }
    // The first poll can still be in flight when the owner clicks Cancel.
    assert_eq!(ui.post("cancel", 200, &id)?, json!({"sent": true}));
    assert_eq!(ui.post("pair-result", 200, &id)?, json!({"sent": true}));
    assert_eq!(ui.post("pair-status", 200, &id)?, json!({"sent": true}));
    assert_eq!(ui.action("revoke", 200)?, Value::Null);
    assert!(original != fixture.success(&["pairing", "--print-only"])?);
    other.action("stop", 200)?;
    Ok(())
}

#[test]
fn status_reports_startup_before_the_address_is_written() -> Result<()> {
    let fixture = Fixture::new()?;
    let address = TcpListener::bind("127.0.0.1:0")?.local_addr()?;
    fixture.success(&[
        "install",
        "Reader's books & notes",
        "--listen",
        &address.to_string(),
    ])?;
    let ui = Dashboard::open(&fixture)?;

    // Hold startup between truncating ready.lock and writing the listener address.
    let mut ready = File::create(fixture.state().join("ready.lock"))?;
    ready.lock()?;
    assert!(fixture.success(&["status"])?.contains("Not ready"));
    let waiting = ui.action("status", 200)?;
    assert_eq!(waiting["status"], "waiting");
    assert!(waiting["live"].is_null());
    ui.action("pair", 409)?;

    write!(ready, "invalid")?;
    let malformed = fixture.command(&["status"])?;
    assert!(!malformed.status.success());
    assert!(String::from_utf8_lossy(&malformed.stderr).contains("reading live server address"));
    ready.set_len(0)?;
    drop(ready);

    let _server = fixture.start_installed()?;
    let status = ui.action("status", 200)?;
    assert_eq!(status["status"], "ready");
    assert_eq!(status["live"], address.to_string());
    Ok(())
}

#[test]
fn checking_status_and_delivery_does_not_keep_an_abandoned_code_alive() -> Result<()> {
    let fixture = Fixture::new()?;
    let address = TcpListener::bind("127.0.0.1:0")?.local_addr()?;
    fixture.success(&[
        "install",
        "Reader's books & notes",
        "--listen",
        &address.to_string(),
    ])?;
    let _server = fixture.start_installed()?;
    let ui = Dashboard::open(&fixture)?;
    let session = ui.action("pair", 200)?;
    let id = session["id"].to_string();
    assert_eq!(ui.post("pair-result", 200, &id)?, json!({"pending": true}));
    let port = session["port"].as_u64().unwrap() as u16;
    let deadline = Instant::now() + Duration::from_secs(7);
    while TcpListener::bind(("127.0.0.1", port)).is_err() {
        ensure!(
            Instant::now() < deadline,
            "abandoned pairing listener still open"
        );
        assert!(ui.action("status", 200)?.get("pairing").is_none());
        let result = ui.post("pair-result", 200, &id)?;
        assert!(result == json!({"pending": true}) || result == json!({"cancelled": true}));
        std::thread::sleep(Duration::from_millis(250));
    }
    let stale = ui.post("pair-status", 200, &id)?;
    assert_eq!(stale, json!({"cancelled": true}));
    assert_eq!(ui.post("pair-result", 200, &id)?, stale);
    ui.action("stop", 200)?;
    Ok(())
}

#[cfg(target_os = "linux")]
#[test]
fn closing_a_preview_or_the_dashboard_stops_hashing() -> Result<()> {
    let fixture = Fixture::new()?;
    let library = "Reader's books & notes";
    fixture.success(&["install", library])?;
    let root = fixture.root().join(library);
    File::create(root.join("large.epub"))?.set_len(16 * 1024 * 1024 * 1024)?;
    let mut ui = Dashboard::open(&fixture)?;
    let pid = ui._process.0.id().to_string();
    let bytes_read = || -> Result<u64> {
        let io = fs::read_to_string(format!("/proc/{pid}/io"))?;
        Ok(io
            .lines()
            .find_map(|line| line.strip_prefix("rchar: "))
            .context("rchar")?
            .parse()?)
    };
    let start_scan = || -> Result<TcpStream> {
        let before = bytes_read()?;
        let mut stream = TcpStream::connect(ui.address)?;
        write!(
            stream,
            "POST /api/scan HTTP/1.1\r\nHost: {0}\r\nOrigin: http://{0}\r\n\
            Authorization: Bearer {1}\r\nContent-Length: 0\r\n\r\n",
            ui.address, ui.key
        )?;
        let deadline = Instant::now() + Duration::from_secs(5);
        while bytes_read()? < before + 1024 * 1024 {
            ensure!(
                Instant::now() < deadline,
                "preview did not start reading the large file"
            );
            std::thread::sleep(Duration::from_millis(5));
        }
        Ok(stream)
    };

    let stream = start_scan()?;
    fs::write(root.join(".synancignore"), "large.epub\n")?;
    drop(stream);
    let deadline = Instant::now() + Duration::from_secs(3);
    let host = ui.address.to_string();
    loop {
        let response = ui.request(
            "POST",
            "/api/scan",
            &host,
            &format!("http://{host}"),
            &ui.key,
            "",
        )?;
        if response.starts_with("HTTP/1.1 200") {
            break;
        }
        ensure!(
            response.contains("Scan in progress") && Instant::now() < deadline,
            "disconnected scan retained its permit"
        );
        std::thread::sleep(Duration::from_millis(10));
    }

    fs::remove_file(root.join(".synancignore"))?;
    let _stream = start_scan()?;
    let status = Command::new("kill").args(["-INT", &pid]).status()?;
    ensure!(status.success());
    let deadline = Instant::now() + Duration::from_secs(3);
    loop {
        if let Some(status) = ui._process.0.try_wait()? {
            ensure!(status.success(), "dashboard failed during shutdown");
            break;
        }
        ensure!(
            Instant::now() < deadline,
            "preview blocked dashboard shutdown"
        );
        std::thread::sleep(Duration::from_millis(10));
    }
    Ok(())
}

#[test]
fn ignore_editor_protects_other_files_and_rejects_stale_changes() -> Result<()> {
    use std::os::unix::fs::symlink;

    let fixture = Fixture::new()?;
    let library = "Reader's books & notes";
    let root = fixture.root().join(library);
    let file = root.join(".synancignore");
    fixture.success(&["install", library])?;
    let ui = Dashboard::open(&fixture)?;
    let mut draft = ui.action("rules", 200)?;
    assert_eq!(draft["text"], "");
    assert!(!file.exists());

    draft["text"] = json!("Book\n");
    let data = draft.to_string();
    let host = ui.address.to_string();
    let origin = format!("http://{host}");
    let rejected = ui.request("POST", "/api/save-rules", &host, "null", &ui.key, &data)?;
    assert!(rejected.starts_with("HTTP/1.1 403"));
    draft["path"] = json!("Book");
    let invalid = ui.request(
        "POST",
        "/api/save-rules",
        &host,
        &origin,
        &ui.key,
        &draft.to_string(),
    )?;
    assert!(invalid.starts_with("HTTP/1.1 400"));
    assert!(!file.exists());
    assert_eq!(ui.post("save-rules", 200, &data)?, json!({}));
    assert_eq!(fs::read_to_string(&file)?, "Book\n");
    let preview = ui.action("scan", 200)?;
    assert_eq!(preview["files"], 0);
    assert_eq!(preview["missing"], json!([]));
    ui.post("save-rules", 409, &data)?;

    let mut current = ui.action("rules", 200)?;
    current["text"] = json!("*.epub\n{broken\n");
    let result = ui.post("save-rules", 409, &current.to_string())?;
    assert!(result["error"].as_str().unwrap().contains("line 2"));
    assert_eq!(fs::read_to_string(&file)?, "Book\n");
    current["text"] = json!("x".repeat(256 * 1024 + 1));
    ui.post("save-rules", 409, &current.to_string())?;
    current["text"] = json!(".DS_Store\n");
    fs::write(&file, "Mine\n")?;
    ui.post("save-rules", 409, &current.to_string())?;
    assert_eq!(fs::read_to_string(&file)?, "Mine\n");

    // A malformed external edit can be repaired without first getting a successful scan.
    fs::write(&file, "{broken\n")?;
    ui.action("scan", 409)?;
    let mut repair = ui.action("rules", 200)?;
    repair["text"] = json!(".DS_Store\n");
    ui.post("save-rules", 200, &repair.to_string())?;
    assert_eq!(ui.action("scan", 200)?["files"], 1);

    let draft = ui.action("rules", 200)?.to_string();
    fs::remove_file(&file)?;
    symlink(root.join("Book"), &file)?;
    ui.action("rules", 409)?;
    ui.post("save-rules", 409, &draft)?;
    assert!(file.is_symlink());
    assert_eq!(fs::read_to_string(root.join("Book"))?, "book");
    fs::rename(&root, fixture.root().join("original"))?;
    fs::create_dir(&root)?;
    ui.action("rules", 409)?;
    ui.post("save-rules", 409, &data)?;
    assert!(!file.exists());
    Ok(())
}
