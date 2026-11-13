//! Public account data read from the card.
//!
//! The applet returns exported keys as `A1 { 80 <public key> [82 <chain code>] }`, with
//! the public key in **uncompressed** form (65 bytes, `0x04 || X || Y`). The backend
//! never asks for a private key, and applet 4.0 refuses an extended master key, so the
//! master chain code is never requested either: the master and parent public keys are
//! read alone to compute their fingerprints.

use bitcoin::hashes::{Hash, hash160};
use oms_signer_api::{AccountInfo, ChildNumber, DerivationPath};

use crate::error::KeycardError;
use crate::identity::COMPRESSED_PUBLIC_KEY_LEN;
use crate::tlv::Cursor;

/// Bytes in a BIP32 chain code.
pub const CHAIN_CODE_LEN: usize = 32;

/// Bytes in the uncompressed public key the applet exports.
const UNCOMPRESSED_PUBLIC_KEY_LEN: usize = 65;

const TAG_KEY_TEMPLATE: u8 = 0xA1;
const TAG_SIGNATURE_TEMPLATE: u8 = 0xA0;
const TAG_PUBLIC_KEY: u8 = 0x80;
const TAG_CHAIN_CODE: u8 = 0x82;
const TAG_RAW_SIGNATURE: u8 = 0x88;
/// Bytes in one BIP340 signature (`R || S`).
const SCHNORR_SIGNATURE_LEN: usize = 64;

/// One exported key: always a compressed public key, plus the chain code when an
/// extended public key was requested.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct ExportedKey {
    public_key: [u8; COMPRESSED_PUBLIC_KEY_LEN],
    chain_code: Option<[u8; CHAIN_CODE_LEN]>,
}

impl ExportedKey {
    pub(crate) fn public_key(&self) -> &[u8; COMPRESSED_PUBLIC_KEY_LEN] {
        &self.public_key
    }

    pub(crate) fn chain_code(&self) -> Option<&[u8; CHAIN_CODE_LEN]> {
        self.chain_code.as_ref()
    }

    /// Parses one key template. `extended` requires the chain code and forbids it when
    /// false, so a card cannot answer a public-only request with more than it asked for.
    pub(crate) fn parse(data: &[u8], extended: bool) -> Result<Self, KeycardError> {
        let mut cursor = Cursor::new(data);
        if cursor.byte()? != TAG_KEY_TEMPLATE {
            return Err(KeycardError::InvalidResponse);
        }
        if cursor.length()? != cursor.remaining() {
            return Err(KeycardError::InvalidResponse);
        }

        let exported = cursor.field(TAG_PUBLIC_KEY)?;
        if exported.len() != UNCOMPRESSED_PUBLIC_KEY_LEN {
            return Err(KeycardError::InvalidResponse);
        }
        // The applet emits the point uncompressed; the account contract wants it compressed.
        let public_key = secp256k1::PublicKey::from_slice(exported)
            .map_err(|_| KeycardError::InvalidResponse)?
            .serialize();
        let chain_code = if extended {
            let value = cursor.field(TAG_CHAIN_CODE)?;
            if value.len() != CHAIN_CODE_LEN {
                return Err(KeycardError::InvalidResponse);
            }
            let mut bytes = [0u8; CHAIN_CODE_LEN];
            bytes.copy_from_slice(value);
            Some(bytes)
        } else {
            None
        };
        if !cursor.is_empty() {
            return Err(KeycardError::InvalidResponse);
        }

        Ok(Self {
            public_key,
            chain_code,
        })
    }
}

/// One signature over one digest, with the public key the card derived for it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct SignedDigest {
    pub(crate) public_key: [u8; COMPRESSED_PUBLIC_KEY_LEN],
    pub(crate) signature: Vec<u8>,
}

