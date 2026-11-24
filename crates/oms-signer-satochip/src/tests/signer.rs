use super::*;
use bitcoin::secp256k1::ecdsa::Signature as EcdsaSignature;

#[test]
fn signer_vectors_recover_authentikey_and_parse_extended_keys() {
    use crate::signer::{parse_authentikey_response, parse_extended_key_response};

    let identity_response = signer_vector_bytes(&["identity", "authentikey_response_plaintext"]);
    let authentikey = parse_authentikey_response(&identity_response).expect("valid Authentikey");
    assert_eq!(
        authentikey.serialize().as_slice(),
        signer_vector_bytes(&["identity", "authentikey_public_key_compressed"])
    );

    for name in ["root", "account", "parent"] {
        let response = signer_vector_bytes(&["accounts", name, "response_plaintext_test_only"]);
        let parsed = parse_extended_key_response(&response, &authentikey)
            .expect("valid extended-key response");
        let expected_chain_code: [u8; 32] = signer_vector_bytes(&["accounts", name, "chain_code"])
            .try_into()
            .expect("32-byte chain code");
        assert_eq!(parsed.chain_code, expected_chain_code);
        assert_eq!(
            parsed.public_key.serialize().as_slice(),
            signer_vector_bytes(&["accounts", name, "public_key_compressed"])
        );
    }
}

#[test]
fn signer_vector_parsers_reject_tampered_signatures_and_unsupported_status() {
    use crate::SatochipError;
    use crate::signer::{parse_authentikey_response, parse_extended_key_response, validate_status};

    let mut identity_response =
        signer_vector_bytes(&["identity", "authentikey_response_plaintext"]);
    *identity_response.last_mut().expect("signature byte") ^= 1;
    assert!(matches!(
        parse_authentikey_response(&identity_response),
        Err(SatochipError::InvalidSignature)
    ));

    let authentikey = parse_authentikey_response(&signer_vector_bytes(&[
        "identity",
        "authentikey_response_plaintext",
    ]))
    .expect("valid Authentikey");
    let mut account_response =
        signer_vector_bytes(&["accounts", "account", "response_plaintext_test_only"]);
    *account_response.last_mut().expect("signature byte") ^= 1;
    assert!(matches!(
        parse_extended_key_response(&account_response, &authentikey),
        Err(SatochipError::InvalidSignature)
    ));

    let valid_status = signer_vector_bytes(&["status", "response_data_supported_profile"]);
    validate_status(&valid_status).expect("supported profile");

    let mut wrong_version = valid_status.clone();
    wrong_version[1] = 0x0b;
    assert!(matches!(
        validate_status(&wrong_version),
        Err(SatochipError::UnsupportedProtocol)
    ));

    let mut two_factor = valid_status.clone();
    two_factor[8] = 1;
    assert!(matches!(
        validate_status(&two_factor),
        Err(SatochipError::TwoFactorEnabled)
    ));

    let mut uninitialized = valid_status;
    uninitialized[9] = 0;
    assert!(matches!(
        validate_status(&uninitialized),
        Err(SatochipError::Uninitialized)
    ));

    let mut setup_incomplete = signer_vector_bytes(&["status", "response_data_supported_profile"]);
    setup_incomplete[10] = 0;
    assert!(matches!(
        validate_status(&setup_incomplete),
        Err(SatochipError::SetupIncomplete)
    ));

    let mut no_secure_channel = signer_vector_bytes(&["status", "response_data_supported_profile"]);
    no_secure_channel[11] = 0;
    assert!(matches!(
        validate_status(&no_secure_channel),
        Err(SatochipError::SecureChannelNotRequired)
    ));

    assert!(matches!(
        validate_status(&[0; 11]),
        Err(SatochipError::InvalidResponse)
    ));
}

#[test]
fn authentikey_parser_rejects_non_x_only_response_shape() {
    use crate::SatochipError;
    use crate::signer::parse_authentikey_response;

    let mut response = signer_vector_bytes(&["identity", "authentikey_response_plaintext"]);
    response[..2].copy_from_slice(&64u16.to_be_bytes());
    assert!(matches!(
        parse_authentikey_response(&response),
        Err(SatochipError::InvalidAuthentikey)
    ));
}

