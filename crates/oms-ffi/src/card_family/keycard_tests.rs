use super::keycard::{KeycardIdentityProbe, KeycardIdentityStatus};
use crate::{
    CardChannel, CardChannelAdapter, CardChannelError, CardModel, PendingCardPin, SessionError,
};
use oms_signer_keycard::CardIssuer;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

#[test]
fn validate_card_identity_key_rejects_malformed() {
    let valid = vec![
        0x02, 0x79, 0xbe, 0x66, 0x7e, 0xf9, 0xdc, 0xbb, 0xac, 0x55, 0xa0, 0x62, 0x95, 0xce, 0x87,
        0x0b, 0x07, 0x02, 0x9b, 0xfc, 0xdb, 0x2d, 0xce, 0x28, 0xd9, 0x59, 0xf2, 0x81, 0x5b, 0x16,
        0xf8, 0x17, 0x98,
    ];
    assert_eq!(super::validate_card_identity_key(valid), Ok(()));
    assert_eq!(
        super::validate_card_identity_key(vec![0; 33]),
        Err(SessionError::InvalidCardIdentity)
    );
    assert_eq!(
        super::validate_card_identity_key(vec![2; 32]),
        Err(SessionError::InvalidCardIdentity)
    );
}

#[derive(Default)]
struct Traffic {
    commands: Vec<u8>,
    closed: bool,
}

struct Scripted(Arc<Mutex<Traffic>>, Vec<u8>);

impl CardChannel for Scripted {
    fn transmit(&self, apdu: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        self.0.lock().unwrap().commands.push(apdu[1]);
        if apdu[1] == 0xa4 {
            Ok(self.1.clone())
        } else {
            Err(CardChannelError::Transport)
        }
    }

    fn is_connected(&self) -> bool {
        !self.0.lock().unwrap().closed
    }

    fn set_timeout(&self, _: u32) -> Result<(), CardChannelError> {
        Ok(())
    }

    fn close(&self) {
        self.0.lock().unwrap().closed = true;
    }
}

fn channel(select: Vec<u8>) -> (Arc<CardChannelAdapter>, Arc<Mutex<Traffic>>) {
    let traffic = Arc::new(Mutex::new(Traffic::default()));
    (
        CardChannelAdapter::new(Box::new(Scripted(traffic.clone(), select))),
        traffic,
    )
}

fn verify_refusal(probe: &KeycardIdentityProbe, expected: SessionError) {
    let (card, traffic) = channel(vec![]);
    let pin = PendingCardPin::new_for_model(b"246810".to_vec(), CardModel::Keycard4).unwrap();
    assert_eq!(probe.authorize(card, pin.clone()).unwrap_err(), expected);
    assert!(pin.take().is_err());
    let traffic = traffic.lock().unwrap();
    assert!(traffic.closed);
    assert!(traffic.commands.is_empty());
}

#[test]
fn never_confirmed_cancelled_and_expired_probes_send_no_apdus() {
    let create = |deadline| {
        KeycardIdentityProbe::verified(KeycardIdentityStatus::Registered, [2; 33], deadline, true)
    };
    let fresh = || Instant::now() + Duration::from_secs(60);
    verify_refusal(&create(fresh()), SessionError::InvalidState);
    let cancelled = create(fresh());
    cancelled.confirm().unwrap();
    cancelled.cancel();
    verify_refusal(&cancelled, SessionError::InvalidState);
    let expired = create(Instant::now());
    assert_eq!(expired.confirm(), Err(SessionError::InvalidState));
    verify_refusal(&expired, SessionError::InvalidState);
}

#[test]
fn confirmed_probe_reports_expiry_and_cancellation() {
    let probe = KeycardIdentityProbe::verified(
        KeycardIdentityStatus::Registered,
        [2; 33],
        Instant::now() + Duration::from_millis(50),
        true,
    );
    assert!(!probe.is_confirmed());
    probe.confirm().unwrap();
    assert!(probe.is_confirmed());
    std::thread::sleep(Duration::from_millis(75));
    assert!(!probe.is_confirmed());
    probe.cancel();
    assert!(!probe.is_confirmed());
}

