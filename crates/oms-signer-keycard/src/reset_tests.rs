//! Identification and factory reset against the simulated card.
//!
//! The simulated card plays the pinned applet: it refuses every command while it has
//! no identity, answers `FACTORY RESET` in plaintext and keeps its certificate.

use std::sync::Arc;

use crate::card_double::{SimulatedCard, Vectors};
use crate::reset::verify_reset_readback_with_random;
use crate::{
    CardPresence, KeycardError, ResetError, ResetOutcome, ResetSession, ResetStep,
    factory_reset_command, identify, identify_presence,
};

fn configured_card(vectors: &Vectors) -> Arc<SimulatedCard> {
    vectors.card().with_wallet(&[7u8; 32])
}

#[test]
fn reset_inspection_rejects_a_card_other_than_the_selected_identity() {
    let vectors = Vectors::load();
    let card = configured_card(&vectors);
    let session = ResetSession::new_for_identity([3; 33]);
    assert_eq!(
        session.inspect(card.clone()),
        Err(ResetError::IdentityMismatch)
    );
    assert!(card.reset_commands().is_empty());
    assert_eq!(session.outcome(), ResetOutcome::NotSent);
}

#[test]
fn the_reset_command_is_the_pinned_plaintext_shape() {
    assert_eq!(factory_reset_command(), [0x80, 0xFD, 0xAA, 0x55]);
}

#[test]
fn identification_separates_a_missing_identity_from_an_inconsistent_one() {
    let vectors = Vectors::load();

    let missing = vectors.card().without_identity();
    assert_eq!(
        identify_presence(missing.as_ref(), &vectors.anchors()),
        Ok(CardPresence::NoIdentity)
    );
    assert_eq!(
        identify(missing.as_ref(), &vectors.anchors()),
        Err(KeycardError::CardRejected(0x6985))
    );

    let refused_with_certificate = vectors.card().refusing_with_ident_certificate();
    assert_eq!(
        identify_presence(refused_with_certificate.as_ref(), &vectors.anchors()),
        Err(KeycardError::InvalidResponse)
    );

    let empty_ident = vectors.card().with_empty_ident_applet();
    assert_eq!(
        identify_presence(empty_ident.as_ref(), &vectors.anchors()),
        Err(KeycardError::InvalidResponse)
    );

    let present = vectors.card();
    let presence = identify_presence(present.as_ref(), &vectors.anchors()).expect("identified");
    assert!(matches!(presence, CardPresence::Identified(_)));
}

#[test]
fn a_card_without_pin_or_wallet_needs_no_reset() {
    let vectors = Vectors::load();
    let card = vectors.card().without_pin();
    let session = ResetSession::new();

    assert_eq!(session.inspect(card.clone()), Ok(ResetStep::AlreadyBlank));
    assert_eq!(session.outcome(), ResetOutcome::NotSent);
    assert_eq!(session.confirm(true), Err(ResetError::NotReady));
    assert!(card.reset_commands().is_empty());
}

#[test]
fn a_card_without_the_reset_capability_is_refused_before_any_command() {
    let vectors = Vectors::load();
    let card = vectors.card().without_factory_reset();
    let session = ResetSession::new();

    assert_eq!(session.inspect(card.clone()), Err(ResetError::Unsupported));
    assert_eq!(session.progress(), Ok(ResetStep::AwaitingInspection));
    assert!(card.reset_commands().is_empty());
}

#[test]
fn a_declined_confirmation_sends_nothing() {
    let vectors = Vectors::load();
    let card = configured_card(&vectors);
    let session = ResetSession::new();

    assert_eq!(
        session.inspect(card.clone()),
        Ok(ResetStep::AwaitingConfirmation)
    );
    session.confirm(false).expect("declined");
    assert_eq!(session.progress(), Ok(ResetStep::Ended));
    assert_eq!(session.outcome(), ResetOutcome::NotSent);
    assert!(card.reset_commands().is_empty());
}

#[test]
fn a_configured_card_is_reset_once_and_verified_read_only() {
    let vectors = Vectors::load();
    let card = configured_card(&vectors);
    let session = ResetSession::new();

    assert_eq!(
        session.inspect(card.clone()),
        Ok(ResetStep::AwaitingConfirmation)
    );
    assert!(card.reset_commands().is_empty());
    session.confirm(true).expect("confirmed");
    assert_eq!(
        session.reset_tap_with_random(card.clone(), &mut vectors.random()),
        Ok(ResetStep::AwaitingVerification)
    );
    assert_eq!(
        card.reset_commands(),
        vec![factory_reset_command().to_vec()]
    );
    assert_eq!(session.outcome(), ResetOutcome::ResetReported);
    assert!(!card.has_wallet());
    assert_eq!(
        session.verify_with_random(card.clone(), &mut vectors.random()),
        Ok(ResetStep::Completed)
    );
    assert_eq!(session.outcome(), ResetOutcome::VerifiedBlank);
    // A second reset tap is refused and sends nothing more.
    assert_eq!(
        session.reset_tap_with_random(card.clone(), &mut vectors.random()),
        Err(ResetError::NotReady)
    );
    assert_eq!(card.reset_commands().len(), 1);
}

