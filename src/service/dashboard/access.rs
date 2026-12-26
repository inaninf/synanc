//! One Firefox profile at a time. Persist only digests of random credentials.
use super::super::{management_lock, write_file};
use anyhow::{Result, anyhow};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::fs;
use std::io::ErrorKind;
use std::path::Path;
use std::time::SystemTime;
use subtle::ConstantTimeEq;

const ACCESS: &str = "dashboard-access.json";
const LIFETIME: u64 = 600;

#[derive(Default, Deserialize, Serialize)]
struct Access {
    offer: Option<Offer>,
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

impl Access {
    fn read(state: &Path) -> Result<Self> {
        match fs::read(state.join(ACCESS)) {
            Ok(bytes) => Ok(serde_json::from_slice(&bytes)?),
            Err(e) if e.kind() == ErrorKind::NotFound => Ok(Self::default()),
            Err(e) => Err(e.into()),
        }
    }

    fn save(&self, state: &Path) -> Result<()> {
        write_file(&state.join(ACCESS), &serde_json::to_vec(self)?)
    }
}

// Called under the management lock. Asking for a replacement does not
// disconnect a working tab until someone actually redeems the new code.
pub fn offer(state: &Path) -> Result<String> {
    let code = generate()?;
    let mut access = Access::read(state)?;
    access.offer = Some(Offer {
        issued: now()?,
        digest: Sha256::digest(code.as_bytes()).into(),
    });
    access.save(state)?;
    Ok(code)
}

pub fn redeem(state: &Path, code: &[u8]) -> Result<Option<String>> {
    let _lock = management_lock(state)?;
    redeem_at(state, code, now()?)
}

fn redeem_at(state: &Path, code: &[u8], current: u64) -> Result<Option<String>> {
    let mut access = Access::read(state)?;
    let Some(offer) = access.offer.take() else {
        return Ok(None);
    };
    let expired = current
        .checked_sub(offer.issued)
        .is_none_or(|age| age >= LIFETIME);
    if expired {
        // A later clock correction must not revive an expired offer.
        access.save(state)?;
        return Ok(None);
    }
    if !bool::from(offer.digest.ct_eq(&Sha256::digest(code))) {
        return Ok(None);
    }
    let token = generate()?;
    access.browser = Some(Sha256::digest(token.as_bytes()).into());
    access.save(state)?;
    Ok(Some(token))
}

pub fn authorized(state: &Path, token: &[u8]) -> Result<bool> {
    Ok(Access::read(state)?
        .browser
        .is_some_and(|digest| bool::from(digest.ct_eq(&Sha256::digest(token)))))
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

    #[test]
    fn rejected_expired_offers_stay_expired_after_a_clock_correction() -> Result<()> {
        let state = tempfile::Builder::new()
            .permissions(std::os::unix::fs::PermissionsExt::from_mode(0o700))
            .tempdir()?;
        let state = state.path();
        let original = offer(state)?;
        let token = redeem(state, original.as_bytes())?.unwrap();
        for offset in [LIFETIME as i64, -1] {
            let code = offer(state)?;
            let issued = Access::read(state)?.offer.unwrap().issued;
            let invalid_time = issued.checked_add_signed(offset).unwrap();
            assert!(redeem_at(state, code.as_bytes(), invalid_time)?.is_none());
            assert!(redeem_at(state, code.as_bytes(), issued + 1)?.is_none());
            assert!(authorized(state, token.as_bytes())?);
        }
        Ok(())
    }
}
