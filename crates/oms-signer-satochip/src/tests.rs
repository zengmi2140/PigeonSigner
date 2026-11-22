use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use bitcoin::secp256k1::{Message, PublicKey, Secp256k1, ecdh, ecdsa::Signature as EcdsaSignature};
use oms_signer_api::{
    CancellationToken, CardChannel, ChannelError, DerivationPath, InterruptReason, ItemFailure,
    ItemResult, SignOutcome, SignProgressListener, SignatureAlgorithm, SignerError, SigningItem,
    SigningPlan,
};
use serde_json::Value;

use crate::{
    ProtocolError, RandomSource,
    apdu::{self, CLA_SATOCHIP, CommandApdu},
    secret::UpstreamSecretKey,
    secure_channel::{SecureChannel, derive_keys},
};

const CRYPTO_VECTORS: &str = include_str!("../../../test-vectors/satochip/crypto-vectors.json");
const SIGNER_VECTORS: &str = include_str!("../../../test-vectors/satochip/signer-vectors.json");
const FIRST_USE_VECTORS: &str =
    include_str!("../../../test-vectors/satochip/first-use-vectors.json");

pub(crate) struct FakeChannel {
    responses: Mutex<VecDeque<Result<Vec<u8>, ChannelError>>>,
    commands: Mutex<Vec<Vec<u8>>>,
    connected: AtomicBool,
    closes: Mutex<usize>,
}

impl FakeChannel {
    pub(crate) fn new(responses: Vec<Result<Vec<u8>, ChannelError>>) -> Self {
        Self {
            responses: Mutex::new(responses.into()),
            commands: Mutex::new(Vec::new()),
            connected: AtomicBool::new(true),
            closes: Mutex::new(0),
        }
    }

    pub(crate) fn commands(&self) -> Vec<Vec<u8>> {
        self.commands.lock().expect("commands lock").clone()
    }

    fn close_count(&self) -> usize {
        *self.closes.lock().expect("close lock")
    }

    fn remaining_responses(&self) -> usize {
        self.responses.lock().expect("response lock").len()
    }
}

impl CardChannel for FakeChannel {
    fn transmit(&self, apdu: &[u8]) -> Result<Vec<u8>, ChannelError> {
        self.commands
            .lock()
            .map_err(|_| ChannelError::Transport)?
            .push(apdu.to_vec());
        self.responses
            .lock()
            .map_err(|_| ChannelError::Transport)?
            .pop_front()
            .unwrap_or(Err(ChannelError::Transport))
    }

    fn is_connected(&self) -> bool {
        self.connected.load(Ordering::SeqCst)
    }

    fn set_timeout(&self, _timeout: std::time::Duration) -> Result<(), ChannelError> {
        Ok(())
    }

    fn close(&self) {
        self.connected.store(false, Ordering::SeqCst);
        if let Ok(mut closes) = self.closes.lock() {
            *closes += 1;
        }
    }
}

pub(crate) struct FixedRandom {
    chunks: VecDeque<Vec<u8>>,
    fail: bool,
}

impl FixedRandom {
    pub(crate) fn new(chunks: Vec<Vec<u8>>) -> Self {
        Self {
            chunks: chunks.into(),
            fail: false,
        }
    }

    fn failing() -> Self {
        Self {
            chunks: VecDeque::new(),
            fail: true,
        }
    }
}

impl RandomSource for FixedRandom {
    fn fill_bytes(&mut self, destination: &mut [u8]) -> Result<(), ProtocolError> {
        if self.fail {
            return Err(ProtocolError::Random);
        }
        let chunk = self.chunks.pop_front().ok_or(ProtocolError::Random)?;
        if chunk.len() != destination.len() {
            return Err(ProtocolError::Random);
        }
        destination.copy_from_slice(&chunk);
        Ok(())
    }
}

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
            super::secure_channel::parse_response_envelope(parsed.data),
            Err(ProtocolError::InvalidEnvelope)
        ));
    }
}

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
        Err(crate::SatochipError::WrongPin)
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
        Err(crate::SatochipError::WrongPin)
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

fn bootstrap_responses() -> Vec<Result<Vec<u8>, ChannelError>> {
    vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(
            signer_vector_bytes(&["status", "response_data_supported_profile"]),
            0x9000,
        )),
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(with_status(Vec::new(), 0x9000)),
        signer_vector_response(&["identity", "encrypted_authentikey_response_counter_4"]),
    ]
}

fn first_use_responses(
    mut responses: Vec<Result<Vec<u8>, ChannelError>>,
) -> Vec<Result<Vec<u8>, ChannelError>> {
    let mut prefix = bootstrap_responses();
    prefix.append(&mut responses);
    prefix
}

fn first_use_vector_response(path: &[&str]) -> Result<Vec<u8>, ChannelError> {
    Ok(with_status(first_use_vector_bytes(path), 0x9000))
}

