use super::*;

#[test]
fn identify_reads_the_profile_from_the_card_response_shape() {
    let v012 = FakeChannel::new(vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(
            signer_vector_bytes(&["status", "response_data_supported_profile"]),
            0x9000,
        )),
    ]);
    assert_eq!(
        crate::identify(&v012).expect("0.12 identification"),
        crate::CardProfile::V0_12
    );
    assert_eq!(v012.commands().len(), 2, "0.12 needs SELECT and GET_STATUS");

    let v016 = FakeChannel::new(vec![Ok(with_status(v016_status_bytes(), 0x9000))]);
    assert_eq!(
        crate::identify(&v016).expect("0.16 identification"),
        crate::CardProfile::V0_16
    );
    assert_eq!(
        v016.commands().len(),
        1,
        "0.16 returns the status in SELECT"
    );

    // Identification reports the shape; the caller's expectation is still enforced afterwards.
    let mismatch = FakeChannel::new(vec![Ok(with_status(v016_status_bytes(), 0x9000))]);
    assert!(matches!(
        crate::profile::select(&mismatch, crate::CardProfile::V0_12),
        Err(crate::SatochipError::ProfileMismatch)
    ));
}

#[test]
fn identify_rejects_unknown_shapes_and_status_words() {
    let mut wrong_protocol = signer_vector_bytes(&["status", "response_data_supported_profile"]);
    wrong_protocol[1] = 0x0b;
    let card = FakeChannel::new(vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(wrong_protocol, 0x9000)),
    ]);
    assert!(matches!(
        crate::identify(&card),
        Err(crate::SatochipError::UnsupportedProtocol)
    ));

    let mut wrong_applet = v016_status_bytes();
    wrong_applet[3] = 0x03;
    let card = FakeChannel::new(vec![Ok(with_status(wrong_applet, 0x9000))]);
    assert!(matches!(
        crate::identify(&card),
        Err(crate::SatochipError::UnsupportedApplet)
    ));

    let truncated = FakeChannel::new(vec![Ok(with_status(vec![0x00, 0x10, 0x00], 0x9000))]);
    assert!(matches!(
        crate::identify(&truncated),
        Err(crate::SatochipError::InvalidResponse)
    ));

    let nfc_disabled = FakeChannel::new(vec![Ok(with_status(Vec::new(), 0x9C48))]);
    assert!(matches!(
        crate::identify(&nfc_disabled),
        Err(crate::SatochipError::NfcDisabled)
    ));

    let no_applet = FakeChannel::new(vec![Ok(with_status(Vec::new(), 0x6A82))]);
    assert!(matches!(
        crate::identify(&no_applet),
        Err(crate::SatochipError::AppletUnavailable)
    ));

    let disconnected = FakeChannel::new(vec![Err(oms_signer_api::ChannelError::Disconnected)]);
    assert!(matches!(
        crate::identify(&disconnected),
        Err(crate::SatochipError::Channel(
            oms_signer_api::ChannelError::Disconnected
        ))
    ));
}

#[test]
fn v016_status_accepts_external_seeded_vector() {
    crate::signer::validate_status(&v016_status_bytes()).expect("supported 0.16 status");
}

#[test]
fn satochip_identity_key_validation_rejects_invalid_keys() {
    let key: [u8; 33] = signer_vector_bytes(&["identity", "authentikey_public_key_compressed"])
        .try_into()
        .expect("compressed key");
    assert_eq!(crate::validate_identity_public_key(&key), Ok(()));

    let mut wrong_prefix = key;
    wrong_prefix[0] = 0x04;
    let short_key = &key[..32];
    let mut off_curve = [0xff; 33];
    off_curve[0] = 0x02;

    for invalid in [&wrong_prefix[..], short_key, &off_curve] {
        assert_eq!(
            crate::validate_identity_public_key(invalid),
            Err(crate::SatochipError::InvalidAuthentikey)
        );
    }
}

