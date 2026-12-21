use crate::service::Readiness;
use crate::{Pairing, discovery, open_private_file, read_or_rotate_pairing, service};
use anyhow::{Context, Result, anyhow, bail, ensure};
use std::io::{self, IsTerminal, Write};
use std::net::SocketAddr;
use std::path::Path;
use std::time::Duration;
use synanc_pairing::{Challenge, GREETING, REPLY_LEN};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::signal::unix::{SignalKind, signal};
use tokio::time::timeout;

pub const WINDOW: Duration = Duration::from_secs(120);
const ATTEMPTS: usize = 3;

fn short_code() -> Result<[u8; 8]> {
    // Discard the incomplete last range so every eight-digit string is equally likely.
    const RANGE: u32 = 100_000_000;
    loop {
        let n = getrandom::u32().map_err(|e| anyhow!("{e}"))?;
        if n < u32::MAX - u32::MAX % RANGE {
            let digits = format!("{:08}", n % RANGE);
            return Ok(digits.as_bytes().try_into()?);
        }
    }
}

fn installed_listener(state: &Path) -> Result<SocketAddr> {
    let configured = service::settings(state)?.listen;
    match service::readiness(state, configured)? {
        Readiness::Ready => Ok(configured),
        Readiness::Stopped => {
            bail!("no installed server is ready. Check 'synanc status' or use --print-only")
        }
        Readiness::RestartRequired(address) => {
            bail!("still serving on {address}. Check 'synanc status' before pairing")
        }
    }
}

pub struct Session {
    _lock: std::fs::File,
    listener: TcpListener,
    pub address: SocketAddr,
    pub code: [u8; 8],
    https: SocketAddr,
    credential: String,
}

// Keep the advertised address and credential valid through delivery and cleanup.
pub fn session_lock(state: &Path) -> Result<std::fs::File> {
    let lock = open_private_file(&state.join("pairing.lock"))?;
    lock.try_lock().context(
        "another pairing session or service command is active. Close it or wait and retry",
    )?;
    Ok(lock)
}

impl Session {
    pub async fn open(
        state: &Path,
        foreground: Option<SocketAddr>,
        pairing: Pairing,
    ) -> Result<Self> {
        if foreground.is_none() {
            service::private_directory(state)?;
        }
        let lock = session_lock(state)?;
        let https = match foreground {
            Some(address) => address,
            None => installed_listener(state)?,
        };
        ensure!(https.port() != 0, "supply the actual HTTPS port");
        let listener = TcpListener::bind((https.ip(), 0))
            .await
            .context("opening pairing listener")?;
        let address = listener.local_addr()?;
        let code = short_code()?;

        // Reject a busy or unbindable session before revoking any working credentials.
        let credential = read_or_rotate_pairing(state, pairing)?;
        Ok(Self {
            _lock: lock,
            listener,
            address,
            code,
            https,
            credential,
        })
    }

    pub async fn run(self, advertise: bool, cancel: impl Future<Output = ()>) -> Result<Outcome> {
        let publisher = if advertise && self.https.is_ipv4() && !self.https.ip().is_loopback() {
            discovery::advertise(self.https, self.address.port())
        } else {
            None
        };
        let outcome = tokio::select! {
            result = serve(self.listener, &self.code, self.https.port(), &self.credential) =>
                result.map(|()| Outcome::Sent),
            _ = cancel => Ok(Outcome::Cancelled),
        };
        if let Some(mut helper) = publisher {
            // wait() first closes the helper's stdin, asking it to stop publication.
            helper
                .wait()
                .await
                .context("waiting for discovery cleanup")?;
        }
        outcome
    }
}

pub enum Outcome {
    Sent,
    Cancelled,
}

