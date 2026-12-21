//! One fresh CPace exchange per attempt. Only the authenticated reader gets the HTTPS credentials.

#[cfg(feature = "jni")]
mod android;

use anyhow::{Result, anyhow, ensure};
use pake_cpace::{
    BIG_Y_BYTES, CPace, ChannelIdentifier, NoAD, SESSION_ID_BYTES, SessionAD, SharedKey,
};
use ring::aead::{Aad, CHACHA20_POLY1305, LessSafeKey, NONCE_LEN, Nonce, UnboundKey};
use ring::hkdf::{HKDF_SHA256, Salt};

pub const GREETING: &[u8] = b"synanc-pair-v1";
const CHANNEL: ChannelIdentifier = ChannelIdentifier {
    id_a: b"synanc laptop",
    id_b: b"synanc reader",
    extra_context: &[GREETING],
};

const CHALLENGE_LEN: usize = SESSION_ID_BYTES + BIG_Y_BYTES;
const CONFIRMATION_LEN: usize = 64;
pub const REPLY_LEN: usize = BIG_Y_BYTES + CONFIRMATION_LEN;
// Big-endian HTTPS port followed by the existing 64-character pairing credential.
const CREDENTIAL_LEN: usize = 2 + 64;
const DELIVERY_LEN: usize = CONFIRMATION_LEN + NONCE_LEN + CREDENTIAL_LEN + 16;

fn credential_key(shared: SharedKey) -> LessSafeKey {
    let prk = Salt::new(HKDF_SHA256, GREETING).extract(&shared);
    let key = prk
        .expand(&[b"synanc HTTPS credentials"], &CHACHA20_POLY1305)
        .expect("the AEAD key length fits in HKDF output");
    LessSafeKey::new(UnboundKey::from(key))
}

fn random_bytes<const N: usize>() -> Result<[u8; N]> {
    let mut bytes = [0; N];
    getrandom::fill(&mut bytes).map_err(|e| anyhow!("{e}"))?;
    Ok(bytes)
}

pub struct Challenge(CPace);

impl Challenge {
    pub fn new(code: &[u8; 8]) -> Result<Self> {
        let session_id = random_bytes()?;
        let cpace = CPace::new(&session_id, code, &CHANNEL, &SessionAD { session_id })
            .map_err(|e| anyhow!("{e}"))?;
        Ok(Self(cpace))
    }

    pub fn message(&self) -> &[u8] {
        self.0.message()
    }

    /// Consume the challenge, including when the reader fails to confirm the key.
    pub fn deliver(self, reply: &[u8; REPLY_LEN], port: u16, credential: &str) -> Result<Vec<u8>> {
        ensure!(
            port != 0 && credential.len() == 64,
            "invalid laptop settings"
        );
        let (message, tag) = reply.split_at(BIG_Y_BYTES);
        let (session, _) = self
            .0
            .initiator_process_message::<NoAD>(message.to_vec())
            .map_err(|_| anyhow!("invalid reader message"))?;
        let confirmation = session.tag();
        let shared = session
            .verify_tag(tag)
            .map_err(|_| anyhow!("reader confirmation failed"))?;

        let nonce = random_bytes()?;
        let mut sealed = [port.to_be_bytes().as_slice(), credential.as_bytes()].concat();
        credential_key(shared)
            .seal_in_place_append_tag(
                Nonce::assume_unique_for_key(nonce),
                Aad::from(GREETING),
                &mut sealed,
            )
            .map_err(|_| anyhow!("could not encrypt credentials"))?;
        Ok([confirmation.as_slice(), &nonce, &sealed].concat())
    }
}