#[test]
fn a_bad_handshake_blocks_the_reset_command() {
    let vectors = Vectors::load();
    let card = configured_card(&vectors).with_bad_handshake();
    let session = ResetSession::new();

    session.inspect(card.clone()).expect("inspected");
    session.confirm(true).expect("confirmed");
    assert!(
        session
            .reset_tap_with_random(card.clone(), &mut vectors.random())
            .is_err()
    );
    assert!(card.reset_commands().is_empty());
    assert_eq!(session.outcome(), ResetOutcome::NotSent);
}

#[test]
fn a_cancelled_session_sends_nothing() {
    let vectors = Vectors::load();
    let card = configured_card(&vectors);
    let session = ResetSession::new();

    session.inspect(card.clone()).expect("inspected");
    session.confirm(true).expect("confirmed");
    session.cancel();
    assert_eq!(
        session.reset_tap_with_random(card.clone(), &mut vectors.random()),
        Err(ResetError::Ended)
    );
    assert!(card.reset_commands().is_empty());
}

#[test]
fn a_lost_reset_response_stays_unknown_until_a_read_only_check() {
    let vectors = Vectors::load();
    let card = configured_card(&vectors).losing_reset_response();
    let session = ResetSession::new();

    session.inspect(card.clone()).expect("inspected");
    session.confirm(true).expect("confirmed");
    assert_eq!(
        session.reset_tap_with_random(card.clone(), &mut vectors.random()),
        Err(ResetError::Channel(oms_signer_api::ChannelError::Timeout))
    );
    assert_eq!(session.progress(), Ok(ResetStep::AwaitingVerification));
    assert_eq!(session.outcome(), ResetOutcome::ResultUnknown);
    assert_eq!(card.reset_commands().len(), 1);
    assert!(!card.has_wallet());

    assert_eq!(
        session.verify_with_random(card.clone(), &mut vectors.random()),
        Ok(ResetStep::Completed)
    );
    assert_eq!(session.outcome(), ResetOutcome::VerifiedBlank);
    assert_eq!(card.reset_commands().len(), 1);
}

#[test]
fn a_read_only_check_requires_the_same_identity_and_never_writes() {
    let vectors = Vectors::load();
    let card = vectors.card().without_pin();
    let expected = vectors.trusted_card();
    let mut wrong = expected;
    wrong[0] ^= 0x01;

    assert_eq!(
        verify_reset_readback_with_random(card.clone(), &wrong, &mut vectors.random()),
        Err(ResetError::IdentityMismatch)
    );
    assert!(card.reset_commands().is_empty());

    let readback =
        verify_reset_readback_with_random(card.clone(), &expected, &mut vectors.random())
            .expect("read back");
    assert!(readback.blank);
    assert!(!readback.pin_set);
    assert!(!readback.has_wallet);
    assert!(card.reset_commands().is_empty());
}

#[test]
fn the_pinned_vector_matches_the_backend() {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/keycard/reset-vectors.json"
    ))
    .expect("reset vectors");
    let text = values["command"].as_str().expect("command");
    let command: Vec<u8> = (0..text.len() / 2)
        .map(|index| u8::from_str_radix(&text[index * 2..index * 2 + 2], 16).expect("hex"))
        .collect();
    assert_eq!(factory_reset_command().to_vec(), command);
    assert_eq!(values["response"].as_str(), Some("9000"));
    let facts = &values["facts"];
    assert_eq!(facts["ins_factory_reset"].as_str(), Some("fd"));
    assert_eq!(facts["capability_factory_reset"].as_str(), Some("10"));
    assert_eq!(facts["identity_gate_status"].as_str(), Some("6985"));
    assert_eq!(facts["certificate_len"].as_u64(), Some(98));
    assert_eq!(facts["plaintext"].as_bool(), Some(true));
    assert_eq!(facts["requires_pin"].as_bool(), Some(false));
    assert_eq!(facts["clears_identity"].as_bool(), Some(false));
    assert_eq!(
        crate::Capabilities::FACTORY_RESET.raw(),
        u8::from_str_radix(
            facts["capability_factory_reset"]
                .as_str()
                .expect("capability"),
            16
        )
        .expect("hex")
    );
}
