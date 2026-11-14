use aes::Aes128;
use ccm::aead::{AeadInOut, KeyInit};
use ccm::consts::{U8, U13};
use ccm::{Ccm, Tag};
use hkdf::Hkdf;
use std::sync::Arc;

use oms_signer_api::{CardChannel, ChannelError};
use secp256k1::ecdsa::Signature;
use secp256k1::{Message, PublicKey, Secp256k1, SecretKey, ecdh};
use sha2::{Digest, Sha256};
use zeroize::Zeroizing;

use crate::apdu::SW_OK;
use crate::{
    ApplicationStatus, Identification, KeycardError, RandomSource, SessionKeys, SystemRandom,
    handshake_salt,
};

type Cipher = Ccm<Aes128, U8, U13>;
const LABEL: &[u8] = b"sc_v2_ccm";
const NONCE_LEN: usize = 13;
const TAG_LEN: usize = 8;
const POINT_LEN: usize = 65;
const HEADER_LEN: usize = 5;
const CLA: u8 = 0x80;
const OPEN: u8 = 0x10;
const SECURED: u8 = 0x18;

/// An authenticated v2 channel on the connection that performed SELECT.
/// Authentication proves possession of the declared key, regardless of its issuer.
///
/// The channel owns its transport so an authorized session can be held by a `Signer`
/// between calls; closing the channel closes the connection.
pub struct SecureChannel {
    transport: Arc<dyn CardChannel>,
    keys: Option<SessionKeys>,
    counter: [u8; NONCE_LEN],
    pending: bool,
}

impl SecureChannel {
    /// The caller must supply the SELECT result from this same connection.
    /// Any failure closes the connection; there is no fallback protocol.
    pub fn open(
        transport: Arc<dyn CardChannel>,
        identification: &Identification,
    ) -> Result<Self, KeycardError> {
        Self::open_with_random(transport, identification, &mut SystemRandom)
    }

    pub(crate) fn open_with_random(
        transport: Arc<dyn CardChannel>,
        identification: &Identification,
        random: &mut impl RandomSource,
    ) -> Result<Self, KeycardError> {
        match establish(transport.as_ref(), identification, random) {
            Ok(keys) => Ok(Self {
                transport,
                keys: Some(keys),
                counter: [0; NONCE_LEN],
                pending: false,
            }),
            Err(error) => {
                transport.close();
                Err(error)
            }
        }
    }

    /// Reads the authenticated application status: PIN and PUK tries left plus whether
    /// the card holds a key. For initialized cards only; the applet does not expose
    /// status before initialization.
    pub fn read_status(&mut self) -> Result<ApplicationStatus, KeycardError> {
        let data = self.exchange([CLA, 0xF2, 0, 0], &[])?;
        match ApplicationStatus::parse(&data) {
            Ok(status) => Ok(status),
            Err(error) => {
                self.close();
                Err(error)
            }
        }
    }

    /// Sends one command inside the channel. Any failure closes it: after a rejected
    /// inner status word the card has consumed the counter but the host has not, so the
    /// channel is desynchronised and must not be reused.
    pub(crate) fn exchange(
        &mut self,
        header: [u8; 4],
        data: &[u8],
    ) -> Result<Zeroizing<Vec<u8>>, KeycardError> {
        let result = (|| {
            let request = self.begin(header, data)?;
            let response = transmit(self.transport.as_ref(), &request)?;
            self.finish(&response)
        })();
        if result.is_err() {
            self.close();
        }
        result
    }

    fn begin(&mut self, header: [u8; 4], data: &[u8]) -> Result<Vec<u8>, KeycardError> {
        if self.pending {
            self.close();
            return Err(KeycardError::ExchangeInProgress);
        }
        let keys = self
            .keys
            .as_ref()
            .ok_or(KeycardError::SecureChannelClosed)?;
        // The applet rejects the all-ones exchange rather than returning its response.
        if self.counter == [0xFF; NONCE_LEN] {
            self.close();
            return Err(KeycardError::CounterExhausted);
        }
        let max_data = usize::from(u8::MAX) - HEADER_LEN - TAG_LEN;
        if data.len() > max_data {
            return Err(KeycardError::CommandTooLong);
        }
        let mut inner = Zeroizing::new(Vec::with_capacity(HEADER_LEN + data.len()));
        inner.extend_from_slice(&header);
        inner.push(data.len() as u8);
        inner.extend_from_slice(data);
        let tag = Cipher::new(keys.host_to_card().into())
            .encrypt_inout_detached((&self.counter).into(), b"", inner.as_mut_slice().into())
            .map_err(|_| KeycardError::AuthenticationFailed)?;

        let mut request = command(SECURED, inner.len() + tag.len());
        request.extend_from_slice(&inner);
        request.extend_from_slice(&tag);
        self.pending = true;
        Ok(request)
    }

