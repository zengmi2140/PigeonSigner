//! P1 external OpenSSL/pysatochip fixtures, not product-generated expectations.
use super::*;
use crate::{
    CardProfile, ConfirmedCardIdentity, SatochipError, SatochipSigner, profile::CardStatus,
};
use oms_signer_api::{ScriptType, Signer};
use sha2::{Digest, Sha256};

fn vectors() -> Value {
    serde_json::from_str(include_str!(
        "../../../test-vectors/satochip/v0.16/signer-vectors.json"
    ))
    .unwrap()
}
fn facts() -> Value {
    serde_json::from_str(include_str!(
        "../../../test-vectors/satochip/v0.16/protocol-facts.json"
    ))
    .unwrap()
}
fn bytes(path: &[&str]) -> Vec<u8> {
    let v = vectors();
    let mut field = &v;
    for part in path {
        field = &field[*part];
    }
    hex_bytes(field.as_str().unwrap())
}
fn response(path: &[&str]) -> Result<Vec<u8>, ChannelError> {
    Ok(with_status(bytes(path), 0x9000))
}
fn random(tap: &str) -> FixedRandom {
    // Reconstruct only the public synthetic input defined by the P1 generator.
    // These hashes are below n-1; adding one matches its scalar reduction.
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
    FixedRandom::new(vec![scalar])
}
fn prefix() -> Vec<Result<Vec<u8>, ChannelError>> {
    vec![
        response(&["status_supported"]),
        response(&["channels", "first_tap", "response_hex"]),
        Ok(vec![0x90, 0]),
        response(&["first_tap", "export_authentikey_response_counter_4"]),
    ]
}
fn authorize(
    extra: Vec<Result<Vec<u8>, ChannelError>>,
) -> (SatochipSigner, ConfirmedCardIdentity, Arc<FakeChannel>) {
    let mut replies = prefix();
    replies.extend(extra);
    let card = Arc::new(FakeChannel::new(replies));
    let (signer, identity) = SatochipSigner::authorize_first_use_for_profile_with_random(
        card.clone(),
        crate::SecretPin::new(b"1234".to_vec()).unwrap(),
        CardProfile::V0_16,
        &mut random("first-tap"),
    )
    .expect("external first-use session");
    (signer, identity, card)
}
fn item() -> SigningItem {
    SigningItem {
        id: 1,
        path: vectors()["signing"]["path"]
            .as_str()
            .unwrap()
            .parse()
            .unwrap(),
        sighash: bytes(&["signing", "sighash"]).try_into().unwrap(),
        expected_public_key: bytes(&["signing", "expected_public_key_compressed"])
            .try_into()
            .unwrap(),
        algorithm: SignatureAlgorithm::Ecdsa,
        bip86_output_key: None,
    }
}
fn plan() -> SigningPlan {
    SigningPlan::new(vec![item()]).unwrap()
}

fn inner(command: &[u8], tap: &str) -> Vec<u8> {
    use aes::cipher::{BlockModeDecrypt, KeyIvInit, block_padding::Pkcs7};
    use hmac::{Hmac, KeyInit, Mac};
    let data = &command[5..];
    let length = u16::from_be_bytes([data[16], data[17]]) as usize;
    assert_eq!(&command[..4], &[0xb0, 0x82, 0, 0]);
    let mut mac = <Hmac<sha1::Sha1> as KeyInit>::new_from_slice(&bytes(&[
        "channels",
        tap,
        "session_mac_key_test_only",
    ]))
    .unwrap();
    mac.update(&data[..18 + length]);
    mac.verify_slice(&data[20 + length..]).unwrap();
    let mut ciphertext = data[18..18 + length].to_vec();
    cbc::Decryptor::<aes::Aes128>::new_from_slices(
        &bytes(&["channels", tap, "session_aes_key_test_only"]),
        &data[..16],
    )
    .unwrap()
    .decrypt_padded::<Pkcs7>(&mut ciphertext)
    .unwrap()
    .to_vec()
}