impl SignedDigest {
    /// Parses `A0 81 <len> 80 <65-byte public key> <DER signature>`.
    ///
    /// The applet always writes the length in long form (`0x81`), the derived public
    /// key uncompressed, and the signature in DER without a sighash byte.
    pub(crate) fn parse(data: &[u8]) -> Result<Self, KeycardError> {
        let mut cursor = Cursor::new(data);
        if cursor.byte()? != TAG_SIGNATURE_TEMPLATE {
            return Err(KeycardError::InvalidResponse);
        }
        if cursor.length()? != cursor.remaining() {
            return Err(KeycardError::InvalidResponse);
        }
        let point = cursor.field(TAG_PUBLIC_KEY)?;
        if point.len() != UNCOMPRESSED_PUBLIC_KEY_LEN {
            return Err(KeycardError::InvalidResponse);
        }
        let public_key = secp256k1::PublicKey::from_slice(point)
            .map_err(|_| KeycardError::InvalidResponse)?
            .serialize();
        let signature = cursor.take(cursor.remaining())?.to_vec();
        if signature.is_empty() {
            return Err(KeycardError::InvalidResponse);
        }
        Ok(Self {
            public_key,
            signature,
        })
    }
}

/// One BIP340 signature over one digest, with the untweaked key the card derived.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct SchnorrSignedDigest {
    pub(crate) public_key: [u8; COMPRESSED_PUBLIC_KEY_LEN],
    pub(crate) signature: [u8; SCHNORR_SIGNATURE_LEN],
}

impl SchnorrSignedDigest {
    /// Parses `A0 81 <len> 80 <65-byte public key> 88 40 <R || S>`.
    ///
    /// The applet writes the untweaked derived public key and wraps the raw BIP340
    /// signature in its own tag, so the response is not a bare 64-byte signature.
    pub(crate) fn parse(data: &[u8]) -> Result<Self, KeycardError> {
        let mut cursor = Cursor::new(data);
        if cursor.byte()? != TAG_SIGNATURE_TEMPLATE {
            return Err(KeycardError::InvalidResponse);
        }
        if cursor.length()? != cursor.remaining() {
            return Err(KeycardError::InvalidResponse);
        }
        let point = cursor.field(TAG_PUBLIC_KEY)?;
        if point.len() != UNCOMPRESSED_PUBLIC_KEY_LEN {
            return Err(KeycardError::InvalidResponse);
        }
        let public_key = secp256k1::PublicKey::from_slice(point)
            .map_err(|_| KeycardError::InvalidResponse)?
            .serialize();
        let raw = cursor.field(TAG_RAW_SIGNATURE)?;
        let signature = raw.try_into().map_err(|_| KeycardError::InvalidResponse)?;
        if !cursor.is_empty() {
            return Err(KeycardError::InvalidResponse);
        }
        Ok(Self {
            public_key,
            signature,
        })
    }
}

/// Encodes a path as the applet expects: four big-endian bytes per child, with the
/// hardened bit set on hardened children.
pub(crate) fn path_data(children: &[ChildNumber]) -> Vec<u8> {
    let mut data = Vec::with_capacity(children.len() * 4);
    for child in children {
        data.extend_from_slice(&child.to_u32().to_be_bytes());
    }
    data
}

/// First four bytes of HASH160 over the compressed public key.
pub(crate) fn fingerprint(public_key: &[u8; COMPRESSED_PUBLIC_KEY_LEN]) -> [u8; 4] {
    let hash = hash160::Hash::hash(public_key).to_byte_array();
    let mut fingerprint = [0u8; 4];
    fingerprint.copy_from_slice(&hash[..4]);
    fingerprint
}

/// Assembles the account the `Signer` contract requires from the three exports.
pub(crate) fn assemble(
    master: &ExportedKey,
    parent: &ExportedKey,
    account: &ExportedKey,
    path: &DerivationPath,
) -> Result<AccountInfo, KeycardError> {
    let chain_code = account
        .chain_code()
        .copied()
        .ok_or(KeycardError::InvalidResponse)?;
    Ok(AccountInfo {
        master_fingerprint: fingerprint(master.public_key()),
        path: path.clone(),
        parent_fingerprint: fingerprint(parent.public_key()),
        chain_code,
        public_key: *account.public_key(),
    })
}

#[cfg(test)]
mod tests {
    use super::{ExportedKey, fingerprint, path_data};
    use oms_signer_api::{ChildNumber, DerivationPath};

    fn template(public_key: &[u8; 65], chain_code: Option<&[u8; 32]>) -> Vec<u8> {
        let mut body = vec![0x80, 65];
        body.extend_from_slice(public_key);
        if let Some(chain_code) = chain_code {
            body.push(0x82);
            body.push(32);
            body.extend_from_slice(chain_code);
        }
        let mut data = vec![0xA1, body.len() as u8];
        data.extend_from_slice(&body);
        data
    }

