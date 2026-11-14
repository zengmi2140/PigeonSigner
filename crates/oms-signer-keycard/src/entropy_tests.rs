//! Card randomness for BIP39 entropy mixing: the `GET CHALLENGE` shape and its failures.

use serde_json::Value;

use crate::KeycardError;
use crate::card_double::{Vectors, authorized, challenge_bytes};

fn challenge_vectors() -> Value {
    serde_json::from_str(include_str!(
        "../../../test-vectors/keycard/challenge-vectors.json"
    ))
    .expect("challenge vector parses")
}

#[test]
fn the_challenge_is_the_cards_own_bytes_and_sends_no_pin() {
    let vectors = Vectors::load();
    let card = vectors.card();
    let mut session = authorized(&vectors, &card).expect("authorized");

    assert_eq!(
        session.card_challenge().expect("challenge").as_slice(),
        challenge_bytes()
    );
    assert!(card.verify_pin_commands().is_empty());
}

#[test]
fn the_challenge_command_matches_the_fixed_vector() {
    let fixed = challenge_vectors();
    let vectors = Vectors::load();
    let card = vectors.card();
    let mut session = authorized(&vectors, &card).expect("authorized");
    let challenge = session.card_challenge().expect("challenge");

    assert_eq!(
        challenge.len(),
        fixed["response"]["length"].as_u64().expect("length") as usize
    );
    let command = card
        .commands()
        .into_iter()
        .find(|command| command.get(1) == Some(&0x84))
        .expect("one GET CHALLENGE");
    assert_eq!(
        hex::encode(&command),
        fixed["command"]["inner_apdu"].as_str().expect("hex")
    );
}

#[test]
fn a_short_challenge_response_is_rejected() {
    let vectors = Vectors::load();
    let card = vectors.card().with_short_challenge();
    let mut session = authorized(&vectors, &card).expect("authorized");

    assert_eq!(
        session.card_challenge().err(),
        Some(KeycardError::InvalidResponse)
    );
}

#[test]
fn a_rejected_challenge_reports_the_card_status() {
    let vectors = Vectors::load();
    let card = vectors.card().with_rejected_challenge();
    let mut session = authorized(&vectors, &card).expect("authorized");

    assert_eq!(
        session.card_challenge().err(),
        Some(KeycardError::CardRejected(0x6A86))
    );
}

#[test]
fn a_card_without_a_pin_still_answers_the_challenge() {
    let vectors = Vectors::load();
    let card = vectors.card().without_pin();
    let mut session = authorized(&vectors, &card).expect("authorized");

    assert_eq!(
        session.card_challenge().expect("challenge").as_slice(),
        challenge_bytes()
    );
}
