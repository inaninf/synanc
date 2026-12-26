use crate::pairing::{Outcome, Session};
use anyhow::{Result, anyhow};
use serde_json::{Value, json};
use std::time::Duration;
use tokio::sync::watch;
use tokio::task::JoinHandle;
use tokio::time::{Instant, sleep_until};

// The owning page polls once a second. Closing a tab can discard its final fetch.
const GRACE: Duration = Duration::from_secs(5);

pub(super) enum PairingAction {
    Renew,
    Cancel,
    Result,
}

pub(super) struct BrowserPairing {
    id: String,
    state: State,
}

enum State {
    Open {
        code: String,
        port: u16,
        expires: Instant,
        lease: watch::Sender<Instant>,
        task: JoinHandle<Result<Outcome>>,
    },
    Finished(Value),
}

impl BrowserPairing {
    pub fn start(session: Session) -> Result<Self> {
        let mut id = [0; 16];
        getrandom::fill(&mut id).map_err(|error| anyhow!("{error}"))?;
        let (lease, deadline) = watch::channel(Instant::now() + GRACE);
        Ok(Self {
            id: format!("{:032x}", u128::from_be_bytes(id)),
            state: State::Open {
                code: std::str::from_utf8(&session.code)?.to_owned(),
                port: session.address.port(),
                expires: session.expires,
                lease,
                task: tokio::spawn(session.run(true, disconnected(deadline))),
            },
        })
    }

    pub fn belongs_to(&self, id: &str) -> bool {
        self.id == id
    }

    pub fn is_open(&self) -> bool {
        matches!(&self.state, State::Open { task, .. } if !task.is_finished())
    }

    pub async fn poll(&mut self) -> Value {
        if let State::Open {
            code,
            port,
            expires,
            lease,
            task,
        } = &self.state
        {
            let now = Instant::now();
            if !task.is_finished() && now < *expires && renew(lease, now) {
                return json!({
                    "id": self.id,
                    "code": code,
                    "port": port,
                    "remaining": (*expires - now).as_millis(),
                });
            }
        }
        self.finish().await
    }

    pub async fn cancel(&mut self) -> Value {
        if let State::Open { lease, .. } = &self.state {
            lease.send_replace(Instant::now());
        }
        self.finish().await
    }

    // If Cancel never reached us, checking delivery must let the lease expire.
    pub async fn result(&mut self) -> Value {
        if self.is_open() {
            return json!({"pending": true});
        }
        self.finish().await
    }

    // Await by reference: even if the HTTP request disappears during cleanup,
    // the next poll or cancellation must still see the actual delivery outcome.
    async fn finish(&mut self) -> Value {
        let result = match &mut self.state {
            State::Finished(result) => return result.clone(),
            State::Open { task, .. } => match task.await {
                Ok(Ok(Outcome::Sent)) => json!({"sent": true}),
                Ok(Ok(Outcome::Cancelled)) => json!({"cancelled": true}),
                Ok(Err(error)) => json!({"error": format!("{error:#}")}),
                Err(_) => {
                    json!({"error": "Could not confirm pairing. Check the reader or revoke access."})
                }
            },
        };
        self.state = State::Finished(result.clone());
        result
    }
}

fn renew(lease: &watch::Sender<Instant>, now: Instant) -> bool {
    lease.send_if_modified(|deadline| {
        if now >= *deadline {
            return false;
        }
        *deadline = now + GRACE;
        true
    })
}

async fn disconnected(mut lease: watch::Receiver<Instant>) {
    loop {
        let deadline = *lease.borrow_and_update();
        if Instant::now() >= deadline {
            return;
        }
        tokio::select! {
            _ = sleep_until(deadline) => (),
            result = lease.changed() => if result.is_err() { return; },
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::time::advance;

    #[tokio::test(start_paused = true)]
    async fn check_ins_extend_a_live_lease_but_never_revive_it() {
        let (lease, deadline) = watch::channel(Instant::now() + GRACE);
        let task = tokio::spawn(disconnected(deadline));
        for _ in 0..10 {
            advance(Duration::from_secs(1)).await;
            assert!(renew(&lease, Instant::now()));
            assert!(!task.is_finished());
        }
        advance(GRACE).await;
        assert!(!renew(&lease, Instant::now()));
        let expired = Instant::now();
        task.await.unwrap();
        assert_eq!(Instant::now(), expired);
    }
}
