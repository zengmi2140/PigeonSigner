use super::*;
use bitcoin::secp256k1::ecdh;

#[test]
fn secure_channel_matches_independent_synthetic_vector_end_to_end() {
    let encrypted_response = response_envelope(
        &vector_bytes(&["response", "iv_even_response_counter"]),
        &vector_bytes(&["response", "ciphertext_aes_128_cbc_pkcs7"]),
    );
    let card = FakeChannel::new(vec![
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(with_status(encrypted_response, 0x9000)),
    ]);
    let request_iv = vector_bytes(&["request", "iv"]);
    let mut random = FixedRandom::new(vec![
        vector_bytes(&["handshake", "client_ephemeral_private_scalar_test_only"]),
        request_iv[..12].to_vec(),
    ]);
    let auth_key = authentikey();
    let (mut session, handshake) =
        SecureChannel::open_with_random(&card, &mut random, Some(&auth_key))
            .expect("valid handshake");
    assert!(handshake.authentikey_signature_verified());

    let response = session
        .transact_with_random(&card, &mut random, &command(0x73, &[]))
        .expect("valid encrypted response");
    assert_eq!(
        response.as_slice(),
        vector_bytes(&["response", "plaintext_synthetic"])
    );

    let commands = card.commands();
    assert_eq!(commands.len(), 2);
    let mut expected_handshake_command = hex_bytes("b081000041");
    expected_handshake_command.extend_from_slice(&vector_bytes(&[
        "handshake",
        "client_ephemeral_public_key_uncompressed",
    ]));
    assert_eq!(commands[0], expected_handshake_command);
    assert_eq!(
        commands[1],
        vector_bytes(&["request", "process_secure_channel_apdu"])
    );
    assert!(card.is_connected());
    assert_eq!(card.close_count(), 0);
}

#[test]
fn first_handshake_does_not_claim_authentikey_verification() {
    let card = FakeChannel::new(vec![Ok(with_status(
        vector_bytes(&["handshake", "response_payload"]),
        0x9000,
    ))]);
    let mut random = FixedRandom::new(vec![vector_bytes(&[
        "handshake",
        "client_ephemeral_private_scalar_test_only",
    ])]);
    let (_, handshake) = SecureChannel::open_with_random(&card, &mut random, None)
        .expect("self-signed ephemeral key");
    assert!(!handshake.authentikey_signature_verified());
}

#[test]
fn unverified_identity_cannot_derive_keys_or_sign() {
    for ins in [0x6D, 0x7A] {
        let card = FakeChannel::new(vec![Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        ))]);
        let mut random = FixedRandom::new(vec![vector_bytes(&[
            "handshake",
            "client_ephemeral_private_scalar_test_only",
        ])]);
        let (mut session, _) =
            SecureChannel::open_with_random(&card, &mut random, None).expect("bootstrap channel");
        assert!(matches!(
            session.transact_with_random(&card, &mut random, &command(ins, &[])),
            Err(ProtocolError::UnverifiedIdentity)
        ));
        assert_eq!(card.commands().len(), 1);
        assert!(!card.is_connected());
    }
}