#[test]
fn all_external_status_and_identification_cases() {
    for case in facts()["status"]["cases"].as_array().unwrap() {
        let status = CardStatus::parse(
            CardProfile::V0_16,
            &hex_bytes(case["response_hex"].as_str().unwrap()),
        );
        let expected = case["expect"].as_str().unwrap();
        if expected.starts_with("accept") {
            assert!(status.is_ok(), "{case}");
        } else if expected == "reject_two_factor" {
            assert_eq!(
                status.unwrap().validate_signing(),
                Err(SatochipError::TwoFactorEnabled)
            );
        } else if expected == "reject_nfc_policy_for_contactless_session" {
            assert_eq!(
                status.unwrap().validate_signing(),
                Err(SatochipError::NfcDisabled)
            );
        } else {
            assert!(status.is_err(), "{case}");
        }
    }
    for case in facts()["identification"]["cases"].as_array().unwrap() {
        let mut replies = vec![Ok(hex_bytes(case["select_response_hex"].as_str().unwrap()))];
        if let Some(status) = case["get_status_response_hex"].as_str() {
            replies.push(Ok(hex_bytes(status)));
        }
        let card = FakeChannel::new(replies);
        let expected = case["expect"].as_str().unwrap();
        let profile = if expected == "V0_12" || case["expected_profile"] == "V0_12" {
            CardProfile::V0_12
        } else {
            CardProfile::V0_16
        };
        assert_eq!(
            crate::profile::select(&card, profile).is_ok(),
            matches!(expected, "V0_12" | "V0_16"),
            "{case}"
        );
        assert!(
            card.commands()
                .iter()
                .all(|cmd| cmd[1] == 0xa4 || cmd[1] == 0x3c)
        );
    }
}

#[test]
fn all_external_handshake_cases_and_locked_identity() {
    let trusted =
        PublicKey::from_slice(&bytes(&["identity", "authentikey_public_key_compressed"])).unwrap();
    for case in facts()["init_secure_channel"]["cases"].as_array().unwrap() {
        for locked in [false, true] {
            let card = FakeChannel::new(vec![Ok(with_status(
                hex_bytes(case["response_hex"].as_str().unwrap()),
                0x9000,
            ))]);
            let result = SecureChannel::open_for_profile(
                &card,
                &mut random("first-tap"),
                locked.then_some(&trusted),
                CardProfile::V0_16,
            );
            let valid = case["id"] == "valid"
                || (!locked && case["id"] == "foreign_authentikey_valid_shape");
            assert_eq!(result.is_ok(), valid, "{case} locked={locked}");
            if let Ok((mut secure, handshake)) = result {
                assert_eq!(handshake.authentikey_signature_verified(), locked);
                secure.close(&card);
            }
            assert_eq!(card.close_count(), 1);
            assert_eq!(card.commands().len(), 1);
        }
    }
    // A 0.12 parser must not silently accept the new trailer.
    let card = FakeChannel::new(vec![response(&["channels", "first_tap", "response_hex"])]);
    assert!(SecureChannel::open_with_random(&card, &mut random("first-tap"), None).is_err());
}

#[test]
fn first_use_account_and_high_s_signatures_match_external_vectors() {
    for name in [
        "signature_low_s_response_counter_14",
        "signature_high_s_response_counter_14",
    ] {
        let (signer, _, card) = authorize(vec![
            response(&["first_tap", "root_response_counter_6"]),
            response(&["first_tap", "account_response_counter_8"]),
            response(&["first_tap", "parent_response_counter_10"]),
            response(&["first_tap", "input_key_response_counter_12"]),
            response(&["first_tap", name]),
        ]);
        let account = signer.get_account(&"m/84h/1h/0h".parse().unwrap()).unwrap();
        assert_eq!(
            account.public_key.as_slice(),
            bytes(&["accounts", "account", "public_key_compressed"])
        );
        assert_eq!(
            account.chain_code.as_slice(),
            bytes(&["accounts", "account", "chain_code"])
        );
        assert_eq!(
            account.master_fingerprint.as_slice(),
            bytes(&["accounts", "root", "fingerprint"])
        );
        assert_eq!(
            account.parent_fingerprint.as_slice(),
            bytes(&["accounts", "parent", "fingerprint"])
        );
        let listener = RecordingListener::default();
        assert_eq!(
            signer
                .sign(&plan(), &listener, &CancellationToken::new())
                .unwrap(),
            SignOutcome::Completed
        );
        assert_eq!(
            listener.results()[0].outcome.as_ref().unwrap().bytes,
            bytes(&["signing", "normalized_from_high_s"])
        );
        let commands = card.commands();
        assert_eq!(
            commands[1],
            bytes(&["channels", "first_tap", "init_secure_channel_apdu"])
        );
        for (index, field) in [
            (2, "verify_pin_request_counter_1"),
            (3, "export_authentikey_request_counter_3"),
            (4, "root_request_counter_5"),
            (5, "account_request_counter_7"),
            (6, "parent_request_counter_9"),
            (7, "input_key_request_counter_11"),
            (8, "sign_request_counter_13"),
        ] {
            let expected = bytes(&["first_tap", field]);
            assert_eq!(
                inner(&commands[index], "first_tap"),
                inner(&expected, "first_tap")
            );
            assert_eq!(&commands[index][17..21], &expected[17..21]);
        }
        assert_eq!(card.remaining_responses(), 0);
    }
}

