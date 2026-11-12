//! Asserts that the locked crates still expose the primitives the pinned protocol
//! needs (`docs/03` section 6.1, `test-vectors/keycard/sources.json`).
//!
//! This is a dependency check, not protocol logic: Secure Channel v2 uses
//! AES-128-CCM with a 13-byte nonce and an 8-byte tag, HKDF-SHA256 with the
//! `sc_v2_ccm` label, and recoverable ECDSA over secp256k1. A version bump that
//! changes any of those shapes has to be re-approved instead of landing silently.

use aes::Aes128;
use ccm::Ccm;
use ccm::consts::{U8, U13};
use hkdf::Hkdf;
use secp256k1::ecdsa::RecoverableSignature;
use secp256k1::{Message, Secp256k1, SecretKey};
use sha2::Sha256;

/// AES-128-CCM with an 8-byte tag and a 13-byte nonce, as the applet implements it.
type SessionCipher = Ccm<Aes128, U8, U13>;

const PROTOCOL_LABEL: &[u8] = b"sc_v2_ccm";
const NONCE_LEN: usize = 13;
const TAG_LEN: usize = 8;

#[test]
fn ccm_round_trips_with_a_thirteen_byte_nonce_and_an_eight_byte_tag() {
    use ccm::aead::{AeadInOut, KeyInit};

    let cipher = SessionCipher::new_from_slice(&[0x11; 16]).expect("AES-128 takes a 16-byte key");
    let nonce = [0u8; NONCE_LEN];
    let mut buffer = *b"keycard";
    let tag = cipher
        .encrypt_inout_detached((&nonce).into(), b"", buffer.as_mut_slice().into())
        .expect("encryption succeeds");
    assert_eq!(tag.len(), TAG_LEN);

    cipher
        .decrypt_inout_detached((&nonce).into(), b"", buffer.as_mut_slice().into(), &tag)
        .expect("the matching tag authenticates");
    assert_eq!(&buffer, b"keycard");

    let mut tampered = *b"keycard";
    let mut wrong_tag = tag;
    wrong_tag[0] ^= 0x01;
    assert!(
        cipher
            .decrypt_inout_detached(
                (&nonce).into(),
                b"",
                tampered.as_mut_slice().into(),
                &wrong_tag
            )
            .is_err(),
        "a modified tag must be rejected"
    );
}

#[test]
fn hkdf_sha256_expands_the_protocol_label_into_both_directional_keys() {
    let salt = [0x22u8; 32];
    let shared_x = [0x33u8; 32];
    let mut okm = [0u8; 32];
    Hkdf::<Sha256>::new(Some(&salt), &shared_x)
        .expand(PROTOCOL_LABEL, &mut okm)
        .expect("32 bytes is inside the HKDF-SHA256 expansion limit");

    let mut other_label = [0u8; 32];
    Hkdf::<Sha256>::new(Some(&salt), &shared_x)
        .expand(b"sc_v2_other", &mut other_label)
        .expect("32 bytes is inside the HKDF-SHA256 expansion limit");
    assert_ne!(okm, other_label, "the info label must change the output");
    assert_ne!(&okm[..16], &okm[16..], "the two halves are distinct keys");
}

#[test]
fn secp256k1_recovers_the_signer_from_a_recoverable_signature() {
    let secp = Secp256k1::new();
    let secret = SecretKey::from_slice(&[0x44; 32]).expect("0x44.. is a valid scalar");
    let message = Message::from_digest([0x55; 32]);
    let (recovery_id, compact) = secp
        .sign_ecdsa_recoverable(&message, &secret)
        .serialize_compact();
    let parsed =
        RecoverableSignature::from_compact(&compact, recovery_id).expect("compact signature");
    let recovered = secp
        .recover_ecdsa(&message, &parsed)
        .expect("recovery succeeds for a valid signature");
    assert_eq!(recovered, secret.public_key(&secp));
}