#[test]
fn signer_bootstrap_closes_after_one_pin_and_authentikey_read() {
    use crate::SecretPin;

    let card = FakeChannel::new(bootstrap_responses());
    let mut random = test_handshake_random();
    let identity =
        crate::SatochipSigner::bootstrap_identity_with_random(&card, synthetic_pin(), &mut random)
            .expect("synthetic bootstrap succeeds");
    assert_eq!(
        identity.authentikey().as_slice(),
        signer_vector_bytes(&["identity", "authentikey_public_key_compressed"])
    );
    assert!(!card.is_connected());
    assert_eq!(card.close_count(), 1);
    assert_eq!(card.commands().len(), 5);
    assert_eq!(
        card.commands()[0],
        [
            0x00, 0xA4, 0x04, 0x00, 0x08, b'S', b'a', b't', b'o', b'C', b'h', b'i', b'p'
        ]
    );
    assert_eq!(card.commands()[1], [0xB0, 0x3C, 0x00, 0x00]);
    assert_eq!(card.commands()[2][1], apdu::INS_INIT_SECURE_CHANNEL);
    assert_eq!(card.commands()[3][1], apdu::INS_PROCESS_SECURE_CHANNEL);
    assert_eq!(card.commands()[4][1], apdu::INS_PROCESS_SECURE_CHANNEL);

    let expected: [u8; 33] =
        signer_vector_bytes(&["identity", "authentikey_public_key_compressed"])
            .try_into()
            .expect("compressed Authentikey");
    let confirmed = identity
        .confirm(&expected)
        .expect("trusted identity matches");
    assert_eq!(
        format!("{confirmed:?}"),
        "ConfirmedCardIdentity(<public key>)"
    );
    let wrong = {
        let mut bytes = vec![0x02];
        bytes.extend_from_slice(&vector_bytes(&["handshake", "card_ephemeral_public_key_x"]));
        PublicKey::from_slice(&bytes)
            .expect("alternate synthetic card key")
            .serialize()
    };
    assert!(matches!(
        identity.confirm(&wrong),
        Err(crate::SatochipError::IdentityMismatch)
    ));
    assert_eq!(
        format!(
            "{:?}",
            SecretPin::new(vec![9, 8, 7, 6]).expect("PIN length")
        ),
        "<redacted>"
    );
}

#[test]
fn first_use_authorizes_with_one_pin_and_reads_the_account_on_the_same_tap() {
    use oms_signer_api::Signer;

    let card = Arc::new(FakeChannel::new(first_use_responses(vec![
        first_use_vector_response(&["account_read", "root_encrypted_response_counter_6"]),
        first_use_vector_response(&["account_read", "account_encrypted_response_counter_8"]),
        first_use_vector_response(&["account_read", "parent_encrypted_response_counter_10"]),
    ])));
    let channel: Arc<dyn CardChannel> = card.clone();
    let mut random = test_handshake_random();
    let (signer, identity) = crate::SatochipSigner::authorize_first_use_with_random(
        channel,
        synthetic_pin(),
        &mut random,
    )
    .expect("first-use authorization");
    assert_eq!(
        identity.authentikey().as_slice(),
        signer_vector_bytes(&["identity", "authentikey_public_key_compressed"])
    );
    assert!(card.is_connected());
    assert_eq!(card.close_count(), 0);

    let path: DerivationPath = "m/84h/1h/0h".parse().expect("account path");
    let account = signer.get_account(&path).expect("account data");
    let expected_master_fingerprint: [u8; 4] =
        signer_vector_bytes(&["accounts", "root", "master_fingerprint"])
            .try_into()
            .expect("fingerprint");
    let expected_public_key: [u8; 33] =
        signer_vector_bytes(&["accounts", "account", "public_key_compressed"])
            .try_into()
            .expect("compressed public key");
    assert_eq!(account.master_fingerprint, expected_master_fingerprint);
    assert_eq!(account.public_key, expected_public_key);

    let commands = card.commands();
    assert_eq!(commands.len(), 8);
    assert_eq!(
        commands
            .iter()
            .filter(|apdu| apdu[1] == apdu::INS_INIT_SECURE_CHANNEL)
            .count(),
        1,
        "one tap opens one secure channel"
    );
    assert_eq!(card.remaining_responses(), 0);
    signer.end_session();
    assert!(signer.session_is_closed_and_zeroized());
    assert_eq!(card.close_count(), 1);
}