#[test]
fn satochip_first_pin_active_mitm_and_zero_pin_probe_behavior() {
    let key: [u8; 33] = signer_vector_bytes(&["identity", "authentikey_public_key_compressed"])
        .try_into()
        .expect("compressed key");
    let other_key: [u8; 33] =
        hex_bytes("02c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5")
            .try_into()
            .expect("valid alt key");

    // 1. Registered 0.12 card matches without sending any PIN or encrypted APDU.
    let card_012 = FakeChannel::new(vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(
            signer_vector_bytes(&["status", "response_data_supported_profile"]),
            0x9000,
        )),
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
    ]);
    let outcome = crate::probe_signing_identity(
        &card_012,
        None,
        &[
            (crate::CardProfile::V0_12, other_key),
            (crate::CardProfile::V0_12, key),
        ],
    )
    .expect("0.12 probe matches registered key");
    assert_eq!(
        outcome,
        crate::SatochipProbeOutcome::Matched {
            profile: crate::CardProfile::V0_12,
            authentikey: key,
        }
    );
    assert!(!card_012.is_connected());
    assert!(
        card_012
            .commands()
            .iter()
            .all(|cmd| cmd[1] != crate::apdu::INS_PROCESS_SECURE_CHANNEL),
        "probe must send zero PIN / encrypted APDUs"
    );

    // 2. A 0.12 card presented under another card's registered key is refused
    // before any PIN when authorize() runs with the locked key.
    let mitm_auth = Arc::new(FakeChannel::new(vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(
            signer_vector_bytes(&["status", "response_data_supported_profile"]),
            0x9000,
        )),
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
    ]));
    let expected_other = crate::ConfirmedCardIdentity::from_trusted_authentikey_for_profile(
        &other_key,
        crate::CardProfile::V0_12,
    )
    .unwrap();
    let Err(err) = crate::SatochipSigner::authorize(
        mitm_auth.clone(),
        crate::SecretPin::new(b"1234".to_vec()).unwrap(),
        expected_other,
    ) else {
        panic!("MITM handshake mismatch must fail before PIN");
    };
    assert_eq!(err, crate::SatochipError::InvalidSignature);
    assert!(
        mitm_auth
            .commands()
            .iter()
            .all(|cmd| cmd[1] != crate::apdu::INS_PROCESS_SECURE_CHANNEL),
        "locked authorize must send zero PIN bytes when handshake does not verify"
    );

    // 3. Unregistered 0.16 card recovers Authentikey without sending any PIN.
    let v016_vectors: Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/v0.16/signer-vectors.json"
    ))
    .unwrap();
    let v016_key: [u8; 33] = hex_bytes(
        v016_vectors["identity"]["authentikey_public_key_compressed"]
            .as_str()
            .unwrap(),
    )
    .try_into()
    .unwrap();
    let v016_handshake = hex_bytes(
        v016_vectors["channels"]["first_tap"]["response_hex"]
            .as_str()
            .unwrap(),
    );
    let card_016_unregistered = FakeChannel::new(vec![
        Ok(with_status(v016_status_bytes(), 0x9000)),
        Ok(with_status(v016_handshake.clone(), 0x9000)),
    ]);
    assert_eq!(
        crate::probe_signing_identity(&card_016_unregistered, None, &[]),
        Ok(crate::SatochipProbeOutcome::UnregisteredV0_16 {
            authentikey: v016_key
        })
    );
    assert!(!card_016_unregistered.is_connected());
    assert!(
        card_016_unregistered
            .commands()
            .iter()
            .all(|cmd| cmd[1] != crate::apdu::INS_PROCESS_SECURE_CHANNEL)
    );

    let card_016_registered = FakeChannel::new(vec![
        Ok(with_status(v016_status_bytes(), 0x9000)),
        Ok(with_status(v016_handshake, 0x9000)),
    ]);
    assert_eq!(
        crate::probe_signing_identity(
            &card_016_registered,
            Some(crate::CardProfile::V0_16),
            &[(crate::CardProfile::V0_16, v016_key)],
        ),
        Ok(crate::SatochipProbeOutcome::Matched {
            profile: crate::CardProfile::V0_16,
            authentikey: v016_key,
        })
    );
}

