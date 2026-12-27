//! Session secrets of this backend.
//!
//! Secure Channel v2 splits one HKDF output into two independent AES-128 keys, one
//! per direction (`docs/zh-CN/protocols/keycard.md` Secure Channel v2, `test-vectors/keycard/sources.json`). The card PIN is
//! the other secret this backend handles. All of them live only here, are erased on
//! drop and never reach `Debug`, `Display` or a log.

use std::fmt;
use std::sync::Mutex;

use zeroize::{Zeroize, Zeroizing};

use crate::error::KeycardError;
use crate::{RandomSource, SystemRandom};
use secp256k1::{Message, PublicKey, Secp256k1, SecretKey};
use sha2::{Digest, Sha256};

/// Bytes in each directional Secure Channel v2 key.
pub const SESSION_KEY_LEN: usize = 16;

/// Bytes in the HKDF output that carries both directional keys.
pub const SESSION_OKM_LEN: usize = SESSION_KEY_LEN * 2;

/// The two directional keys of one Secure Channel v2 session.
pub struct SessionKeys {
    host_to_card: Zeroizing<[u8; SESSION_KEY_LEN]>,
    card_to_host: Zeroizing<[u8; SESSION_KEY_LEN]>,
}

impl SessionKeys {
    /// Consumes and wipes the HKDF output; host-to-card is first, card-to-host second.
    pub fn from_okm(okm: Zeroizing<[u8; SESSION_OKM_LEN]>) -> Self {
        let mut host_to_card = Zeroizing::new([0; SESSION_KEY_LEN]);
        let mut card_to_host = Zeroizing::new([0; SESSION_KEY_LEN]);
        host_to_card.copy_from_slice(&okm[..SESSION_KEY_LEN]);
        card_to_host.copy_from_slice(&okm[SESSION_KEY_LEN..]);
        Self {
            host_to_card,
            card_to_host,
        }
    }

    /// The key that protects host-to-card traffic.
    pub fn host_to_card(&self) -> &[u8; SESSION_KEY_LEN] {
        &self.host_to_card
    }

    /// The key that protects card-to-host traffic.
    pub fn card_to_host(&self) -> &[u8; SESSION_KEY_LEN] {
        &self.card_to_host
    }

    /// Erases both keys now instead of waiting for the drop.
    pub fn clear(&mut self) {
        self.host_to_card.zeroize();
        self.card_to_host.zeroize();
    }
}

impl fmt::Debug for SessionKeys {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

/// Bytes in the six-digit card PIN the applet accepts.
pub const CARD_PIN_LEN: usize = 6;

/// The six-digit PIN of one card, valid only for the call that sends it.
pub struct CardPin(Zeroizing<[u8; CARD_PIN_LEN]>);

impl CardPin {
    /// Copies six ASCII digits out of `digits`; the caller keeps ownership of its
    /// own buffer and must erase it.
    pub fn new(digits: &[u8]) -> Result<Self, KeycardError> {
        if digits.len() != CARD_PIN_LEN || digits.iter().any(|digit| !digit.is_ascii_digit()) {
            return Err(KeycardError::InvalidPin);
        }
        let mut pin = Zeroizing::new([0u8; CARD_PIN_LEN]);
        pin.copy_from_slice(digits);
        Ok(Self(pin))
    }

    pub(crate) fn as_bytes(&self) -> &[u8; CARD_PIN_LEN] {
        &self.0
    }