#[test]
fn first_use_session_signs_and_verifies_on_the_same_channel() {
    use oms_signer_api::Signer;

    let card = Arc::new(FakeChannel::new(first_use_responses(vec![
        first_use_vector_response(&["account_read", "root_encrypted_response_counter_6"]),
        first_use_vector_response(&["account_read", "account_encrypted_response_counter_8"]),
        first_use_vector_response(&["account_read", "parent_encrypted_response_counter_10"]),
        first_use_vector_response(&["signing", "input_key_encrypted_response_counter_12"]),
        first_use_vector_response(&["signing", "signature_encrypted_response_counter_14"]),
    ])));
    let channel: Arc<dyn CardChannel> = card.clone();
    let mut random = test_handshake_random();
    let (signer, _) = crate::SatochipSigner::authorize_first_use_with_random(
        channel,
        synthetic_pin(),
        &mut random,
    )
    .expect("first-use authorization");
    let path: DerivationPath = "m/84h/1h/0h".parse().expect("account path");
    signer.get_account(&path).expect("account data");

    let item = signer_vector_item(0);
    let listener = RecordingListener::default();
    assert_eq!(
        signer.sign(
            &SigningPlan::new(vec![item.clone()]).expect("plan"),
            &listener,
            &CancellationToken::new(),
        ),
        Ok(SignOutcome::Completed)
    );
    let results = listener.results();
    let signature = results[0].outcome.as_ref().expect("signature accepted");
    let parsed = EcdsaSignature::from_der(&signature.bytes).expect("DER signature");
    let key = PublicKey::from_slice(&item.expected_public_key).expect("expected key");
    Secp256k1::verification_only()
        .verify_ecdsa(&Message::from_digest(item.sighash), &parsed, &key)
        .expect("signature matches the precomputed sighash");
    assert_eq!(card.remaining_responses(), 0);
}

#[test]
fn first_use_rejects_an_authentikey_that_did_not_sign_the_handshake() {
    let mut responses = first_use_responses(Vec::new());
    *responses.last_mut().expect("Authentikey response") = first_use_vector_response(&[
        "mismatched_identity",
        "encrypted_authentikey_response_counter_4",
    ]);
    let card = Arc::new(FakeChannel::new(responses));
    let channel: Arc<dyn CardChannel> = card.clone();
    let mut random = test_handshake_random();
    assert!(matches!(
        crate::SatochipSigner::authorize_first_use_with_random(
            channel,
            synthetic_pin(),
            &mut random,
        ),
        Err(crate::SatochipError::IdentityMismatch)
    ));
    assert_eq!(
        card.commands().len(),
        5,
        "nothing is derived after mismatch"
    );
    assert!(!card.is_connected());
    assert_eq!(card.close_count(), 1);
}

#[test]
fn first_use_wrong_pin_is_not_retried_and_never_reads_authentikey() {
    let card = Arc::new(FakeChannel::new(vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(
            signer_vector_bytes(&["status", "response_data_supported_profile"]),
            0x9000,
        )),
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(with_status(Vec::new(), 0x63C2)),
    ]));
    let channel: Arc<dyn CardChannel> = card.clone();
    let mut random = test_handshake_random();
    assert!(matches!(
        crate::SatochipSigner::authorize_first_use_with_random(
            channel,
            synthetic_pin(),
            &mut random,
        ),
        Err(crate::SatochipError::WrongPin { remaining: Some(2) })
    ));
    assert_eq!(card.commands().len(), 4, "PIN is never retried");
    assert!(!card.is_connected());
    assert_eq!(card.close_count(), 1);
}