fn v012_recovery_vectors() -> Value {
    serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/v012-identity-recovery.json"
    ))
    .expect("identity recovery vectors")
}

fn v012_recovery_handshake(vectors: &Value, name: &str) -> Vec<u8> {
    hex_bytes(
        vectors["handshakes"][name]["response_payload"]
            .as_str()
            .expect("handshake payload"),
    )
}

fn v012_probe_channel(handshakes: Vec<Result<Vec<u8>, ChannelError>>) -> FakeChannel {
    let mut responses = vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(
            signer_vector_bytes(&["status", "response_data_supported_profile"]),
            0x9000,
        )),
    ];
    responses.extend(handshakes);
    FakeChannel::new(responses)
}

fn assert_only_handshakes_after_status(card: &FakeChannel, handshakes: usize) {
    let commands = card.commands();
    assert_eq!(commands.len(), 2 + handshakes);
    assert!(
        commands[2..]
            .iter()
            .all(|command| command[1] == apdu::INS_INIT_SECURE_CHANNEL),
        "only unencrypted handshakes may follow the status read"
    );
}

#[test]
fn unregistered_v012_identity_is_recovered_only_when_two_handshakes_name_one_key() {
    let vectors = v012_recovery_vectors();
    let other_key: [u8; 33] = hex_bytes(
        vectors["other_authentikey_public_key_compressed"]
            .as_str()
            .unwrap(),
    )
    .try_into()
    .unwrap();
    let cases = vectors["cases"].as_array().expect("cases");
    assert_eq!(cases.len(), 5);
    for case in cases {
        let name = case["name"].as_str().unwrap();
        let responses: Vec<_> = case["responses"]
            .as_array()
            .unwrap()
            .iter()
            .map(|response| {
                Ok(with_status(
                    v012_recovery_handshake(&vectors, response.as_str().unwrap()),
                    0x9000,
                ))
            })
            .collect();
        let expected = match case["recovered"].as_str() {
            Some(key) => Ok(crate::SatochipProbeOutcome::UnregisteredV0_12 {
                authentikey: hex_bytes(key).try_into().unwrap(),
            }),
            None => Err(crate::SatochipError::InvalidAuthentikey),
        };
        // A registered key that signed neither handshake must not change the result.
        let registered: &[_] = if name == "card_changed_between_handshakes" {
            &[]
        } else {
            &[(crate::CardProfile::V0_12, other_key)]
        };
        let card = v012_probe_channel(responses);
        assert_eq!(
            crate::probe_signing_identity(&card, None, registered),
            expected,
            "{name}"
        );
        assert!(!card.is_connected(), "{name}");
        assert_only_handshakes_after_status(&card, 2);
    }
}

#[test]
fn unregistered_v012_probe_fails_closed_when_the_second_handshake_is_unusable() {
    let vectors = v012_recovery_vectors();
    let first = v012_recovery_handshake(&vectors, "first");
    let second = v012_recovery_handshake(&vectors, "second_low_s");
    let mut bad_self_signature = second.clone();
    bad_self_signature[60] ^= 1;
    let mut bad_authentikey_der = second.clone();
    let authentikey_der = 34 + 2 + usize::from(second[35]) + 2;
    bad_authentikey_der[authentikey_der] ^= 1;
    let truncated = second[..second.len() - 1].to_vec();

    for (second, expected) in [
        (
            Err(ChannelError::Disconnected),
            crate::SatochipError::Channel(ChannelError::Disconnected),
        ),
        (
            Ok(vec![0x6f, 0x00]),
            crate::SatochipError::CardRejected(0x6f00),
        ),
        (
            Ok(with_status(bad_self_signature, 0x9000)),
            crate::SatochipError::InvalidSignature,
        ),
        (
            Ok(with_status(bad_authentikey_der, 0x9000)),
            crate::SatochipError::InvalidSignature,
        ),
        (
            Ok(with_status(truncated, 0x9000)),
            crate::SatochipError::InvalidResponse,
        ),
    ] {
        let card = v012_probe_channel(vec![Ok(with_status(first.clone(), 0x9000)), second]);
        assert_eq!(
            crate::probe_signing_identity(&card, None, &[]),
            Err(expected)
        );
        assert!(!card.is_connected());
        assert_only_handshakes_after_status(&card, 2);
    }
}

