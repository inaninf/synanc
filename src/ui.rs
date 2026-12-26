//! The dashboard runs independently of the reader service, including while it is stopped.
mod controls;
mod library;
mod pairing;

use crate::{Body, default_state_dir, error, full};
use anyhow::{Context, Result, anyhow};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use controls::Controls;
use http_body_util::{BodyExt, Limited};
use hyper::body::{Body as _, Incoming};
use hyper::header::{AUTHORIZATION, CONTENT_TYPE, HOST, ORIGIN};
use hyper::server::conn::http1;
use hyper::service::service_fn;
use hyper::{Method, Request, Response, StatusCode};
use hyper_util::rt::{TokioIo, TokioTimer};
use std::convert::Infallible;
use std::io::{self, Write};
use std::net::Ipv4Addr;
use std::sync::Arc;
use std::time::Duration;
use subtle::ConstantTimeEq;
use tempfile::NamedTempFile;
use tokio::net::TcpListener;
use tokio::process::Command;
use tokio::sync::{Semaphore, watch};
use tokio::time::{Instant, sleep_until};

const IDLE: Duration = Duration::from_secs(120);

struct Dashboard {
    host: String,
    origin: String,
    authorization: String,
    last_use: watch::Sender<Instant>,
    controls: Controls,
}

pub async fn run(no_open: bool) -> Result<()> {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await?;
    let host = listener.local_addr()?.to_string();
    let origin = format!("http://{host}");
    let mut secret = [0; 32];
    getrandom::fill(&mut secret).map_err(|e| anyhow!("{e}"))?;
    let key = URL_SAFE_NO_PAD.encode(secret);
    let url = format!("{origin}/#{key}");
    let (last_use, mut activity) = watch::channel(Instant::now());
    let ui = Arc::new(Dashboard {
        host,
        origin,
        authorization: format!("Bearer {key}"),
        last_use,
        controls: Controls::new(default_state_dir()?),
    });
    let mut launch_file = if no_open {
        println!("{url}");
        io::stdout().flush()?;
        None
    } else {
        Some(open_browser(&url).context("opening dashboard, try 'synanc ui --no-open'")?)
    };
    eprintln!("Dashboard open. Ctrl-C closes it without stopping the reader service.");
    let connections = Arc::new(Semaphore::new(16));
    let interrupt = tokio::signal::ctrl_c();
    tokio::pin!(interrupt);
    loop {
        let deadline = *activity.borrow_and_update() + IDLE;
        let socket = tokio::select! {
            _ = &mut interrupt => break,
            _ = sleep_until(deadline) => break,
            _ = activity.changed() => {
                launch_file.take();
                continue;
            }
            accepted = listener.accept() => accepted?.0,
        };
        let Ok(permit) = connections.clone().try_acquire_owned() else {
            continue;
        };
        let ui = ui.clone();
        tokio::spawn(async move {
            let _permit = permit;
            let _ = http1::Builder::new()
                .timer(TokioTimer::new())
                .header_read_timeout(Duration::from_secs(5))
                .keep_alive(false)
                .max_headers(48)
                .serve_connection(
                    TokioIo::new(socket),
                    service_fn(move |req| ui.clone().handle(req)),
                )
                .await;
        });
    }
    ui.controls.shutdown().await;
    Ok(())
}

