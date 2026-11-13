//! BIP86 Schnorr signing against the official vectors and the scripted card.

use std::sync::Arc;

use bitcoin::NetworkKind;
use bitcoin::bip32::{ChildNumber as Bip32ChildNumber, Xpriv};
use bitcoin::key::TapTweak;
use bitcoin::secp256k1::{Message, Secp256k1};
use bitcoin::taproot::TapTweakHash;
use oms_signer_api::{
    CancellationToken, DerivationPath, ItemFailure, ItemResult, SignOutcome, SignProgressListener,
    Signature, SignatureAlgorithm, Signer, SigningItem, SigningPlan,
};
use serde_json::Value;
use zeroize::Zeroizing;

use crate::KeycardSigner;
use crate::card_double::{SignBehaviour, SimulatedCard, Vectors, path};

fn vector() -> Value {
    serde_json::from_str(include_str!(
        "../../../test-vectors/keycard/schnorr-vectors.json"
    ))
    .expect("schnorr vector parses")
}

fn hex(value: &Value) -> Vec<u8> {
    hex::decode(value.as_str().expect("hex vector")).expect("hex")
}

fn bip86_seed() -> Zeroizing<[u8; 64]> {
    Zeroizing::new(
        hex(&vector()["bip86"]["seed_hex"])
            .try_into()
            .expect("64-byte seed"),
    )
}

fn child_path(chain: u32, index: u32) -> DerivationPath {
    path(&[0x8000_0000 | 86, 0x8000_0000, 0x8000_0000, chain, index])
}

/// Derives the BIP86 child key from the official seed.
fn derive(chain: u32, index: u32) -> Xpriv {
    let seed = bip86_seed();
    let secp = Secp256k1::new();
    let master = Xpriv::new_master(NetworkKind::Main, seed.as_slice()).expect("master");
    let children = [
        Bip32ChildNumber::from_hardened_idx(86).unwrap(),
        Bip32ChildNumber::from_hardened_idx(0).unwrap(),
        Bip32ChildNumber::from_hardened_idx(0).unwrap(),
        Bip32ChildNumber::from_normal_idx(chain).unwrap(),
        Bip32ChildNumber::from_normal_idx(index).unwrap(),
    ];
    master.derive_priv(&secp, &children).expect("child")
}

fn internal_key(chain: u32, index: u32) -> [u8; 33] {
    derive(chain, index)
        .private_key
        .public_key(&Secp256k1::new())
        .serialize()
}

/// BIP341 no-script TapTweak for one internal key.
fn tweak_of(internal: &[u8; 33]) -> [u8; 32] {
    let x_only = secp256k1::PublicKey::from_slice(internal)
        .expect("internal key")
        .x_only_public_key()
        .0;
    TapTweakHash::from_key_and_tweak(x_only, None)
        .to_scalar()
        .to_be_bytes()
}

fn output_of(internal: &[u8; 33]) -> [u8; 32] {
    let x_only = secp256k1::PublicKey::from_slice(internal)
        .expect("internal key")
        .x_only_public_key()
        .0;
    x_only
        .tap_tweak(&Secp256k1::verification_only(), None)
        .0
        .to_x_only_public_key()
        .serialize()
}

fn schnorr_item(
    id: u32,
    path: DerivationPath,
    sighash: [u8; 32],
    internal: [u8; 33],
    output: [u8; 32],
) -> SigningItem {
    SigningItem {
        id,
        path,
        sighash,
        expected_public_key: internal,
        algorithm: SignatureAlgorithm::Schnorr,
        bip86_output_key: Some(output),
    }
}

#[derive(Default)]
struct Recorder(std::sync::Mutex<Vec<ItemResult>>);

impl Recorder {
    fn results(&self) -> Vec<ItemResult> {
        self.0.lock().expect("results").clone()
    }
}

