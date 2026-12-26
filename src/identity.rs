use anyhow::{Context, Result, ensure};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use rusqlite::{Connection, OptionalExtension, params};
use rustls::ServerConfig;
use rustls::pki_types::{CertificateDer, PrivateKeyDer, pem::PemObject};
use sha2::{Digest, Sha256};
use std::{fs, path::Path, process::Command, sync::Arc};
use subtle::ConstantTimeEq;
use tokio_rustls::TlsAcceptor;

pub struct Identity {
    pub tls: TlsAcceptor,
    pub pairing_code: String,
}

#[derive(Clone, Copy)]
pub enum Pairing {
    Reuse,
    Rotate,
}

struct Credentials {
    certificate_pem: Vec<u8>,
    key_pem: Vec<u8>,
    token: Vec<u8>,
}

impl Identity {
    // Read only the public certificate and token. Asking for a code must never
    // initialize a new identity or require a second listener.
    pub fn saved_code(db: &Connection) -> Result<String> {
        let (pem, token): (Vec<u8>, Vec<u8>) = db.query_row(
            "SELECT certificate, token FROM identity WHERE slot = 1",
            [],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )?;
        pairing_code(&CertificateDer::from_pem_slice(&pem)?, &token)
    }

    pub fn load(db: &mut Connection, state: &Path, pairing: Pairing) -> Result<Self> {
        // Two servers starting together must agree on the first pairing code.
        let tx = db.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        tx.execute_batch(
            "CREATE TABLE IF NOT EXISTS identity (
                slot INTEGER PRIMARY KEY CHECK (slot = 1),
                certificate BLOB NOT NULL, key BLOB NOT NULL, token BLOB NOT NULL
            )",
        )?;
        let stored = tx
            .query_row(
                "SELECT certificate, key, token FROM identity WHERE slot = 1",
                [],
                |row| {
                    Ok(Credentials {
                        certificate_pem: row.get(0)?,
                        key_pem: row.get(1)?,
                        token: row.get(2)?,
                    })
                },
            )
            .optional()?;
        let credentials = match (stored, pairing) {
            (Some(credentials), Pairing::Reuse) => credentials,
            (Some(mut credentials), Pairing::Rotate) => {
                credentials.token = new_token()?;
                tx.execute(
                    "UPDATE identity SET token = ?1 WHERE slot = 1",
                    [&credentials.token],
                )?;
                credentials
            }
            (None, Pairing::Rotate) => anyhow::bail!("no saved pairing to rotate"),
            (None, Pairing::Reuse) => {
                let credentials = generate_credentials(state)?;
                tx.execute(
                    "INSERT INTO identity VALUES (1, ?1, ?2, ?3)",
                    params![
                        credentials.certificate_pem,
                        credentials.key_pem,
                        credentials.token
                    ],
                )?;
                credentials
            }
        };

        let cert = CertificateDer::from_pem_slice(&credentials.certificate_pem)?;
        let key = PrivateKeyDer::from_pem_slice(&credentials.key_pem)?;
        let pairing_code = pairing_code(&cert, &credentials.token)?;
        let config = ServerConfig::builder()
            .with_no_client_auth()
            .with_single_cert(vec![cert], key)?;
        tx.commit()?;

        Ok(Self {
            tls: TlsAcceptor::from(Arc::new(config)),
            pairing_code,
        })
    }
}

fn pairing_code(cert: &CertificateDer<'_>, token: &[u8]) -> Result<String> {
    ensure!(token.len() == 16, "invalid saved reader token");
    let mut code = Sha256::digest(cert).to_vec();
    code.extend_from_slice(token);
    Ok(URL_SAFE_NO_PAD.encode(code))
}

// A reader can reuse one HTTPS connection for thousands of books. End the
// SQLite read on every request so the next one observes a committed rotation.
pub fn authorized(db: &Connection, provided: &[u8]) -> Result<bool> {
    let mut query = db.prepare_cached("SELECT token FROM identity WHERE slot = 1")?;
    let token: [u8; 16] = query.query_row([], |row| row.get(0))?;
    let expected = URL_SAFE_NO_PAD.encode(token);
    Ok(bool::from(expected.as_bytes().ct_eq(provided)))
}

fn new_token() -> Result<Vec<u8>> {
    let mut token = vec![0u8; 16];
    getrandom::fill(&mut token).map_err(|e| anyhow::anyhow!("{e}"))?;
    Ok(token)
}

fn generate_credentials(state: &Path) -> Result<Credentials> {
    let (certificate_pem, key_pem) = certificate(state, "synanc", "")?;
    Ok(Credentials {
        certificate_pem,
        key_pem,
        token: new_token()?,
    })
}

pub(crate) fn dashboard_certificate(state: &Path) -> Result<(Vec<u8>, Vec<u8>)> {
    certificate(state, "synanc dashboard", "subjectAltName = IP:127.0.0.1")
}

fn certificate(state: &Path, name: &str, extensions: &str) -> Result<(Vec<u8>, Vec<u8>)> {
    // Without extensions, macOS LibreSSL can emit a v1 certificate. Rustls requires v3.
    let request = format!(
        "[req]
prompt = no
distinguished_name = subject
x509_extensions = server

[subject]
CN = {name}

[server]
basicConstraints = critical,CA:FALSE
extendedKeyUsage = serverAuth
{extensions}
"
    );

    let temp = tempfile::tempdir_in(state)?;
    fs::write(temp.path().join("request.cnf"), request)?;
    let output = Command::new("openssl")
        .current_dir(temp.path())
        .args(["req", "-x509", "-newkey", "rsa:2048", "-sha256", "-nodes"])
        .args(["-days", "3650", "-config", "request.cnf"])
        .args(["-keyout", "key.pem", "-out", "cert.pem"])
        .output()
        .context("running openssl to create the laptop certificate")?;
    ensure!(
        output.status.success(),
        "openssl failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );

    let certificate_pem = fs::read(temp.path().join("cert.pem"))?;
    let key_pem = fs::read(temp.path().join("key.pem"))?;
    Ok((certificate_pem, key_pem))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn failed_tls_setup_rolls_back_the_token_change() -> Result<()> {
        let _guard = crate::TEST_DESCRIPTORS.blocking_lock();
        let state = tempfile::tempdir()?;
        let mut db = Connection::open_in_memory()?;
        let original = Identity::load(&mut db, state.path(), Pairing::Reuse)?;
        let key: Vec<u8> = db.query_row("SELECT key FROM identity", [], |row| row.get(0))?;

        db.execute("UPDATE identity SET key = X''", [])?;
        assert!(Identity::load(&mut db, state.path(), Pairing::Rotate).is_err());

        db.execute("UPDATE identity SET key = ?1", [key])?;
        let restored = Identity::load(&mut db, state.path(), Pairing::Reuse)?;
        assert!(restored.pairing_code == original.pairing_code);
        Ok(())
    }
}