#[test]
fn first_use_channel_reads_authentikey_then_blocks_until_binding() {
    let pin_response = with_status(Vec::new(), 0x9000);
    let authentikey_response = response_envelope(
        &vector_bytes(&["bootstrap_authentikey", "response_iv_counter_four"]),
        &vector_bytes(&["bootstrap_authentikey", "response_ciphertext"]),
    );
    let card = FakeChannel::new(vec![
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(pin_response),
        Ok(with_status(authentikey_response, 0x9000)),
    ]);
    let mut random = FixedRandom::new(vec![
        vector_bytes(&["handshake", "client_ephemeral_private_scalar_test_only"]),
        vector_bytes(&["bootstrap_pin_request", "iv"])[..12].to_vec(),
        vector_bytes(&["request", "iv"])[..12].to_vec(),
    ]);
    let (mut session, handshake) = SecureChannel::open_with_random(&card, &mut random, None)
        .expect("unverified bootstrap handshake");
    assert!(!handshake.authentikey_signature_verified());

    let pin_result = session
        .transact_with_random(
            &card,
            &mut random,
            &command(apdu::INS_VERIFY_PIN, &[1, 2, 3]),
        )
        .expect("PIN success has an empty response body");
    assert!(pin_result.as_slice().is_empty());
    assert!(card.is_connected());

    let authentikey_result = session
        .transact_with_random(
            &card,
            &mut random,
            &command(apdu::INS_BIP32_GET_AUTHENTIKEY, &[]),
        )
        .expect("AuthentiKey response is encrypted");
    assert_eq!(
        authentikey_result.as_slice(),
        vector_bytes(&["response", "plaintext_synthetic"])
    );
    assert!(card.is_connected(), "channel waits for identity binding");
    assert!(matches!(
        session.transact_with_random(
            &card,
            &mut random,
            &command(apdu::INS_BIP32_GET_AUTHENTIKEY, &[]),
        ),
        Err(ProtocolError::UnverifiedIdentity)
    ));
    assert!(!card.is_connected());
    assert_eq!(card.close_count(), 1);
    assert!(session.keys_are_zeroized());

    let commands = card.commands();
    assert_eq!(commands.len(), 3);
    assert_eq!(
        commands[1],
        vector_bytes(&["bootstrap_pin_request", "process_apdu"])
    );
    assert_eq!(commands[2][1], apdu::INS_PROCESS_SECURE_CHANNEL);
}

fn open_first_use_channel_through_authentikey(card: &FakeChannel) -> SecureChannel {
    let mut random = FixedRandom::new(vec![
        vector_bytes(&["handshake", "client_ephemeral_private_scalar_test_only"]),
        vector_bytes(&["bootstrap_pin_request", "iv"])[..12].to_vec(),
        vector_bytes(&["request", "iv"])[..12].to_vec(),
    ]);
    let (mut session, _) =
        SecureChannel::open_with_random(card, &mut random, None).expect("first-use handshake");
    session
        .transact_with_random(
            card,
            &mut random,
            &command(apdu::INS_VERIFY_PIN, &[1, 2, 3]),
        )
        .expect("PIN success");
    session
        .transact_with_random(
            card,
            &mut random,
            &command(apdu::INS_BIP32_GET_AUTHENTIKEY, &[]),
        )
        .expect("Authentikey response");
    session
}

fn first_use_channel_responses(
    mut extra: Vec<Result<Vec<u8>, ChannelError>>,
) -> Vec<Result<Vec<u8>, ChannelError>> {
    let mut responses = vec![
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(
            response_envelope(
                &vector_bytes(&["bootstrap_authentikey", "response_iv_counter_four"]),
                &vector_bytes(&["bootstrap_authentikey", "response_ciphertext"]),
            ),
            0x9000,
        )),
    ];
    responses.append(&mut extra);
    responses
}

#[test]
fn binding_the_handshake_signer_upgrades_the_first_use_channel() {
    let card = FakeChannel::new(first_use_channel_responses(vec![Ok(with_status(
        Vec::new(),
        0x9C23,
    ))]));
    let mut session = open_first_use_channel_through_authentikey(&card);
    session
        .bind_identity(&card, &authentikey())
        .expect("handshake was signed by this Authentikey");
    assert!(card.is_connected());

    let mut random = FixedRandom::new(vec![vector_bytes(&["request", "iv"])[..12].to_vec()]);
    assert!(
        matches!(
            session.transact_with_random(&card, &mut random, &command(0x6D, &[])),
            Err(ProtocolError::StatusWord(0x9C23))
        ),
        "a verified channel sends derivation commands to the card"
    );
    assert_eq!(card.commands().len(), 4);
    assert!(matches!(
        session.bind_identity(&card, &authentikey()),
        Err(ProtocolError::Closed)
    ));
}

