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

#[test]
fn change_pin_matches_fixed_vector_checks_identity_and_never_retries() {
    let pin_vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/keycard/pin-manage-vectors.json"
    ))
    .unwrap();
    let old_pin_str = pin_vectors["old_pin"].as_str().unwrap();
    let new_pin_str = pin_vectors["new_pin"].as_str().unwrap();
    assert_eq!(pin_vectors["change_pin"]["cla"], "80");
    assert_eq!(pin_vectors["change_pin"]["ins"], "21");

    let vectors = Vectors::load();
    let card_id = vectors.trusted_card();
    let card = vectors.card().with_pin(old_pin_str);

    // Mismatched expected identity fails before any credential bytes leave the phone.
    let wrong_id = [0x03; 33];
    let err = crate::change_pin_once_if(
        card.clone(),
        &vectors.trust(),
        Some(&wrong_id),
        &pin(old_pin_str),
        &pin(new_pin_str),
        || true,
    )
    .unwrap_err();
    assert!(!err.uncertain_outcome);
    assert_eq!(err.error, KeycardError::IdentityMismatch);
    assert!(card.verify_pin_commands().is_empty());
    assert!(card.change_pin_commands().is_empty());

    // Same PIN rejected locally with zero card commands.
    let err_same = crate::change_pin_once_if(
        card.clone(),
        &vectors.trust(),
        Some(&card_id),
        &pin(old_pin_str),
        &pin(old_pin_str),
        || true,
    )
    .unwrap_err();
    assert!(!err_same.uncertain_outcome);
    assert_eq!(err_same.error, KeycardError::SamePin);
    assert!(card.verify_pin_commands().is_empty());

    // Happy path: matches fixed inner APDU from keycard-go/status-keycard vectors.
    card.reconnect();
    crate::credentials::change_pin_once_with_random(
        card.clone(),
        &vectors.trust(),
        Some(&card_id),
        &pin(old_pin_str),
        &pin(new_pin_str),
        &mut vectors.random(),
        || true,
    )
    .expect("change PIN succeeds");
    let change_cmds = card.change_pin_commands();
    assert_eq!(change_cmds.len(), 1);
    assert_eq!(
        hex::encode(&change_cmds[0]),
        pin_vectors["change_pin"]["inner_apdu"].as_str().unwrap()
    );

    // Single verification with new PIN succeeds, old PIN fails.
    card.reconnect();
    crate::credentials::verify_pin_locked_once_with_random(
        card.clone(),
        &vectors.trust(),
        Some(&card_id),
        &pin(new_pin_str),
        &mut vectors.random(),
    )
    .expect("new PIN accepted");
    card.reconnect();
    assert_eq!(
        crate::credentials::verify_pin_locked_once_with_random(
            card.clone(),
            &vectors.trust(),
            Some(&card_id),
            &pin(old_pin_str),
            &mut vectors.random(),
        ),
        Err(KeycardError::WrongPin { remaining: 2 })
    );

    // Unknown outcome on CHANGE_PIN (response dropped) returns uncertain_outcome = true and
    // is never retried automatically; read-only status + single verify resolves it.
    let uncertain_card = vectors
        .card()
        .with_pin(old_pin_str)
        .losing_change_pin_response();
    let err_uncertain = crate::credentials::change_pin_once_with_random(
        uncertain_card.clone(),
        &vectors.trust(),
        Some(&card_id),
        &pin(old_pin_str),
        &pin(new_pin_str),
        &mut vectors.random(),
        || true,
    )
    .unwrap_err();
    assert!(err_uncertain.uncertain_outcome);
    assert_eq!(uncertain_card.change_pin_commands().len(), 1);

    uncertain_card.reconnect();
    let status = crate::credentials::verify_credential_setup_locked_with_random(
        uncertain_card.clone(),
        &vectors.trust(),
        Some(&card_id),
        &mut vectors.random(),
    )
    .unwrap();
    assert_eq!(status.pin_tries, 3);
    uncertain_card.reconnect();
    crate::credentials::verify_pin_locked_once_with_random(
        uncertain_card.clone(),
        &vectors.trust(),
        Some(&card_id),
        &pin(new_pin_str),
        &mut vectors.random(),
    )
    .expect("new PIN actually landed before timeout");
}

