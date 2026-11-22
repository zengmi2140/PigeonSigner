//! Signing against the simulated card: one result per item, no progress on refusal.

use std::sync::{Arc, Mutex};

use oms_signer_api::{
    CancellationToken, ChildNumber, DerivationPath, ItemFailure, ItemResult, SignOutcome,
    SignProgressListener, Signature, SignatureAlgorithm, Signer, SigningItem, SigningPlan,
};
use secp256k1::{Message, Secp256k1};

use crate::card_double::{SignBehaviour, SimulatedCard, Vectors, path};
use crate::{KeycardError, KeycardSigner};

/// Records every result the backend delivers.
#[derive(Default)]
struct Recorder(Mutex<Vec<ItemResult>>);

impl Recorder {
    fn results(&self) -> Vec<ItemResult> {
        self.0.lock().expect("results").clone()
    }

    fn ids(&self) -> Vec<u32> {
        self.results().into_iter().map(|result| result.id).collect()
    }
}

impl SignProgressListener for Recorder {
    fn on_item(&self, result: ItemResult) {
        self.0.lock().expect("results").push(result);
    }
}

fn plan(items: Vec<SigningItem>) -> SigningPlan {
    SigningPlan::new(items).expect("plan")
}

fn item(id: u32, path: DerivationPath, sighash: [u8; 32], expected: [u8; 33]) -> SigningItem {
    SigningItem {
        id,
        path,
        sighash,
        expected_public_key: expected,
        algorithm: SignatureAlgorithm::Ecdsa,
        bip86_output_key: None,
    }
}

fn signer(vectors: &Vectors, card: &Arc<SimulatedCard>) -> KeycardSigner {
    let channel: Arc<dyn oms_signer_api::CardChannel> = card.clone();
    KeycardSigner::authorize_with_random(
        channel,
        &vectors.trust(),
        &vectors.pin(),
        None,
        &mut vectors.random(),
    )
    .expect("authorized")
}

fn expected_key(card: &SimulatedCard, name: &str) -> [u8; 33] {
    card.node(name).public_key.serialize()
}

#[test]
fn a_planned_digest_is_signed_once_and_verifies_against_the_published_key() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810");
    let signer = signer(&vectors, &card);
    let sighash = [0x11u8; 32];
    let recorder = Recorder::default();

    let outcome = signer
        .sign(
            &plan(vec![item(
                7,
                path(&[0x8000_0000, 1]),
                sighash,
                expected_key(&card, "m/0h/1"),
            )]),
            &recorder,
            &CancellationToken::new(),
        )
        .expect("sign");

    assert_eq!(outcome, SignOutcome::Completed);
    let results = recorder.results();
    assert_eq!(results.len(), 1);
    assert_eq!(results[0].id, 7);
    let signature = match &results[0].outcome {
        Ok(signature) => signature,
        other => panic!("expected a signature, got {other:?}"),
    };
    assert_eq!(signature.algorithm, SignatureAlgorithm::Ecdsa);
    // The signature verifies against the BIP32 vector key, not against our own parsing.
    let parsed = secp256k1::ecdsa::Signature::from_der(&signature.bytes).expect("DER");
    Secp256k1::verification_only()
        .verify_ecdsa(
            &Message::from_digest(sighash),
            &parsed,
            &secp256k1::PublicKey::from_slice(&expected_key(&card, "m/0h/1")).expect("key"),
        )
        .expect("the card signed for the planned key");
    // The command matches the shape fixed from the pinned applet source.
    let expected = &vectors.account["sign"];
    let commands = card.commands();
    let sign_command = commands.last().expect("a command");
    assert_eq!(
        hex::encode(&sign_command[..4]),
        expected["header"].as_str().expect("header")
    );
    assert_eq!(
        &sign_command[5..37],
        &sighash,
        "the digest comes first, unhashed"
    );
    assert_eq!(
        hex::encode(&sign_command[37..]),
        expected["path_data"].as_str().expect("path data")
    );
}

