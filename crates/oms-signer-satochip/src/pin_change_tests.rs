use std::sync::Arc;

use oms_signer_api::{CardChannel, ChannelError};
use serde_json::Value;

use crate::{
    CardProfile, ConfirmedCardIdentity, InitializationCardState, SatochipError,
    SatochipProbeOutcome, SecretPin,
    apdu::CommandApdu,
    pin_change::{
        PinChangeError, change_pin_first_use_v012_with_random, change_pin_locked_with_random,
        check_pin_status_with_random, encode_change_pin_data, probe_pin_status_open_with_random,
        verify_pin_once_with_random,
    },
    tests::{FakeChannel, FixedRandom, hex_bytes, with_status},
};

const CHANGE_PIN_VECTORS: &str =
    include_str!("../../../test-vectors/satochip/change-pin-vectors.json");
const PROTOCOL_FACTS: &str = include_str!("../../../test-vectors/satochip/protocol-facts.json");
const V012_CRYPTO_VECTORS: &str =
    include_str!("../../../test-vectors/satochip/crypto-vectors.json");
const V012_SIGNER_VECTORS: &str =
    include_str!("../../../test-vectors/satochip/signer-vectors.json");
const V016_VECTORS: &str = include_str!("../../../test-vectors/satochip/v0.16/signer-vectors.json");

fn change_pin_vectors() -> Value {
    serde_json::from_str(CHANGE_PIN_VECTORS).unwrap()
}

fn protocol_facts() -> Value {
    serde_json::from_str(PROTOCOL_FACTS).unwrap()
}

fn json_bytes(root: &Value, path: &[&str]) -> Vec<u8> {
    let mut node = root;
    for part in path {
        node = &node[*part];
    }
    hex_bytes(node.as_str().unwrap())
}

fn v012_crypto(path: &[&str]) -> Vec<u8> {
    json_bytes(&serde_json::from_str(V012_CRYPTO_VECTORS).unwrap(), path)
}

fn v012_signer(path: &[&str]) -> Vec<u8> {
    json_bytes(&serde_json::from_str(V012_SIGNER_VECTORS).unwrap(), path)
}

fn v016_bytes(path: &[&str]) -> Vec<u8> {
    json_bytes(&serde_json::from_str(V016_VECTORS).unwrap(), path)
}

fn v012_random(apdu_count: usize) -> FixedRandom {
    let mut chunks = vec![v012_crypto(&[
        "handshake",
        "client_ephemeral_private_scalar_test_only",
    ])];
    for idx in 0..apdu_count {
        chunks.push(vec![0x10 + idx as u8; 12]);
    }
    FixedRandom::new(chunks)
}

fn v016_random(tap: &str, apdu_count: usize) -> FixedRandom {
    use sha2::{Digest, Sha256};
    let mut scalar = Sha256::digest(format!(
        "PigeonSigner/test-vector/satochip-v0.16/key/{tap}-client-ephemeral"
    ))
    .to_vec();
    for byte in scalar.iter_mut().rev() {
        let (value, carry) = byte.overflowing_add(1);
        *byte = value;
        if !carry {
            break;
        }
    }
    let mut chunks = vec![scalar];
    for idx in 0..apdu_count {
        chunks.push(vec![0x20 + idx as u8; 12]);
    }
    FixedRandom::new(chunks)
}

fn to_hex(bytes: &[u8]) -> String {
    bytes.iter().map(|byte| format!("{byte:02x}")).collect()
}

fn decrypt_v012_pin_tap(command: &[u8]) -> Vec<u8> {
    decrypt_secure_command(
        command,
        &v012_crypto(&["key_agreement_and_kdf", "session_key"]),
        &v012_crypto(&["key_agreement_and_kdf", "mac_key"]),
    )
}

fn decrypt_v016_second_tap(command: &[u8]) -> Vec<u8> {
    decrypt_secure_command(
        command,
        &v016_bytes(&["channels", "second_tap", "session_aes_key_test_only"]),
        &v016_bytes(&["channels", "second_tap", "session_mac_key_test_only"]),
    )
}