fn first_use_vector_bytes(path: &[&str]) -> Vec<u8> {
    let vectors: Value = serde_json::from_str(FIRST_USE_VECTORS).expect("valid first-use vectors");
    let mut value = &vectors;
    for segment in path {
        value = value
            .get(*segment)
            .expect("required first-use vector field");
    }
    hex_bytes(value.as_str().expect("first-use vector field is a string"))
}

fn authorized_signer(
    responses: Vec<Result<Vec<u8>, ChannelError>>,
) -> (crate::SatochipSigner, Arc<FakeChannel>) {
    let bootstrap_card = FakeChannel::new(bootstrap_responses());
    let mut bootstrap_random = test_handshake_random();
    let identity = crate::SatochipSigner::bootstrap_identity_with_random(
        &bootstrap_card,
        synthetic_pin(),
        &mut bootstrap_random,
    )
    .expect("identity bootstrap");
    let expected: [u8; 33] =
        signer_vector_bytes(&["identity", "authentikey_public_key_compressed"])
            .try_into()
            .expect("compressed Authentikey");
    let identity = identity
        .confirm(&expected)
        .expect("independent identity match");

    let card = Arc::new(FakeChannel::new(authorized_responses(responses)));
    let channel: Arc<dyn CardChannel> = card.clone();
    let mut random = test_handshake_random();
    let signer = crate::SatochipSigner::authorize_with_random(
        channel,
        synthetic_pin(),
        identity,
        &mut random,
    )
    .expect("authorized synthetic signer");
    (signer, card)
}

fn authorized_responses(
    mut responses: Vec<Result<Vec<u8>, ChannelError>>,
) -> Vec<Result<Vec<u8>, ChannelError>> {
    let mut prefix = vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(
            signer_vector_bytes(&["status", "response_data_supported_profile"]),
            0x9000,
        )),
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(with_status(Vec::new(), 0x9000)),
    ];
    prefix.append(&mut responses);
    prefix
}

#[derive(Default)]
struct RecordingListener(Mutex<Vec<ItemResult>>);

impl RecordingListener {
    fn results(&self) -> Vec<ItemResult> {
        self.0.lock().expect("listener lock").clone()
    }
}

impl SignProgressListener for RecordingListener {
    fn on_item(&self, result: ItemResult) {
        self.0.lock().expect("listener lock").push(result);
    }
}

struct CancelAfterFirstItem {
    token: CancellationToken,
    results: Mutex<Vec<ItemResult>>,
}

impl CancelAfterFirstItem {
    fn new(token: CancellationToken) -> Self {
        Self {
            token,
            results: Mutex::new(Vec::new()),
        }
    }

    fn results(&self) -> Vec<ItemResult> {
        self.results.lock().expect("listener lock").clone()
    }
}

impl SignProgressListener for CancelAfterFirstItem {
    fn on_item(&self, result: ItemResult) {
        let mut results = self.results.lock().expect("listener lock");
        results.push(result);
        self.token.cancel();
    }
}

fn signer_vector_item(id: u32) -> SigningItem {
    SigningItem {
        id,
        path: signer_vector_string(&["signing", "path"])
            .parse()
            .expect("signing path"),
        sighash: signer_vector_bytes(&["signing", "sighash_sha256"])
            .try_into()
            .expect("sighash"),
        expected_public_key: signer_vector_bytes(&["signing", "expected_public_key_compressed"])
            .try_into()
            .expect("expected public key"),
        algorithm: SignatureAlgorithm::Ecdsa,
        bip86_output_key: None,
    }
}

fn signer_vector_response(path: &[&str]) -> Result<Vec<u8>, ChannelError> {
    Ok(with_status(signer_vector_bytes(path), 0x9000))
}

fn synthetic_pin() -> crate::SecretPin {
    crate::SecretPin::new(vec![9, 8, 7, 6]).expect("synthetic PIN length")
}

fn test_handshake_random() -> FixedRandom {
    FixedRandom::new(vec![vector_bytes(&[
        "handshake",
        "client_ephemeral_private_scalar_test_only",
    ])])
}

fn authentikey() -> PublicKey {
    let uncompressed = vector_bytes(&["handshake", "authentikey_public_key_uncompressed"]);
    let mut compressed = vec![0x02 | (uncompressed[64] & 1)];
    compressed.extend_from_slice(&uncompressed[1..33]);
    PublicKey::from_slice(&compressed).expect("synthetic Authentikey")
}

fn command<'a>(ins: u8, data: &'a [u8]) -> CommandApdu<'a> {
    CommandApdu::new(CLA_SATOCHIP, ins, 0, 0, data)
}

fn response_envelope(iv: &[u8], ciphertext: &[u8]) -> Vec<u8> {
    let mut response = iv.to_vec();
    response.extend_from_slice(&(ciphertext.len() as u16).to_be_bytes());
    response.extend_from_slice(ciphertext);
    response
}

fn vector_bytes(path: &[&str]) -> Vec<u8> {
    hex_bytes(&vector_string(path))
}