#[test]
fn reconnect_verifies_pin_and_derives_again_before_signing() {
    let (first, identity, _) = authorize(vec![]);
    first.end_session();
    let card = Arc::new(FakeChannel::new(vec![
        response(&["status_supported"]),
        response(&["channels", "second_tap", "response_hex"]),
        Ok(vec![0x90, 0]),
        response(&["second_tap", "input_key_response_counter_4"]),
        response(&["second_tap", "signature_low_s_response_counter_6"]),
    ]));
    let signer = SatochipSigner::authorize_with_random(
        card.clone(),
        crate::SecretPin::new(b"1234".to_vec()).unwrap(),
        identity,
        &mut random("second-tap"),
    )
    .unwrap();
    let listener = RecordingListener::default();
    assert_eq!(
        signer
            .sign(&plan(), &listener, &CancellationToken::new())
            .unwrap(),
        SignOutcome::Completed
    );
    assert_eq!(
        listener.results()[0].outcome.as_ref().unwrap().bytes,
        bytes(&["signing", "signature_low_s_der"])
    );
    for (index, field) in [
        (2, "verify_pin_request_counter_1"),
        (3, "input_key_request_counter_3"),
        (4, "sign_request_counter_5"),
    ] {
        assert_eq!(
            inner(&card.commands()[index], "second_tap"),
            inner(&bytes(&["second_tap", field]), "second_tap")
        );
    }
}

#[test]
fn mismatch_and_bad_pin_stop_without_retry() {
    let card = Arc::new(FakeChannel::new(vec![response(&["status_supported"])]));
    assert!(matches!(
        SatochipSigner::authorize_first_use_with_random(
            card.clone(),
            crate::SecretPin::new(b"1234".to_vec()).unwrap(),
            &mut random("first-tap")
        ),
        Err(SatochipError::ProfileMismatch)
    ));
    assert_eq!(card.commands().len(), 1);
    assert_eq!(card.close_count(), 1);
    for sw in [0x63c4, 0x9c0c, 0x9c06] {
        let mut replies = prefix();
        replies.truncate(3);
        replies[2] = Ok(with_status(vec![], sw));
        let card = Arc::new(FakeChannel::new(replies));
        assert!(
            SatochipSigner::authorize_first_use_for_profile_with_random(
                card.clone(),
                crate::SecretPin::new(b"1234".to_vec()).unwrap(),
                CardProfile::V0_16,
                &mut random("first-tap")
            )
            .is_err()
        );
        assert_eq!(card.commands().len(), 3);
        assert_eq!(card.close_count(), 1);
    }
    for replies in [
        vec![
            Ok(vec![0x90, 0]),
            signer_vector_response(&["status", "response_data_supported_profile"]),
        ],
        vec![
            response(&["status_supported"]),
            response(&["channels", "foreign_card", "response_hex"]),
        ],
    ] {
        let (first, identity, _) = authorize(vec![]);
        first.end_session();
        let card = Arc::new(FakeChannel::new(replies));
        assert!(
            SatochipSigner::authorize_with_random(
                card.clone(),
                crate::SecretPin::new(b"1234".to_vec()).unwrap(),
                identity,
                &mut random("foreign-card")
            )
            .is_err()
        );
        assert_eq!(card.commands().len(), 2);
        assert_eq!(card.close_count(), 1);
    }
    let mut replies = prefix();
    replies[3] = response(&["first_tap", "foreign_export_authentikey_response_counter_4"]);
    let card = Arc::new(FakeChannel::new(replies));
    assert!(matches!(
        SatochipSigner::authorize_first_use_for_profile_with_random(
            card.clone(),
            crate::SecretPin::new(b"1234".to_vec()).unwrap(),
            CardProfile::V0_16,
            &mut random("first-tap")
        ),
        Err(SatochipError::IdentityMismatch)
    ));
    assert_eq!(card.commands().len(), 4);
    assert_eq!(card.close_count(), 1);
}