#[test]
fn a_public_key_that_does_not_match_the_plan_never_counts_as_a_signature() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810");
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();
    let wrong = expected_key(&card, "m/0h");

    let outcome = signer
        .sign(
            &plan(vec![item(1, path(&[0x8000_0000, 1]), [0x22; 32], wrong)]),
            &recorder,
            &CancellationToken::new(),
        )
        .expect("sign");

    assert_eq!(outcome, SignOutcome::Completed);
    assert_eq!(
        recorder.results()[0].outcome,
        Err(ItemFailure::PublicKeyMismatch)
    );
}

#[test]
fn a_corrupt_signature_is_refused_and_the_remaining_items_are_not_signed() {
    let vectors = Vectors::load();
    let card = vectors
        .card()
        .with_pin("246810")
        .signing(SignBehaviour::CorruptSignature);
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();
    let first = item(
        1,
        path(&[0x8000_0000, 1]),
        [0x33; 32],
        expected_key(&card, "m/0h/1"),
    );
    let second = item(
        2,
        path(&[0x8000_0000]),
        [0x44; 32],
        expected_key(&card, "m/0h"),
    );

    let outcome = signer
        .sign(
            &plan(vec![first, second]),
            &recorder,
            &CancellationToken::new(),
        )
        .expect("sign");

    assert_eq!(outcome, SignOutcome::Completed);
    let results = recorder.results();
    assert_eq!(results.len(), 2);
    assert_eq!(results[0].outcome, Err(ItemFailure::DeviceRejected));
    assert_eq!(results[1].outcome, Err(ItemFailure::Internal));
    // Only the first item reached the card.
    assert_eq!(card.commands().iter().filter(|c| c[1] == 0xC0).count(), 1);
}

#[test]
fn a_card_rejection_is_a_device_failure_for_that_item_only() {
    let vectors = Vectors::load();
    let card = vectors
        .card()
        .with_pin("246810")
        .signing(SignBehaviour::Reject(0x6985));
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();

    let outcome = signer
        .sign(
            &plan(vec![item(
                1,
                path(&[0x8000_0000, 1]),
                [0x55; 32],
                expected_key(&card, "m/0h/1"),
            )]),
            &recorder,
            &CancellationToken::new(),
        )
        .expect("sign");

    assert_eq!(outcome, SignOutcome::Completed);
    assert_eq!(
        recorder.results()[0].outcome,
        Err(ItemFailure::DeviceRejected)
    );
}

#[test]
fn losing_the_card_interrupts_and_ends_the_session() {
    let vectors = Vectors::load();
    let card = vectors
        .card()
        .with_pin("246810")
        .signing(SignBehaviour::Disconnect);
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();

    let outcome = signer
        .sign(
            &plan(vec![item(
                1,
                path(&[0x8000_0000, 1]),
                [0x66; 32],
                expected_key(&card, "m/0h/1"),
            )]),
            &recorder,
            &CancellationToken::new(),
        )
        .expect("sign");

    assert!(matches!(outcome, SignOutcome::Interrupted(_)));
    assert!(
        recorder.results().is_empty(),
        "an interrupt delivers no item"
    );
    assert_eq!(
        signer.sign(
            &plan(vec![item(2, path(&[]), [0x77; 32], [2; 33])]),
            &recorder,
            &CancellationToken::new()
        ),
        Err(oms_signer_api::SignerError::SessionEnded)
    );
}

#[test]
fn cancelling_before_the_first_item_signs_nothing() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810");
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();
    let cancel = CancellationToken::new();
    cancel.cancel();

    let outcome = signer
        .sign(
            &plan(vec![item(
                1,
                path(&[0x8000_0000, 1]),
                [0x88; 32],
                expected_key(&card, "m/0h/1"),
            )]),
            &recorder,
            &cancel,
        )
        .expect("sign");

    assert_eq!(outcome, SignOutcome::Cancelled);
    assert!(recorder.results().is_empty());
    assert!(card.commands().iter().all(|command| command[1] != 0xC0));
}