#[test]
fn even_a_failed_second_tap_consumes_the_proof() {
    let probe = KeycardIdentityProbe::verified(
        KeycardIdentityStatus::Registered,
        [2; 33],
        Instant::now() + Duration::from_secs(60),
        true,
    );
    probe.confirm().unwrap();
    let (card, traffic) = channel(vec![0x6a, 0x82]);
    let pin = PendingCardPin::new_for_model(b"246810".to_vec(), CardModel::Keycard4).unwrap();
    assert_eq!(
        probe.authorize(card, pin).unwrap_err(),
        SessionError::CardAppletUnavailable
    );
    assert_eq!(traffic.lock().unwrap().commands, [0xa4]);
    verify_refusal(&probe, SessionError::InvalidState);
}

#[test]
fn only_a_selected_matching_key_can_confirm() {
    let key = [2; 33];
    let other = [3; 33];
    for (issuer, unregistered) in [
        (CardIssuer::Production, KeycardIdentityStatus::UnknownIssuer),
        (CardIssuer::Test, KeycardIdentityStatus::TestCertificate),
        (CardIssuer::Other, KeycardIdentityStatus::UnknownIssuer),
    ] {
        for (expected, status) in [
            (None, unregistered),
            (Some(other), KeycardIdentityStatus::Mismatch),
            (Some(key), KeycardIdentityStatus::Registered),
        ] {
            assert_eq!(
                KeycardIdentityStatus::classify(issuer, &key, expected, &[]),
                status
            );
            let probe = KeycardIdentityProbe::verified(
                status,
                key,
                Instant::now() + Duration::from_secs(60),
                true,
            );
            if status == KeycardIdentityStatus::Registered {
                probe.confirm().unwrap();
            } else {
                assert_eq!(probe.confirm(), Err(SessionError::InvalidState));
                verify_refusal(&probe, SessionError::InvalidState);
            }
        }
    }
}

#[test]
fn unknown_risk_requires_a_separate_confirmation_for_an_existing_wallet() {
    for status in [
        KeycardIdentityStatus::TestCertificate,
        KeycardIdentityStatus::UnknownIssuer,
        KeycardIdentityStatus::Registered,
        KeycardIdentityStatus::Mismatch,
    ] {
        for has_wallet in [false, true] {
            let probe = KeycardIdentityProbe::verified(
                status,
                [2; 33],
                Instant::now() + Duration::from_secs(60),
                has_wallet,
            );
            verify_refusal(&probe, SessionError::InvalidState);
            let allowed = has_wallet
                && matches!(
                    status,
                    KeycardIdentityStatus::TestCertificate | KeycardIdentityStatus::UnknownIssuer
                );
            assert_eq!(probe.can_confirm_unknown_risk(), allowed);
            if allowed {
                assert_eq!(probe.confirm(), Err(SessionError::InvalidState));
                probe.confirm_unknown_risk().unwrap();
                assert_eq!(
                    probe.confirm_unknown_risk(),
                    Err(SessionError::InvalidState)
                );
                probe.cancel();
            } else {
                assert_eq!(
                    probe.confirm_unknown_risk(),
                    Err(SessionError::InvalidState)
                );
            }
            verify_refusal(&probe, SessionError::InvalidState);
        }
    }
}

fn test_ca_select() -> (Vec<u8>, [u8; 33]) {
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/keycard/select-vectors.json"
    ))
    .unwrap();
    let hex = |value: &serde_json::Value| {
        let raw = value.as_str().unwrap();
        (0..raw.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&raw[i..i + 2], 16).unwrap())
            .collect::<Vec<_>>()
    };
    (
        hex(&vectors["responses"]["initialized_applet_4_0"]["response"]),
        hex(&vectors["certificates"]["test_ca"]["identity_public_key"])
            .try_into()
            .unwrap(),
    )
}

