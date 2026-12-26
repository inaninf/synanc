use super::pairing::{BrowserPairing, PairingAction};
use crate::{Pairing, discovery, pairing, read_or_rotate_pairing, service};
use anyhow::{Context, Result, bail, ensure};
use serde_json::{Value, json};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use synanc::{IgnoreFile, SaveOutcome};
use tokio::sync::{Mutex, Semaphore};
use tokio::task::spawn_blocking;
use tokio_util::sync::CancellationToken;

pub(super) struct Controls {
    state: PathBuf,
    hostname: Option<String>,
    scan: Arc<Semaphore>,
    shutdown: CancellationToken,
    pairing: Mutex<Option<BrowserPairing>>,
}

impl Controls {
    pub fn new(state: PathBuf) -> Self {
        Self {
            state,
            hostname: discovery::hostname(),
            scan: Arc::new(Semaphore::new(1)),
            shutdown: CancellationToken::new(),
            pairing: Mutex::new(None),
        }
    }

    pub async fn shutdown(&self) {
        self.shutdown.cancel();
        if let Some(session) = self.pairing.lock().await.as_mut() {
            session.cancel().await;
        }
    }

    pub async fn update_pairing(&self, id: &str, action: PairingAction) -> Result<Value> {
        let mut pairing = self.pairing.lock().await;
        let Some(session) = pairing.as_mut().filter(|s| s.belongs_to(id)) else {
            return Ok(json!({"superseded": true}));
        };
        Ok(match action {
            PairingAction::Cancel => session.cancel().await,
            PairingAction::Renew => session.poll().await,
            PairingAction::Result => session.result().await,
        })
    }

    pub async fn save_rules(&self, edit: IgnoreFile) -> Result<Value> {
        let state = self.state.clone();
        spawn_blocking(move || {
            let _lock = service::management_lock(&state)?;
            let saved = super::library::snapshot(&state)?.save_ignore_file(&state, &edit)?;
            Ok(match saved {
                SaveOutcome::Saved => json!({}),
                SaveOutcome::SavedWithBackup(path) => json!({"backup": path.to_string_lossy()}),
            })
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
            // Dropping a blocking task's JoinHandle does not stop the worker.
            let cancel = self.shutdown.child_token();
            let _on_disconnect = cancel.clone().drop_guard();
            return spawn_blocking(move || {
                let _permit = permit;
                super::library::preview(&state, &cancel)
            })
            .await?;
        }
        if path == "/api/status" {
            let mut status = spawn_blocking(move || status(&state)).await??;
            status["hostname"] = json!(self.hostname);
            return Ok(status);
        }
        let mut pairing = self.pairing.lock().await;
        ensure!(
            !pairing.as_ref().is_some_and(BrowserPairing::is_open),
            "A pairing session is already open. Close it first."
        );
        match path {
            "/api/pair" => {
                let session = pairing::Session::open(&state, None, Pairing::Reuse).await?;
                let active = pairing.insert(BrowserPairing::start(session)?);
                return Ok(active.poll().await);
            }
            "/api/start" => spawn_blocking(move || service::start(&state)).await??,
            "/api/stop" => spawn_blocking(move || service::stop(&state)).await??,
            "/api/revoke" => spawn_blocking(move || revoke(&state)).await??,
            _ => bail!("Unknown dashboard action."),
        }
        Ok(Value::Null)
    }
}

fn revoke(state: &Path) -> Result<()> {
    service::settings(state)?;
    let _lock = pairing::session_lock(state)?;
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
        "versions": live.and_then(|_| service::LiveVersions::read(state)),
    }))
}
