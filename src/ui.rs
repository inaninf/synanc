//! The dashboard runs independently of the reader service, including while it is stopped.
mod controls;
mod library;
mod pairing;

use crate::service::{dashboard, management_lock};
use crate::{Body, default_state_dir, error, full};
use anyhow::{Context, Result, anyhow};
use base64::{
    Engine,
    engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD},
};
use bytes::Bytes;
use controls::Controls;
use http_body_util::{BodyExt, Limited};
use hyper::body::{Body as _, Incoming};
use hyper::header::{AUTHORIZATION, CONTENT_TYPE, HOST, HeaderValue, ORIGIN};
use hyper::server::conn::http1;
use hyper::service::service_fn;
use hyper::{Method, Request, Response, StatusCode};
use hyper_util::rt::{TokioIo, TokioTimer};
use pairing::PairingAction;
use sha2::{Digest, Sha256};
use std::convert::Infallible;
use std::io::{self, Write};
use std::net::Ipv4Addr;
use std::path::PathBuf;
use std::sync::{Arc, LazyLock};
use std::time::Duration;
use subtle::ConstantTimeEq;
use tempfile::NamedTempFile;
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::net::TcpListener;
use tokio::process::Command;
use tokio::signal::unix::{SignalKind, signal};
use tokio::sync::{Semaphore, watch};
use tokio::time::{Instant, sleep_until};
use tokio_rustls::TlsAcceptor;

const IDLE: Duration = Duration::from_secs(120);

struct Page {
    html: Bytes,
    policy: HeaderValue,
    revision: String,
}

// A restart can interrupt a page load. Deliver the code that reconnects
// with the document, and allow only those exact script and style bytes.
static PAGE: LazyLock<Page> = LazyLock::new(|| {
    let template = include_str!("ui/index.html");
    let script = include_str!("ui/app.js");
    let style = include_str!("ui/style.css");
    let mut hash = Sha256::new();
    for asset in [
        template,
        script,
        style,
        include_str!("ui/worker.js"),
        include_str!("ui/favicon.svg"),
        include_str!("ui/books.svg"),
    ] {
        hash.update(asset);
    }
    let revision = URL_SAFE_NO_PAD.encode(hash.finalize());
    let html = template
        .replace("{{revision}}", &revision)
        .replace("{{style}}", style)
        .replace("{{script}}", script);
    let policy = format!(
        "default-src 'none'; connect-src 'self'; script-src 'sha256-{}'; style-src 'sha256-{}'; \
         img-src 'self'; worker-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'",
        STANDARD.encode(Sha256::digest(script)),
        STANDARD.encode(Sha256::digest(style)),
    );
    Page {
        html: html.into(),
        policy: policy.parse().unwrap(),
        revision,
    }
});

enum Access {
    Temporary {
        key: String,
        last_use: watch::Sender<Instant>,
    },
    Pinned(dashboard::Grants),
}

impl Access {
    fn check(&self, key: &[u8]) -> Result<(), StatusCode> {
        match self {
            Self::Temporary {
                key: expected,
                last_use,
            } => {
                if !bool::from(key.ct_eq(expected.as_bytes())) {
                    return Err(StatusCode::UNAUTHORIZED);
                }
                last_use.send_replace(Instant::now());
                Ok(())
            }
            Self::Pinned(grants) => match grants.authorized(key) {
                Ok(true) => Ok(()),
                Ok(false) => Err(StatusCode::UNAUTHORIZED),
                Err(_) => Err(StatusCode::SERVICE_UNAVAILABLE),
            },
        }
    }
}

struct Dashboard {
    host: String,
    origin: String,
    access: Access,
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
        access: Access::Temporary { key, last_use },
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
    let idle = async move {
        loop {
            let deadline = *activity.borrow_and_update() + IDLE;
            tokio::select! {
                _ = sleep_until(deadline) => return,
                _ = activity.changed() => { launch_file.take(); }
            }
        }
    };
    serve(listener, ui, None, idle).await
}