#[test]
fn binding_an_authentikey_that_did_not_sign_the_handshake_closes() {
    let card = FakeChannel::new(first_use_channel_responses(Vec::new()));
    let mut session = open_first_use_channel_through_authentikey(&card);
    let other_key = PublicKey::from_slice(&first_use_vector_bytes(&[
        "mismatched_identity",
        "authentikey_public_key_compressed",
    ]))
    .expect("alternate Authentikey");
    assert!(matches!(
        session.bind_identity(&card, &other_key),
        Err(ProtocolError::Signature)
    ));
    assert!(!card.is_connected());
    assert_eq!(card.close_count(), 1);
    assert!(session.keys_are_zeroized());
    assert_eq!(card.commands().len(), 3);
}

#[test]
fn binding_is_refused_before_the_authentikey_read_or_on_a_verified_channel() {
    let card = FakeChannel::new(vec![
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(with_status(Vec::new(), 0x9000)),
    ]);
    let mut random = FixedRandom::new(vec![
        vector_bytes(&["handshake", "client_ephemeral_private_scalar_test_only"]),
        vector_bytes(&["bootstrap_pin_request", "iv"])[..12].to_vec(),
    ]);
    let (mut session, _) =
        SecureChannel::open_with_random(&card, &mut random, None).expect("first-use handshake");
    session
        .transact_with_random(
            &card,
            &mut random,
            &command(apdu::INS_VERIFY_PIN, &[1, 2, 3]),
        )
        .expect("PIN success");
    assert!(matches!(
        session.bind_identity(&card, &authentikey()),
        Err(ProtocolError::UnverifiedIdentity)
    ));
    assert!(!card.is_connected());

    let card = FakeChannel::new(vec![Ok(with_status(
        vector_bytes(&["handshake", "response_payload"]),
        0x9000,
    ))]);
    let mut random = test_handshake_random();
    let auth_key = authentikey();
    let (mut session, _) = SecureChannel::open_with_random(&card, &mut random, Some(&auth_key))
        .expect("verified handshake");
    assert!(matches!(
        session.bind_identity(&card, &auth_key),
        Err(ProtocolError::UnverifiedIdentity)
    ));
    assert!(!card.is_connected());
}

#[test]
fn bootstrap_does_not_allow_key_derivation_after_pin_before_authentikey() {
    let card = FakeChannel::new(vec![
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(with_status(Vec::new(), 0x9000)),
    ]);
    let mut random = FixedRandom::new(vec![
        vector_bytes(&["handshake", "client_ephemeral_private_scalar_test_only"]),
        vector_bytes(&["bootstrap_pin_request", "iv"])[..12].to_vec(),
    ]);
    let (mut session, _) =
        SecureChannel::open_with_random(&card, &mut random, None).expect("bootstrap handshake");
    session
        .transact_with_random(
            &card,
            &mut random,
            &command(apdu::INS_VERIFY_PIN, &[1, 2, 3]),
        )
        .expect("PIN success");
    assert!(matches!(
        session.transact_with_random(&card, &mut random, &command(0x6D, &[])),
        Err(ProtocolError::UnverifiedIdentity)
    ));
    assert_eq!(card.commands().len(), 2);
    assert!(!card.is_connected());
}

#[test]
fn bootstrap_rejects_unexpected_pin_response_data() {
    let unexpected_pin_response = response_envelope(
        &vector_bytes(&["response", "iv_even_response_counter"]),
        &vector_bytes(&["response", "ciphertext_aes_128_cbc_pkcs7"]),
    );
    let card = FakeChannel::new(vec![
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(with_status(unexpected_pin_response, 0x9000)),
    ]);
    let mut random = FixedRandom::new(vec![
        vector_bytes(&["handshake", "client_ephemeral_private_scalar_test_only"]),
        vector_bytes(&["bootstrap_pin_request", "iv"])[..12].to_vec(),
    ]);
    let (mut session, _) =
        SecureChannel::open_with_random(&card, &mut random, None).expect("bootstrap handshake");
    assert!(matches!(
        session.transact_with_random(
            &card,
            &mut random,
            &command(apdu::INS_VERIFY_PIN, &[1, 2, 3]),
        ),
        Err(ProtocolError::InvalidEnvelope)
    ));
    assert_eq!(card.commands().len(), 2);
    assert!(!card.is_connected());
}