#[test]
fn invalid_account_signature_and_signing_failures_close_without_retry() {
    let (signer, _, card) = authorize(vec![
        response(&["first_tap", "root_response_counter_6"]),
        response(&[
            "first_tap",
            "account_signed_by_foreign_authentikey_response_counter_8",
        ]),
    ]);
    assert!(signer.get_account(&"m/84h/1h/0h".parse().unwrap()).is_err());
    assert!(signer.session_is_closed_and_zeroized());
    assert_eq!(card.commands().len(), 6);

    for failure in [
        response(&["first_tap", "signature_wrong_key_response_counter_14"]),
        Ok(vec![0x9c, 0x13]),
        Ok(vec![0x9c, 0x26]),
        Err(ChannelError::Disconnected),
    ] {
        let (signer, _, card) = authorize(vec![
            response(&["first_tap", "root_response_counter_6"]),
            response(&["first_tap", "account_response_counter_8"]),
            response(&["first_tap", "parent_response_counter_10"]),
            response(&["first_tap", "input_key_response_counter_12"]),
            failure,
        ]);
        signer.get_account(&"m/84h/1h/0h".parse().unwrap()).unwrap();
        let listener = RecordingListener::default();
        let outcome = signer
            .sign(&plan(), &listener, &CancellationToken::new())
            .unwrap();
        assert!(
            listener
                .results()
                .iter()
                .all(|result| result.outcome.is_err())
        );
        assert!(matches!(
            outcome,
            SignOutcome::Completed | SignOutcome::Interrupted(_)
        ));
        assert!(signer.session_is_closed_and_zeroized());
        assert_eq!(card.commands().len(), 9);
        assert_eq!(card.close_count(), 1);
        assert_eq!(
            signer.sign(&plan(), &listener, &CancellationToken::new()),
            Err(SignerError::SessionEnded)
        );
    }
}

#[test]
fn key_mismatch_never_dispatches_signature_and_cancel_closes() {
    let (first, identity, _) = authorize(vec![]);
    first.end_session();
    let card = Arc::new(FakeChannel::new(vec![
        response(&["status_supported"]),
        response(&["channels", "second_tap", "response_hex"]),
        Ok(vec![0x90, 0]),
        response(&["second_tap", "input_key_response_counter_4"]),
    ]));
    let signer = SatochipSigner::authorize_with_random(
        card.clone(),
        crate::SecretPin::new(b"1234".to_vec()).unwrap(),
        identity,
        &mut random("second-tap"),
    )
    .unwrap();
    let mut wrong = item();
    wrong.expected_public_key = bytes(&["accounts", "account", "public_key_compressed"])
        .try_into()
        .unwrap();
    let listener = RecordingListener::default();
    signer
        .sign(
            &SigningPlan::new(vec![wrong]).unwrap(),
            &listener,
            &CancellationToken::new(),
        )
        .unwrap();
    assert_eq!(
        listener.results()[0].outcome,
        Err(ItemFailure::PublicKeyMismatch)
    );
    assert_eq!(card.commands().len(), 4);
    let cancel = CancellationToken::new();
    cancel.cancel();
    assert_eq!(
        signer.sign(&plan(), &listener, &cancel).unwrap(),
        SignOutcome::Cancelled
    );
    assert!(signer.session_is_closed_and_zeroized());
}

#[test]
fn status_words_keep_command_context_and_fail_closed() {
    for (sw, expected) in [
        (0x9c48, SatochipError::NfcDisabled),
        (0x9c49, SatochipError::CardRejected(0x9c49)),
    ] {
        let card = Arc::new(FakeChannel::new(vec![Ok(with_status(vec![], sw))]));
        assert!(
            matches!(SatochipSigner::authorize_first_use_for_profile_with_random(card.clone(), crate::SecretPin::new(b"1234".to_vec()).unwrap(), CardProfile::V0_16, &mut random("first-tap")), Err(error) if error == expected)
        );
        assert_eq!(card.commands().len(), 1);
        assert_eq!(card.close_count(), 1);
    }
    for (sw, expected) in [
        (0x9c13, SatochipError::DerivedKeyExpired),
        (0x9c26, SatochipError::DeprecatedCommand),
        (0x9c48, SatochipError::CardRejected(0x9c48)),
        (0x9c49, SatochipError::CardRejected(0x9c49)),
        (0x9c4b, SatochipError::CardRejected(0x9c4b)),
    ] {
        assert_eq!(
            SatochipError::from_protocol(ProtocolError::StatusWord(sw)),
            expected
        );
    }
}

