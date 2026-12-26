//! Opt-in login job. Keep its HTTPS identity separate from reader pairing.
mod access;

pub(crate) use access::{Grants, revoke};

use super::{Job, Manager, private_directory, write_file};
use anyhow::{Context, Result, bail, ensure};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, pem::PemObject};
use rustls::{ClientConfig, RootCertStore, ServerConfig};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::fs;
use std::net::{Ipv4Addr, SocketAddr};
use std::path::Path;
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::time::{sleep, timeout};
use tokio_rustls::{TlsAcceptor, TlsConnector};

const PROFILE: &str = "dashboard.json";
pub(crate) const BOUND_GRANTS: &str = "/browser-access/v2";

#[derive(Deserialize, Serialize)]
pub(crate) struct Profile {
    port: u16,
    certificate: String,
    key: String,
}

impl Profile {
    fn create(state: &Path, reader: SocketAddr) -> Result<Self> {
        let (certificate, key) = crate::identity::dashboard_certificate(state)?;
        // Pick once, including when the reader is stopped during setup.
        let listener = std::net::TcpListener::bind((Ipv4Addr::LOCALHOST, 0))?;
        let port = listener.local_addr()?.port();
        let port = if port == reader.port() {
            std::net::TcpListener::bind((Ipv4Addr::LOCALHOST, 0))?
                .local_addr()?
                .port()
        } else {
            port
        };
        let profile = Self {
            port,
            certificate: String::from_utf8(certificate)?,
            key: String::from_utf8(key)?,
        };
        profile.acceptor()?;
        // The profile and browser grants are separate files. A partial
        // restore must not carry access over to a new HTTPS identity.
        revoke(state)?;
        write_file(&state.join(PROFILE), &serde_json::to_vec(&profile)?)?;
        Ok(profile)
    }

    pub fn load(state: &Path) -> Result<Self> {
        private_directory(state)?;
        let bytes = fs::read(state.join(PROFILE))?;
        let profile: Self = serde_json::from_slice(&bytes)?;
        ensure!(profile.port != 0, "missing dashboard port");
        Ok(profile)
    }

    pub fn address(&self) -> SocketAddr {
        (Ipv4Addr::LOCALHOST, self.port).into()
    }

    fn certificate(&self) -> Result<CertificateDer<'static>> {
        Ok(CertificateDer::from_pem_slice(self.certificate.as_bytes())?)
    }

    pub fn fingerprint(&self) -> Result<String> {
        Ok(Sha256::digest(self.certificate()?)
            .iter()
            .map(|b| format!("{b:02X}"))
            .collect::<Vec<_>>()
            .join(":"))
    }

    pub fn acceptor(&self) -> Result<TlsAcceptor> {
        let key = PrivateKeyDer::from_pem_slice(self.key.as_bytes())?;
        let tls = ServerConfig::builder()
            .with_no_client_auth()
            .with_single_cert(vec![self.certificate()?], key)?;
        Ok(TlsAcceptor::from(Arc::new(tls)))
    }

    // Confirm who is listening before opening Firefox or offering a code.
    // Nothing from the browser access file is sent during this check.
    pub async fn wait_ready(&self, issuing_code: bool) -> Result<()> {
        let cert = self.certificate()?;
        let mut roots = RootCertStore::empty();
        roots.add(cert.clone())?;
        let client = ClientConfig::builder()
            .with_root_certificates(roots)
            .with_no_client_auth();
        let tls = TlsConnector::from(Arc::new(client));
        let address = self.address();
        let ready = async {
            loop {
                match TcpStream::connect(address).await {
                    Ok(socket) => {
                        let mut stream = tls.connect(address.ip().into(), socket).await?;
                        let peer = stream.get_ref().1.peer_certificates().unwrap_or_default();
                        ensure!(
                            peer.first() == Some(&cert),
                            "unexpected dashboard certificate"
                        );
                        if issuing_code {
                            check_browser_access(&mut stream, address).await?;
                        }
                        return Ok(());
                    }
                    Err(e) if e.kind() == std::io::ErrorKind::ConnectionRefused => {
                        sleep(Duration::from_millis(100)).await;
                    }
                    Err(e) => return Err(e.into()),
                }
            }
        };
        timeout(Duration::from_secs(8), ready)
            .await
            .context("dashboard startup timed out")?
    }
}

// An older job can still hold the same certificate after a failed upgrade.
// Don't replace grants it can still read until it understands the new format.
async fn check_browser_access(
    stream: &mut tokio_rustls::client::TlsStream<TcpStream>,
    address: SocketAddr,
) -> Result<()> {
    let probe =
        format!("HEAD {BOUND_GRANTS} HTTP/1.1\r\nHost: {address}\r\nConnection: close\r\n\r\n");
    stream.write_all(probe.as_bytes()).await?;
    const EXPECTED: &[u8] = b"HTTP/1.1 204 ";
    let mut status = [0; EXPECTED.len()];
    stream.read_exact(&mut status).await?;
    ensure!(
        status == EXPECTED,
        "dashboard needs a browser access update"
    );
    Ok(())
}

pub fn enabled(state: &Path) -> Result<bool> {
    Ok(state.join(PROFILE).try_exists()?)
}

// The caller holds the service management lock for all login job changes.
pub fn enable(state: &Path) -> Result<Profile> {
    let config = super::settings(state).context("run 'synanc install' first")?;
    let manager = Manager::new(state, Job::Dashboard)?;
    let existing = enabled(state)?;
    manager.check_ownership(existing)?;
    let profile = if existing {
        Profile::load(state)?
    } else {
        Profile::create(state, config.listen)?
    };
    if existing && manager.path.try_exists()? {
        manager.ensure_enabled()?;
    } else {
        activate(&manager)?;
    }
    Ok(profile)
}

pub fn start(state: &Path) -> Result<Profile> {
    let profile = Profile::load(state)?;
    let manager = Manager::new(state, Job::Dashboard)?;
    manager.check_ownership(true)?;
    ensure!(
        manager.path.try_exists()?,
        "rerun 'synanc ui --pin' to restore the login job"
    );
    manager.start()?;
    Ok(profile)
}

pub(super) fn prepare_update(state: &Path, listen: SocketAddr) -> Result<Option<Manager>> {
    if !enabled(state)? {
        return Ok(None);
    }
    let profile = Profile::load(state)?;
    if profile.port == listen.port() {
        bail!("port {} is reserved for the local dashboard", listen.port());
    }
    let manager = Manager::new(state, Job::Dashboard)?;
    manager.check_ownership(true)?;
    Ok(Some(manager))
}

pub(super) fn activate(manager: &Manager) -> Result<()> {
    write_file(&manager.path, &manager.definition)?;
    manager
        .activate()
        .context("could not start dashboard, rerun 'synanc install'")
}

pub fn disable(state: &Path) -> Result<()> {
    // A running dashboard has already loaded its private key. Revoke the
    // browser even if the profile disappeared or the job cannot be stopped.
    revoke(state)?;
    let manager = Manager::new(state, Job::Dashboard)?;
    let profile = enabled(state)?;
    if !profile && !manager.path.try_exists()? {
        return Ok(());
    }
    manager.check_ownership(true)?;
    if manager.path.try_exists()? {
        manager.disable()?;
        fs::remove_file(&manager.path)?;
    }
    manager.reload()?;
    if profile {
        fs::remove_file(state.join(PROFILE))?;
    }
    Ok(())
}