#[test]
fn a_path_deeper_than_the_applet_allows_is_refused_without_a_command() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810");
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();
    let deep: Vec<ChildNumber> = (0..11)
        .map(|index| ChildNumber::normal(index).expect("child"))
        .collect();

    let outcome = signer
        .sign(
            &plan(vec![item(
                1,
                DerivationPath::new(deep).expect("path"),
                [0x99; 32],
                expected_key(&card, "m/0h/1"),
            )]),
            &recorder,
            &CancellationToken::new(),
        )
        .expect("sign");

    assert_eq!(outcome, SignOutcome::Completed);
    assert_eq!(
        recorder.results()[0].outcome,
        Err(ItemFailure::DeviceRejected)
    );
    assert!(card.commands().iter().all(|command| command[1] != 0xC0));
}

#[test]
fn a_schnorr_item_without_a_bip86_output_key_is_refused_without_a_command() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810");
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();
    let mut schnorr = item(
        1,
        path(&[0x8000_0000]),
        [0xAA; 32],
        expected_key(&card, "m/0h"),
    );
    schnorr.algorithm = SignatureAlgorithm::Schnorr;

    let outcome = signer
        .sign(&plan(vec![schnorr]), &recorder, &CancellationToken::new())
        .expect("sign");

    assert_eq!(outcome, SignOutcome::Completed);
    assert_eq!(
        recorder.results()[0].outcome,
        Err(ItemFailure::PublicKeyMismatch)
    );
    assert!(card.commands().iter().all(|command| command[1] != 0xC0));
}

#[test]
fn the_signer_reads_the_account_through_the_contract() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810");
    let signer = signer(&vectors, &card);

    let account = signer
        .get_account(&path(&[0x8000_0000, 1]))
        .expect("account");

    assert_eq!(account.master_fingerprint, [0x34, 0x42, 0x19, 0x3e]);
    assert_eq!(account.public_key, expected_key(&card, "m/0h/1"));
    assert_eq!(
        account.chain_code,
        card.node("m/0h/1").chain_code.to_bytes()
    );
}

#[test]
fn capabilities_cover_every_script_type_the_core_maps_here() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810");
    let signer = signer(&vectors, &card);
    let capabilities = signer.capabilities();
    assert_eq!(capabilities.backend_id, "keycard");
    assert_eq!(
        capabilities.algorithms,
        vec![SignatureAlgorithm::Ecdsa, SignatureAlgorithm::Schnorr]
    );
    for script_type in [
        oms_signer_api::ScriptType::P2pkh,
        oms_signer_api::ScriptType::P2shP2wpkh,
        oms_signer_api::ScriptType::P2wpkh,
        oms_signer_api::ScriptType::P2tr,
    ] {
        assert!(capabilities.script_types.contains(&script_type));
    }
}

#[test]
fn a_wrong_pin_at_authorization_never_builds_a_signer() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("999999");
    let channel: Arc<dyn oms_signer_api::CardChannel> = card.clone();
    assert_eq!(
        KeycardSigner::authorize_with_random(
            channel,
            &vectors.trust(),
            &vectors.pin(),
            None,
            &mut vectors.random(),
        )
        .map(|_| ()),
        Err(KeycardError::WrongPin { remaining: 2 })
    );
}