#[test]
fn schnorr_policy_disabled_or_blocked_refuses_before_derivation() {
    for policy in [1, 2] {
        let mut replies = prefix();
        let mut status = bytes(&["status_supported"]);
        status[13] = policy;
        replies[0] = Ok(with_status(status, 0x9000));
        let card = Arc::new(FakeChannel::new(replies));
        let (signer, _) = SatochipSigner::authorize_first_use_for_profile_with_random(
            card.clone(),
            crate::SecretPin::new(b"1234".to_vec()).unwrap(),
            CardProfile::V0_16,
            &mut random("first-tap"),
        )
        .unwrap();
        assert!(
            !signer
                .capabilities()
                .script_types
                .contains(&ScriptType::P2tr)
        );
        let mut item = item();
        item.algorithm = SignatureAlgorithm::Schnorr;
        item.bip86_output_key = Some([1; 32]);
        let listener = RecordingListener::default();
        signer
            .sign(
                &SigningPlan::new(vec![item]).unwrap(),
                &listener,
                &CancellationToken::new(),
            )
            .unwrap();
        assert_eq!(card.commands().len(), 4);
    }
}

#[test]
fn transport_failure_interrupts_the_plan_instead_of_completing_with_internal() {
    // First item: the transport dies on the item's first derivation command,
    // before the card can render any verdict. A transport failure means the
    // tap's channel is gone, so the plan interrupts like a lost tag and the
    // caller can resume with only the unfinished items.
    let (signer, _, card) = authorize(vec![Err(ChannelError::Transport)]);
    let listener = RecordingListener::default();
    let mut second = item();
    second.id = 2;
    let two_items = SigningPlan::new(vec![item(), second]).unwrap();
    assert_eq!(
        signer
            .sign(&two_items, &listener, &CancellationToken::new())
            .unwrap(),
        SignOutcome::Interrupted(InterruptReason::Disconnected),
        "a transport failure interrupts the plan instead of completing it with internal failures"
    );
    assert!(
        listener.results().is_empty(),
        "the interrupt path delivers no per-item result"
    );
    assert_eq!(
        card.commands().len(),
        5,
        "the transport dies on the first item derivation, the failed transmit included"
    );
    assert!(!card.is_connected());
    assert_eq!(card.close_count(), 1);
    assert!(signer.session_is_closed_and_zeroized());
    assert_eq!(
        signer.sign(&plan(), &listener, &CancellationToken::new()),
        Err(SignerError::SessionEnded),
        "the closed signer session still needs a fresh authorization to resume"
    );
    drop(signer);

    // Middle item: the first signature is fully produced and delivered, then
    // the second item's derivation loses the transport. The delivered result
    // stands, nothing else is reported, and the plan interrupts so the flow
    // keeps the verified progress and signs only the unfinished item.
    let (signer, _, card) = authorize(vec![
        response(&["first_tap", "root_response_counter_6"]),
        response(&["first_tap", "account_response_counter_8"]),
        response(&["first_tap", "parent_response_counter_10"]),
        response(&["first_tap", "input_key_response_counter_12"]),
        response(&["first_tap", "signature_low_s_response_counter_14"]),
        Err(ChannelError::Transport),
    ]);
    signer.get_account(&"m/84h/1h/0h".parse().unwrap()).unwrap();
    let listener = RecordingListener::default();
    assert_eq!(
        signer
            .sign(&two_items, &listener, &CancellationToken::new())
            .unwrap(),
        SignOutcome::Interrupted(InterruptReason::Disconnected)
    );
    assert_eq!(
        listener.results().len(),
        1,
        "only the finished item reports"
    );
    assert_eq!(
        listener.results()[0].outcome.as_ref().unwrap().bytes,
        bytes(&["signing", "normalized_from_high_s"])
    );
    assert_eq!(card.remaining_responses(), 0);
    assert!(!card.is_connected());
    assert!(signer.session_is_closed_and_zeroized());
}
