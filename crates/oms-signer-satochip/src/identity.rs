use bitcoin::secp256k1::PublicKey;

use crate::SatochipError;

const COMPRESSED_PUBLIC_KEY_LEN: usize = 33;

/// Checks that a card identity is a valid compressed secp256k1 public key.
pub fn validate_identity_public_key(key: &[u8]) -> Result<(), SatochipError> {
    parse_compressed_public_key(key).map(|_| ())
}

/// Validates and parses a compressed SEC1 secp256k1 public key.
pub(crate) fn parse_compressed_public_key(key: &[u8]) -> Result<PublicKey, SatochipError> {
    if key.len() != COMPRESSED_PUBLIC_KEY_LEN || !matches!(key.first().copied(), Some(2 | 3)) {
        return Err(SatochipError::InvalidAuthentikey);
    }
    PublicKey::from_slice(key).map_err(|_| SatochipError::InvalidAuthentikey)
}