fn decrypt_secure_command(command: &[u8], enc_key: &[u8], mac_key: &[u8]) -> Vec<u8> {
    use aes::cipher::{BlockModeDecrypt, KeyIvInit, block_padding::Pkcs7};
    use hmac::{Hmac, KeyInit, Mac};
    assert_eq!(&command[..4], &[0xB0, 0x82, 0x00, 0x00]);
    let data = &command[5..];
    let length = u16::from_be_bytes([data[16], data[17]]) as usize;
    let mut mac = <Hmac<sha1::Sha1> as KeyInit>::new_from_slice(mac_key).unwrap();
    mac.update(&data[..18 + length]);
    assert_eq!(&data[18 + length..20 + length], &[0x00, 0x14]);
    assert_eq!(mac.finalize().into_bytes().as_slice(), &data[20 + length..]);
    let mut buf = data[18..18 + length].to_vec();
    let dec = cbc::Decryptor::<aes::Aes128>::new_from_slices(enc_key, &data[..16]).unwrap();
    dec.decrypt_padded::<Pkcs7>(&mut buf).unwrap().to_vec()
}

fn encrypt_secure_response(plaintext: &[u8], counter: u32, enc_key: &[u8]) -> Vec<u8> {
    use aes::cipher::{BlockModeEncrypt, KeyIvInit, block_padding::Pkcs7};
    let mut iv = [0u8; 16];
    iv[12..16].copy_from_slice(&counter.to_be_bytes());
    let mut out = plaintext.to_vec();
    let padded_len = (out.len() / 16 + 1) * 16;
    out.resize(padded_len, 0);
    let cipher = cbc::Encryptor::<aes::Aes128>::new_from_slices(enc_key, &iv).unwrap();
    let encrypted = cipher
        .encrypt_padded::<Pkcs7>(&mut out, plaintext.len())
        .unwrap();
    let mut envelope = Vec::with_capacity(16 + 2 + encrypted.len() + 2);
    envelope.extend_from_slice(&iv);
    envelope.extend_from_slice(&(encrypted.len() as u16).to_be_bytes());
    envelope.extend_from_slice(encrypted);
    envelope.extend_from_slice(&[0x90, 0x00]);
    envelope
}

#[test]
fn encode_change_pin_matches_upstream_vectors_and_rejects_same_and_invalid_lengths() {
    let vectors = change_pin_vectors();
    assert_eq!(vectors["command"]["cla"], "b0");
    assert_eq!(vectors["command"]["ins"], "44");

    for case in vectors["valid_cases"].as_array().unwrap() {
        let old_pin = SecretPin::new(case["old_pin_ascii"].as_str().unwrap().as_bytes().to_vec())
            .expect("valid old PIN length");
        let new_pin = SecretPin::new(case["new_pin_ascii"].as_str().unwrap().as_bytes().to_vec())
            .expect("valid new PIN length");
        let payload = encode_change_pin_data(&old_pin, &new_pin).expect("encoded payload");
        assert_eq!(
            to_hex(payload.as_slice()),
            case["payload"].as_str().unwrap()
        );
        let cmd = CommandApdu::new(0xB0, 0x44, 0x00, 0x00, payload.as_slice());
        let apdu = crate::apdu::encode_short(&cmd).expect("short APDU");
        assert_eq!(
            to_hex(apdu.as_slice()),
            case["inner_apdu"].as_str().unwrap()
        );
    }

    for invalid_len in vectors["invalid_pin_lengths"].as_array().unwrap() {
        let len = invalid_len.as_u64().unwrap() as usize;
        assert_eq!(
            SecretPin::new(vec![b'1'; len]).unwrap_err(),
            SatochipError::InvalidPinLength
        );
    }

    let same_a = SecretPin::new(b"123456".to_vec()).unwrap();
    let same_b = SecretPin::new(b"123456".to_vec()).unwrap();
    assert_eq!(
        encode_change_pin_data(&same_a, &same_b).unwrap_err(),
        PinChangeError::SamePin
    );
}