    fn finish(&mut self, response: &[u8]) -> Result<Zeroizing<Vec<u8>>, KeycardError> {
        let keys = self
            .keys
            .as_ref()
            .ok_or(KeycardError::SecureChannelClosed)?;
        if !self.pending {
            self.close();
            return Err(KeycardError::UnexpectedResponse);
        }
        let data = outer_data(response)?;
        if !(TAG_LEN + 2..=256).contains(&data.len()) {
            return Err(KeycardError::InvalidResponse);
        }
        let (ciphertext, tag) = data.split_at(data.len() - TAG_LEN);
        let mut plaintext = Zeroizing::new(ciphertext.to_vec());
        Cipher::new(keys.card_to_host().into())
            .decrypt_inout_detached(
                (&self.counter).into(),
                b"",
                plaintext.as_mut_slice().into(),
                &Tag::<U8>::try_from(tag).map_err(|_| KeycardError::InvalidResponse)?,
            )
            .map_err(|_| KeycardError::AuthenticationFailed)?;

        let length = plaintext.len() - 2;
        let status = u16::from_be_bytes([plaintext[length], plaintext[length + 1]]);
        if status != SW_OK {
            return Err(KeycardError::CardRejected(status));
        }
        plaintext.truncate(length);
        for byte in self.counter.iter_mut().rev() {
            *byte = byte.wrapping_add(1);
            if *byte != 0 {
                break;
            }
        }
        self.pending = false;
        if self.counter == [0xFF; NONCE_LEN] {
            self.close();
        }
        Ok(plaintext)
    }

    fn close(&mut self) {
        self.pending = false;
        if self.keys.take().is_some() {
            self.transport.close();
        }
    }

    /// Hands the connection back after wiping the session keys, without closing it.
    ///
    /// `FACTORY RESET` is answered in plaintext outside the channel and resets the
    /// card-side keys itself, so the one command is sent on this connection after the
    /// handshake proved the identity and before the caller closes it.
    pub(crate) fn release(mut self) -> Arc<dyn CardChannel> {
        self.pending = false;
        self.keys = None;
        Arc::clone(&self.transport)
    }
}

impl Drop for SecureChannel {
    fn drop(&mut self) {
        self.close();
    }
}

fn establish(
    transport: &dyn CardChannel,
    identification: &Identification,
    random: &mut impl RandomSource,
) -> Result<SessionKeys, KeycardError> {
    if !identification.application().capabilities().secure_channel() {
        return Err(KeycardError::SecureChannelUnavailable);
    }
    if !transport.is_connected() {
        return Err(KeycardError::Channel(ChannelError::Disconnected));
    }
    let salt = handshake_salt(random).map_err(|_| KeycardError::RandomUnavailable)?;
    let mut scalar = Zeroizing::new([0u8; 32]);
    random
        .fill_bytes(scalar.as_mut())
        .map_err(|_| KeycardError::RandomUnavailable)?;
    let mut ephemeral =
        SecretKey::from_slice(scalar.as_ref()).map_err(|_| KeycardError::RandomUnavailable)?;
    drop(scalar);
    let result = (|| {
        let secp = Secp256k1::new();
        let host = PublicKey::from_secret_key(&secp, &ephemeral).serialize_uncompressed();
        let mut request = command(OPEN, salt.len() + host.len());
        request.extend_from_slice(&salt);
        request.extend_from_slice(&host);
        let response = transmit(transport, &request)?;
        let data = outer_data(&response)?;
        if !(POINT_LEN + 8..=POINT_LEN + 72).contains(&data.len()) || data[0] != 0x04 {
            return Err(KeycardError::InvalidResponse);
        }
        let (card_bytes, der) = data.split_at(POINT_LEN);
        let card = PublicKey::from_slice(card_bytes).map_err(|_| KeycardError::InvalidResponse)?;
        let identity = PublicKey::from_slice(identification.identity().identity_public_key())
            .map_err(|_| KeycardError::InvalidCertificate)?;

        let mut transcript = Sha256::new();
        for field in [LABEL, &salt, &host, card_bytes] {
            transcript.update(field);
        }
        let digest = Message::from_digest(transcript.finalize().into());
        let mut signature =
            Signature::from_der(der).map_err(|_| KeycardError::AuthenticationFailed)?;
        if signature.serialize_der().as_ref() != der {
            return Err(KeycardError::AuthenticationFailed);
        }
        // Java Card may emit either S form; libsecp256k1 only verifies low S.
        signature.normalize_s();
        secp.verify_ecdsa(&digest, &signature, &identity)
            .map_err(|_| KeycardError::AuthenticationFailed)?;

        let point = Zeroizing::new(ecdh::shared_secret_point(&card, &ephemeral));
        let mut okm = Zeroizing::new([0u8; crate::SESSION_OKM_LEN]);
        Hkdf::<Sha256>::new(Some(&salt), &point[..32])
            .expand(LABEL, okm.as_mut())
            .map_err(|_| KeycardError::AuthenticationFailed)?;
        Ok(SessionKeys::from_okm(okm))
    })();
    ephemeral.non_secure_erase();
    result
}

fn command(ins: u8, length: usize) -> Vec<u8> {
    let mut apdu = Vec::with_capacity(HEADER_LEN + length);
    apdu.extend_from_slice(&[CLA, ins, 0, 0, length as u8]);
    apdu
}

fn transmit(transport: &dyn CardChannel, request: &[u8]) -> Result<Vec<u8>, KeycardError> {
    let response = transport.transmit(request).map_err(KeycardError::Channel)?;
    if let [0x61, length] = response.as_slice() {
        return transport
            .transmit(&[0x00, 0xC0, 0, 0, *length])
            .map_err(KeycardError::Channel);
    }
    Ok(response)
}

fn outer_data(response: &[u8]) -> Result<&[u8], KeycardError> {
    let (data, status) = response
        .split_last_chunk()
        .ok_or(KeycardError::InvalidResponse)?;
    match u16::from_be_bytes(*status) {
        SW_OK => Ok(data),
        status => Err(KeycardError::OuterStatus(status)),
    }
}

#[cfg(test)]
#[path = "v2_tests.rs"]
mod tests;