#[test]
fn unblock_pin_matches_fixed_vector_rejects_duress_prefix_wrong_puk_and_not_blocked() {
    let pin_vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/keycard/pin-manage-vectors.json"
    ))
    .unwrap();
    let puk_str = pin_vectors["puk"].as_str().unwrap();
    let new_pin_str = pin_vectors["new_pin"].as_str().unwrap();
    let conflict_pin_str = pin_vectors["conflicting_new_pin"].as_str().unwrap();
    assert_eq!(pin_vectors["unblock_pin"]["cla"], "80");
    assert_eq!(pin_vectors["unblock_pin"]["ins"], "22");

    let vectors = Vectors::load();
    let card_id = vectors.trusted_card();

    // Not blocked PIN refuses unblock without sending PUK.
    let active_card = vectors
        .card()
        .with_pin("123456")
        .with_puk(puk_str)
        .with_pin_tries(1);
    let puk = CardPuk::new(puk_str.as_bytes()).unwrap();
    let err_not_blocked = crate::credentials::unblock_pin_once_with_random(
        active_card.clone(),
        &vectors.trust(),
        Some(&card_id),
        &puk,
        &pin(new_pin_str),
        &mut vectors.random(),
        || true,
    )
    .unwrap_err();
    assert!(!err_not_blocked.uncertain_outcome);
    assert_eq!(err_not_blocked.error, KeycardError::PinNotBlocked);
    assert!(active_card.unblock_pin_commands().is_empty());

    // Blocked PIN card refuses new PIN equal to PUK[..6] (duress default) before sending.
    let blocked_card = vectors
        .card()
        .with_pin("123456")
        .with_puk(puk_str)
        .with_pin_tries(0);
    let err_duress = crate::credentials::unblock_pin_once_with_random(
        blocked_card.clone(),
        &vectors.trust(),
        Some(&card_id),
        &puk,
        &pin(conflict_pin_str),
        &mut vectors.random(),
        || true,
    )
    .unwrap_err();
    assert!(!err_duress.uncertain_outcome);
    assert_eq!(err_duress.error, KeycardError::PinMatchesDuressDefault);
    assert!(blocked_card.unblock_pin_commands().is_empty());

    // Wrong PUK returns remaining tries without retrying.
    blocked_card.reconnect();
    let wrong_puk = CardPuk::new(b"000000000000").unwrap();
    let err_wrong_puk = crate::credentials::unblock_pin_once_with_random(
        blocked_card.clone(),
        &vectors.trust(),
        Some(&card_id),
        &wrong_puk,
        &pin(new_pin_str),
        &mut vectors.random(),
        || true,
    )
    .unwrap_err();
    assert!(!err_wrong_puk.uncertain_outcome);
    assert_eq!(err_wrong_puk.error, KeycardError::WrongPuk { remaining: 4 });
    assert_eq!(blocked_card.unblock_pin_commands().len(), 1);

    // Exhausted PUK returns PukBlocked before sending.
    let puk_blocked_card = vectors
        .card()
        .with_pin("123456")
        .with_puk(puk_str)
        .with_pin_tries(0)
        .with_puk_tries(0);
    let err_puk_blocked = crate::credentials::unblock_pin_once_with_random(
        puk_blocked_card.clone(),
        &vectors.trust(),
        Some(&card_id),
        &puk,
        &pin(new_pin_str),
        &mut vectors.random(),
        || true,
    )
    .unwrap_err();
    assert!(!err_puk_blocked.uncertain_outcome);
    assert_eq!(err_puk_blocked.error, KeycardError::PukBlocked);
    assert!(puk_blocked_card.unblock_pin_commands().is_empty());

    // Happy unblock path matches fixed APDU vector and resets PIN + PUK tries.
    blocked_card.reconnect();
    crate::credentials::unblock_pin_once_with_random(
        blocked_card.clone(),
        &vectors.trust(),
        Some(&card_id),
        &puk,
        &pin(new_pin_str),
        &mut vectors.random(),
        || true,
    )
    .expect("PUK unblock succeeds");
    let unblock_cmds = blocked_card.unblock_pin_commands();
    assert_eq!(unblock_cmds.len(), 2);
    assert_eq!(
        hex::encode(&unblock_cmds[1]),
        pin_vectors["unblock_pin"]["inner_apdu"].as_str().unwrap()
    );
    blocked_card.reconnect();
    let status = crate::credentials::verify_credential_setup_locked_with_random(
        blocked_card.clone(),
        &vectors.trust(),
        Some(&card_id),
        &mut vectors.random(),
    )
    .unwrap();
    assert_eq!(status.pin_tries, 3);
    assert_eq!(status.puk_tries, 5);
    blocked_card.reconnect();
    crate::credentials::verify_pin_locked_once_with_random(
        blocked_card.clone(),
        &vectors.trust(),
        Some(&card_id),
        &pin(new_pin_str),
        &mut vectors.random(),
    )
    .expect("new PIN works after PUK unblock");

    // Lost response during UNBLOCK_PIN marks outcome uncertain.
    let lost_card = vectors
        .card()
        .with_pin("123456")
        .with_puk(puk_str)
        .with_pin_tries(0)
        .losing_unblock_pin_response();
    let err_lost = crate::credentials::unblock_pin_once_with_random(
        lost_card.clone(),
        &vectors.trust(),
        Some(&card_id),
        &puk,
        &pin(new_pin_str),
        &mut vectors.random(),
        || true,
    )
    .unwrap_err();
    assert!(err_lost.uncertain_outcome);
    assert_eq!(lost_card.unblock_pin_commands().len(), 1);
}