#[test]
fn first_use_rejects_a_tampered_authentikey_response_and_closes() {
    let mut responses = first_use_responses(Vec::new());
    let mut tampered =
        signer_vector_bytes(&["identity", "encrypted_authentikey_response_counter_4"]);
    let last_ciphertext_byte = tampered.len() - 1;
    tampered[last_ciphertext_byte] ^= 1;
    *responses.last_mut().expect("Authentikey response") = Ok(with_status(tampered, 0x9000));
    let card = Arc::new(FakeChannel::new(responses));
    let channel: Arc<dyn CardChannel> = card.clone();
    let mut random = test_handshake_random();
    assert!(
        crate::SatochipSigner::authorize_first_use_with_random(
            channel,
            synthetic_pin(),
            &mut random,
        )
        .is_err()
    );
    assert!(!card.is_connected());
    assert_eq!(card.close_count(), 1);
}

#[test]
fn trusted_authentikey_constructor_rejects_invalid_compressed_keys() {
    let trusted = signer_vector_bytes(&["identity", "authentikey_public_key_compressed"]);
    let trusted: [u8; 33] = trusted.try_into().expect("compressed Authentikey");
    assert!(crate::ConfirmedCardIdentity::from_trusted_authentikey(&trusted).is_ok());
    assert!(matches!(
        crate::ConfirmedCardIdentity::from_trusted_authentikey(&[0; 33]),
        Err(crate::SatochipError::InvalidAuthentikey)
    ));
}

#[test]
fn signer_rejects_bad_pin_once_and_profile_before_pin() {
    let mut wrong_pin_responses = vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(
            signer_vector_bytes(&["status", "response_data_supported_profile"]),
            0x9000,
        )),
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(with_status(Vec::new(), 0x63C2)),
    ];
    let wrong_pin_card = FakeChannel::new(std::mem::take(&mut wrong_pin_responses));
    let mut random = test_handshake_random();
    assert!(matches!(
        crate::SatochipSigner::bootstrap_identity_with_random(
            &wrong_pin_card,
            synthetic_pin(),
            &mut random,
        ),
        Err(crate::SatochipError::WrongPin { remaining: Some(2) })
    ));
    assert_eq!(wrong_pin_card.commands().len(), 4, "PIN is never retried");
    assert_eq!(wrong_pin_card.close_count(), 1);

    let blocked_card = FakeChannel::new(vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(
            signer_vector_bytes(&["status", "response_data_supported_profile"]),
            0x9000,
        )),
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(with_status(Vec::new(), 0x9C0C)),
    ]);
    let mut random = test_handshake_random();
    assert!(matches!(
        crate::SatochipSigner::bootstrap_identity_with_random(
            &blocked_card,
            synthetic_pin(),
            &mut random,
        ),
        Err(crate::SatochipError::PinBlocked)
    ));
    assert_eq!(
        blocked_card.commands().len(),
        4,
        "blocked PIN is never retried"
    );

    let mut two_factor_status = signer_vector_bytes(&["status", "response_data_supported_profile"]);
    two_factor_status[8] = 1;
    let two_factor_card = FakeChannel::new(vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(two_factor_status, 0x9000)),
    ]);
    assert!(matches!(
        crate::SatochipSigner::bootstrap_identity(&two_factor_card, synthetic_pin()),
        Err(crate::SatochipError::TwoFactorEnabled)
    ));
    assert_eq!(
        two_factor_card.commands().len(),
        2,
        "status rejection precedes PIN"
    );
    assert_eq!(two_factor_card.close_count(), 1);

    let mut unsupported_status =
        signer_vector_bytes(&["status", "response_data_supported_profile"]);
    unsupported_status[3] = 4;
    let unsupported_card = FakeChannel::new(vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(unsupported_status, 0x9000)),
    ]);
    assert!(matches!(
        crate::SatochipSigner::bootstrap_identity(&unsupported_card, synthetic_pin()),
        Err(crate::SatochipError::UnsupportedApplet)
    ));
    assert_eq!(unsupported_card.commands().len(), 2);

    let mut insecure_status = signer_vector_bytes(&["status", "response_data_supported_profile"]);
    insecure_status[11] = 0;
    let insecure_card = FakeChannel::new(vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(insecure_status, 0x9000)),
    ]);
    assert!(matches!(
        crate::SatochipSigner::bootstrap_identity(&insecure_card, synthetic_pin()),
        Err(crate::SatochipError::SecureChannelNotRequired)
    ));
    assert_eq!(insecure_card.commands().len(), 2);
}