#[test]
fn a_registry_match_confirms_like_a_selected_record() {
    let key = [2; 33];
    let other = [3; 33];
    for (issuer, unregistered) in [
        (CardIssuer::Production, KeycardIdentityStatus::UnknownIssuer),
        (CardIssuer::Test, KeycardIdentityStatus::TestCertificate),
        (CardIssuer::Other, KeycardIdentityStatus::UnknownIssuer),
    ] {
        assert_eq!(
            KeycardIdentityStatus::classify(issuer, &key, None, &[other, key]),
            KeycardIdentityStatus::Registered
        );
        assert_eq!(
            KeycardIdentityStatus::classify(issuer, &key, None, &[other]),
            unregistered
        );
        assert_eq!(
            KeycardIdentityStatus::classify(issuer, &key, None, &[]),
            unregistered
        );
        let probe = KeycardIdentityProbe::verified(
            KeycardIdentityStatus::Registered,
            key,
            Instant::now() + Duration::from_secs(60),
            true,
        );
        probe.confirm().unwrap();
    }
}

#[test]
fn registry_probe_rejects_a_key_that_is_not_compressed() {
    let (card, traffic) = channel(vec![]);
    assert!(matches!(
        KeycardIdentityProbe::probe_against_registry(card.clone(), vec![vec![0; 32]]),
        Err(SessionError::InvalidCardIdentity)
    ));
    let traffic = traffic.lock().unwrap();
    assert!(traffic.commands.is_empty());
    assert!(traffic.closed);
}

#[test]
fn invalid_registry_point_is_rejected_before_discovery_and_closes_channel() {
    let (card, traffic) = channel(vec![]);
    assert!(matches!(
        KeycardIdentityProbe::probe_against_registry(card.clone(), vec![vec![0; 33]]),
        Err(SessionError::InvalidCardIdentity)
    ));
    let traffic = traffic.lock().unwrap();
    assert!(traffic.commands.is_empty());
    assert!(traffic.closed);
}

#[test]
fn invalid_selected_identity_closes_channel() {
    let (card, traffic) = channel(vec![]);
    assert!(matches!(
        KeycardIdentityProbe::probe(card.clone(), Some(vec![0; 32])),
        Err(SessionError::InvalidCardIdentity)
    ));
    let traffic = traffic.lock().unwrap();
    assert!(traffic.commands.is_empty());
    assert!(traffic.closed);
}

#[test]
fn first_tap_without_a_verified_handshake_cannot_issue_a_proof() {
    let (select, key) = test_ca_select();
    let (card, traffic) = channel(select);
    assert!(matches!(
        KeycardIdentityProbe::probe(card, Some(key.to_vec())),
        Err(SessionError::CardChannelFailed)
    ));
    let traffic = traffic.lock().unwrap();
    assert_eq!(traffic.commands, [0xa4, 0x10]);
    assert!(traffic.closed);
}

#[test]
fn second_tap_requires_both_the_locked_key_and_a_fresh_handshake() {
    let (select, key) = test_ca_select();
    for status in [
        KeycardIdentityStatus::Registered,
        KeycardIdentityStatus::TestCertificate,
    ] {
        for (expected_key, commands, error) in [
            ([3; 33], &[0xa4][..], SessionError::InvalidCardIdentity),
            (key, &[0xa4, 0x10][..], SessionError::CardChannelFailed),
        ] {
            let probe = KeycardIdentityProbe::verified(
                status,
                expected_key,
                Instant::now() + Duration::from_secs(60),
                true,
            );
            if status == KeycardIdentityStatus::Registered {
                probe.confirm().unwrap();
            } else {
                probe.confirm_unknown_risk().unwrap();
            }
            let (card, traffic) = channel(select.clone());
            let pin =
                PendingCardPin::new_for_model(b"246810".to_vec(), CardModel::Keycard4).unwrap();
            assert_eq!(probe.authorize(card, pin.clone()).unwrap_err(), error);
            assert!(pin.take().is_err());
            let traffic = traffic.lock().unwrap();
            assert_eq!(traffic.commands, commands);
            assert!(traffic.closed);
        }
    }
}

