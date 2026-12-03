//! The 98-byte certificate and the CA key it recovers to.
//!
//! The certificate is `identity public key (33) || r (32) || s (32) || recovery id (1)`.
//! Because the recovery id travels with it, the CA public key is recovered from the
//! certificate itself and compared with the caller's anchors; no CA key is
//! transmitted by the card. Recovering a trusted CA key proves only that a CA signed
//! this identity key, which is why the result is called a *declared* identity: proof
//! that the card holds the matching private key comes from the secure-channel
//! handshake, not from the certificate.

use secp256k1::ecdsa::{RecoverableSignature, RecoveryId};
use secp256k1::{Message, PublicKey, Secp256k1};
use sha2::{Digest, Sha256};

use crate::error::KeycardError;
use crate::trust::TrustAnchors;

/// Bytes in a Keycard identity certificate.
pub const CERTIFICATE_LEN: usize = 98;
/// Bytes in a compressed SEC1 public key.
pub const COMPRESSED_PUBLIC_KEY_LEN: usize = 33;

/// Checks that a card identity is a valid compressed secp256k1 public key.
pub fn validate_identity_public_key(key: &[u8]) -> Result<(), KeycardError> {
    parse_compressed_public_key(key).map(|_| ())
}

fn parse_compressed_public_key(key: &[u8]) -> Result<PublicKey, KeycardError> {
    if key.len() != COMPRESSED_PUBLIC_KEY_LEN || !matches!(key.first().copied(), Some(2 | 3)) {
        return Err(KeycardError::InvalidCertificate);
    }
    PublicKey::from_slice(key).map_err(|_| KeycardError::InvalidCertificate)
}

const SIGNATURE_OFFSET: usize = COMPRESSED_PUBLIC_KEY_LEN;
const SIGNATURE_LEN: usize = 64;
const RECOVERY_ID_OFFSET: usize = SIGNATURE_OFFSET + SIGNATURE_LEN;

/// Which trust anchor the certificate recovers to.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CardIssuer {
    /// The recovered CA key is one of the caller's production anchors.
    Production,
    /// The recovered CA key is one of the caller's test anchors.
    Test,
    /// The certificate is well formed but no anchor matches its CA key.
    Other,
}

/// The identity a card declares through its certificate.
///
/// Constructed only by parsing a certificate, so the identity key is known to be on
/// the curve and the CA key is known to be the one that signed it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DeclaredIdentity {
    certificate: [u8; CERTIFICATE_LEN],
    ca_public_key: [u8; COMPRESSED_PUBLIC_KEY_LEN],
    identity_public_key: [u8; COMPRESSED_PUBLIC_KEY_LEN],
    issuer: CardIssuer,
}

impl DeclaredIdentity {
    pub(crate) fn from_certificate(
        certificate: &[u8],
        anchors: &TrustAnchors,
    ) -> Result<Self, KeycardError> {
        if certificate.len() != CERTIFICATE_LEN {
            return Err(KeycardError::InvalidResponse);
        }

        let identity = parse_compressed_public_key(&certificate[..COMPRESSED_PUBLIC_KEY_LEN])?;

        // The CA signs SHA-256 over the compressed identity key exactly as stored.
        let digest = Sha256::digest(&certificate[..COMPRESSED_PUBLIC_KEY_LEN]);
        let mut digest_bytes = [0u8; 32];
        digest_bytes.copy_from_slice(&digest);
        let message = Message::from_digest(digest_bytes);

        let recovery_id = RecoveryId::from_i32(i32::from(certificate[RECOVERY_ID_OFFSET]))
            .map_err(|_| KeycardError::InvalidCertificate)?;
        let signature = RecoverableSignature::from_compact(
            &certificate[SIGNATURE_OFFSET..RECOVERY_ID_OFFSET],
            recovery_id,
        )
        .map_err(|_| KeycardError::InvalidCertificate)?;

        let ca_public_key = Secp256k1::verification_only()
            .recover_ecdsa(&message, &signature)
            .map_err(|_| KeycardError::InvalidCertificate)?
            .serialize();

        let mut certificate_bytes = [0u8; CERTIFICATE_LEN];
        certificate_bytes.copy_from_slice(certificate);
        let mut identity_public_key = [0u8; COMPRESSED_PUBLIC_KEY_LEN];
        identity_public_key.copy_from_slice(identity.serialize().as_slice());

        Ok(Self {
            issuer: anchors.classify(&ca_public_key),
            certificate: certificate_bytes,
            ca_public_key,
            identity_public_key,
        })
    }

    /// The anchor this certificate recovers to.
    pub fn issuer(&self) -> CardIssuer {
        self.issuer
    }

    /// The CA public key recovered from the certificate.
    pub fn ca_public_key(&self) -> &[u8; COMPRESSED_PUBLIC_KEY_LEN] {
        &self.ca_public_key
    }

    /// The identity public key the certificate carries.
    pub fn identity_public_key(&self) -> &[u8; COMPRESSED_PUBLIC_KEY_LEN] {
        &self.identity_public_key
    }

    /// The certificate exactly as the card returned it.
    pub fn certificate(&self) -> &[u8; CERTIFICATE_LEN] {
        &self.certificate
    }
}