/// Keep the exchange state on the stack while Kotlin handles Wi-Fi socket I/O.
/// The transport receives only public messages and fixed response sizes.
pub fn pair_reader(
    code: &[u8],
    mut exchange: impl FnMut(&[u8], usize) -> Result<Vec<u8>>,
) -> Result<Vec<u8>> {
    ensure!(
        code.len() == 8 && code.iter().all(u8::is_ascii_digit),
        "expected eight digits"
    );
    let challenge = exchange(GREETING, CHALLENGE_LEN)?;
    let (message, ad) = CPace::responder_process_message::<SessionAD>(challenge)
        .map_err(|_| anyhow!("invalid laptop message"))?;
    let cpace = CPace::new(&ad.session_id, code, &CHANNEL, &NoAD {}).map_err(|e| anyhow!("{e}"))?;
    let session = message
        .finish(cpace)
        .map_err(|_| anyhow!("invalid laptop message"))?;
    let reply = [session.own_message(), &session.tag()].concat();
    let mut delivery = exchange(&reply, DELIVERY_LEN)?;
    ensure!(delivery.len() == DELIVERY_LEN, "invalid delivery size");
    let (tag, body) = delivery.split_at_mut(CONFIRMATION_LEN);
    let shared = session
        .verify_tag(tag)
        .map_err(|_| anyhow!("laptop confirmation failed"))?;
    let (nonce, sealed) = body.split_at_mut(NONCE_LEN);
    let nonce = Nonce::try_assume_unique_for_key(nonce).map_err(|_| anyhow!("invalid nonce"))?;
    let plaintext = credential_key(shared)
        .open_in_place(nonce, Aad::from(GREETING), sealed)
        .map_err(|_| anyhow!("invalid credential delivery"))?;
    Ok(plaintext.to_vec())
}

#[cfg(test)]
mod tests {
    use super::*;

    const CODE: &[u8; 8] = b"00012345";
    const CREDENTIAL: &str = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

    fn pair(code: &[u8], edit: impl Fn(&mut Vec<u8>)) -> Result<Vec<u8>> {
        let mut challenge = Some(Challenge::new(CODE)?);
        pair_reader(code, |request, size| {
            let mut response = if request == GREETING {
                challenge.as_ref().unwrap().message().to_vec()
            } else {
                let mut delivery =
                    challenge
                        .take()
                        .unwrap()
                        .deliver(request.try_into()?, 8787, CREDENTIAL)?;
                assert!(
                    !delivery
                        .windows(64)
                        .any(|window| window == CREDENTIAL.as_bytes())
                );
                edit(&mut delivery);
                delivery
            };
            response.truncate(size);
            Ok(response)
        })
    }

    #[test]
    fn only_the_matching_reader_gets_the_port_and_credential() -> Result<()> {
        let result = pair(CODE, |_| {})?;
        assert_eq!(&result[..2], &8787u16.to_be_bytes());
        assert_eq!(&result[2..], CREDENTIAL.as_bytes());
        assert!(pair(b"00012346", |_| panic!("wrong code received a delivery")).is_err());
        Ok(())
    }

    #[test]
    fn altered_or_incomplete_deliveries_fail() {
        for offset in [
            0,
            CONFIRMATION_LEN,
            CONFIRMATION_LEN + NONCE_LEN,
            DELIVERY_LEN - 1,
        ] {
            assert!(pair(CODE, |data| data[offset] ^= 1).is_err());
        }
        assert!(pair(CODE, |data| data.truncate(DELIVERY_LEN - 1)).is_err());
    }

    #[test]
    fn a_reply_does_not_authorize_a_second_challenge() -> Result<()> {
        let first = Challenge::new(CODE)?;
        let mut other = Some(Challenge::new(CODE)?);
        let mut saw_reply = false;
        let result = pair_reader(CODE, |request, _| {
            if request == GREETING {
                return Ok(first.message().to_vec());
            }
            saw_reply = true;
            let replay = request.try_into()?;
            assert!(
                other
                    .take()
                    .unwrap()
                    .deliver(replay, 8787, CREDENTIAL)
                    .is_err()
            );
            anyhow::bail!("end of test")
        });
        assert!(saw_reply && result.is_err());
        Ok(())
    }
}