#[test]
fn only_the_exact_verify_pin_command_accepts_an_empty_response() {
    let card = FakeChannel::new(vec![
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(with_status(Vec::new(), 0x9000)),
    ]);
    let request_iv = vector_bytes(&["request", "iv"]);
    let mut random = FixedRandom::new(vec![
        vector_bytes(&["handshake", "client_ephemeral_private_scalar_test_only"]),
        request_iv[..12].to_vec(),
    ]);
    let auth_key = authentikey();
    let (mut session, _) = SecureChannel::open_with_random(&card, &mut random, Some(&auth_key))
        .expect("verified handshake");
    let non_verify_pin_command = CommandApdu::new(CLA_SATOCHIP, apdu::INS_VERIFY_PIN, 1, 0, &[1]);

    assert!(matches!(
        session.transact_with_random(&card, &mut random, &non_verify_pin_command),
        Err(ProtocolError::InvalidEnvelope)
    ));
    assert_eq!(card.commands().len(), 2);
    assert!(!card.is_connected());
    assert!(session.keys_are_zeroized());
}

#[test]
fn bootstrap_pin_failure_closes_without_retry() {
    let card = FakeChannel::new(vec![
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(with_status(Vec::new(), 0x63C2)),
    ]);
    let mut random = FixedRandom::new(vec![
        vector_bytes(&["handshake", "client_ephemeral_private_scalar_test_only"]),
        vector_bytes(&["bootstrap_pin_request", "iv"])[..12].to_vec(),
    ]);
    let (mut session, _) =
        SecureChannel::open_with_random(&card, &mut random, None).expect("bootstrap handshake");
    assert!(matches!(
        session.transact_with_random(
            &card,
            &mut random,
            &command(apdu::INS_VERIFY_PIN, &[1, 2, 3]),
        ),
        Err(ProtocolError::StatusWord(0x63C2))
    ));
    assert_eq!(card.commands().len(), 2);
    assert!(!card.is_connected());
}

#[test]
fn raw_ecdh_and_satochip_hmac_kdf_match_the_independent_vector() {
    let mut compressed_peer = vec![0x02];
    compressed_peer.extend_from_slice(&vector_bytes(&["handshake", "card_ephemeral_public_key_x"]));
    let peer = PublicKey::from_slice(&compressed_peer).expect("synthetic card point");
    let client_secret = UpstreamSecretKey::from_bytes(&vector_array(&[
        "handshake",
        "client_ephemeral_private_scalar_test_only",
    ]))
    .expect("synthetic client scalar");
    let shared_point = ecdh::shared_secret_point(&peer, client_secret.get());
    assert_eq!(
        &shared_point[..32],
        &vector_bytes(&["key_agreement_and_kdf", "raw_ecdh_point_x"])[..]
    );
    let keys = derive_keys(&peer, client_secret.get()).expect("derive protocol keys");

    assert_eq!(
        &keys.encryption.as_array()[..],
        &vector_array::<16>(&["key_agreement_and_kdf", "session_key"])[..]
    );
    assert_eq!(
        &keys.mac.as_array()[..],
        &vector_array::<20>(&["key_agreement_and_kdf", "mac_key"])[..]
    );
}

