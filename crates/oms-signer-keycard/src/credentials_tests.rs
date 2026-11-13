use crate::card_double::Vectors;
use crate::credentials::{verify_credential_setup_with_random, verify_pin_once_with_random};
use crate::{
    CardPin, CardPuk, CardTrust, KeycardError, PendingCredentials, RandomError, RandomSource,
    TrustAnchors,
};

fn vector() -> serde_json::Value {
    serde_json::from_str(include_str!(
        "../../../test-vectors/keycard/credentials-vectors.json"
    ))
    .unwrap()
}

struct PukRandom {
    values: Vec<Vec<u8>>,
    index: usize,
}

impl PukRandom {
    fn new(values: &[&str]) -> Self {
        Self {
            values: values
                .iter()
                .map(|value| value.bytes().map(|digit| digit - b'0').collect())
                .collect(),
            index: 0,
        }
    }
}

impl RandomSource for PukRandom {
    fn fill_bytes(&mut self, out: &mut [u8]) -> Result<(), RandomError> {
        let value = self.values.get(self.index).ok_or(RandomError)?;
        self.index += 1;
        if value.len() != out.len() {
            return Err(RandomError);
        }
        out.copy_from_slice(value);
        Ok(())
    }
}

fn pin(digits: &str) -> CardPin {
    CardPin::new(digits.as_bytes()).unwrap()
}

fn credentials(puk: &str) -> PendingCredentials {
    PendingCredentials::generate_with_random(pin("123456"), &mut PukRandom::new(&[puk])).unwrap()
}

fn untrusted() -> CardTrust<'static> {
    let anchors: &'static TrustAnchors = Box::leak(Box::new(TrustAnchors::default()));
    let trusted: &'static [[u8; 33]] = Box::leak(Vec::new().into_boxed_slice());
    CardTrust::new(anchors, trusted)
}

fn mismatched() -> CardTrust<'static> {
    let anchors: &'static TrustAnchors = Box::leak(Box::new(TrustAnchors::default()));
    let trusted: &'static [[u8; 33]] = Box::leak(vec![[0x02; 33]].into_boxed_slice());
    CardTrust::new(anchors, trusted)
}

#[test]
fn init_payload_and_duress_default_match_the_fixed_vector() {
    let values = vector();
    let puk = values["puk"].as_str().unwrap();
    let credentials = PendingCredentials::generate_with_random(
        CardPin::new(values["pin"].as_str().unwrap().as_bytes()).unwrap(),
        &mut PukRandom::new(&[puk]),
    )
    .unwrap();
    assert_eq!(
        hex::encode(credentials.init_payload()),
        values["init_payload"].as_str().unwrap()
    );
    assert_eq!(
        hex::encode(credentials.puk().duress_pin()),
        values["duress_pin"].as_str().unwrap()
    );
    assert_eq!(
        credentials.pin().as_bytes().len(),
        values["pin_length"].as_u64().unwrap() as usize
    );
    assert_eq!(
        credentials.puk().digits().len(),
        values["puk_length"].as_u64().unwrap() as usize
    );
}

#[test]
fn a_puk_whose_first_half_is_the_pin_is_redrawn() {
    let values = vector();
    let conflicting = values["conflicting_puk"].as_str().unwrap();
    let credentials = PendingCredentials::generate_with_random(
        pin("123456"),
        &mut PukRandom::new(&[conflicting, values["puk"].as_str().unwrap()]),
    )
    .unwrap();
    assert_eq!(credentials.puk().duress_pin(), b"987654".as_slice());
    assert_ne!(credentials.puk().duress_pin(), b"123456".as_slice());
}

#[test]
fn a_persistent_duress_collision_fails_closed() {
    let conflicting = vector()["conflicting_puk"].as_str().unwrap().to_owned();
    let attempts = [conflicting.as_str(); 8];
    assert_eq!(
        PendingCredentials::generate_with_random(pin("123456"), &mut PukRandom::new(&attempts))
            .unwrap_err(),
        KeycardError::RandomUnavailable
    );
    assert_eq!(CardPuk::new(b"12345").err(), Some(KeycardError::InvalidPuk));
    assert_eq!(
        CardPuk::new(b"12345678901a").err(),
        Some(KeycardError::InvalidPuk)
    );
    assert_eq!(
        CardPin::new(b"12345").unwrap_err(),
        KeycardError::InvalidPin
    );
}

#[test]
fn unknown_and_mismatched_cards_receive_no_credentials() {
    for trust in [untrusted(), mismatched()] {
        let vectors = Vectors::load();
        let card = vectors.card().without_pin();
        let result = credentials("987654321098").write_with_random(
            card.clone(),
            &trust,
            &mut vectors.random(),
            || true,
        );
        assert_eq!(result, Err(KeycardError::UntrustedCard));
        assert!(card.init_commands().is_empty());
        assert_eq!(card.selects(), 1);
        assert_eq!(card.commands().len(), 0);
    }
}

#[test]
fn a_card_that_already_reports_a_pin_receives_no_credentials() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810");
    let result = credentials("987654321098").write_with_random(
        card.clone(),
        &vectors.trust(),
        &mut vectors.random(),
        || true,
    );
    assert_eq!(result, Err(KeycardError::AlreadyInitialized));
    assert!(card.init_commands().is_empty());
    assert_eq!(card.selects(), 1);
}