impl SignProgressListener for Recorder {
    fn on_item(&self, result: ItemResult) {
        self.0.lock().expect("results").push(result);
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

fn bip86_card(vectors: &Vectors) -> Arc<SimulatedCard> {
    let seed = bip86_seed();
    vectors.card().with_wallet(seed.as_slice())
}

#[test]
fn the_official_bip86_vector_tweaks_to_its_output_key() {
    let vector = vector();
    let internal = internal_key(0, 0);
    assert_eq!(
        &internal[1..],
        hex(&vector["bip86"]["internal_key"]).as_slice(),
        "the derived internal key matches the official BIP86 vector"
    );
    assert_eq!(
        output_of(&internal).as_slice(),
        hex(&vector["bip86"]["output_key"]),
        "the no-script TapTweak reaches the official output key"
    );
}

#[test]
fn the_official_bip341_signature_verifies_against_its_output_key() {
    let vector = vector();
    let internal: [u8; 32] = hex(&vector["bip341"]["internal_key"])
        .try_into()
        .expect("internal key");
    let mut compressed = [0u8; 33];
    compressed[0] = 0x02;
    compressed[1..].copy_from_slice(&internal);
    assert_eq!(
        tweak_of(&compressed).as_slice(),
        hex(&vector["bip341"]["tweak"])
    );
    assert_eq!(
        output_of(&compressed).as_slice(),
        hex(&vector["bip341"]["output_key"])
    );
    let signature = secp256k1::schnorr::Signature::from_slice(&hex(&vector["bip341"]["signature"]))
        .expect("BIP340 signature");
    let sighash: [u8; 32] = hex(&vector["bip341"]["sighash"])
        .try_into()
        .expect("sighash");
    let output =
        secp256k1::XOnlyPublicKey::from_slice(&output_of(&compressed)).expect("output key");
    let secp = Secp256k1::verification_only();
    secp.verify_schnorr(&signature, &Message::from_digest(sighash), &output)
        .expect("the official signature verifies against the official output key");
    let mut changed = sighash;
    changed[0] ^= 1;
    assert!(
        secp.verify_schnorr(&signature, &Message::from_digest(changed), &output)
            .is_err(),
        "a changed digest must not verify"
    );
}

#[test]
fn the_card_signs_the_official_bip86_key_and_the_signature_verifies_against_the_output_key() {
    let vectors = Vectors::load();
    let card = bip86_card(&vectors);
    let signer = signer(&vectors, &card);
    let internal = internal_key(0, 0);
    let output = output_of(&internal);
    let sighash = [0x42u8; 32];
    let recorder = Recorder::default();

    let outcome = signer
        .sign(
            &SigningPlan::new(vec![schnorr_item(
                3,
                child_path(0, 0),
                sighash,
                internal,
                output,
            )])
            .expect("plan"),
            &recorder,
            &CancellationToken::new(),
        )
        .expect("sign");

    assert_eq!(outcome, SignOutcome::Completed);
    let signature = match &recorder.results()[0].outcome {
        Ok(signature) => signature.clone(),
        other => panic!("expected a Schnorr signature, got {other:?}"),
    };
    assert_eq!(signature.algorithm, SignatureAlgorithm::Schnorr);
    assert_eq!(
        signature.bytes.len(),
        64,
        "BIP340 R||S without a sighash byte"
    );
    secp256k1::Secp256k1::verification_only()
        .verify_schnorr(
            &secp256k1::schnorr::Signature::from_slice(&signature.bytes).expect("signature"),
            &Message::from_digest(sighash),
            &secp256k1::XOnlyPublicKey::from_slice(&output).expect("output key"),
        )
        .expect("the card signed the plan's output key");

    // The command binds the digest, the TapTweak and the path, in that order.
    let vector = vector();
    let commands = card.commands();
    let command = commands
        .iter()
        .rev()
        .find(|command| command[1] == 0xC0)
        .expect("SIGN");
    assert_eq!(
        hex::encode(&command[..4]),
        vector["commands"]["sign"]["header"]
            .as_str()
            .expect("header")
    );
    assert_eq!(&command[5..37], &sighash, "the digest comes first");
    assert_eq!(
        &command[37..69],
        tweak_of(&internal).as_slice(),
        "the TapTweak follows the digest"
    );
    let expected_path: Vec<u8> = [0x8000_0000u32 | 86, 0x8000_0000, 0x8000_0000, 0, 0]
        .iter()
        .flat_map(|index| index.to_be_bytes())
        .collect();
    assert_eq!(
        &command[69..],
        expected_path.as_slice(),
        "the path closes the payload"
    );
}

#[test]
fn odd_and_even_internal_keys_are_both_accepted() {
    let vectors = Vectors::load();
    let card = bip86_card(&vectors);
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();
    let mut found_odd = false;
    let mut found_even = false;
    for chain in 0..2 {
        for index in 0..4 {
            let internal = internal_key(chain, index);
            let odd = internal[0] == 0x03;
            if odd == found_odd {
                continue;
            }
            let sighash = [u8::try_from(chain * 10 + index).unwrap(); 32];
            let outcome = signer
                .sign(
                    &SigningPlan::new(vec![schnorr_item(
                        1,
                        child_path(chain, index),
                        sighash,
                        internal,
                        output_of(&internal),
                    )])
                    .expect("plan"),
                    &recorder,
                    &CancellationToken::new(),
                )
                .expect("sign");
            assert_eq!(outcome, SignOutcome::Completed);
            let signature = match &recorder.results().last().expect("result").outcome {
                Ok(signature) => signature.clone(),
                other => panic!("expected a signature, got {other:?}"),
            };
            secp256k1::Secp256k1::verification_only()
                .verify_schnorr(
                    &secp256k1::schnorr::Signature::from_slice(&signature.bytes)
                        .expect("signature"),
                    &Message::from_digest(sighash),
                    &secp256k1::XOnlyPublicKey::from_slice(&output_of(&internal)).expect("output"),
                )
                .expect("both parities verify against the tweaked output key");
            if odd {
                found_odd = true;
            } else {
                found_even = true;
            }
            if found_odd && found_even {
                return;
            }
        }
    }
    panic!("the fixed paths did not cover both internal-key parities");
}

#[test]
fn resuming_after_a_lost_card_signs_only_the_unfinished_schnorr_items() {
    let vectors = Vectors::load();
    let card = bip86_card(&vectors).signing(SignBehaviour::DisconnectOnSign(2));
    let first_internal = internal_key(0, 0);
    let second_internal = internal_key(0, 1);
    let first = schnorr_item(
        1,
        child_path(0, 0),
        [0x0a; 32],
        first_internal,
        output_of(&first_internal),
    );
    let second = schnorr_item(
        2,
        child_path(0, 1),
        [0x0b; 32],
        second_internal,
        output_of(&second_internal),
    );
    let recorder = Recorder::default();
    let interrupted = {
        let signer = signer(&vectors, &card);
        signer
            .sign(
                &SigningPlan::new(vec![first, second.clone()]).expect("plan"),
                &recorder,
                &CancellationToken::new(),
            )
            .expect("sign")
    };
    assert!(matches!(interrupted, SignOutcome::Interrupted(_)));
    assert_eq!(
        recorder.results().len(),
        1,
        "only the verified item was delivered"
    );
    assert_eq!(recorder.results()[0].id, 1);
    let signs_before = card.commands().iter().filter(|c| c[1] == 0xC0).count();
    assert_eq!(signs_before, 2, "the second SIGN was the one that dropped");

    // The card is re-presented, the locked identity is checked and the PIN is sent again.
    let card = card.reconnect();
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
            &SigningPlan::new(vec![second]).expect("plan"),
            &recorder,
            &CancellationToken::new(),
        )
        .expect("sign");
    assert_eq!(outcome, SignOutcome::Completed);
    assert_eq!(recorder.results().len(), 1);
    assert_eq!(
        recorder.results()[0].id,
        2,
        "the finished item was not signed again"
    );
    let signature = match &recorder.results()[0].outcome {
        Ok(signature) => signature.clone(),
        other => panic!("expected a signature, got {other:?}"),
    };
    secp256k1::Secp256k1::verification_only()
        .verify_schnorr(
            &secp256k1::schnorr::Signature::from_slice(&signature.bytes).expect("signature"),
            &Message::from_digest([0x0b; 32]),
            &secp256k1::XOnlyPublicKey::from_slice(&output_of(&second_internal)).expect("output"),
        )
        .expect("the resumed item verifies against its output key");
    let signs_after = card.commands().iter().filter(|c| c[1] == 0xC0).count();
    assert_eq!(
        signs_after,
        signs_before + 1,
        "only the unfinished item was signed again"
    );
}

#[test]
fn a_plan_output_key_that_does_not_match_the_tweak_is_refused_before_sending() {
    let vectors = Vectors::load();
    let card = bip86_card(&vectors);
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();
    let internal = internal_key(0, 0);

    let outcome = signer
        .sign(
            &SigningPlan::new(vec![schnorr_item(
                1,
                child_path(0, 0),
                [0x11; 32],
                internal,
                [0x22; 32],
            )])
            .expect("plan"),
            &recorder,
            &CancellationToken::new(),
        )
        .expect("sign");

    assert_eq!(outcome, SignOutcome::Completed);
    assert_eq!(
        recorder.results()[0].outcome,
        Err(ItemFailure::PublicKeyMismatch)
    );
    assert!(
        card.commands().iter().all(|command| command[1] != 0xC0),
        "a plan mismatch never reaches the card"
    );
}

#[test]
fn a_schnorr_item_without_an_output_key_is_refused_without_a_command() {
    let vectors = Vectors::load();
    let card = bip86_card(&vectors);
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();
    let internal = internal_key(0, 0);
    let mut item = schnorr_item(
        1,
        child_path(0, 0),
        [0x33; 32],
        internal,
        output_of(&internal),
    );
    item.bip86_output_key = None;

    let outcome = signer
        .sign(
            &SigningPlan::new(vec![item]).expect("plan"),
            &recorder,
            &CancellationToken::new(),
        )
        .expect("sign");

    assert_eq!(outcome, SignOutcome::Completed);
    assert_eq!(
        recorder.results()[0].outcome,
        Err(ItemFailure::PublicKeyMismatch)
    );
    assert!(card.commands().iter().all(|command| command[1] != 0xC0));
}

#[test]
fn a_card_returning_a_different_internal_key_is_refused() {
    let vectors = Vectors::load();
    let card = bip86_card(&vectors).signing(SignBehaviour::WrongPublicKey);
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();
    let internal = internal_key(0, 0);

    let outcome = signer
        .sign(
            &SigningPlan::new(vec![schnorr_item(
                1,
                child_path(0, 0),
                [0x44; 32],
                internal,
                output_of(&internal),
            )])
            .expect("plan"),
            &recorder,
            &CancellationToken::new(),
        )
        .expect("sign");

    assert_eq!(outcome, SignOutcome::Completed);
    assert_eq!(
        recorder.results()[0].outcome,
        Err(ItemFailure::PublicKeyMismatch)
    );
    assert_eq!(
        card.commands().iter().filter(|c| c[1] == 0xC0).count(),
        1,
        "nothing is retried"
    );
}

#[test]
fn a_corrupt_schnorr_signature_is_refused_and_never_counts_as_progress() {
    let vectors = Vectors::load();
    let card = bip86_card(&vectors).signing(SignBehaviour::CorruptSignature);
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();
    let internal = internal_key(0, 0);
    let second = internal_key(0, 1);
    let first_item = schnorr_item(
        1,
        child_path(0, 0),
        [0x55; 32],
        internal,
        output_of(&internal),
    );
    let second_item = schnorr_item(2, child_path(0, 1), [0x66; 32], second, output_of(&second));

    let outcome = signer
        .sign(
            &SigningPlan::new(vec![first_item, second_item]).expect("plan"),
            &recorder,
            &CancellationToken::new(),
        )
        .expect("sign");

    assert_eq!(outcome, SignOutcome::Completed);
    let results = recorder.results();
    assert_eq!(results[0].outcome, Err(ItemFailure::DeviceRejected));
    assert_eq!(results[1].outcome, Err(ItemFailure::Internal));
    assert_eq!(
        card.commands().iter().filter(|c| c[1] == 0xC0).count(),
        1,
        "a corrupt signature ends the plan without signing the next item"
    );
}

#[test]
fn a_card_rejection_of_a_schnorr_item_is_a_device_failure() {
    let vectors = Vectors::load();
    let card = bip86_card(&vectors).signing(SignBehaviour::Reject(0x6985));
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();
    let internal = internal_key(0, 0);

    let outcome = signer
        .sign(
            &SigningPlan::new(vec![schnorr_item(
                1,
                child_path(0, 0),
                [0x77; 32],
                internal,
                output_of(&internal),
            )])
            .expect("plan"),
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
fn a_schnorr_path_deeper_than_the_applet_allows_is_refused_without_a_command() {
    let vectors = Vectors::load();
    let card = bip86_card(&vectors);
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();
    let deep: Vec<oms_signer_api::ChildNumber> = (0..11)
        .map(|index| oms_signer_api::ChildNumber::normal(index).expect("child"))
        .collect();
    let internal = internal_key(0, 0);

    let outcome = signer
        .sign(
            &SigningPlan::new(vec![schnorr_item(
                1,
                DerivationPath::new(deep).expect("path"),
                [0x88; 32],
                internal,
                output_of(&internal),
            )])
            .expect("plan"),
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
fn the_backend_delivers_only_a_verified_signature() {
    let vectors = Vectors::load();
    let card = bip86_card(&vectors);
    let signer = signer(&vectors, &card);
    let recorder = Recorder::default();
    let internal = internal_key(0, 0);
    let output = output_of(&internal);
    let sighash = [0x99u8; 32];

    let outcome = signer
        .sign(
            &SigningPlan::new(vec![schnorr_item(
                1,
                child_path(0, 0),
                sighash,
                internal,
                output,
            )])
            .expect("plan"),
            &recorder,
            &CancellationToken::new(),
        )
        .expect("sign");

    assert_eq!(outcome, SignOutcome::Completed);
    let signature: Signature = match &recorder.results()[0].outcome {
        Ok(signature) => signature.clone(),
        other => panic!("expected a signature, got {other:?}"),
    };
    assert_eq!(signature.algorithm, SignatureAlgorithm::Schnorr);
    assert_eq!(
        signature.bytes.len(),
        64,
        "the backend strips the applet's 0x88 tag"
    );
    assert!(secp256k1::schnorr::Signature::from_slice(&signature.bytes).is_ok());
}