pub async fn open_pinned(state: PathBuf, pin: bool, no_open: bool) -> Result<()> {
    let lock = management_lock(&state)?;
    let profile = if pin {
        dashboard::enable(&state)?
    } else {
        dashboard::start(&state)?
    };
    let address = profile.address();
    profile.wait_ready(pin).await.with_context(|| format!(
        "cannot verify the dashboard at {address}. Check for a port conflict or rerun 'synanc install'"
    ))?;
    let url = format!("https://{address}/");
    println!("{url}");
    println!("Dashboard certificate SHA-256: {}", profile.fingerprint()?);
    if pin {
        println!(
            "On first use, check the fingerprint in Firefox before accepting this certificate."
        );
        println!(
            "One-time browser code (10 minutes): {}",
            dashboard::Grants::new(state, &profile)?.offer()?
        );
        println!("Paste the code in the dashboard, then pin the tab. Keep the code private.");
    }
    drop(lock);
    if !no_open {
        // The pinned URL contains no credential. It is safe to pass to the opener directly.
        let status = Command::new(opener()).arg(url).status().await?;
        anyhow::ensure!(status.success(), "open the printed URL in Firefox");
    }
    Ok(())
}

pub async fn run_pinned(state: PathBuf) -> Result<()> {
    let profile = dashboard::Profile::load(&state)?;
    let address = profile.address();
    let listener = TcpListener::bind(address)
        .await
        .with_context(|| format!("binding the local dashboard to {address}"))?;
    let ui = Arc::new(Dashboard {
        host: address.to_string(),
        origin: format!("https://{address}"),
        controls: Controls::new(state.clone()),
        access: Access::Pinned(dashboard::Grants::new(state, &profile)?),
    });
    serve(
        listener,
        ui,
        Some(profile.acceptor()?),
        std::future::pending(),
    )
    .await
}

async fn serve(
    listener: TcpListener,
    ui: Arc<Dashboard>,
    tls: Option<TlsAcceptor>,
    idle: impl Future<Output = ()>,
) -> Result<()> {
    let connections = Arc::new(Semaphore::new(16));
    let mut terminate = signal(SignalKind::terminate())?;
    let interrupt = tokio::signal::ctrl_c();
    tokio::pin!(interrupt, idle);
    loop {
        let socket = tokio::select! {
            _ = &mut interrupt => break,
            _ = terminate.recv() => break,
            _ = &mut idle => break,
            accepted = listener.accept() => accepted?.0,
        };
        let Ok(permit) = connections.clone().try_acquire_owned() else {
            continue;
        };
        let ui = ui.clone();
        let tls = tls.clone();
        tokio::spawn(async move {
            let _permit = permit;
            if let Some(tls) = tls {
                if let Ok(Ok(stream)) =
                    tokio::time::timeout(Duration::from_secs(5), tls.accept(socket)).await
                {
                    ui.connection(stream).await;
                }
            } else {
                ui.connection(socket).await;
            }
        });
    }
    ui.controls.shutdown().await;
    Ok(())
}

fn opener() -> &'static str {
    if cfg!(target_os = "macos") {
        "open"
    } else {
        "xdg-open"
    }
}