#[test]
fn missing_satochip_applet_is_reported_before_any_pin_exchange() {
    let card = FakeChannel::new(vec![Ok(with_status(Vec::new(), 0x6a82))]);
    assert!(matches!(
        crate::SatochipSigner::bootstrap_identity(&card, synthetic_pin()),
        Err(crate::SatochipError::AppletUnavailable)
    ));
    assert_eq!(card.commands().len(), 1, "only SELECT may be sent");
    assert_eq!(card.close_count(), 1);
}

#[test]
fn signer_account_fields_match_independent_synthetic_response_vectors() {
    use oms_signer_api::Signer;

    let responses = vec![
        signer_vector_response(&["accounts", "root", "encrypted_response_counter_4"]),
        signer_vector_response(&["accounts", "account", "encrypted_response_counter_6"]),
        signer_vector_response(&["accounts", "parent", "encrypted_response_counter_8"]),
    ];
    let (signer, card) = authorized_signer(responses);
    let path: DerivationPath = "m/84h/1h/0h".parse().expect("account path");
    let account = signer.get_account(&path).expect("account data");
    let expected_master_fingerprint: [u8; 4] =
        signer_vector_bytes(&["accounts", "root", "master_fingerprint"])
            .try_into()
            .expect("fingerprint");
    let expected_parent_fingerprint: [u8; 4] =
        signer_vector_bytes(&["accounts", "account", "parent_fingerprint"])
            .try_into()
            .expect("fingerprint");
    let expected_chain_code: [u8; 32] = signer_vector_bytes(&["accounts", "account", "chain_code"])
        .try_into()
        .expect("chain code");
    let expected_public_key: [u8; 33] =
        signer_vector_bytes(&["accounts", "account", "public_key_compressed"])
            .try_into()
            .expect("compressed public key");

    assert_eq!(account.path, path);
    assert_eq!(account.master_fingerprint, expected_master_fingerprint);
    assert_eq!(account.parent_fingerprint, expected_parent_fingerprint);
    assert_eq!(account.chain_code, expected_chain_code);
    assert_eq!(account.public_key, expected_public_key);
    assert_eq!(card.commands().len(), 7);

    let too_deep = DerivationPath::new(vec![oms_signer_api::ChildNumber::Normal(0); 11])
        .expect("API allows paths the card itself will reject");
    let before = card.commands().len();
    assert_eq!(signer.get_account(&too_deep), Err(SignerError::InvalidPath));
    assert_eq!(
        card.commands().len(),
        before,
        "reject depth before card I/O"
    );
    signer.end_session();
    assert!(signer.session_is_closed_and_zeroized());
}