// Keep the key out of the opener's command line. The browser follows this private
// file once and removes the fragment before making any API requests.
fn open_browser(url: &str) -> Result<NamedTempFile> {
    let mut file = tempfile::Builder::new().suffix(".html").tempfile()?;
    write!(file, r#"<meta http-equiv="refresh" content="0;url={url}">"#)?;
    file.flush()?;
    let opener = if cfg!(target_os = "macos") {
        "open"
    } else {
        "xdg-open"
    };
    // Some desktop openers wait for the browser to exit. Serve the page meanwhile.
    let mut child = Command::new(opener).arg(file.path()).spawn()?;
    tokio::spawn(async move {
        if !child.wait().await.is_ok_and(|status| status.success()) {
            eprintln!("Could not open the dashboard with {opener}. Try 'synanc ui --no-open'.");
        }
    });
    Ok(file)
}

impl Dashboard {
    async fn handle(self: Arc<Self>, req: Request<Incoming>) -> Result<Response<Body>, Infallible> {
        let mut response = self.route(req).await;
        let headers = response.headers_mut();
        headers.insert("x-content-type-options", "nosniff".parse().unwrap());
        headers.insert("referrer-policy", "no-referrer".parse().unwrap());
        headers.insert(
            "cross-origin-resource-policy",
            "same-origin".parse().unwrap(),
        );
        headers.insert("x-frame-options", "DENY".parse().unwrap());
        headers.insert(
            "content-security-policy",
            concat!(
                "default-src 'none'; connect-src 'self'; script-src 'self'; style-src 'self'; ",
                "img-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'"
            )
            .parse()
            .unwrap(),
        );
        Ok(response)
    }

    async fn route(&self, req: Request<Incoming>) -> Response<Body> {
        let hosts = req.headers().get_all(HOST);
        let mut hosts = hosts.iter();
        if hosts.next().is_none_or(|h| h != self.host.as_str())
            || hosts.next().is_some()
            || req.uri().authority().is_some()
            || req.uri().query().is_some()
        {
            return error(StatusCode::FORBIDDEN);
        }
        let path = req.uri().path();
        if req.method() == Method::GET {
            let (mime, data) = match path {
                "/" => ("text/html; charset=utf-8", include_str!("ui/index.html")),
                "/style.css" => ("text/css", include_str!("ui/style.css")),
                "/app.js" => ("text/javascript", include_str!("ui/app.js")),
                "/books.svg" => ("image/svg+xml", include_str!("ui/books.svg")),
                "/favicon.svg" => ("image/svg+xml", include_str!("ui/favicon.svg")),
                "/pinned.svg" => ("image/svg+xml", include_str!("ui/pinned.svg")),
                _ => return error(StatusCode::NOT_FOUND),
            };
            return full(StatusCode::OK, data, mime);
        }
        if req.method() != Method::POST || !path.starts_with("/api/") {
            return error(StatusCode::METHOD_NOT_ALLOWED);
        }
        if req
            .headers()
            .get(ORIGIN)
            .is_none_or(|h| h != self.origin.as_str())
        {
            return error(StatusCode::FORBIDDEN);
        }
        let Some(auth) = req.headers().get(AUTHORIZATION) else {
            return error(StatusCode::UNAUTHORIZED);
        };
        if !bool::from(auth.as_bytes().ct_eq(self.authorization.as_bytes())) {
            return error(StatusCode::UNAUTHORIZED);
        }
        self.last_use.send_replace(Instant::now());
        let result = if matches!(path, "/api/save-rules" | "/api/pair-status" | "/api/cancel") {
            if req
                .headers()
                .get(CONTENT_TYPE)
                .is_none_or(|h| h != "application/json")
            {
                return error(StatusCode::UNSUPPORTED_MEDIA_TYPE);
            }
            let edit = path == "/api/save-rules";
            let cancel = path == "/api/cancel";
            let limit = if edit { 2 * 1024 * 1024 } else { 64 };
            let body = Limited::new(req.into_body(), limit).collect();
            let bytes = match tokio::time::timeout(Duration::from_secs(5), body).await {
                Err(_) => return error(StatusCode::REQUEST_TIMEOUT),
                Ok(Err(_)) => return error(StatusCode::PAYLOAD_TOO_LARGE),
                Ok(Ok(body)) => body.to_bytes(),
            };
            if edit {
                let Ok(rules) = serde_json::from_slice(&bytes) else {
                    return error(StatusCode::BAD_REQUEST);
                };
                self.controls.save_rules(rules).await
            } else {
                let Ok(id) = serde_json::from_slice::<String>(&bytes) else {
                    return error(StatusCode::BAD_REQUEST);
                };
                self.controls.update_pairing(&id, cancel).await
            }
        } else {
            if req.body().size_hint().exact() != Some(0) {
                return error(StatusCode::BAD_REQUEST);
            }
            self.controls.action(path).await
        };
        let (status, json) = match result {
            Ok(value) => (StatusCode::OK, value),
            Err(err) => (
                StatusCode::CONFLICT,
                serde_json::json!({"error": format!("{err:#}")}),
            ),
        };
        full(status, json.to_string(), "application/json")
    }
}