    /// Compares a confirmation entry in constant time without exposing either buffer.
    pub fn matches(&self, digits: &[u8]) -> bool {
        if self.0.len() != digits.len() {
            return false;
        }
        let mut diff = 0u8;
        for (a, b) in self.0.iter().zip(digits.iter()) {
            diff |= a ^ b;
        }
        diff == 0
    }
}

impl Drop for CardPin {
    fn drop(&mut self) {
        self.0.zeroize();
        #[cfg(test)]
        assert!(self.0.iter().all(|byte| *byte == 0));
    }
}

impl fmt::Debug for CardPin {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

/// Bytes in the twelve-digit card PUK the applet accepts.
pub const CARD_PUK_LEN: usize = 12;

/// The twelve-digit PUK of one card, valid only for the setup session that created it.
///
/// The applet derives its default duress PIN from the first half of the PUK, so a PUK
/// whose first six digits equal the PIN would make the real PIN enter duress mode.
pub struct CardPuk(Zeroizing<[u8; CARD_PUK_LEN]>);

impl CardPuk {
    /// Copies twelve ASCII digits out of `digits`.
    pub fn new(digits: &[u8]) -> Result<Self, KeycardError> {
        if digits.len() != CARD_PUK_LEN || digits.iter().any(|digit| !digit.is_ascii_digit()) {
            return Err(KeycardError::InvalidPuk);
        }
        let mut puk = Zeroizing::new([0u8; CARD_PUK_LEN]);
        puk.copy_from_slice(digits);
        Ok(Self(puk))
    }

    /// The twelve ASCII digits, for the controlled one-time display.
    pub fn digits(&self) -> &[u8; CARD_PUK_LEN] {
        &self.0
    }

    /// The duress PIN the applet derives when the payload carries no explicit one.
    pub fn duress_pin(&self) -> &[u8] {
        &self.0[..CARD_PIN_LEN]
    }

    /// Whether the first half of this PUK equals `pin` (the applet's default duress slot).
    pub fn matches_duress_prefix(&self, pin: &CardPin) -> bool {
        pin.matches(self.duress_pin())
    }
}

impl Drop for CardPuk {
    fn drop(&mut self) {
        self.0.zeroize();
        #[cfg(test)]
        assert!(self.0.iter().all(|byte| *byte == 0));
    }
}

impl fmt::Debug for CardPuk {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

/// Fresh card identity material held only until the single write attempt.
pub struct PendingIdentity {
    pub(crate) certificate: [u8; crate::CERTIFICATE_LEN],
    pub(crate) private: Zeroizing<[u8; 32]>,
}

impl PendingIdentity {
    pub fn generate() -> Result<Self, KeycardError> {
        Self::generate_with_random(&mut SystemRandom)
    }

    pub(crate) fn generate_with_random(
        random: &mut impl RandomSource,
    ) -> Result<Self, KeycardError> {
        let mut private = Zeroizing::new([0u8; 32]);
        let mut issuer_bytes = Zeroizing::new([0u8; 32]);
        random
            .fill_bytes(private.as_mut())
            .map_err(|_| KeycardError::RandomUnavailable)?;
        random
            .fill_bytes(issuer_bytes.as_mut())
            .map_err(|_| KeycardError::RandomUnavailable)?;
        let mut identity =
            SecretKey::from_slice(private.as_ref()).map_err(|_| KeycardError::RandomUnavailable)?;
        let mut issuer = match SecretKey::from_slice(issuer_bytes.as_ref()) {
            Ok(key) => key,
            Err(_) => {
                identity.non_secure_erase();
                return Err(KeycardError::RandomUnavailable);
            }
        };
        let secp = Secp256k1::new();
        let public = PublicKey::from_secret_key(&secp, &identity).serialize();
        identity.non_secure_erase();
        let digest = Message::from_digest(Sha256::digest(public).into());
        let (recovery, signature) = secp
            .sign_ecdsa_recoverable(&digest, &issuer)
            .serialize_compact();
        issuer.non_secure_erase();
        drop(issuer_bytes);
        let mut certificate = [0u8; crate::CERTIFICATE_LEN];
        certificate[..33].copy_from_slice(&public);
        certificate[33..97].copy_from_slice(&signature);
        certificate[97] = recovery.to_i32() as u8;
        Ok(Self {
            certificate,
            private,
        })
    }

    pub fn certificate(&self) -> &[u8; crate::CERTIFICATE_LEN] {
        &self.certificate
    }
}

impl fmt::Debug for PendingIdentity {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

/// Bytes in the BIP39 seed a card may hold.
pub const BIP39_SEED_LEN: usize = 64;

/// One BIP39 seed waiting for the single LOAD KEY, with the public account the card
/// must report afterwards.
///
/// A retry before LOAD KEY can still use the seed. After the command returns,
/// only the expected public account is needed for readback.
pub struct PendingWallet {
    seed: Mutex<Option<Box<Zeroizing<[u8; BIP39_SEED_LEN]>>>>,
    expected: crate::wallet::ExpectedWalletAccount,
}

impl PendingWallet {
    pub fn new(
        seed: Box<Zeroizing<[u8; BIP39_SEED_LEN]>>,
        expected: crate::wallet::ExpectedWalletAccount,
    ) -> Self {
        Self {
            seed: Mutex::new(Some(seed)),
            expected,
        }
    }