    /// The uncompressed generator point, a valid curve point for structural tests.
    const POINT: [u8; 65] = [
        0x04, 0x79, 0xBE, 0x66, 0x7E, 0xF9, 0xDC, 0xBB, 0xAC, 0x55, 0xA0, 0x62, 0x95, 0xCE, 0x87,
        0x0B, 0x07, 0x02, 0x9B, 0xFC, 0xDB, 0x2D, 0xCE, 0x28, 0xD9, 0x59, 0xF2, 0x81, 0x5B, 0x16,
        0xF8, 0x17, 0x98, 0x48, 0x3A, 0xDA, 0x77, 0x26, 0xA3, 0xC4, 0x65, 0x5D, 0xA4, 0xFB, 0xFC,
        0x0E, 0x11, 0x08, 0xA8, 0xFD, 0x17, 0xB4, 0x48, 0xA6, 0x85, 0x54, 0x19, 0x9C, 0x47, 0xD0,
        0x8F, 0xFB, 0x10, 0xD4, 0xB8,
    ];

    #[test]
    fn a_public_only_template_carries_no_chain_code() {
        let key = ExportedKey::parse(&template(&POINT, None), false).expect("public key");
        assert_eq!(
            key.public_key()[0],
            0x02,
            "the exported point is compressed again"
        );
        assert_eq!(key.public_key().len(), 33);
        assert_eq!(key.chain_code(), None);
    }

    #[test]
    fn an_extended_template_carries_the_chain_code() {
        let key =
            ExportedKey::parse(&template(&POINT, Some(&[0x04; 32])), true).expect("extended key");
        assert_eq!(key.chain_code(), Some(&[0x04; 32]));
    }

    #[test]
    fn a_chain_code_is_rejected_when_only_the_public_key_was_asked_for() {
        assert!(ExportedKey::parse(&template(&POINT, Some(&[0x04; 32])), false).is_err());
    }

    #[test]
    fn a_missing_chain_code_is_rejected_for_an_extended_request() {
        assert!(ExportedKey::parse(&template(&POINT, None), true).is_err());
    }

    #[test]
    fn an_off_curve_point_is_rejected() {
        let mut broken = POINT;
        broken[1] ^= 0x01;
        assert!(ExportedKey::parse(&template(&broken, None), false).is_err());
    }

    #[test]
    fn trailing_bytes_and_duplicate_fields_are_rejected() {
        let mut extra = template(&POINT, None);
        extra.push(0x00);
        assert!(ExportedKey::parse(&extra, false).is_err());
        let mut duplicate = vec![0xA1, 139, 0x80, 65];
        duplicate.extend_from_slice(&POINT);
        duplicate.extend_from_slice(&[0x80, 65]);
        duplicate.extend_from_slice(&POINT);
        assert!(ExportedKey::parse(&duplicate, false).is_err());
    }

    #[test]
    fn paths_are_encoded_as_four_bytes_per_child() {
        let path = DerivationPath::new(vec![
            ChildNumber::hardened(0).expect("hardened"),
            ChildNumber::normal(1).expect("normal"),
        ])
        .expect("path");
        assert_eq!(path_data(path.children()), vec![0x80, 0, 0, 0, 0, 0, 0, 1]);
    }

    #[test]
    fn fingerprints_are_the_first_four_hash160_bytes() {
        // BIP32 test vector 1 master public key; its published fingerprint is 3442193e.
        let master = [
            0x03, 0x39, 0xa3, 0x60, 0x13, 0x30, 0x15, 0x97, 0xda, 0xef, 0x41, 0xfb, 0xe5, 0x93,
            0xa0, 0x2c, 0xc5, 0x13, 0xd0, 0xb5, 0x55, 0x27, 0xec, 0x2d, 0xf1, 0x05, 0x0e, 0x2e,
            0x8f, 0xf4, 0x9c, 0x85, 0xc2,
        ];
        assert_eq!(fingerprint(&master), [0x34, 0x42, 0x19, 0x3e]);
    }
}