#[test]
fn a_signed_item_carries_no_sighash_byte() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810");
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();
    let sighash = [0xCCu8; 32];
    signer
        .sign(
            &plan(vec![item(
                1,
                path(&[0x8000_0000]),
                sighash,
                expected_key(&card, "m/0h"),
            )]),
            &recorder,
            &CancellationToken::new(),
        )
        .expect("sign");
    let signature = match &recorder.results()[0].outcome {
        Ok(signature) => signature.clone(),
        other => panic!("expected a signature, got {other:?}"),
    };
    // DER ends with the s value, never with a sighash type byte.
    assert!(signature.bytes.len() > 8);
    assert_ne!(*signature.bytes.last().expect("bytes"), 0x01);
    assert_eq!(
        secp256k1::ecdsa::Signature::from_der(&signature.bytes)
            .expect("DER")
            .serialize_der()
            .to_vec(),
        signature.bytes
    );
}

#[test]
fn a_second_item_after_a_successful_one_is_also_signed() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810");
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();

    let outcome = signer
        .sign(
            &plan(vec![
                item(
                    1,
                    path(&[0x8000_0000]),
                    [0x01; 32],
                    expected_key(&card, "m/0h"),
                ),
                item(
                    2,
                    path(&[0x8000_0000, 1]),
                    [0x02; 32],
                    expected_key(&card, "m/0h/1"),
                ),
            ]),
            &recorder,
            &CancellationToken::new(),
        )
        .expect("sign");

    assert_eq!(outcome, SignOutcome::Completed);
    assert_eq!(recorder.ids(), vec![1, 2]);
    assert!(
        recorder
            .results()
            .iter()
            .all(|result| matches!(result.outcome, Ok(Signature { .. })))
    );
}

#[test]
fn a_locked_identity_mismatch_never_sends_a_pin() {
    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810");
    let channel: Arc<dyn oms_signer_api::CardChannel> = card.clone();
    // Even a card from a trusted production anchor cannot replace the locked card.
    let other = expected_key(&card, "m/0h");
    let anchors = vectors.anchors();
    assert_eq!(
        KeycardSigner::authorize_with_random(
            channel,
            &crate::CardTrust::new(&anchors, &[]),
            &vectors.pin(),
            Some(&other),
            &mut vectors.random(),
        )
        .map(|_| ()),
        Err(KeycardError::IdentityMismatch)
    );
    assert!(
        card.commands().is_empty(),
        "no encrypted command may be sent to a different card"
    );
}

#[test]
fn resuming_after_a_lost_card_signs_only_the_unfinished_items() {
    let vectors = Vectors::load();
    let card = vectors
        .card()
        .with_pin("246810")
        .signing(SignBehaviour::DisconnectOnSign(2));
    let first = item(
        1,
        path(&[0x8000_0000]),
        [0x01; 32],
        expected_key(&card, "m/0h"),
    );
    let second = item(
        2,
        path(&[0x8000_0000, 1]),
        [0x02; 32],
        expected_key(&card, "m/0h/1"),
    );
    let third = item(
        3,
        path(&[0x8000_0000]),
        [0x03; 32],
        expected_key(&card, "m/0h"),
    );

    let recorder = Recorder::default();
    let interrupted = {
        let signer = signer(&vectors, &card);
        signer
            .sign(
                &plan(vec![first.clone(), second.clone(), third.clone()]),
                &recorder,
                &CancellationToken::new(),
            )
            .expect("sign")
    };
    assert!(matches!(interrupted, SignOutcome::Interrupted(_)));
    assert_eq!(
        recorder.ids(),
        vec![1],
        "only the verified item was delivered"
    );

    // The card is re-presented on a fresh connection and the session re-authorizes.
    let card = card.reconnect();
    let signs_before_resume = card.commands().iter().filter(|c| c[1] == 0xC0).count();
    let locked = vectors.trusted_card();
    let channel: Arc<dyn oms_signer_api::CardChannel> = card.clone();
    let resumed = KeycardSigner::authorize_with_random(
        channel,
        &vectors.trust(),
        &vectors.pin(),
        Some(&locked),
        &mut vectors.random(),
    )
    .expect("re-authorized");
    let recorder = Recorder::default();
    let outcome = resumed
        .sign(
            &plan(vec![second, third]),
            &recorder,
            &CancellationToken::new(),
        )
        .expect("sign");
    assert_eq!(outcome, SignOutcome::Completed);
    assert_eq!(recorder.ids(), vec![2, 3]);
    // The resumed session asked for the two unfinished items and never repeated item 1.
    let resumed_signs =
        card.commands().iter().filter(|c| c[1] == 0xC0).count() - signs_before_resume;
    assert_eq!(
        resumed_signs, 2,
        "only the unfinished items are signed again"
    );
}