#[test]
fn applet_rejects_bad_request_mac_or_iv_status_without_retry() {
    for status_word in [0x9C23, 0x9C22] {
        let card = FakeChannel::new(vec![
            Ok(with_status(
                vector_bytes(&["handshake", "response_payload"]),
                0x9000,
            )),
            Ok(with_status(Vec::new(), status_word)),
        ]);
        let request_iv = vector_bytes(&["request", "iv"]);
        let mut random = FixedRandom::new(vec![
            vector_bytes(&["handshake", "client_ephemeral_private_scalar_test_only"]),
            request_iv[..12].to_vec(),
        ]);
        let auth_key = authentikey();
        let (mut session, _) = SecureChannel::open_with_random(&card, &mut random, Some(&auth_key))
            .expect("handshake");
        let result = session.transact_with_random(&card, &mut random, &command(0x73, &[]));
        assert!(matches!(result, Err(ProtocolError::StatusWord(sw)) if sw == status_word));
        assert!(!card.is_connected());
        assert_eq!(card.close_count(), 1);
        assert_eq!(card.commands().len(), 2);
    }
}

#[test]
fn invalid_handshake_or_unexpected_authentikey_fails_closed() {
    let mut invalid_signature = vector_bytes(&["handshake", "response_payload"]);
    let auth_message_len = vector_bytes(&["handshake", "authentikey_signed_message"]).len();
    let auth_signature_len = vector_bytes(&["handshake", "authentikey_signature_der"]).len();
    invalid_signature[auth_message_len + 2 + auth_signature_len - 1] ^= 1;

    let card = FakeChannel::new(vec![Ok(with_status(invalid_signature, 0x9000))]);
    let mut random = FixedRandom::new(vec![vector_bytes(&[
        "handshake",
        "client_ephemeral_private_scalar_test_only",
    ])]);
    let auth_key = authentikey();
    assert!(matches!(
        SecureChannel::open_with_random(&card, &mut random, Some(&auth_key)),
        Err(ProtocolError::Signature)
    ));
    assert!(!card.is_connected());
    assert_eq!(card.close_count(), 1);

    let wrong_auth_key = PublicKey::from_slice(&{
        let mut compressed = vec![0x02];
        compressed.extend_from_slice(&vector_bytes(&["handshake", "card_ephemeral_public_key_x"]));
        compressed
    })
    .expect("synthetic alternate key");
    let card = FakeChannel::new(vec![Ok(with_status(
        vector_bytes(&["handshake", "response_payload"]),
        0x9000,
    ))]);
    let mut random = FixedRandom::new(vec![vector_bytes(&[
        "handshake",
        "client_ephemeral_private_scalar_test_only",
    ])]);
    assert!(matches!(
        SecureChannel::open_with_random(&card, &mut random, Some(&wrong_auth_key)),
        Err(ProtocolError::Signature)
    ));
    assert!(!card.is_connected());
    assert_eq!(card.close_count(), 1);
}

#[test]
fn truncated_handshake_fails_closed() {
    let mut response = vector_bytes(&["handshake", "response_payload"]);
    response.pop();
    let card = FakeChannel::new(vec![Ok(with_status(response, 0x9000))]);
    let mut random = FixedRandom::new(vec![vector_bytes(&[
        "handshake",
        "client_ephemeral_private_scalar_test_only",
    ])]);
    assert!(matches!(
        SecureChannel::open_with_random(&card, &mut random, None),
        Err(ProtocolError::InvalidEnvelope)
    ));
    assert!(!card.is_connected());
    assert_eq!(card.close_count(), 1);
}