#[test]
fn signer_derives_compares_and_verifies_each_signature_before_callback() {
    use oms_signer_api::Signer;

    let responses = vec![
        signer_vector_response(&["accounts", "root", "encrypted_response_counter_4"]),
        signer_vector_response(&["accounts", "account", "encrypted_response_counter_6"]),
        signer_vector_response(&["accounts", "parent", "encrypted_response_counter_8"]),
        signer_vector_response(&["signing", "input_key_encrypted_response_counter_10"]),
        signer_vector_response(&["signing", "signature_encrypted_response_counter_12"]),
    ];
    let (signer, card) = authorized_signer(responses);
    let account_path: DerivationPath = "m/84h/1h/0h".parse().expect("account path");
    signer
        .get_account(&account_path)
        .expect("core account check");

    let item = signer_vector_item(0);
    let plan = SigningPlan::new(vec![item.clone()]).expect("one item");
    let listener = RecordingListener::default();
    assert_eq!(
        signer.sign(&plan, &listener, &CancellationToken::new()),
        Ok(SignOutcome::Completed)
    );
    let results = listener.results();
    assert_eq!(results.len(), 1);
    let signature = results[0].outcome.as_ref().expect("signature accepted");
    assert_eq!(signature.algorithm, SignatureAlgorithm::Ecdsa);
    let parsed = EcdsaSignature::from_der(&signature.bytes).expect("DER signature");
    let key = PublicKey::from_slice(&item.expected_public_key).expect("expected key");
    Secp256k1::verification_only()
        .verify_ecdsa(&Message::from_digest(item.sighash), &parsed, &key)
        .expect("signature matches the core's precomputed sighash");
    assert_eq!(card.remaining_responses(), 0);
    assert_eq!(
        card.commands().last().expect("sign request")[1],
        apdu::INS_PROCESS_SECURE_CHANNEL
    );
    signer.end_session();
    assert!(signer.session_is_closed_and_zeroized());
}

#[test]
fn signer_refuses_key_mismatch_and_bad_signature() {
    use oms_signer_api::Signer;

    let responses = vec![
        signer_vector_response(&["accounts", "root", "encrypted_response_counter_4"]),
        signer_vector_response(&["accounts", "account", "encrypted_response_counter_6"]),
        signer_vector_response(&["accounts", "parent", "encrypted_response_counter_8"]),
        signer_vector_response(&["signing", "input_key_encrypted_response_counter_10"]),
        signer_vector_response(&["signing", "signature_encrypted_response_counter_12"]),
    ];
    let (signer, card) = authorized_signer(responses);
    let account_path: DerivationPath = "m/84h/1h/0h".parse().expect("account path");
    signer.get_account(&account_path).expect("account check");
    let mut wrong_key_item = signer_vector_item(0);
    wrong_key_item.expected_public_key[1] ^= 1;
    let listener = RecordingListener::default();
    assert_eq!(
        signer.sign(
            &SigningPlan::new(vec![wrong_key_item]).expect("plan"),
            &listener,
            &CancellationToken::new(),
        ),
        Ok(SignOutcome::Completed)
    );
    assert_eq!(
        listener.results()[0].outcome,
        Err(ItemFailure::PublicKeyMismatch)
    );
    assert_eq!(
        card.remaining_responses(),
        1,
        "signature APDU was never sent"
    );
    drop(signer);

    let responses = vec![
        signer_vector_response(&["accounts", "root", "encrypted_response_counter_4"]),
        signer_vector_response(&["accounts", "account", "encrypted_response_counter_6"]),
        signer_vector_response(&["accounts", "parent", "encrypted_response_counter_8"]),
        signer_vector_response(&["signing", "input_key_encrypted_response_counter_10"]),
        signer_vector_response(&[
            "signing",
            "wrong_key_signature_encrypted_response_counter_12",
        ]),
    ];
    let (signer, card) = authorized_signer(responses);
    signer.get_account(&account_path).expect("account check");
    let listener = RecordingListener::default();
    assert_eq!(
        signer.sign(
            &SigningPlan::new(vec![signer_vector_item(0), signer_vector_item(1)])
                .expect("two-item plan"),
            &listener,
            &CancellationToken::new(),
        ),
        Ok(SignOutcome::Completed)
    );
    assert_eq!(
        listener.results()[0].outcome,
        Err(ItemFailure::DeviceRejected)
    );
    assert_eq!(listener.results()[0].id, 0);
    assert_eq!(listener.results()[1].outcome, Err(ItemFailure::Internal));
    assert_eq!(listener.results()[1].id, 1);
    assert_eq!(
        card.commands().len(),
        9,
        "the second item never reaches the card"
    );
    assert!(!card.is_connected());
    assert!(signer.session_is_closed_and_zeroized());
}

