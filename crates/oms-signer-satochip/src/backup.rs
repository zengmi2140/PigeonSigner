//! Single-frame public identity backup for Satochip cards.
//! Its checksum guards only against accidental corruption, not card origin.

use bitcoin::secp256k1::PublicKey;
use sha2::{Digest, Sha256};

use crate::{CardProfile, SatochipError};

const PREFIX: &str = "PIGEON-SC1:";
const HEX: &[u8; 16] = b"0123456789abcdef";
const KEY_LEN: usize = 33;
const CHECKSUM_LEN: usize = 4;

fn profile_tag(profile: CardProfile) -> &'static str {
    match profile {
        CardProfile::V0_12 => "012",
        CardProfile::V0_16 => "016",
    }
}

fn parse_profile_tag(tag: &[u8]) -> Result<CardProfile, SatochipError> {
    match tag {
        b"012" => Ok(CardProfile::V0_12),
        b"016" => Ok(CardProfile::V0_16),
        _ => Err(SatochipError::InvalidAuthentikey),
    }
}

fn push_hex(output: &mut String, bytes: &[u8]) {
    for byte in bytes {
        output.push(char::from(HEX[usize::from(byte >> 4)]));
        output.push(char::from(HEX[usize::from(byte & 0x0f)]));
    }
}

/// Validates and parses a 33-byte compressed SEC1 secp256k1 public key.
pub(crate) fn parse_compressed_public_key(key: &[u8]) -> Result<PublicKey, SatochipError> {
    if key.len() != KEY_LEN || !matches!(key[0], 2 | 3) {
        return Err(SatochipError::InvalidAuthentikey);
    }
    PublicKey::from_slice(key).map_err(|_| SatochipError::InvalidAuthentikey)
}

/// Encodes a valid Satochip profile and compressed secp256k1 Authentikey.
pub fn encode_identity_backup(profile: CardProfile, key: &[u8]) -> Result<String, SatochipError> {
    parse_compressed_public_key(key)?;
    let tag = profile_tag(profile);
    let mut output =
        String::with_capacity(PREFIX.len() + tag.len() + 1 + KEY_LEN * 2 + 1 + CHECKSUM_LEN * 2);
    output.push_str(PREFIX);
    output.push_str(tag);
    output.push(':');
    push_hex(&mut output, key);
    let digest = Sha256::digest(output.as_bytes());
    output.push(':');
    push_hex(&mut output, &digest[..CHECKSUM_LEN]);
    Ok(output)
}

/// Parses a single-frame Satochip public identity backup, rejecting alternate
/// encodings, malformed keys, unknown profile tags and damaged checksums.
pub fn parse_identity_backup(text: &str) -> Result<(CardProfile, [u8; KEY_LEN]), SatochipError> {
    let bytes = text.as_bytes();
    let tag_start = PREFIX.len();
    let key_start = tag_start + 4;
    let key_end = key_start + KEY_LEN * 2;
    let total_len = key_end + 1 + CHECKSUM_LEN * 2;
    if bytes.len() != total_len
        || !bytes.starts_with(PREFIX.as_bytes())
        || bytes[tag_start + 3] != b':'
        || bytes[key_end] != b':'
    {
        return Err(SatochipError::InvalidAuthentikey);
    }
    let profile = parse_profile_tag(&bytes[tag_start..tag_start + 3])?;
    let mut key = [0u8; KEY_LEN];
    for (slot, pair) in key
        .iter_mut()
        .zip(bytes[key_start..key_end].as_chunks::<2>().0)
    {
        let nibble = |b| match b {
            b'0'..=b'9' => Some(b - b'0'),
            b'a'..=b'f' => Some(b - b'a' + 10),
            _ => None,
        };
        *slot = (nibble(pair[0]).ok_or(SatochipError::InvalidAuthentikey)? << 4)
            | nibble(pair[1]).ok_or(SatochipError::InvalidAuthentikey)?;
    }
    if encode_identity_backup(profile, &key)? != text {
        return Err(SatochipError::InvalidAuthentikey);
    }
    Ok((profile, key))
}
