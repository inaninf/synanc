use crate::{Pairing, discovery, pairing, read_or_rotate_pairing, service};
use anyhow::{Context, Result, bail, ensure};
use serde_json::{Value, json};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use synanc::IgnoreFile;
use tokio::sync::{Mutex, Semaphore, oneshot};
use tokio::task::{JoinHandle, spawn_blocking};
use tokio::time::Instant;

pub(super) struct Controls {
    state: PathBuf,
    hostname: Option<String>,
    scan: Arc<Semaphore>,
    pairing: Mutex<Option<Active>>,
}

struct Active {
    code: String,
    port: u16,
    expires: Instant,
    cancel: oneshot::Sender<()>,
    outcome: JoinHandle<Result<pairing::Outcome>>,
}

impl Controls {
    pub fn new(state: PathBuf) -> Self {
        Self {
            state,
            hostname: discovery::hostname(),
            scan: Arc::new(Semaphore::new(1)),
            pairing: Mutex::new(None),
        }
    }

    pub async fn shutdown(&self) {
        if let Some(session) = self.pairing.lock().await.take() {
            let _ = session.cancel.send(());
            let _ = session.outcome.await;
        }
    }

    pub async fn save_rules(&self, edit: IgnoreFile) -> Result<Value> {
        let state = self.state.clone();
        spawn_blocking(move || {
            let _lock = service::management_lock(&state)?;
            super::library::snapshot(&state)?.save_ignore_file(&state, &edit)?;
            Ok(Value::Null)
        })
        .await?
    }

    pub async fn action(&self, path: &str) -> Result<Value> {
        let state = self.state.clone();
        if path == "/api/rules" {
            return spawn_blocking(move || {
                let file = super::library::snapshot(&state)?.ignore_file()?;
                Ok(serde_json::to_value(file)?)
            })
            .await?;
        }
        if path == "/api/scan" {
            let permit = self
                .scan
                .clone()
                .try_acquire_owned()
                .context("Scan in progress")?;
            return spawn_blocking(move || {
                let _permit = permit;
                super::library::preview(&state)
            })
            .await?;
        }
        let mut pairing = self.pairing.lock().await;
        match path {
            "/api/status" => {
                let mut status = spawn_blocking(move || status(&state)).await??;
                status["hostname"] = json!(self.hostname);
                if let Some(session) = pairing.as_ref() {
                    if session.outcome.is_finished() {
                        let session = pairing.take().expect("checked above");
                        status["pairing"] = outcome(session.outcome.await?);
                    } else {
                        status["pairing"] = session.details();
                    }
                }
                Ok(status)
            }
            "/api/pair" => {
                ensure!(pairing.is_none(), "A pairing session is already open.");
                let session = pairing::Session::open(&state, None, Pairing::Reuse).await?;
                let (cancel, cancelled) = oneshot::channel();
                let active = Active {
                    code: std::str::from_utf8(&session.code)?.to_owned(),
                    port: session.address.port(),
                    expires: Instant::now() + pairing::WINDOW,
                    cancel,
                    outcome: tokio::spawn(session.run(true, async {
                        let _ = cancelled.await;
                    })),
                };
                let details = active.details();
                *pairing = Some(active);
                Ok(details)
            }
            "/api/cancel" => {
                let Some(session) = pairing.take() else {
                    return Ok(Value::Null);
                };
                let _ = session.cancel.send(());
                Ok(outcome(session.outcome.await?))
            }
            _ => {
                ensure!(pairing.is_none(), "Close pairing first.");
                match path {
                    "/api/start" => spawn_blocking(service::start).await??,
                    "/api/stop" => spawn_blocking(service::stop).await??,
                    "/api/revoke" => spawn_blocking(move || revoke(&state)).await??,
                    _ => bail!("Unknown dashboard action."),
                }
                Ok(Value::Null)
            }
        }
    }
}

impl Active {
    fn details(&self) -> Value {
        let remaining = self.expires.saturating_duration_since(Instant::now());
        json!({ "code": self.code, "port": self.port, "remaining": remaining.as_millis() })
    }
}

fn outcome(result: Result<pairing::Outcome>) -> Value {
    match result {
        Ok(pairing::Outcome::Sent) => json!({"sent": true}),
        Ok(pairing::Outcome::Cancelled) => Value::Null,
        Err(err) => json!({"error": format!("{err:#}")}),
    }
}

fn revoke(state: &Path) -> Result<()> {
    service::settings(state)?;
    let lock = crate::open_private_file(&state.join("pairing.lock"))?;
    lock.try_lock()
        .context("Close the other pairing session first")?;
    read_or_rotate_pairing(state, Pairing::Rotate)?;
    Ok(())
}

fn status(state: &Path) -> Result<Value> {
    let Some((settings, ready)) = service::inspect(state)? else {
        return Ok(json!({"status": "missing"}));
    };
    let (status, live) = match ready {
        service::Readiness::Ready => ("ready", Some(settings.listen)),
        service::Readiness::Stopped => ("waiting", None),
        service::Readiness::RestartRequired(address) => ("outdated", Some(address)),
    };
    Ok(json!({
        "status": status,
        "library": settings.library,
        "listen": settings.listen,
        "live": live,
        "loopback": live.unwrap_or(settings.listen).ip().is_loopback(),
    }))
}