#[test]
fn signer_interrupts_without_current_callback_and_cancel_closes_between_items() {
    use oms_signer_api::Signer;

    let (signer, card) = authorized_signer(vec![Err(ChannelError::Timeout)]);
    let listener = RecordingListener::default();
    assert_eq!(
        signer.sign(
            &SigningPlan::new(vec![signer_vector_item(0)]).expect("plan"),
            &listener,
            &CancellationToken::new(),
        ),
        Ok(SignOutcome::Interrupted(InterruptReason::Timeout))
    );
    assert!(listener.results().is_empty());
    assert!(!card.is_connected());
    assert!(signer.session_is_closed_and_zeroized());
    drop(signer);

    let (reauthorized, _) = authorized_signer(vec![signer_vector_response(&[
        "accounts",
        "root",
        "encrypted_response_counter_4",
    ])]);
    let root_path = DerivationPath::new(Vec::new()).expect("root path");
    assert!(reauthorized.get_account(&root_path).is_ok());
    drop(reauthorized);

    let (signer, auth_loss_card) = authorized_signer(vec![Ok(with_status(Vec::new(), 0x9C06))]);
    let listener = RecordingListener::default();
    assert_eq!(
        signer.sign(
            &SigningPlan::new(vec![signer_vector_item(0)]).expect("plan"),
            &listener,
            &CancellationToken::new(),
        ),
        Ok(SignOutcome::Interrupted(
            InterruptReason::AuthorizationRequired
        ))
    );
    assert!(listener.results().is_empty());
    assert!(!auth_loss_card.is_connected());
    assert!(signer.session_is_closed_and_zeroized());
    drop(signer);

    let responses = vec![
        signer_vector_response(&["accounts", "root", "encrypted_response_counter_4"]),
        signer_vector_response(&["accounts", "account", "encrypted_response_counter_6"]),
        signer_vector_response(&["accounts", "parent", "encrypted_response_counter_8"]),
        signer_vector_response(&["signing", "input_key_encrypted_response_counter_10"]),
        signer_vector_response(&["signing", "signature_encrypted_response_counter_12"]),
        Err(ChannelError::Timeout),
    ];
    let (signer, card) = authorized_signer(responses);
    let account_path: DerivationPath = "m/84h/1h/0h".parse().expect("account path");
    signer.get_account(&account_path).expect("account check");
    let cancel = CancellationToken::new();
    let listener = CancelAfterFirstItem::new(cancel.clone());
    let plan = SigningPlan::new(vec![signer_vector_item(0), signer_vector_item(1)])
        .expect("two unique items");
    assert_eq!(
        signer.sign(&plan, &listener, &cancel),
        Ok(SignOutcome::Cancelled)
    );
    assert_eq!(listener.results().len(), 1);
    assert_eq!(
        card.remaining_responses(),
        1,
        "second item never reaches the card"
    );
    assert!(!card.is_connected());
    assert!(signer.session_is_closed_and_zeroized());
}