// Keep the key out of the opener's command line. The browser follows this private
// file once and removes the fragment before making any API requests.
fn open_browser(url: &str) -> Result<NamedTempFile> {
    let mut file = tempfile::Builder::new().suffix(".html").tempfile()?;
    write!(file, r#"<meta http-equiv="refresh" content="0;url={url}">"#)?;
    file.flush()?;
    let opener = opener();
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
    async fn connection(self: Arc<Self>, stream: impl AsyncRead + AsyncWrite + Unpin) {
        let _ = http1::Builder::new()
            .timer(TokioTimer::new())
            .header_read_timeout(Duration::from_secs(5))
            .keep_alive(false)
            .max_headers(48)
            .serve_connection(
                TokioIo::new(stream),
                service_fn(move |req| self.clone().handle(req)),
            )
            .await;
    }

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
        headers.insert("content-security-policy", PAGE.policy.clone());
        Ok(response)
    }

    async fn route(&self, req: Request<Incoming>) -> Response<Body> {
        let (req, body) = req.into_parts();
        let hosts = req.headers.get_all(HOST);
        let mut hosts = hosts.iter();
        if hosts.next().is_none_or(|h| h != self.host.as_str())
            || hosts.next().is_some()
            || req.uri.authority().is_some()
            || req.uri.query().is_some()
        {
            return error(StatusCode::FORBIDDEN);
        }
        let path = req.uri.path();
        if req.method == Method::HEAD
            && path == dashboard::BOUND_GRANTS
            && matches!(self.access, Access::Pinned(_))
        {
            return full(StatusCode::NO_CONTENT, Bytes::new(), "text/plain");
        }
        if req.method == Method::GET {
            let (mime, data) = match path {
                "/" => {
                    return full(
                        StatusCode::OK,
                        PAGE.html.clone(),
                        "text/html; charset=utf-8",
                    );
                }
                "/worker.js" if matches!(self.access, Access::Pinned(_)) => {
                    ("text/javascript", include_str!("ui/worker.js"))
                }
                // The first pinned dashboard loaded these separately. If an
                // update lands after its HTML, fetch the complete new page.
                "/app.js" if matches!(self.access, Access::Pinned(_)) => {
                    ("text/javascript", "location.reload();")
                }
                "/style.css" if matches!(self.access, Access::Pinned(_)) => {
                    ("text/css", include_str!("ui/style.css"))
                }
                "/books.svg" => ("image/svg+xml", include_str!("ui/books.svg")),
                "/favicon.svg" => ("image/svg+xml", include_str!("ui/favicon.svg")),
                _ => return error(StatusCode::NOT_FOUND),
            };
            return full(StatusCode::OK, data, mime);
        }
        if req.method != Method::POST || !path.starts_with("/api/") {
            return error(StatusCode::METHOD_NOT_ALLOWED);
        }
        let mut origins = req.headers.get_all(ORIGIN).iter();
        if origins
            .next()
            .is_none_or(|origin| origin != self.origin.as_str())
            || origins.next().is_some()
        {
            return error(StatusCode::FORBIDDEN);
        }
        let mut auth = req.headers.get_all(AUTHORIZATION).iter();
        let Some(key) = auth
            .next()
            .and_then(|value| value.as_bytes().strip_prefix(b"Bearer "))
        else {
            return error(StatusCode::UNAUTHORIZED);
        };
        if auth.next().is_some() {
            return error(StatusCode::UNAUTHORIZED);
        }
        if let Access::Pinned(grants) = &self.access
            && path == "/api/authorize"
        {
            if body.size_hint().exact() != Some(0) {
                return error(StatusCode::BAD_REQUEST);
            }
            return match grants.redeem(key) {
                Ok(Some(token)) => full(
                    StatusCode::OK,
                    serde_json::json!({"token": token}).to_string(),
                    "application/json",
                ),
                Ok(None) => error(StatusCode::UNAUTHORIZED),
                Err(_) => error(StatusCode::SERVICE_UNAVAILABLE),
            };
        }
        if let Err(status) = self.access.check(key) {
            return error(status);
        }
        let status_request = path == "/api/status";
        let pairing = match path {
            "/api/pair-status" => Some(PairingAction::Renew),
            "/api/pair-result" => Some(PairingAction::Result),
            "/api/cancel" => Some(PairingAction::Cancel),
            _ => None,
        };
        let result = if path == "/api/save-rules" || pairing.is_some() {
            if req
                .headers
                .get(CONTENT_TYPE)
                .is_none_or(|h| h != "application/json")
            {
                return error(StatusCode::UNSUPPORTED_MEDIA_TYPE);
            }
            let limit = if pairing.is_some() {
                64
            } else {
                2 * 1024 * 1024
            };
            let body = Limited::new(body, limit).collect();
            let bytes = match tokio::time::timeout(Duration::from_secs(5), body).await {
                Err(_) => return error(StatusCode::REQUEST_TIMEOUT),
                Ok(Err(_)) => return error(StatusCode::PAYLOAD_TOO_LARGE),
                Ok(Ok(body)) => body.to_bytes(),
            };
            // Revocation or a new browser login can take effect while we
            // wait for the edit or pairing request to finish uploading.
            if let Err(status) = self.access.check(key) {
                return error(status);
            }
            if let Some(action) = pairing {
                let Ok(id) = serde_json::from_slice::<String>(&bytes) else {
                    return error(StatusCode::BAD_REQUEST);
                };
                self.controls.update_pairing(&id, action).await
            } else {
                let Ok(rules) = serde_json::from_slice(&bytes) else {
                    return error(StatusCode::BAD_REQUEST);
                };
                self.controls.save_rules(rules).await
            }
        } else {
            if body.size_hint().exact() != Some(0) {
                return error(StatusCode::BAD_REQUEST);
            }
            self.controls.action(path).await
        };
        let (status, mut json) = match result {
            Ok(value) => (StatusCode::OK, value),
            Err(err) => (
                StatusCode::CONFLICT,
                serde_json::json!({"error": format!("{err:#}")}),
            ),
        };
        if status == StatusCode::OK && status_request {
            json["dashboard"] = serde_json::json!(PAGE.revision);
        }
        full(status, json.to_string(), "application/json")
    }
}