pub async fn run(state: &Path, foreground: Option<SocketAddr>, pairing: Pairing) -> Result<()> {
    let mut interrupt = signal(SignalKind::interrupt())?;
    let mut terminate = signal(SignalKind::terminate())?;
    let mut hangup = signal(SignalKind::hangup())?;
    let session = Session::open(state, foreground, pairing).await?;
    let address = session.address;
    if address.ip().is_unspecified() {
        eprintln!(
            "For manual pairing, use the laptop's Wi-Fi address with port {}.",
            address.port()
        );
    } else {
        eprintln!("Pairing address: {address}");
    }
    eprintln!("Enter this code on the reader within two minutes. Three attempts. Ctrl-C cancels.");
    println!("{}", std::str::from_utf8(&session.code)?);
    io::stdout().flush()?;

    let cancel = async {
        tokio::select! {
            _ = interrupt.recv() => (),
            _ = terminate.recv() => (),
            _ = hangup.recv() => (),
        }
    };
    if let Outcome::Sent = session.run(io::stdout().is_terminal(), cancel).await? {
        eprintln!("Pairing credentials sent.");
    }
    Ok(())
}

async fn serve(listener: TcpListener, code: &[u8; 8], port: u16, credential: &str) -> Result<()> {
    timeout(WINDOW, accept_reader(listener, code, port, credential))
        .await
        .context("pairing expired. Run 'synanc pairing' for a new code")?
}

async fn accept_reader(
    listener: TcpListener,
    code: &[u8; 8],
    port: u16,
    credential: &str,
) -> Result<()> {
    // Serialize attempts so parallel connections cannot race the limit or redeem the code twice.
    let mut remaining = ATTEMPTS;
    loop {
        let (mut stream, _) = listener.accept().await?;
        let mut greeting = [0; GREETING.len()];
        let read = timeout(Duration::from_secs(3), stream.read_exact(&mut greeting)).await;
        if !matches!(read, Ok(Ok(_))) || greeting != GREETING {
            continue;
        }
        remaining -= 1;
        let attempt = authorize(&mut stream, code, port, credential);
        if let Ok(Ok(delivery)) = timeout(Duration::from_secs(10), attempt).await {
            // The code is spent even if the reader disconnects during delivery.
            drop(listener);
            stream.write_all(&delivery).await?;
            return Ok(());
        }
        if remaining == 0 {
            bail!("pairing attempts exhausted. Run 'synanc pairing' for a new code");
        }
        eprintln!("Pairing attempt failed. Attempts remaining: {remaining}");
    }
}

async fn authorize(
    stream: &mut TcpStream,
    code: &[u8; 8],
    port: u16,
    credential: &str,
) -> Result<Vec<u8>> {
    let challenge = Challenge::new(code)?;
    stream.write_all(challenge.message()).await?;
    let mut reply = [0; REPLY_LEN];
    stream.read_exact(&mut reply).await?;
    challenge.deliver(&reply, port, credential)
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::time::Instant;

    #[tokio::test]
    async fn cancellation_releases_the_listener_and_pairing_lock() -> Result<()> {
        let state = tempfile::tempdir()?;
        let lock_path = state.path().join("pairing.lock");
        let lock = open_private_file(&lock_path)?;
        lock.try_lock()?;
        let listener = TcpListener::bind("127.0.0.1:0").await?;
        let address = listener.local_addr()?;
        let session = Session {
            _lock: lock,
            listener,
            address,
            code: *b"01234567",
            https: "127.0.0.1:8787".parse()?,
            credential: "a".repeat(64),
        };
        assert!(matches!(
            session.run(false, async {}).await?,
            Outcome::Cancelled
        ));
        open_private_file(&lock_path)?.try_lock()?;
        TcpListener::bind(address).await?;
        Ok(())
    }

    #[tokio::test(start_paused = true)]
    async fn unused_session_expires_and_drops_the_listener() -> Result<()> {
        let listener = TcpListener::bind("127.0.0.1:0").await?;
        let address = listener.local_addr()?;
        let start = Instant::now();
        let result = serve(listener, b"01234567", 8787, &"a".repeat(64)).await;
        assert!(result.unwrap_err().to_string().contains("expired"));
        assert_eq!(start.elapsed(), Duration::from_secs(120));
        TcpListener::bind(address).await?;
        Ok(())
    }
}