#[test]
fn transport_failure_interrupts_the_plan_instead_of_completing_with_internal() {
    use oms_signer_api::Signer;

    // First item: the transport dies on the item's first derivation command,
    // before the card can render any verdict. A transport failure means the
    // tap's channel is gone, so the plan interrupts like a lost tag and the
    // caller can resume with only the unfinished items.
    let (signer, card) = authorized_signer(vec![Err(ChannelError::Transport)]);
    let listener = RecordingListener::default();
    assert_eq!(
        signer.sign(
            &SigningPlan::new(vec![signer_vector_item(0), signer_vector_item(1)])
                .expect("two-item plan"),
            &listener,
            &CancellationToken::new(),
        ),
        Ok(SignOutcome::Interrupted(InterruptReason::Disconnected)),
        "a transport failure interrupts the plan instead of completing it with internal failures"
    );
    assert!(
        listener.results().is_empty(),
        "the interrupt path delivers no per-item result"
    );
    assert_eq!(
        card.commands().len(),
        5,
        "the transport dies on the first item derivation after the authorized prefix"
    );
    assert!(!card.is_connected());
    assert_eq!(card.close_count(), 1);
    assert!(signer.session_is_closed_and_zeroized());
    assert_eq!(
        signer.sign(
            &SigningPlan::new(vec![signer_vector_item(0)]).expect("plan"),
            &listener,
            &CancellationToken::new(),
        ),
        Err(SignerError::SessionEnded),
        "the closed signer session still needs a fresh authorization to resume"
    );
    drop(signer);

    // Middle item: the first signature is fully produced and delivered, then
    // the second item's derivation loses the transport. The delivered result
    // stands, nothing else is reported, and the plan interrupts so the flow
    // keeps the verified progress and signs only the unfinished item.
    let responses = vec![
        signer_vector_response(&["accounts", "root", "encrypted_response_counter_4"]),
        signer_vector_response(&["accounts", "account", "encrypted_response_counter_6"]),
        signer_vector_response(&["accounts", "parent", "encrypted_response_counter_8"]),
        signer_vector_response(&["signing", "input_key_encrypted_response_counter_10"]),
        signer_vector_response(&["signing", "signature_encrypted_response_counter_12"]),
        Err(ChannelError::Transport),
    ];
    let (signer, card) = authorized_signer(responses);
    let account_path: DerivationPath = "m/84h/1h/0h".parse().expect("account path");
    signer.get_account(&account_path).expect("account check");
    let listener = RecordingListener::default();
    assert_eq!(
        signer.sign(
            &SigningPlan::new(vec![signer_vector_item(0), signer_vector_item(1)])
                .expect("two-item plan"),
            &listener,
            &CancellationToken::new(),
        ),
        Ok(SignOutcome::Interrupted(InterruptReason::Disconnected))
    );
    assert_eq!(
        listener.results().len(),
        1,
        "only the finished item reports"
    );
    assert_eq!(
        listener.results()[0]
            .outcome
            .as_ref()
            .expect("first signature")
            .bytes,
        signer_vector_bytes(&["signing", "signature_der"])
    );
    assert_eq!(card.remaining_responses(), 0);
    assert!(!card.is_connected());
    assert!(signer.session_is_closed_and_zeroized());
}

#[test]
fn transport_during_the_account_check_is_a_disconnect() {
    use oms_signer_api::Signer;

    // The renewal path shares the classification: a transport failure while
    // reading the account reports Disconnected, so the wallet session layer
    // treats it as a communication failure and keeps the session PIN instead
    // of reporting a security failure.
    let (signer, card) = authorized_signer(vec![Err(ChannelError::Transport)]);
    let account_path: DerivationPath = "m/84h/1h/0h".parse().expect("account path");
    assert_eq!(
        signer.get_account(&account_path),
        Err(SignerError::Disconnected),
        "transport loss during the account check is a resumable disconnect"
    );
    assert!(!card.is_connected());
    assert!(signer.session_is_closed_and_zeroized());
}

#[test]
fn disconnected_and_transport_interrupt_the_same_way() {
    use oms_signer_api::Signer;

    // A lost tag and a generic transport failure both mean the tap's channel
    // is gone; the plan interrupts identically and only re-authorization
    // differs from a fatal backend error.
    for error in [ChannelError::Disconnected, ChannelError::Transport] {
        let (signer, card) = authorized_signer(vec![Err(error)]);
        let listener = RecordingListener::default();
        assert_eq!(
            signer.sign(
                &SigningPlan::new(vec![signer_vector_item(0), signer_vector_item(1)])
                    .expect("two-item plan"),
                &listener,
                &CancellationToken::new(),
            ),
            Ok(SignOutcome::Interrupted(InterruptReason::Disconnected))
        );
        assert!(!card.is_connected());
        assert!(signer.session_is_closed_and_zeroized());
    }
}