    /// The public account and the identity that must be presented, for read-only checks.
    pub fn expected(&self) -> &crate::wallet::ExpectedWalletAccount {
        &self.expected
    }

    pub(crate) fn take_seed(&self) -> Result<Box<Zeroizing<[u8; BIP39_SEED_LEN]>>, KeycardError> {
        self.seed
            .lock()
            .map_err(|_| KeycardError::SessionEnded)?
            .take()
            .ok_or(KeycardError::SessionEnded)
    }

    #[cfg(test)]
    pub(crate) fn has_pending_seed(&self) -> bool {
        self.seed.lock().unwrap().is_some()
    }

    /// Erases the seed now instead of waiting for the drop.
    pub fn clear(&mut self) {
        self.seed
            .get_mut()
            .unwrap_or_else(|error| error.into_inner())
            .take();
    }
}

impl fmt::Debug for PendingWallet {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

#[cfg(test)]
mod tests {
    use zeroize::{Zeroize, Zeroizing};

    use super::{SESSION_KEY_LEN, SESSION_OKM_LEN, SessionKeys};

    fn okm(first: u8) -> Zeroizing<[u8; SESSION_OKM_LEN]> {
        let mut bytes = Zeroizing::new([0; SESSION_OKM_LEN]);
        for (index, byte) in bytes.iter_mut().enumerate() {
            *byte = first.wrapping_add(index as u8);
        }
        bytes
    }

    #[test]
    fn okm_splits_into_the_two_directional_keys() {
        let bytes = okm(0x10);
        let keys = SessionKeys::from_okm(okm(0x10));
        assert_eq!(*keys.host_to_card(), bytes[..SESSION_KEY_LEN]);
        assert_eq!(*keys.card_to_host(), bytes[SESSION_KEY_LEN..]);
    }

    #[test]
    fn debug_output_is_redacted() {
        let keys = SessionKeys::from_okm(okm(0x20));
        assert_eq!(format!("{keys:?}"), "<redacted>");
    }

    #[test]
    fn clear_erases_both_keys() {
        let mut keys = SessionKeys::from_okm(okm(0x30));
        keys.clear();
        assert_eq!(*keys.host_to_card(), [0u8; SESSION_KEY_LEN]);
        assert_eq!(*keys.card_to_host(), [0u8; SESSION_KEY_LEN]);
    }

    #[test]
    fn pending_identity_is_redacted_and_zeroizing_wipes_before_drop() {
        let identity = super::PendingIdentity::generate().unwrap();
        assert_eq!(format!("{identity:?}"), "<redacted>");
        struct Probe<'a>(&'a std::cell::Cell<bool>);
        impl Zeroize for Probe<'_> {
            fn zeroize(&mut self) {
                self.0.set(true);
            }
        }
        impl Drop for Probe<'_> {
            fn drop(&mut self) {
                assert!(self.0.get());
            }
        }
        let wiped = std::cell::Cell::new(false);
        drop(Zeroizing::new(Probe(&wiped)));
        assert!(wiped.get());
    }

    #[test]
    fn card_pin_and_puk_redact_wipe_on_drop_and_detect_duress_prefix() {
        let pin = super::CardPin::new(b"654321").unwrap();
        let puk = super::CardPuk::new(b"654321999999").unwrap();
        assert_eq!(format!("{pin:?}"), "<redacted>");
        assert_eq!(format!("{puk:?}"), "<redacted>");
        assert!(puk.matches_duress_prefix(&pin));
        let other = super::CardPin::new(b"112233").unwrap();
        assert!(!puk.matches_duress_prefix(&other));
        drop(pin);
        drop(other);
        drop(puk);
    }
}
