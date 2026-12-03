//! Secret buffers owned by this crate. Upstream `secp256k1::SecretKey` copies
//! are erased best-effort; this does not claim to clear compiler or library copies.

use std::fmt;

use bitcoin::secp256k1::SecretKey;
use zeroize::{Zeroize, Zeroizing};

pub(crate) struct SecretArray<const N: usize>(Zeroizing<[u8; N]>);

impl<const N: usize> SecretArray<N> {
    pub(crate) fn new(bytes: [u8; N]) -> Self {
        Self(Zeroizing::new(bytes))
    }

    pub(crate) fn as_array(&self) -> &[u8; N] {
        &self.0
    }

    pub(crate) fn clear(&mut self) {
        self.0.zeroize();
    }

    #[cfg(test)]
    pub(crate) fn is_zeroized(&self) -> bool {
        self.0.iter().all(|byte| *byte == 0)
    }
}

impl<const N: usize> fmt::Debug for SecretArray<N> {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

pub(crate) struct SecretBuffer(Zeroizing<Vec<u8>>);

impl SecretBuffer {
    pub(crate) fn new(bytes: Vec<u8>) -> Self {
        Self(Zeroizing::new(bytes))
    }

    pub(crate) fn as_slice(&self) -> &[u8] {
        &self.0
    }

    pub(crate) fn as_mut_vec(&mut self) -> &mut Vec<u8> {
        &mut self.0
    }
}

/// One card contribution, transferable only inside Rust and never cloneable.
pub struct CardRandom(Zeroizing<[u8; 32]>);

impl CardRandom {
    pub(crate) fn from_slice(bytes: &[u8]) -> Option<Self> {
        if bytes.len() != 32 {
            return None;
        }
        let mut value = Self(Zeroizing::new([0; 32]));
        value.0.copy_from_slice(bytes);
        Some(value)
    }

    /// Consume the card buffer; the source is wiped before returning ownership.
    pub fn into_bytes(mut self) -> Zeroizing<[u8; 32]> {
        let bytes = Zeroizing::new(*self.0);
        self.0.zeroize();
        bytes
    }
}

impl fmt::Debug for CardRandom {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

impl Drop for CardRandom {
    fn drop(&mut self) {
        self.0.zeroize();
        #[cfg(test)]
        assert!(self.0.iter().all(|byte| *byte == 0));
    }
}

/// PIN bytes held only while one explicit card authorization is in progress.
pub struct SecretPin(Zeroizing<Vec<u8>>);

impl SecretPin {
    pub fn new(bytes: Vec<u8>) -> Result<Self, crate::error::SatochipError> {
        let bytes = Zeroizing::new(bytes);
        if !(4..=16).contains(&bytes.len()) {
            return Err(crate::error::SatochipError::InvalidPinLength);
        }
        Ok(Self(bytes))
    }

    pub(crate) fn as_slice(&self) -> &[u8] {
        &self.0
    }

    pub(crate) fn matches_bytes(&self, other: &[u8]) -> bool {
        if self.0.len() != other.len() {
            return false;
        }
        let mut diff = 0u8;
        for (a, b) in self.0.iter().zip(other.iter()) {
            diff |= a ^ b;
        }
        diff == 0
    }
}

impl Drop for SecretPin {
    fn drop(&mut self) {
        self.0.zeroize();
        #[cfg(test)]
        assert!(self.0.iter().all(|byte| *byte == 0));
    }
}

impl fmt::Debug for SecretPin {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

impl fmt::Debug for SecretBuffer {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

/// A short-lived upstream key wrapper. `non_secure_erase` is best-effort only.
pub(crate) struct UpstreamSecretKey(SecretKey);

impl UpstreamSecretKey {
    pub(crate) fn from_bytes(bytes: &[u8; 32]) -> Option<Self> {
        SecretKey::from_slice(bytes).ok().map(Self)
    }