#[test]
fn one_init_carries_the_pin_then_the_puk() {
    let vectors = Vectors::load();
    let card = vectors.card().without_pin();
    credentials("987654321098")
        .write_with_random(
            card.clone(),
            &vectors.trust(),
            &mut vectors.random(),
            || true,
        )
        .unwrap();
    let init = card.init_commands();
    assert_eq!(init.len(), 1);
    let mut expected = vec![0x80, 0xFE, 0, 0, 18];
    expected.extend_from_slice(b"123456987654321098");
    assert_eq!(init[0], expected);
}

#[test]
fn the_cancellation_gate_stops_the_init_before_it_is_sent() {
    let vectors = Vectors::load();
    let card = vectors.card().without_pin();
    let result = credentials("987654321098").write_with_random(
        card.clone(),
        &vectors.trust(),
        &mut vectors.random(),
        || false,
    );
    assert_eq!(result, Err(KeycardError::SessionEnded));
    assert!(card.init_commands().is_empty());
}

#[test]
fn a_new_channel_reports_initialized_and_the_default_tries() {
    let vectors = Vectors::load();
    let card = vectors.card().without_pin();
    credentials("987654321098")
        .write_with_random(
            card.clone(),
            &vectors.trust(),
            &mut vectors.random(),
            || true,
        )
        .unwrap();
    card.reconnect();
    let status =
        verify_credential_setup_with_random(card.clone(), &vectors.trust(), &mut vectors.random())
            .unwrap();
    assert!(status.initialized);
    assert_eq!(status.pin_tries, 3);
    assert_eq!(status.puk_tries, 5);
    assert!(status.keys_initialized);
    assert_eq!(card.init_commands().len(), 1);
}

#[test]
fn a_lost_init_response_is_recovered_read_only_and_never_resent() {
    let vectors = Vectors::load();
    let card = vectors.card().without_pin().losing_init_response();
    assert!(
        credentials("987654321098")
            .write_with_random(
                card.clone(),
                &vectors.trust(),
                &mut vectors.random(),
                || true
            )
            .is_err()
    );
    assert_eq!(card.init_commands().len(), 1);
    card.reconnect();
    let status =
        verify_credential_setup_with_random(card.clone(), &vectors.trust(), &mut vectors.random())
            .unwrap();
    assert!(status.initialized);
    assert_eq!(card.init_commands().len(), 1);
}

#[test]
fn a_failed_init_transport_is_reported_as_not_initialized() {
    let vectors = Vectors::load();
    let card = vectors.card().without_pin().failing_init_transport();
    assert!(
        credentials("987654321098")
            .write_with_random(
                card.clone(),
                &vectors.trust(),
                &mut vectors.random(),
                || true
            )
            .is_err()
    );
    assert_eq!(card.init_commands().len(), 1);
    card.reconnect();
    let status =
        verify_credential_setup_with_random(card.clone(), &vectors.trust(), &mut vectors.random())
            .unwrap();
    assert!(!status.initialized);
    assert_eq!(card.init_commands().len(), 1);
}

#[test]
fn a_wrong_pin_reports_remaining_tries_and_is_never_retried() {
    let vectors = Vectors::load();
    let card = vectors.card().without_pin();
    credentials("987654321098")
        .write_with_random(
            card.clone(),
            &vectors.trust(),
            &mut vectors.random(),
            || true,
        )
        .unwrap();
    card.reconnect();
    let result = verify_pin_once_with_random(
        card.clone(),
        &vectors.trust(),
        &pin("000000"),
        &mut vectors.random(),
    );
    assert_eq!(result, Err(KeycardError::WrongPin { remaining: 2 }));
    assert_eq!(card.verify_pin_commands().len(), 1);
    card.reconnect();
    verify_pin_once_with_random(
        card.clone(),
        &vectors.trust(),
        &pin("123456"),
        &mut vectors.random(),
    )
    .unwrap();
    assert_eq!(card.verify_pin_commands().len(), 2);
}

#[test]
fn a_blocked_or_uninitialized_card_is_refused_before_any_pin() {
    let vectors = Vectors::load();
    let blocked = vectors.card().with_pin("246810").with_pin_tries(0);
    assert_eq!(
        verify_pin_once_with_random(
            blocked.clone(),
            &vectors.trust(),
            &pin("246810"),
            &mut vectors.random()
        ),
        Err(KeycardError::PinBlocked)
    );
    assert_eq!(blocked.verify_pin_commands().len(), 1);

    let fresh = vectors.card().without_pin();
    assert_eq!(
        verify_pin_once_with_random(
            fresh.clone(),
            &vectors.trust(),
            &pin("246810"),
            &mut vectors.random()
        ),
        Err(KeycardError::NotInitialized)
    );
    assert!(fresh.verify_pin_commands().is_empty());
}

#[test]
fn credentials_are_redacted_and_the_pin_confirmation_compares_bytes() {
    let credentials = credentials("987654321098");
    assert_eq!(format!("{credentials:?}"), "<redacted>");
    assert_eq!(format!("{:?}", credentials.puk()), "<redacted>");
    assert_eq!(format!("{:?}", credentials.pin()), "<redacted>");
    assert!(credentials.pin().matches(b"123456"));
    assert!(!credentials.pin().matches(b"123457"));
    assert!(!credentials.pin().matches(b"12345"));
}

#[test]
fn an_untrusted_verify_never_sends_a_pin() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810");
    assert_eq!(
        verify_pin_once_with_random(
            card.clone(),
            &untrusted(),
            &pin("246810"),
            &mut vectors.random()
        ),
        Err(KeycardError::UntrustedCard)
    );
    assert!(card.verify_pin_commands().is_empty());
    assert_eq!(card.selects(), 1);
}
