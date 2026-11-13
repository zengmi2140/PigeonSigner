//! Single-frame public identity backup. Its checksum is not authentication.

use secp256k1::PublicKey;
use sha2::{Digest, Sha256};

use crate::KeycardError;

const PREFIX: &str = "PIGEON-KC1:";
const HEX: &[u8; 16] = b"0123456789abcdef";
const KEY_LEN: usize = 33;
const CHECKSUM_LEN: usize = 4;

fn push_hex(output: &mut String, bytes: &[u8]) {
    for byte in bytes {
        output.push(char::from(HEX[usize::from(byte >> 4)]));
        output.push(char::from(HEX[usize::from(byte & 0x0f)]));
    }
}

/// Encodes a valid compressed secp256k1 identity key.
pub fn encode_identity_backup(key: &[u8]) -> Result<String, KeycardError> {
    if key.len() != KEY_LEN || !matches!(key[0], 2 | 3) || PublicKey::from_slice(key).is_err() {
        return Err(KeycardError::InvalidCertificate);
    }
    let mut output = String::from(PREFIX);
    push_hex(&mut output, key);
    let digest = Sha256::digest(output.as_bytes());
    output.push(':');
    push_hex(&mut output, &digest[..CHECKSUM_LEN]);
    Ok(output)
}

/// Rejects alternate encodings, malformed keys and damaged backups.
pub fn parse_identity_backup(text: &str) -> Result<[u8; KEY_LEN], KeycardError> {
    let bytes = text.as_bytes();
    let key_end = PREFIX.len() + KEY_LEN * 2;
    if bytes.len() != key_end + 1 + CHECKSUM_LEN * 2
        || !bytes.starts_with(PREFIX.as_bytes())
        || bytes[key_end] != b':'
    {
        return Err(KeycardError::InvalidResponse);
    }
    let mut key = [0; KEY_LEN];
    for (slot, pair) in key
        .iter_mut()
        .zip(bytes[PREFIX.len()..key_end].as_chunks::<2>().0)
    {
        let nibble = |b| match b {
            b'0'..=b'9' => Some(b - b'0'),
            b'a'..=b'f' => Some(b - b'a' + 10),
            _ => None,
        };
        *slot = (nibble(pair[0]).ok_or(KeycardError::InvalidResponse)? << 4)
            | nibble(pair[1]).ok_or(KeycardError::InvalidResponse)?;
    }
    if encode_identity_backup(&key)? != text {
        return Err(KeycardError::InvalidResponse);
    }
    Ok(key)
}