    pub(crate) fn get(&self) -> &SecretKey {
        &self.0
    }
}

impl Drop for UpstreamSecretKey {
    fn drop(&mut self) {
        self.0.non_secure_erase();
    }
}

impl fmt::Debug for UpstreamSecretKey {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::Cell;
    use zeroize::Zeroize;

    struct WipeProbe<'a>(&'a Cell<bool>);

    impl Zeroize for WipeProbe<'_> {
        fn zeroize(&mut self) {
            self.0.set(true);
        }
    }

    impl Drop for WipeProbe<'_> {
        fn drop(&mut self) {
            assert!(self.0.get(), "inner value dropped before wipe");
        }
    }

    #[test]
    fn zeroizing_storage_wipes_before_drop_and_debug_is_redacted() {
        let wiped = Cell::new(false);
        drop(Zeroizing::new(WipeProbe(&wiped)));
        assert!(wiped.get());

        let secret = SecretArray::new([7; 32]);
        assert_eq!(format!("{secret:?}"), "<redacted>");
        let buffer = SecretBuffer::new(vec![1, 2, 3]);
        assert_eq!(format!("{buffer:?}"), "<redacted>");
        let pin = SecretPin::new(vec![9, 8, 7, 6]).expect("valid synthetic PIN length");
        assert_eq!(format!("{pin:?}"), "<redacted>");
        assert!(pin.matches_bytes(&[9, 8, 7, 6]));
        assert!(!pin.matches_bytes(&[9, 8, 7, 5]));
        assert!(!pin.matches_bytes(&[9, 8, 7, 6, 0]));
        drop(pin);
        assert!(matches!(
            SecretPin::new(vec![9, 8, 7]),
            Err(crate::error::SatochipError::InvalidPinLength)
        ));
        let key = UpstreamSecretKey::from_bytes(&[1; 32]);
        assert_eq!(
            format!("{:?}", key.as_ref().expect("valid synthetic key")),
            "<redacted>"
        );
    }
}

/// Secrets retained only for one initialization session and its reconnects.
pub(crate) struct InitializationSecrets {
    pub(crate) seed: Option<Box<Zeroizing<[u8; 64]>>>,
    pub(crate) pin: SecretPin,
}

impl InitializationSecrets {
    pub(crate) fn into_pin(mut self) -> SecretPin {
        std::mem::replace(&mut self.pin, SecretPin(Zeroizing::new(Vec::new())))
    }
}

impl fmt::Debug for InitializationSecrets {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

impl Drop for InitializationSecrets {
    fn drop(&mut self) {
        if let Some(seed) = self.seed.as_mut() {
            seed.zeroize();
        }
        self.seed = None;
        self.pin.0.zeroize();
        #[cfg(test)]
        {
            assert!(self.seed.is_none());
            assert!(self.pin.0.iter().all(|byte| *byte == 0));
        }
    }
}

#[cfg(test)]
mod initialization_secret_tests {
    use super::*;

    #[test]
    fn initialization_secrets_redact_and_wipe_in_drop() {
        let secrets = InitializationSecrets {
            seed: Some(Box::new(Zeroizing::new([7; 64]))),
            pin: SecretPin::new(vec![1, 2, 3, 4]).unwrap(),
        };
        assert_eq!(format!("{secrets:?}"), "<redacted>");
        drop(secrets);
    }
}

#[cfg(test)]
mod card_random_tests {
    use super::*;

    #[test]
    fn card_random_redacts_transfers_and_wipes_on_drop() {
        assert!(CardRandom::from_slice(&[7; 31]).is_none());
        assert!(CardRandom::from_slice(&[7; 33]).is_none());
        let random = CardRandom::from_slice(&[7; 32]).unwrap();
        assert_eq!(format!("{random:?}"), "<redacted>");
        assert_eq!(*random.into_bytes(), [7; 32]);
        drop(CardRandom::from_slice(&[9; 32]).unwrap());
    }
}