#[test]
fn satochip_response_iv_bitflip() {
    use oms_signer_api::{Signer, SignerError};

    // 1. Direct SecureChannel check: flipping IV[0..12] passes envelope/counter/PKCS#7
    //    decryption without error, yet fails downstream Authentikey signature check
    //    and closes + zeroizes the channel.
    let valid_auth = with_status(
        signer_vector_bytes(&["identity", "encrypted_authentikey_response_counter_4"]),
        0x9000,
    );
    let tampered_auth_iv2 = flip_response_iv_byte(&valid_auth, 2, 1);
    let card = FakeChannel::new(vec![
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(tampered_auth_iv2.clone()),
    ]);
    let mut random = FixedRandom::new(vec![
        vector_bytes(&["handshake", "client_ephemeral_private_scalar_test_only"]),
        vector_bytes(&["request", "iv"])[..12].to_vec(),
        vec![0x11; 12],
    ]);
    let (mut session, _) =
        SecureChannel::open_with_random(&card, &mut random, None).expect("first-use handshake");
    let pin = synthetic_pin();
    let pin_cmd = CommandApdu::new(CLA_SATOCHIP, apdu::INS_VERIFY_PIN, 0, 0, pin.as_slice());
    assert!(
        session
            .transact_with_random(&card, &mut random, &pin_cmd)
            .is_ok()
    );
    let decrypted = session
        .transact_with_random(
            &card,
            &mut random,
            &CommandApdu::new(CLA_SATOCHIP, apdu::INS_BIP32_GET_AUTHENTIKEY, 0, 0, &[]),
        )
        .expect("AES-CBC + PKCS#7 decrypt passes despite IV[2] bit-flip");
    assert_eq!(
        crate::signer::parse_authentikey_response(decrypted.as_slice()),
        Err(crate::SatochipError::InvalidSignature)
    );
    session.close(&card);
    assert!(session.keys_are_zeroized());

    // 2. First-use 0.12 Authentikey read: both length bit-flip (IV[0]) and X-coord
    //    bit-flip (IV[2]) fail closed without retry and close the channel.
    let tampered_auth_iv0 = flip_response_iv_byte(&valid_auth, 0, 1);
    for (tampered, expected_err) in [
        (tampered_auth_iv0, crate::SatochipError::InvalidAuthentikey),
        (tampered_auth_iv2, crate::SatochipError::InvalidSignature),
    ] {
        let mut responses = bootstrap_responses();
        *responses.last_mut().expect("authentikey response") = Ok(tampered);
        let card = Arc::new(FakeChannel::new(responses));
        let mut random = test_handshake_random();
        let result = crate::SatochipSigner::authorize_first_use_with_random(
            card.clone(),
            synthetic_pin(),
            &mut random,
        );
        assert!(matches!(result, Err(err) if err == expected_err));
        assert!(!card.is_connected());
        assert_eq!(card.close_count(), 1);
        assert_eq!(
            card.commands().len(),
            5,
            "no retry after Authentikey failure"
        );
    }

    // 3. BIP32 GET_EXTENDED_KEY (0x6D): IV[0] flips chain_code[0], passes CBC padding,
    //    and is caught by embedded child/Authentikey signatures covering chain_code.
    let root_resp = with_status(
        signer_vector_bytes(&["accounts", "root", "encrypted_response_counter_4"]),
        0x9000,
    );
    let (signer, card) = authorized_signer(vec![Ok(flip_response_iv_byte(&root_resp, 0, 1))]);
    let account_path: DerivationPath = "m/84h/1h/0h".parse().expect("account path");
    assert_eq!(
        signer.get_account(&account_path),
        Err(SignerError::Internal)
    );
    assert!(!card.is_connected());
    assert_eq!(card.close_count(), 1);
    assert!(signer.session_is_closed_and_zeroized());
    assert_eq!(
        card.commands().len(),
        5,
        "no retry after root chain_code bit-flip"
    );

    let input_resp = with_status(
        signer_vector_bytes(&["signing", "input_key_encrypted_response_counter_10"]),
        0x9000,
    );
    let (signer, card) = authorized_signer(vec![
        signer_vector_response(&["accounts", "root", "encrypted_response_counter_4"]),
        signer_vector_response(&["accounts", "account", "encrypted_response_counter_6"]),
        signer_vector_response(&["accounts", "parent", "encrypted_response_counter_8"]),
        Ok(flip_response_iv_byte(&input_resp, 0, 1)),
    ]);
    signer
        .get_account(&account_path)
        .expect("clean account read");
    let two_items =
        SigningPlan::new(vec![signer_vector_item(0), signer_vector_item(1)]).expect("plan");
    let listener = RecordingListener::default();
    assert_eq!(
        signer.sign(&two_items, &listener, &CancellationToken::new()),
        Ok(SignOutcome::Completed)
    );
    assert_eq!(
        listener.results()[0].outcome,
        Err(ItemFailure::DeviceRejected)
    );
    assert_eq!(listener.results()[1].outcome, Err(ItemFailure::Internal));
    assert_eq!(card.commands().len(), 8, "second item never sent to card");
    assert!(!card.is_connected());
    assert!(signer.session_is_closed_and_zeroized());

    // 4. ECDSA signature response (0x7A): IV[0] (DER tag) and IV[4] (signature scalar)
    //    both fail closed before returning any signature, closing and zeroizing session.
    let sig_resp = with_status(
        signer_vector_bytes(&["signing", "signature_encrypted_response_counter_12"]),
        0x9000,
    );
    for (iv_offset, expected_failure) in [
        (0usize, ItemFailure::DeviceRejected),
        (4usize, ItemFailure::DeviceRejected),
    ] {
        let (signer, card) = authorized_signer(vec![
            signer_vector_response(&["accounts", "root", "encrypted_response_counter_4"]),
            signer_vector_response(&["accounts", "account", "encrypted_response_counter_6"]),
            signer_vector_response(&["accounts", "parent", "encrypted_response_counter_8"]),
            signer_vector_response(&["signing", "input_key_encrypted_response_counter_10"]),
            Ok(flip_response_iv_byte(&sig_resp, iv_offset, 1)),
        ]);
        signer.get_account(&account_path).expect("account read");
        let listener = RecordingListener::default();
        assert_eq!(
            signer.sign(&two_items, &listener, &CancellationToken::new()),
            Ok(SignOutcome::Completed)
        );
        assert_eq!(listener.results()[0].outcome, Err(expected_failure));
        assert_eq!(listener.results()[1].outcome, Err(ItemFailure::Internal));
        assert_eq!(card.commands().len(), 9, "second item never reaches card");
        assert!(!card.is_connected());
        assert!(signer.session_is_closed_and_zeroized());
    }

    // 5. All envelope/counter/padding decryption failures collapse to a single error
    //    category externally without leaking padding oracle distinctions.
    for err in [
        ProtocolError::InvalidEnvelope,
        ProtocolError::Counter,
        ProtocolError::Decryption,
        ProtocolError::Encryption,
        ProtocolError::InvalidResponse,
    ] {
        let mapped = crate::SatochipError::from_protocol(err);
        assert_eq!(mapped, crate::SatochipError::InvalidResponse);
        assert_eq!(mapped.signer_error(), SignerError::Internal);
    }
}

