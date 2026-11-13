use super::keycard::{KeycardIdentityProbe, KeycardIdentityStatus};
use crate::{
    CardChannel, CardChannelAdapter, CardChannelError, CardModel, PendingCardPin, SessionError,
};
use oms_signer_keycard::CardIssuer;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

#[test]
fn public_identity_backup_ffi_rejects_damage() {
    let vector: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/keycard/backup-vectors.json"
    ))
    .unwrap();
    let text = vector["backup"].as_str().unwrap().to_owned();
    let key = super::keycard::parse_keycard_identity_backup(text.clone()).unwrap();
    assert_eq!(super::keycard::keycard_identity_backup(key).unwrap(), text);
    assert_eq!(
        super::keycard::parse_keycard_identity_backup(format!("{text}x")),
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
        (
            CardIssuer::Production,
            KeycardIdentityStatus::OfficialCandidate,
        ),
        (CardIssuer::Test, KeycardIdentityStatus::TestCertificate),
        (CardIssuer::Other, KeycardIdentityStatus::UnknownIssuer),
    ] {
        for (expected, status) in [
            (None, unregistered),
            (Some(other), KeycardIdentityStatus::Mismatch),
            (Some(key), KeycardIdentityStatus::Registered),
        ] {
            assert_eq!(
                KeycardIdentityStatus::classify(issuer, &key, expected),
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
        KeycardIdentityStatus::OfficialCandidate,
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