fn signer_vector_bytes(path: &[&str]) -> Vec<u8> {
    hex_bytes(&signer_vector_string(path))
}

fn signer_vector_string(path: &[&str]) -> String {
    let vectors: Value = serde_json::from_str(SIGNER_VECTORS).expect("valid signer vectors");
    let mut value = &vectors;
    for segment in path {
        value = value.get(*segment).expect("required signer vector field");
    }
    value
        .as_str()
        .expect("signer vector field is a string")
        .to_owned()
}

fn vector_array<const N: usize>(path: &[&str]) -> [u8; N] {
    vector_bytes(path)
        .try_into()
        .unwrap_or_else(|_| panic!("vector has the wrong byte length: {path:?}"))
}

fn vector_string(path: &[&str]) -> String {
    let vectors: Value =
        serde_json::from_str(CRYPTO_VECTORS).expect("valid Satochip crypto vectors");
    let mut value = &vectors;
    for segment in path {
        value = value.get(*segment).expect("required vector field");
    }
    value
        .as_str()
        .expect("vector field is a hexadecimal string")
        .to_owned()
}

pub(crate) fn with_status(mut data: Vec<u8>, status_word: u16) -> Vec<u8> {
    data.extend_from_slice(&status_word.to_be_bytes());
    data
}

pub(crate) fn hex_bytes(value: &str) -> Vec<u8> {
    assert_eq!(
        value.len() % 2,
        0,
        "hex value must have an even number of digits"
    );
    value
        .as_bytes()
        .chunks(2)
        .map(|pair| {
            let high = (pair[0] as char).to_digit(16).expect("hex digit") as u8;
            let low = (pair[1] as char).to_digit(16).expect("hex digit") as u8;
            (high << 4) | low
        })
        .collect()
}

fn v016_status_bytes() -> Vec<u8> {
    let vectors: Value = serde_json::from_str(include_str!(
        "../../../test-vectors/satochip/v0.16/signer-vectors.json"
    ))
    .expect("vectors");
    hex_bytes(vectors["status_supported"].as_str().expect("status"))
}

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
fn satochip_identity_backup_roundtrips_and_rejects_corruption() {
    let key: [u8; 33] = signer_vector_bytes(&["identity", "authentikey_public_key_compressed"])
        .try_into()
        .expect("compressed key");
    let v012 = crate::encode_identity_backup(crate::CardProfile::V0_12, &key).expect("encode 012");
    let v016 = crate::encode_identity_backup(crate::CardProfile::V0_16, &key).expect("encode 016");
    assert!(v012.starts_with("PIGEON-SC1:012:"));
    assert!(v016.starts_with("PIGEON-SC1:016:"));
    assert_eq!(
        crate::parse_identity_backup(&v012),
        Ok((crate::CardProfile::V0_12, key))
    );
    assert_eq!(
        crate::parse_identity_backup(&v016),
        Ok((crate::CardProfile::V0_16, key))
    );

    let mut bad_checksum = v012.clone();
    bad_checksum.pop();
    bad_checksum.push(if v012.ends_with('0') { '1' } else { '0' });
    let mut upper = v012.clone();
    upper.make_ascii_uppercase();
    for bad in [
        bad_checksum,
        v012.replace("PIGEON-SC1", "PIGEON-KC1"),
        v012.replace(":012:", ":013:"),
        upper,
        format!("PIGEON-SC1:012:{}:00000000", "00".repeat(33)),
        format!(" {v012}"),
    ] {
        assert_eq!(
            crate::parse_identity_backup(&bad),
            Err(crate::SatochipError::InvalidAuthentikey),
            "rejected malformed backup: {bad}"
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

    // 2. Active MITM presenting a different 0.12 card fails to match the registered key
    // and is refused before any PIN is sent when authorize() is attempted with the locked key.
    let mitm_probe = FakeChannel::new(vec![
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
    assert_eq!(
        crate::probe_signing_identity(
            &mitm_probe,
            Some(crate::CardProfile::V0_12),
            &[(crate::CardProfile::V0_12, other_key)],
        ),
        Ok(crate::SatochipProbeOutcome::UnregisteredV0_12)
    );
    assert!(
        mitm_probe
            .commands()
            .iter()
            .all(|cmd| cmd[1] != crate::apdu::INS_PROCESS_SECURE_CHANNEL)
    );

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
        "../../../test-vectors/satochip/v0.16/signer-vectors.json"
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

fn flip_response_iv_byte(response: &[u8], iv_offset: usize, mask: u8) -> Vec<u8> {
    assert!(
        iv_offset < 12,
        "only flip random IV prefix bits, keep counter intact"
    );
    assert!(
        response.len() > 20,
        "response must hold 16-byte IV, 2-byte length, ciphertext and SW"
    );
    let mut tampered = response.to_vec();
    tampered[iv_offset] ^= mask;
    tampered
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

#[path = "tests_v016.rs"]
mod v016;