#[test]
fn an_integrity_failure_is_not_a_resumable_interrupt() {
    let vectors = Vectors::load();
    let card = vectors
        .card()
        .with_pin("246810")
        .signing(SignBehaviour::CorruptSignature);
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();

    let outcome = signer
        .sign(
            &plan(vec![item(
                1,
                path(&[0x8000_0000]),
                [0x04; 32],
                expected_key(&card, "m/0h"),
            )]),
            &recorder,
            &CancellationToken::new(),
        )
        .expect("sign");

    assert_eq!(outcome, SignOutcome::Completed);
    assert_eq!(
        recorder.results()[0].outcome,
        Err(ItemFailure::DeviceRejected)
    );
}

#[test]
fn a_bad_ccm_tag_after_pin_never_delivers_a_signature_or_retries() {
    use oms_signer_api::CardChannel as _;

    let vectors = Vectors::load();
    let card = vectors
        .card()
        .with_pin("246810")
        .signing(SignBehaviour::CorruptTag);
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();
    let plan = plan(
        (1..=2)
            .map(|id| {
                item(
                    id,
                    path(&[0x8000_0000]),
                    [0x04; 32],
                    expected_key(&card, "m/0h"),
                )
            })
            .collect(),
    );
    assert_eq!(
        signer.sign(&plan, &recorder, &CancellationToken::new()),
        Ok(SignOutcome::Completed),
    );
    let results = recorder.results();
    assert_eq!(results.len(), 2);
    assert!(
        results
            .iter()
            .all(|item| item.outcome == Err(ItemFailure::Internal))
    );
    assert!(!card.is_connected());
    assert_eq!(
        card.commands().iter().map(|c| c[1]).collect::<Vec<_>>(),
        [0x20, 0xC0]
    );
}

#[test]
fn cancelling_after_the_first_item_delivers_nothing_more() {
    struct CancelOnFirst {
        cancel: CancellationToken,
        results: Mutex<Vec<u32>>,
    }
    impl SignProgressListener for CancelOnFirst {
        fn on_item(&self, result: ItemResult) {
            self.results.lock().expect("results").push(result.id);
            self.cancel.cancel();
        }
    }

    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810");
    let signer = signer(&vectors, &card);
    let cancel = CancellationToken::new();
    let listener = CancelOnFirst {
        cancel: cancel.clone(),
        results: Mutex::new(Vec::new()),
    };

    let outcome = signer
        .sign(
            &plan(vec![
                item(
                    1,
                    path(&[0x8000_0000]),
                    [0x05; 32],
                    expected_key(&card, "m/0h"),
                ),
                item(
                    2,
                    path(&[0x8000_0000, 1]),
                    [0x06; 32],
                    expected_key(&card, "m/0h/1"),
                ),
            ]),
            &listener,
            &cancel,
        )
        .expect("sign");

    assert_eq!(outcome, SignOutcome::Cancelled);
    assert_eq!(*listener.results.lock().expect("results"), vec![1]);
    assert_eq!(
        card.commands()
            .iter()
            .filter(|command| command[1] == 0xC0)
            .count(),
        1
    );
}