#[test]
fn probe_open_channel_leaves_channel_open_on_missing_applet_and_detects_blank_and_seeded() {
    // Non-Satochip card: returns AppletUnavailable WITHOUT closing channel so cross-family probe continues.
    let foreign = FakeChannel::new(vec![Ok(vec![0x6a, 0x82])]);
    assert_eq!(
        crate::probe_open_channel(&foreign, &[]),
        Err(crate::SatochipError::AppletUnavailable)
    );
    assert!(
        foreign.is_connected(),
        "cross-family probe requires channel to stay open when Satochip applet is absent"
    );

    let foreign_status = FakeChannel::new(vec![Ok(vec![0x6a, 0x82])]);
    assert_eq!(
        crate::read_status_open(&foreign_status),
        Err(crate::SatochipError::AppletUnavailable)
    );
    assert!(foreign_status.is_connected());

    // Blank 0.12 card (setup=0, seeded=0) returns Uninitialized(NeedsSetup) with zero PIN.
    let mut blank_012 = signer_vector_bytes(&["status", "response_data_supported_profile"]);
    blank_012[9] = 0;
    blank_012[10] = 0;
    let blank_card = FakeChannel::new(vec![
        Ok(vec![0x90, 0x00]),
        Ok(with_status(blank_012, 0x9000)),
    ]);
    assert_eq!(
        crate::probe_open_channel(&blank_card, &[]),
        Ok(crate::SatochipAutoProbe::Uninitialized {
            profile: crate::CardProfile::V0_12,
            state: crate::InitializationCardState::NeedsSetup,
            identity: None,
        })
    );
    assert_eq!(blank_card.commands().len(), 2);
}