#[test]
fn keycard_production_ca_matrix() {
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/keycard/select-vectors.json"
    ))
    .unwrap();
    let hex = |raw: &str| -> Vec<u8> {
        (0..raw.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&raw[i..i + 2], 16).unwrap())
            .collect()
    };

    // No OfficialCandidate variant remains in FFI: even CardIssuer::Production classifies as UnknownIssuer.
    for case_name in [
        "initialized_applet_4_0",
        "initialized_applet_4_0_1",
        "unknown_issuer_applet_4_0_1",
        "synthetic_production_anchor_applet_4_0_1",
    ] {
        let case = &vectors["responses"][case_name];
        let select = hex(case["response"].as_str().unwrap());
        let key: [u8; 33] = hex(case["expect"]["identity_public_key"].as_str().unwrap())
            .try_into()
            .unwrap();
        let issuer = match case["expect"]["issuer"].as_str().unwrap() {
            "test" => CardIssuer::Test,
            "production" => CardIssuer::Production,
            _ => CardIssuer::Other,
        };
        let expected_unregistered = if issuer == CardIssuer::Test {
            KeycardIdentityStatus::TestCertificate
        } else {
            KeycardIdentityStatus::UnknownIssuer
        };

        assert_eq!(
            KeycardIdentityStatus::classify(issuer, &key, None, &[]),
            expected_unregistered,
            "{case_name} unregistered classification"
        );
        assert_eq!(
            KeycardIdentityStatus::classify(issuer, &key, None, &[key]),
            KeycardIdentityStatus::Registered,
            "{case_name} registered classification (e.g. FIRST_USE_CONFIRMED)"
        );

        // Blank card (`has_wallet == false`) cannot accept unknown risk; initialized wallet card can.
        let blank_probe = KeycardIdentityProbe::verified(
            expected_unregistered,
            key,
            Instant::now() + Duration::from_secs(60),
            false,
        );
        assert!(!blank_probe.can_confirm_unknown_risk());
        assert_eq!(blank_probe.confirm(), Err(SessionError::InvalidState));
        assert_eq!(
            blank_probe.confirm_unknown_risk(),
            Err(SessionError::InvalidState)
        );
        verify_refusal(&blank_probe, SessionError::InvalidState);

        // Without handshake proof, probe_against_registry refuses after SELECT + OpenSecureChannel without PIN.
        let (card, traffic) = channel(select.clone());
        assert_eq!(
            KeycardIdentityProbe::probe_against_registry(card, vec![key.to_vec()]).err(),
            Some(SessionError::CardChannelFailed)
        );
        assert_eq!(traffic.lock().unwrap().commands, [0xa4, 0x10]);

        // Confirmed unregistered wallet or registered card still refuses second-tap wrong-key or missing handshake without PIN.
        let unreg_probe = KeycardIdentityProbe::verified(
            expected_unregistered,
            key,
            Instant::now() + Duration::from_secs(60),
            true,
        );
        unreg_probe.confirm_unknown_risk().unwrap();
        let (card, traffic) = channel(select.clone());
        let pin = PendingCardPin::new_for_model(b"246810".to_vec(), CardModel::Keycard4).unwrap();
        assert_eq!(
            unreg_probe.authorize(card, pin.clone()).unwrap_err(),
            SessionError::CardChannelFailed
        );
        assert!(pin.take().is_err());
        assert_eq!(traffic.lock().unwrap().commands, [0xa4, 0x10]);
    }
}

#[test]
fn cancellation_during_second_select_closes_the_channel_before_handshake() {
    struct CancelOnSelect(Scripted, Arc<KeycardIdentityProbe>);
    impl CardChannel for CancelOnSelect {
        fn transmit(&self, apdu: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
            let response = self.0.transmit(apdu);
            self.1.cancel();
            response
        }
        fn is_connected(&self) -> bool {
            self.0.is_connected()
        }
        fn set_timeout(&self, ms: u32) -> Result<(), CardChannelError> {
            self.0.set_timeout(ms)
        }
        fn close(&self) {
            self.0.close();
        }
    }

    let (select, key) = test_ca_select();
    let probe = Arc::new(KeycardIdentityProbe::verified(
        KeycardIdentityStatus::UnknownIssuer,
        key,
        Instant::now() + Duration::from_secs(60),
        true,
    ));
    probe.confirm_unknown_risk().unwrap();
    let traffic = Arc::new(Mutex::new(Traffic::default()));
    let card = CardChannelAdapter::new(Box::new(CancelOnSelect(
        Scripted(traffic.clone(), select),
        probe.clone(),
    )));
    let pin = PendingCardPin::new_for_model(b"246810".to_vec(), CardModel::Keycard4).unwrap();
    assert_eq!(
        probe.authorize(card, pin.clone()).unwrap_err(),
        SessionError::InvalidState
    );
    assert!(pin.take().is_err());
    let traffic = traffic.lock().unwrap();
    assert_eq!(traffic.commands, [0xa4]);
    assert!(traffic.closed);
}