#[test]
fn bad_response_counter_or_padding_closes_the_session() {
    let mut wrong_counter_iv = vector_bytes(&["response", "iv_even_response_counter"]);
    wrong_counter_iv[15] = 3;
    let wrong_counter = response_envelope(
        &wrong_counter_iv,
        &vector_bytes(&["response", "ciphertext_aes_128_cbc_pkcs7"]),
    );
    let bad_padding = response_envelope(
        &vector_bytes(&["response", "iv_even_response_counter"]),
        &[0; 16],
    );

    for (response, expected_error) in [
        (wrong_counter, ProtocolError::Counter),
        (bad_padding, ProtocolError::Decryption),
    ] {
        let card = FakeChannel::new(vec![
            Ok(with_status(
                vector_bytes(&["handshake", "response_payload"]),
                0x9000,
            )),
            Ok(with_status(response, 0x9000)),
        ]);
        let request_iv = vector_bytes(&["request", "iv"]);
        let mut random = FixedRandom::new(vec![
            vector_bytes(&["handshake", "client_ephemeral_private_scalar_test_only"]),
            request_iv[..12].to_vec(),
        ]);
        let auth_key = authentikey();
        let (mut session, _) = SecureChannel::open_with_random(&card, &mut random, Some(&auth_key))
            .expect("handshake");
        let result = session.transact_with_random(&card, &mut random, &command(0x73, &[]));
        assert!(matches!(result, Err(error) if error == expected_error));
        assert!(!card.is_connected());
        assert_eq!(card.close_count(), 1);
        assert!(matches!(
            session.transact_with_random(&card, &mut random, &command(0x73, &[])),
            Err(ProtocolError::Closed)
        ));
    }
}

#[test]
fn production_random_path_opens_and_transacts_without_a_test_rng() {
    let card = FakeChannel::new(vec![
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(with_status(Vec::new(), 0x9C23)),
    ]);
    let auth_key = authentikey();
    let (mut session, handshake) = SecureChannel::open(&card, Some(&auth_key))
        .expect("production random source opens the synthetic test channel");
    assert!(handshake.authentikey_signature_verified());
    assert!(matches!(
        session.transact(&card, &command(0x73, &[])),
        Err(ProtocolError::StatusWord(0x9C23))
    ));
    assert_eq!(card.commands().len(), 2);
    assert!(!card.is_connected());
}

#[test]
fn random_source_failure_closes_before_sending_handshake() {
    let card = FakeChannel::new(vec![]);
    let mut random = FixedRandom::failing();
    assert!(matches!(
        SecureChannel::open_with_random(&card, &mut random, None),
        Err(ProtocolError::Random)
    ));
    assert!(!card.is_connected());
    assert!(card.commands().is_empty());
}

#[test]
fn request_iv_random_failure_closes_and_clears_an_established_session() {
    let card = FakeChannel::new(vec![Ok(with_status(
        vector_bytes(&["handshake", "response_payload"]),
        0x9000,
    ))]);
    let mut random = FixedRandom::new(vec![vector_bytes(&[
        "handshake",
        "client_ephemeral_private_scalar_test_only",
    ])]);
    let auth_key = authentikey();
    let (mut session, _) = SecureChannel::open_with_random(&card, &mut random, Some(&auth_key))
        .expect("verified handshake");
    random.fail = true;

    assert!(matches!(
        session.transact_with_random(&card, &mut random, &command(0x73, &[])),
        Err(ProtocolError::Random)
    ));
    assert_eq!(card.commands().len(), 1);
    assert_eq!(card.close_count(), 1);
    assert!(!card.is_connected());
    assert!(session.keys_are_zeroized());
}

#[test]
fn response_parser_rejects_extra_mac_truncation_and_invalid_ciphertext_size() {
    let short = vec![0; 17];
    let mut zero_ciphertext = vec![0; 18];
    zero_ciphertext[16..18].copy_from_slice(&0u16.to_be_bytes());
    let mut non_block_ciphertext = vec![0; 18 + 15];
    non_block_ciphertext[16..18].copy_from_slice(&15u16.to_be_bytes());
    let mut appended_mac = response_envelope(
        &vector_bytes(&["response", "iv_even_response_counter"]),
        &vector_bytes(&["response", "ciphertext_aes_128_cbc_pkcs7"]),
    );
    appended_mac.extend_from_slice(&[0; 20]);

    for response in [short, zero_ciphertext, non_block_ciphertext, appended_mac] {
        let wire_response = with_status(response, 0x9000);
        let parsed = apdu::parse_response(&wire_response).expect("outer status");
        assert!(matches!(
            crate::secure_channel::parse_response_envelope(parsed.data),
            Err(ProtocolError::InvalidEnvelope)
        ));
    }
}