#[test]
fn one_tap_authorize_locked_unlock_recheck_and_disconnect_resume() {
    use oms_signer_api::{CardChannel as _, InterruptReason};

    let vectors = Vectors::load();
    let card = vectors.card().with_pin("246810");
    let mut wrong_identity = vectors.trusted_card();
    wrong_identity[1] ^= 0x01;
    let channel: Arc<dyn oms_signer_api::CardChannel> = card.clone();
    assert_eq!(
        crate::authorize::authorize_with_random(
            channel,
            &vectors.trust(),
            &mut vectors.random(),
            Some(&wrong_identity),
        )
        .err(),
        Some(KeycardError::IdentityMismatch)
    );
    assert!(!card.is_connected());
    assert!(card.verify_pin_commands().is_empty());

    let card = vectors
        .card()
        .with_pin("246810")
        .signing(SignBehaviour::DisconnectOnSign(2));
    let channel: Arc<dyn oms_signer_api::CardChannel> = card.clone();
    let session = crate::authorize::authorize_with_random(
        channel,
        &vectors.trust(),
        &mut vectors.random(),
        Some(&vectors.trusted_card()),
    )
    .expect("step 1 locked handshake");
    let signer = KeycardSigner::unlock(session, &vectors.pin()).expect("step 2 PIN");
    let account = signer
        .get_account(&path(&[0x8000_0000]))
        .expect("step 3 account recheck");
    assert_eq!(
        account.public_key,
        expected_key(&card, "m/0h"),
        "step 3 account key must match m/0h vector"
    );
    let recorder = Recorder::default();
    let sighash1 = [0x11u8; 32];
    let sighash2 = [0x22u8; 32];
    let outcome = signer
        .sign(
            &plan(vec![
                item(
                    1,
                    path(&[0x8000_0000]),
                    sighash1,
                    expected_key(&card, "m/0h"),
                ),
                item(
                    2,
                    path(&[0x8000_0000, 1]),
                    sighash2,
                    expected_key(&card, "m/0h/1"),
                ),
            ]),
            &recorder,
            &CancellationToken::new(),
        )
        .expect("interrupted second item");
    assert_eq!(
        outcome,
        SignOutcome::Interrupted(InterruptReason::Disconnected)
    );
    assert_eq!(recorder.ids(), vec![1]);
    assert!(!card.is_connected());
    assert_eq!(card.verify_pin_commands().len(), 1);
    assert_eq!(card.selects(), 1);

    let reconnected = card.reconnect().signing(SignBehaviour::Honest);
    let channel2: Arc<dyn oms_signer_api::CardChannel> = reconnected.clone();
    let session2 = crate::authorize::authorize_with_random(
        channel2,
        &vectors.trust(),
        &mut vectors.random(),
        Some(&vectors.trusted_card()),
    )
    .expect("resume step 1 locked handshake");
    let signer2 = KeycardSigner::unlock(session2, &vectors.pin()).expect("resume step 2 PIN");
    assert_eq!(
        signer2
            .get_account(&path(&[0x8000_0000]))
            .expect("resume step 3 account")
            .public_key,
        account.public_key
    );
    let recorder2 = Recorder::default();
    assert_eq!(
        signer2.sign(
            &plan(vec![item(
                2,
                path(&[0x8000_0000, 1]),
                sighash2,
                expected_key(&reconnected, "m/0h/1"),
            )]),
            &recorder2,
            &CancellationToken::new(),
        ),
        Ok(SignOutcome::Completed)
    );
    let results = recorder2.results();
    assert_eq!(results.len(), 1);
    let sig2 = results[0].outcome.as_ref().expect("sig2");
    let parsed = secp256k1::ecdsa::Signature::from_der(&sig2.bytes).expect("DER");
    Secp256k1::verification_only()
        .verify_ecdsa(
            &Message::from_digest(sighash2),
            &parsed,
            &secp256k1::PublicKey::from_slice(&expected_key(&reconnected, "m/0h/1")).unwrap(),
        )
        .expect("sig2 verifies independently");
    assert_eq!(reconnected.verify_pin_commands().len(), 2);
}
