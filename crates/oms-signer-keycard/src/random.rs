//! The only randomness entry point of this backend (`docs/zh-CN/03-architecture.md` dependency whitelist and `docs/zh-CN/05-development-principles.md` source approval).
//!
//! Secure Channel v2 needs a fresh 32-byte HKDF salt and a fresh ephemeral
//! secp256k1 secret per handshake. Identity initialization also draws its identity
//! and one-time issuer keys here, and credential setup draws the PUK. All are taken
//! here so the source guardrail can
//! keep `getrandom` out of every other module of this crate; the salt is sent on
//! the wire, the ephemeral secret is not.

use thiserror::Error;

/// Bytes in the Secure Channel v2 HKDF salt.
pub const HKDF_SALT_LEN: usize = 32;

/// Operating-system randomness was unavailable.
#[derive(Debug, Error, PartialEq, Eq)]
#[error("the operating system random source is unavailable")]
pub struct RandomError;

/// Injectable randomness, so tests and fixed vectors can supply known bytes.
pub trait RandomSource {
    /// Fills `destination` completely or fails.
    fn fill_bytes(&mut self, destination: &mut [u8]) -> Result<(), RandomError>;
}

/// The operating-system source and the only `getrandom` caller in this crate.
pub struct SystemRandom;

impl RandomSource for SystemRandom {
    fn fill_bytes(&mut self, destination: &mut [u8]) -> Result<(), RandomError> {
        getrandom::fill(destination).map_err(|_| RandomError)
    }
}

/// Returns one fresh HKDF salt for a single handshake.
pub fn handshake_salt(source: &mut impl RandomSource) -> Result<[u8; HKDF_SALT_LEN], RandomError> {
    let mut salt = [0u8; HKDF_SALT_LEN];
    source.fill_bytes(&mut salt)?;
    Ok(salt)
}

#[cfg(test)]
mod tests {
    use super::{HKDF_SALT_LEN, RandomError, RandomSource, SystemRandom, handshake_salt};

    struct Counting(u8);

    impl RandomSource for Counting {
        fn fill_bytes(&mut self, destination: &mut [u8]) -> Result<(), RandomError> {
            for byte in destination {
                *byte = self.0;
                self.0 = self.0.wrapping_add(1);
            }
            Ok(())
        }
    }

    struct Unavailable;

    impl RandomSource for Unavailable {
        fn fill_bytes(&mut self, _destination: &mut [u8]) -> Result<(), RandomError> {
            Err(RandomError)
        }
    }

    #[test]
    fn handshake_salt_takes_all_bytes_from_the_injected_source() {
        let salt = handshake_salt(&mut Counting(0)).expect("injected source always fills");
        assert_eq!(salt.len(), HKDF_SALT_LEN);
        assert_eq!(salt[0], 0);
        assert_eq!(salt[HKDF_SALT_LEN - 1], (HKDF_SALT_LEN - 1) as u8);
    }

    #[test]
    fn handshake_salt_reports_a_failed_source() {
        assert_eq!(handshake_salt(&mut Unavailable), Err(RandomError));
    }

    #[test]
    fn system_random_fills_the_whole_buffer() {
        let mut bytes = [0u8; 64];
        SystemRandom
            .fill_bytes(&mut bytes)
            .expect("the operating system random source is available");
        assert!(bytes.iter().any(|byte| *byte != 0));
    }

    #[test]
    fn random_error_keeps_its_message() {
        assert_eq!(
            RandomError.to_string(),
            "the operating system random source is unavailable"
        );
    }
}