#[test]
fn locked_v012_change_pin_verifies_identity_before_sending_and_accepts_empty_ok() {
    let authentikey: [u8; 33] = v012_signer(&["identity", "authentikey_public_key_compressed"])
        .try_into()
        .unwrap();
    let identity = ConfirmedCardIdentity::from_trusted_authentikey_for_profile(
        &authentikey,
        CardProfile::V0_12,
    )
    .unwrap();
    let channel = Arc::new(FakeChannel::new(vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(
            v012_signer(&["status", "response_data_supported_profile"]),
            0x9000,
        )),
        Ok(with_status(
            v012_crypto(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(vec![0x90, 0x00]),
        Ok(vec![0x90, 0x00]),
    ]));
    let old_pin = SecretPin::new(b"123456".to_vec()).unwrap();
    let new_pin = SecretPin::new(b"654321".to_vec()).unwrap();
    change_pin_locked_with_random(
        channel.as_ref(),
        &identity,
        old_pin,
        new_pin,
        &mut v012_random(2),
        |key| key == authentikey,
    )
    .expect("locked v0.12 CHANGE_PIN succeeds");

    let commands = channel.commands();
    assert_eq!(commands.len(), 5);
    assert_eq!(
        decrypt_v012_pin_tap(&commands[3])[1],
        crate::apdu::INS_VERIFY_PIN
    );
    let decrypted = decrypt_v012_pin_tap(&commands[4]);
    assert_eq!(to_hex(&decrypted), "b04400000e0631323334353606363534333231");
    assert!(!channel.is_connected());
}

#[test]
fn locked_v016_change_pin_verifies_identity_and_handles_wrong_and_unexpected_body_facts() {
    let authentikey: [u8; 33] = v016_bytes(&["identity", "authentikey_public_key_compressed"])
        .try_into()
        .unwrap();
    let identity = ConfirmedCardIdentity::from_trusted_authentikey_for_profile(
        &authentikey,
        CardProfile::V0_16,
    )
    .unwrap();

    // Case 1: valid empty 0x9000 response from protocol-facts
    let facts = protocol_facts();
    let ok_fact = facts["parser_cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|case| case["id"] == "change_pin_valid_empty_response")
        .unwrap();
    assert_eq!(ok_fact["expect"], "accept_empty_outer_9000_only");

    let channel_ok = FakeChannel::new(vec![
        Ok(with_status(v016_bytes(&["status_supported"]), 0x9000)),
        Ok(with_status(
            v016_bytes(&["channels", "second_tap", "response_hex"]),
            0x9000,
        )),
        Ok(vec![0x90, 0x00]),
        Ok(vec![0x90, 0x00]),
    ]);
    change_pin_locked_with_random(
        &channel_ok,
        &identity,
        SecretPin::new(b"123456".to_vec()).unwrap(),
        SecretPin::new(b"654321".to_vec()).unwrap(),
        &mut v016_random("second-tap", 2),
        |key| key == authentikey,
    )
    .expect("locked v0.16 CHANGE_PIN succeeds");
    assert_eq!(
        to_hex(&decrypt_v016_second_tap(&channel_ok.commands()[3])),
        "b04400000e0631323334353606363534333231"
    );

    // Case 2: unexpected response bytes rejected as uncertain InvalidResponse
    let bad_body_fact = facts["parser_cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|case| case["id"] == "change_pin_unexpected_response_data")
        .unwrap();
    assert_eq!(bad_body_fact["expect"], "reject");
    let channel_bad = FakeChannel::new(vec![
        Ok(with_status(v016_bytes(&["status_supported"]), 0x9000)),
        Ok(with_status(
            v016_bytes(&["channels", "second_tap", "response_hex"]),
            0x9000,
        )),
        Ok(vec![0x90, 0x00]),
        Ok(vec![0x01, 0x90, 0x00]),
    ]);
    let err = change_pin_locked_with_random(
        &channel_bad,
        &identity,
        SecretPin::new(b"123456".to_vec()).unwrap(),
        SecretPin::new(b"654321".to_vec()).unwrap(),
        &mut v016_random("second-tap", 2),
        |_| true,
    )
    .unwrap_err();
    assert!(err.uncertain_outcome);
    assert_eq!(
        err.error,
        PinChangeError::Satochip(SatochipError::InvalidResponse)
    );
    assert_eq!(err.verified_authentikey, Some(authentikey));

    // A status at the write stage is handled differently from an old-PIN rejection.
    let channel_unconfirmed = FakeChannel::new(vec![
        Ok(with_status(v016_bytes(&["status_supported"]), 0x9000)),
        Ok(with_status(
            v016_bytes(&["channels", "second_tap", "response_hex"]),
            0x9000,
        )),
        Ok(vec![0x90, 0x00]),
        Ok(with_status(Vec::new(), 0x6F00)),
    ]);
    let err_unconfirmed = change_pin_locked_with_random(
        &channel_unconfirmed,
        &identity,
        SecretPin::new(b"123456".to_vec()).unwrap(),
        SecretPin::new(b"654321".to_vec()).unwrap(),
        &mut v016_random("second-tap", 2),
        |_| true,
    )
    .unwrap_err();
    assert!(err_unconfirmed.uncertain_outcome);
    assert_eq!(channel_unconfirmed.commands().len(), 4);

    // Case 3: wrong old PIN returns definite WrongPin with remaining tries, no retry
    let channel_wrong = FakeChannel::new(vec![
        Ok(with_status(v016_bytes(&["status_supported"]), 0x9000)),
        Ok(with_status(
            v016_bytes(&["channels", "second_tap", "response_hex"]),
            0x9000,
        )),
        Ok(vec![0x63, 0xC4]),
    ]);
    let err_wrong = change_pin_locked_with_random(
        &channel_wrong,
        &identity,
        SecretPin::new(b"123456".to_vec()).unwrap(),
        SecretPin::new(b"654321".to_vec()).unwrap(),
        &mut v016_random("second-tap", 1),
        |_| panic!("old PIN was rejected before the write"),
    )
    .unwrap_err();
    assert!(!err_wrong.uncertain_outcome);
    assert_eq!(
        err_wrong.error,
        PinChangeError::WrongPin { remaining: Some(4) }
    );
    assert_eq!(channel_wrong.commands().len(), 3);
}

#[test]
fn locked_change_pin_rejects_mismatched_identity_before_sending_pin_bytes() {
    let wrong_key = v016_bytes(&["identity", "authentikey_public_key_compressed"])
        .try_into()
        .unwrap();
    let identity =
        ConfirmedCardIdentity::from_trusted_authentikey_for_profile(&wrong_key, CardProfile::V0_12)
            .unwrap();
    let channel = FakeChannel::new(vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(
            v012_signer(&["status", "response_data_supported_profile"]),
            0x9000,
        )),
        Ok(with_status(
            v012_crypto(&["handshake", "response_payload"]),
            0x9000,
        )),
    ]);
    let err = change_pin_locked_with_random(
        &channel,
        &identity,
        SecretPin::new(b"123456".to_vec()).unwrap(),
        SecretPin::new(b"654321".to_vec()).unwrap(),
        &mut v012_random(0),
        |_| panic!("wrong card must not reach the write"),
    )
    .unwrap_err();
    assert!(!err.uncertain_outcome);
    assert_eq!(
        err.error,
        PinChangeError::Satochip(SatochipError::IdentityMismatch)
    );
    // Only SELECT, GET_STATUS, and INIT_SECURE_CHANNEL ran; PIN was never sent.
    assert_eq!(channel.commands().len(), 3);
    assert_eq!(
        channel.commands()[2][1],
        crate::apdu::INS_INIT_SECURE_CHANNEL
    );
}

#[test]
fn first_use_v012_requires_risk_confirmation_then_verifies_binds_0xad_and_changes_pin() {
    let channel_unconfirmed = FakeChannel::new(vec![]);
    let err_unconfirmed = change_pin_first_use_v012_with_random(
        &channel_unconfirmed,
        SecretPin::new(b"123456".to_vec()).unwrap(),
        SecretPin::new(b"654321".to_vec()).unwrap(),
        false,
        &mut v012_random(0),
        |_| panic!("risk confirmation is required before the write"),
    )
    .unwrap_err();
    assert_eq!(
        err_unconfirmed.error,
        PinChangeError::FirstUseRiskNotConfirmed
    );
    assert!(channel_unconfirmed.commands().is_empty());

    let enc_key = v012_crypto(&["key_agreement_and_kdf", "session_key"]);
    let authentikey_response = v012_signer(&["identity", "authentikey_response_plaintext"]);
    let encrypted_authentikey = encrypt_secure_response(&authentikey_response, 4, &enc_key);

    let channel = FakeChannel::new(vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(
            v012_signer(&["status", "response_data_supported_profile"]),
            0x9000,
        )),
        Ok(with_status(
            v012_crypto(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(vec![0x90, 0x00]),
        Ok(encrypted_authentikey),
        Ok(vec![0x90, 0x00]),
    ]);
    let returned_key = change_pin_first_use_v012_with_random(
        &channel,
        SecretPin::new(b"123456".to_vec()).unwrap(),
        SecretPin::new(b"654321".to_vec()).unwrap(),
        true,
        &mut v012_random(3),
        |key| key.to_vec() == v012_signer(&["identity", "authentikey_public_key_compressed"]),
    )
    .expect("first-use v0.12 PIN change succeeds");
    assert_eq!(
        returned_key.to_vec(),
        v012_signer(&["identity", "authentikey_public_key_compressed"])
    );
    let commands = channel.commands();
    assert_eq!(commands.len(), 6);
    assert_eq!(
        to_hex(&decrypt_v012_pin_tap(&commands[3])),
        "b042000006313233343536"
    );
    assert_eq!(to_hex(&decrypt_v012_pin_tap(&commands[4])), "b0ad0000");
    assert_eq!(
        to_hex(&decrypt_v012_pin_tap(&commands[5])),
        "b04400000e0631323334353606363534333231"
    );
}

#[test]
fn first_use_v012_timeout_during_change_pin_marks_uncertain_with_bound_authentikey() {
    let enc_key = v012_crypto(&["key_agreement_and_kdf", "session_key"]);
    let authentikey_response = v012_signer(&["identity", "authentikey_response_plaintext"]);
    let encrypted_authentikey = encrypt_secure_response(&authentikey_response, 4, &enc_key);

    let channel = FakeChannel::new(vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(
            v012_signer(&["status", "response_data_supported_profile"]),
            0x9000,
        )),
        Ok(with_status(
            v012_crypto(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(vec![0x90, 0x00]),
        Ok(encrypted_authentikey),
        Err(ChannelError::Timeout),
    ]);
    let err = change_pin_first_use_v012_with_random(
        &channel,
        SecretPin::new(b"123456".to_vec()).unwrap(),
        SecretPin::new(b"654321".to_vec()).unwrap(),
        true,
        &mut v012_random(3),
        |_| true,
    )
    .unwrap_err();
    assert!(err.uncertain_outcome);
    assert_eq!(
        err.error,
        PinChangeError::Satochip(SatochipError::Channel(ChannelError::Timeout))
    );
    assert_eq!(
        err.verified_authentikey.unwrap().to_vec(),
        v012_signer(&["identity", "authentikey_public_key_compressed"])
    );
}

#[test]
fn probe_pin_status_and_verify_pin_once_cover_uninitialized_blocked_and_check() {
    let mut unsetup_status = v016_bytes(&["status_supported"]);
    unsetup_status[4..8].copy_from_slice(&[0, 0, 0, 0]);
    unsetup_status[9] = 0;
    unsetup_status[10] = 0;
    let unsetup_channel = FakeChannel::new(vec![Ok(with_status(unsetup_status, 0x9000))]);
    let unsetup_probe =
        probe_pin_status_open_with_random(&unsetup_channel, &[], &mut v016_random("first-tap", 0))
            .expect("unsetup v0.16 still identifies as NeedsSetup");
    assert_eq!(unsetup_probe.profile, CardProfile::V0_16);
    assert_eq!(
        unsetup_probe.initialization_state,
        InitializationCardState::NeedsSetup
    );
    assert_eq!(unsetup_probe.identity, None);
    assert!(unsetup_channel.is_connected());

    let mut blocked_status = v016_bytes(&["status_supported"]);
    blocked_status[4] = 0;
    let authentikey: [u8; 33] = v016_bytes(&["identity", "authentikey_public_key_compressed"])
        .try_into()
        .unwrap();
    let blocked_channel = FakeChannel::new(vec![
        Ok(with_status(blocked_status, 0x9000)),
        Ok(with_status(
            v016_bytes(&["channels", "second_tap", "response_hex"]),
            0x9000,
        )),
    ]);
    let checked = check_pin_status_with_random(
        &blocked_channel,
        CardProfile::V0_16,
        Some(&authentikey),
        &mut v016_random("second-tap", 0),
    )
    .expect("read-only check succeeds on blocked card");
    assert!(checked.pin_blocked);
    assert_eq!(checked.pin_tries_remaining, 0);
    assert_eq!(
        checked.identity,
        Some(SatochipProbeOutcome::Matched {
            profile: CardProfile::V0_16,
            authentikey,
        })
    );

    let identity = ConfirmedCardIdentity::from_trusted_authentikey_for_profile(
        &authentikey,
        CardProfile::V0_16,
    )
    .unwrap();
    let verify_ok = FakeChannel::new(vec![
        Ok(with_status(v016_bytes(&["status_supported"]), 0x9000)),
        Ok(with_status(
            v016_bytes(&["channels", "second_tap", "response_hex"]),
            0x9000,
        )),
        Ok(vec![0x90, 0x00]),
    ]);
    verify_pin_once_with_random(
        &verify_ok,
        &identity,
        SecretPin::new(b"654321".to_vec()).unwrap(),
        &mut v016_random("second-tap", 1),
    )
    .expect("single verify_pin_once succeeds");
    assert_eq!(
        to_hex(&decrypt_v016_second_tap(&verify_ok.commands()[2])),
        "b042000006363534333231"
    );
}
