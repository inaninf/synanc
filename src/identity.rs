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

struct Credentials {
    certificate_pem: Vec<u8>,
    key_pem: Vec<u8>,
    token: Vec<u8>,
}

impl Identity {
    pub fn load(db: &mut Connection, state: &Path) -> Result<Self> {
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
        let credentials = match stored {
            Some(credentials) => credentials,
            None => {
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
        let token = credentials.token;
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

fn generate_credentials(state: &Path) -> Result<Credentials> {
    let temp = tempfile::tempdir_in(state)?;
    let output = Command::new("openssl")
        .current_dir(temp.path())
        .args(["req", "-x509", "-newkey", "rsa:2048", "-sha256", "-nodes"])
        .args(["-days", "3650", "-subj", "/CN=synanc"])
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
    let mut token = vec![0u8; 16];
    getrandom::fill(&mut token).map_err(|e| anyhow::anyhow!("{e}"))?;
    Ok(Credentials {
        certificate_pem,
        key_pem,
        token,
    })
}
