use anyhow::{Context, Result, ensure};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use rusqlite::{Connection, OptionalExtension, params};
use rustls::ServerConfig;
use rustls::pki_types::{CertificateDer, PrivateKeyDer, pem::PemObject};
use sha2::{Digest, Sha256};
use std::{fs, path::Path, process::Command, sync::Arc};
use tokio_rustls::TlsAcceptor;

pub struct Identity {
    pub tls: TlsAcceptor,
    pub authorization: String,
    pub pairing_code: String,
}

impl Identity {
    pub fn load(db: &mut Connection, state: &Path) -> Result<Self> {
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
                    Ok((
                        row.get::<_, Vec<u8>>(0)?,
                        row.get::<_, Vec<u8>>(1)?,
                        row.get::<_, Vec<u8>>(2)?,
                    ))
                },
            )
            .optional()?;
        let (cert, key, token) = match stored {
            Some(stored) => stored,
            None => {
                let temp = tempfile::tempdir_in(state)?;
                let output = Command::new("openssl")
                    .current_dir(temp.path())
                    .args([
                        "req",
                        "-x509",
                        "-newkey",
                        "rsa:2048",
                        "-sha256",
                        "-nodes",
                        "-days",
                        "3650",
                        "-subj",
                        "/CN=synanc",
                        "-keyout",
                        "key.pem",
                        "-out",
                        "cert.pem",
                    ])
                    .output()
                    .context("running openssl to create the laptop certificate")?;
                ensure!(
                    output.status.success(),
                    "openssl failed: {}",
                    String::from_utf8_lossy(&output.stderr)
                );
                let cert = fs::read(temp.path().join("cert.pem"))?;
                let key = fs::read(temp.path().join("key.pem"))?;
                let mut token = vec![0u8; 16];
                getrandom::fill(&mut token).map_err(|e| anyhow::anyhow!("{e}"))?;
                tx.execute(
                    "INSERT INTO identity VALUES (1, ?1, ?2, ?3)",
                    params![cert, key, token],
                )?;
                (cert, key, token)
            }
        };
        let cert = CertificateDer::from_pem_slice(&cert)?;
        let key = PrivateKeyDer::from_pem_slice(&key)?;
        ensure!(token.len() == 16, "invalid saved reader token");
        let mut code = Sha256::digest(&cert).to_vec();
        code.extend_from_slice(&token);
        let config = ServerConfig::builder()
            .with_no_client_auth()
            .with_single_cert(vec![cert], key)?;
        tx.commit()?;
        Ok(Self {
            tls: TlsAcceptor::from(Arc::new(config)),
            authorization: format!("Bearer {}", URL_SAFE_NO_PAD.encode(token)),
            pairing_code: URL_SAFE_NO_PAD.encode(code),
        })
    }
}