#[test]
fn open_locked_channel_rejects_mismatch_with_zero_pin_and_unlocks_on_match() {
    let mut wrong_authentikey: [u8; 33] =
        signer_vector_bytes(&["identity", "authentikey_public_key_compressed"])
            .try_into()
            .expect("compressed Authentikey");
    wrong_authentikey[32] ^= 0x01;
    let wrong_identity = crate::ConfirmedCardIdentity::from_trusted_authentikey(&wrong_authentikey)
        .expect("valid test point or next tweak");
    let wrong_channel = Arc::new(FakeChannel::new(vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(
            signer_vector_bytes(&["status", "response_data_supported_profile"]),
            0x9000,
        )),
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
    ]));
    let mut random = test_handshake_random();
    let result = crate::SatochipSigner::open_locked_channel_with_random(
        wrong_channel.clone(),
        wrong_identity,
        &mut random,
    );
    assert!(result.is_err());
    assert!(!wrong_channel.is_connected());
    assert_eq!(wrong_channel.close_count(), 1);
    assert_eq!(
        wrong_channel.commands().len(),
        3,
        "only SELECT, GET_STATUS, and INIT_SECURE_CHANNEL may be sent before rejecting mismatch"
    );

    // Dropping an un-unlocked VerifiedSatochipChannel closes the card channel.
    let expected: [u8; 33] =
        signer_vector_bytes(&["identity", "authentikey_public_key_compressed"])
            .try_into()
            .expect("compressed Authentikey");
    let identity = crate::ConfirmedCardIdentity::from_trusted_authentikey(&expected)
        .expect("valid Authentikey");
    let drop_channel = Arc::new(FakeChannel::new(vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(
            signer_vector_bytes(&["status", "response_data_supported_profile"]),
            0x9000,
        )),
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
    ]));
    let mut random = test_handshake_random();
    let verified = crate::SatochipSigner::open_locked_channel_with_random(
        drop_channel.clone(),
        identity,
        &mut random,
    )
    .expect("verified handshake");
    assert!(drop_channel.is_connected());
    drop(verified);
    assert!(!drop_channel.is_connected());
    assert_eq!(drop_channel.close_count(), 1);
    assert_eq!(drop_channel.commands().len(), 3, "no PIN sent on drop");

    // Matched handshake followed by explicit unlock succeeds cleanly.
    let ok_identity = crate::ConfirmedCardIdentity::from_trusted_authentikey(&expected)
        .expect("valid Authentikey");
    let ok_channel = Arc::new(FakeChannel::new(authorized_responses(vec![])));
    let mut random = test_handshake_random();
    let verified = crate::SatochipSigner::open_locked_channel_with_random(
        ok_channel.clone(),
        ok_identity,
        &mut random,
    )
    .expect("verified handshake");
    let signer = crate::SatochipSigner::unlock_channel(verified, synthetic_pin())
        .expect("unlock with verified channel");
    assert_eq!(ok_channel.commands().len(), 4);
    signer.end_session();
    assert!(!ok_channel.is_connected());
}
