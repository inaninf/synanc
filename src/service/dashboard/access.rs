//! One Firefox profile at a time. Persist only digests of random credentials.
use super::super::{management_lock, write_file};
use anyhow::{Result, anyhow};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::fs;
use std::io::ErrorKind;
use std::path::{Path, PathBuf};
use std::time::SystemTime;
use subtle::ConstantTimeEq;

const ACCESS: &str = "dashboard-access.json";
const LIFETIME: u64 = 600;

// A retiring process and its replacement can briefly share a state directory.
// Use the identity loaded by this listener, even if the profile file changed.
pub(crate) struct Grants {
    state: PathBuf,
    dashboard: Identity,
}

#[derive(Clone, Deserialize, PartialEq, Serialize)]
struct Identity {
    port: u16,
    fingerprint: String,
}

#[derive(Default, Deserialize, Serialize)]
struct Access {
    dashboard: Option<Identity>,
    // The first dashboard release ignores the identity. Read its old
    // records on upgrade, but leave those fields empty for a retiring job.
    #[serde(rename = "bound_offer", alias = "offer")]
    offer: Option<Offer>,
    #[serde(rename = "bound_browser", alias = "browser")]
    browser: Option<[u8; 32]>,
}

#[derive(Deserialize, Serialize)]
struct Offer {
    issued: u64,
    digest: [u8; 32],
}

fn now() -> Result<u64> {
    Ok(SystemTime::now()
        .duration_since(SystemTime::UNIX_EPOCH)?
        .as_secs())
}

fn generate() -> Result<String> {
    let mut secret = [0; 32];
    getrandom::fill(&mut secret).map_err(|e| anyhow!("{e}"))?;
    Ok(URL_SAFE_NO_PAD.encode(secret))
}

impl Identity {
    fn from_profile(profile: &super::Profile) -> Result<Self> {
        Ok(Self {
            port: profile.port,
            fingerprint: profile.fingerprint()?,
        })
    }
}

impl Grants {
    pub fn new(state: PathBuf, profile: &super::Profile) -> Result<Self> {
        Ok(Self {
            state,
            dashboard: Identity::from_profile(profile)?,
        })
    }

    fn read(&self) -> Result<Access> {
        let mut access: Access = match fs::read(self.state.join(ACCESS)) {
            Ok(bytes) => serde_json::from_slice(&bytes)?,
            Err(e) if e.kind() == ErrorKind::NotFound => return Ok(Access::default()),
            Err(e) => return Err(e.into()),
        };
        // For pre-upgrade grants, only accept the installed profile.
        if access.dashboard.is_none() {
            let installed = super::Profile::load(&self.state)?;
            access.dashboard = Some(Identity::from_profile(&installed)?);
        }
        if access.dashboard.as_ref() != Some(&self.dashboard) {
            return Ok(Access::default());
        }
        Ok(access)
    }

    fn save(&self, mut access: Access) -> Result<()> {
        access.dashboard = Some(self.dashboard.clone());
        write_file(&self.state.join(ACCESS), &serde_json::to_vec(&access)?)
    }

    // Called under the management lock. Asking for a replacement does not
    // disconnect a working tab until someone actually redeems the new code.
    pub fn offer(&self) -> Result<String> {
        let code = generate()?;
        let mut access = self.read()?;
        access.offer = Some(Offer {
            issued: now()?,
            digest: Sha256::digest(code.as_bytes()).into(),
        });
        self.save(access)?;
        Ok(code)
    }

    pub fn redeem(&self, code: &[u8]) -> Result<Option<String>> {
        let _lock = management_lock(&self.state)?;
        self.redeem_at(code, now()?)
    }

    fn redeem_at(&self, code: &[u8], current: u64) -> Result<Option<String>> {
        let mut access = self.read()?;
        let Some(offer) = access.offer.take() else {
            return Ok(None);
        };
        let expired = current
            .checked_sub(offer.issued)
            .is_none_or(|age| age >= LIFETIME);
        if expired {
            // A later clock correction must not revive an expired offer.
            self.save(access)?;
            return Ok(None);
        }
        if !bool::from(offer.digest.ct_eq(&Sha256::digest(code))) {
            return Ok(None);
        }
        let token = generate()?;
        access.browser = Some(Sha256::digest(token.as_bytes()).into());
        self.save(access)?;
        Ok(Some(token))
    }

    pub fn authorized(&self, token: &[u8]) -> Result<bool> {
        Ok(self
            .read()?
            .browser
            .is_some_and(|digest| bool::from(digest.ct_eq(&Sha256::digest(token)))))
    }
}

pub fn revoke(state: &Path) -> Result<()> {
    match fs::remove_file(state.join(ACCESS)) {
        Ok(()) => Ok(()),
        Err(e) if e.kind() == ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e.into()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture(state: &Path, port: u16, fingerprint: &str) -> Grants {
        Grants {
            state: state.into(),
            dashboard: Identity {
                port,
                fingerprint: fingerprint.into(),
            },
        }
    }

    #[test]
    fn only_the_matching_port_and_certificate_can_use_a_grant() -> Result<()> {
        let state = tempfile::Builder::new()
            .permissions(std::os::unix::fs::PermissionsExt::from_mode(0o700))
            .tempdir()?;
        let active = fixture(state.path(), 1234, "current");
        let others = [
            fixture(state.path(), 1235, "current"),
            fixture(state.path(), 1234, "previous"),
        ];
        let code = active.offer()?;
        for other in &others {
            assert!(other.redeem(code.as_bytes())?.is_none());
        }
        let token = active.redeem(code.as_bytes())?.unwrap();
        for other in &others {
            assert!(!other.authorized(token.as_bytes())?);
        }
        assert!(active.authorized(token.as_bytes())?);
        Ok(())
    }

    #[test]
    fn rejected_expired_offers_stay_expired_after_a_clock_correction() -> Result<()> {
        let state = tempfile::Builder::new()
            .permissions(std::os::unix::fs::PermissionsExt::from_mode(0o700))
            .tempdir()?;
        let grants = fixture(state.path(), 1234, "fixture");
        let original = grants.offer()?;
        let token = grants.redeem(original.as_bytes())?.unwrap();
        for offset in [LIFETIME as i64, -1] {
            let code = grants.offer()?;
            let issued = grants.read()?.offer.unwrap().issued;
            let invalid_time = issued.checked_add_signed(offset).unwrap();
            assert!(grants.redeem_at(code.as_bytes(), invalid_time)?.is_none());
            assert!(grants.redeem_at(code.as_bytes(), issued + 1)?.is_none());
            assert!(grants.authorized(token.as_bytes())?);
        }
        Ok(())
    }
}