#[test]
fn open_card_profile_stops_before_pin_when_select_or_handshake_fails() {
    let (_, key) = test_ca_select();
    let account_vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/qr/native-accounts.json"
    ))
    .unwrap();
    let case = &account_vectors["cases"][0];
    let psbt_vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/psbt/shieldsigner.json"
    ))
    .unwrap();
    let psbt = psbt_vectors["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|item| item["id"] == "NORMAL-4_multi_input")
        .unwrap()["psbt_base64"]
        .as_str()
        .unwrap()
        .as_bytes()
        .to_vec();

    let wallet = crate::WalletSession::open_card_profile(
        crate::PublicWalletAccount {
            network: crate::AppNetwork::Bitcoin,
            account_type: crate::AccountType::P2wpkh,
            derivation_path: "m/84h/0h/0h".to_owned(),
            master_fingerprint: case["fingerprint"].as_str().unwrap().to_ascii_uppercase(),
            account_xpub: case["xpub"].as_str().unwrap().to_owned(),
            multisig_descriptor: None,
        },
        CardModel::Keycard4,
        key.to_vec(),
    )
    .expect("zero-tap saved profile opens");
    assert_eq!(wallet.has_card_session_pin(), Ok(false));

    let tx = wallet.clone().import_transaction(psbt).expect("import");
    let review = tx.review().expect("review");
    let tx_id = review.transaction_id;
    tx.confirm(tx_id).expect("confirm");

    // Wrong or unresponsive applet at SELECT stops cleanly with no PIN APDU and no retained PIN.
    let (select_fail_card, select_traffic) = channel(vec![0x6a, 0x82]);
    let select_pin =
        PendingCardPin::new_for_model(b"246810".to_vec(), CardModel::Keycard4).unwrap();
    assert_eq!(
        tx.sign_with_card(
            tx_id,
            select_fail_card,
            select_pin.clone(),
            Box::new(NoOpObserver),
        ),
        Err(SessionError::CardAppletUnavailable)
    );
    assert!(select_pin.take().is_err());
    assert_eq!(select_traffic.lock().unwrap().commands, [0xa4]);
    assert!(select_traffic.lock().unwrap().closed);
    assert_eq!(wallet.has_card_session_pin(), Ok(false));
    assert_eq!(tx.status().unwrap().state, crate::SignState::Authorizing);

    // Failed OpenSecureChannel stops before any VERIFY_PIN is ever sent.
    let (select_ok, _) = test_ca_select();
    let (handshake_fail_card, handshake_traffic) = channel(select_ok);
    let handshake_pin =
        PendingCardPin::new_for_model(b"246810".to_vec(), CardModel::Keycard4).unwrap();
    assert_eq!(
        tx.sign_with_card(
            tx_id,
            handshake_fail_card,
            handshake_pin.clone(),
            Box::new(NoOpObserver),
        ),
        Err(SessionError::CardChannelFailed)
    );
    assert!(handshake_pin.take().is_err());
    assert_eq!(handshake_traffic.lock().unwrap().commands, [0xa4, 0x10]);
    assert!(handshake_traffic.lock().unwrap().closed);
    assert_eq!(wallet.has_card_session_pin(), Ok(false));
}

#[test]
fn keycard_wrong_pin_preserves_remaining_tries() {
    assert_eq!(
        super::keycard::map_error(oms_signer_keycard::KeycardError::WrongPin { remaining: 2 }),
        SessionError::CardWrongPin { remaining: 2 }
    );
    assert_eq!(
        super::keycard::map_error(oms_signer_keycard::KeycardError::WrongPin { remaining: 0 }),
        SessionError::CardPinBlocked
    );
    assert_eq!(
        super::keycard::map_error(oms_signer_keycard::KeycardError::PinBlocked),
        SessionError::CardPinBlocked
    );
}

struct NoOpObserver;

impl crate::TransactionObserver for NoOpObserver {
    fn on_progress(&self, _: crate::SignProgress) {}
}
