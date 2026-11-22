//! Official BIP32 / BIP39 / BIP84 / BIP86 vectors and signing behavior.

use std::str::FromStr;
use std::sync::Mutex;

use bitcoin::bip32::{ChainCode, Fingerprint, Xpub};
use bitcoin::secp256k1::{self, XOnlyPublicKey, ecdsa, schnorr};
use bitcoin::{Address, CompressedPublicKey, Network};
use oms_signer_api::{ChildNumber, PlanError};
use serde_json::Value;

use super::*;

const BIP32: &str = include_str!("../../../test-vectors/bip/bip32.json");
const BIP39: &str = include_str!("../../../test-vectors/bip/bip39.json");
const BIP84: &str = include_str!("../../../test-vectors/bip/bip84.json");
const BIP86: &str = include_str!("../../../test-vectors/bip/bip86.json");
const ZPUB_VERSION: [u8; 4] = [0x04, 0xb2, 0x47, 0x46];

fn json(text: &str) -> Value {
    serde_json::from_str(text).expect("valid JSON")
}

fn words_from_phrase(phrase: &str) -> WordIndices {
    let mut words = WordIndices::new();
    for word in phrase.split(' ') {
        let index = bip39::Language::English
            .find_word(word)
            .expect("BIP39 word");
        words.push(index).expect("index in range");
    }
    words
}

fn path(text: &str) -> DerivationPath {
    text.parse().expect("valid path")
}

/// Rebuilds the extended public key the core will assemble from `AccountInfo`.
fn xpub_of(account: &AccountInfo) -> Xpub {
    let children = account.path.children();
    Xpub {
        network: NetworkKind::Main,
        depth: u8::try_from(children.len()).expect("depth"),
        parent_fingerprint: Fingerprint::from(account.parent_fingerprint),
        child_number: children.last().map_or(bip32::ChildNumber::from(0), |c| {
            bip32::ChildNumber::from(c.to_u32())
        }),
        public_key: secp256k1::PublicKey::from_slice(&account.public_key).expect("public key"),
        chain_code: ChainCode::from(account.chain_code),
    }
}

fn zpub_of(account: &AccountInfo) -> String {
    let mut raw = xpub_of(account).encode();
    raw[..4].copy_from_slice(&ZPUB_VERSION);
    bitcoin::base58::encode_check(&raw)
}

fn bip84_vector_signer() -> (Value, SeedSigner) {
    let vector = json(BIP84);
    let words = words_from_phrase(vector["mnemonic"].as_str().expect("mnemonic"));
    let signer = SeedSigner::new(&words, Passphrase::none()).expect("valid mnemonic");
    (vector, signer)
}

#[test]
fn bip32_vectors_match_xpub_and_xprv() {
    let vectors = json(BIP32);
    let secp = Secp256k1::signing_only();
    let mut chains = 0;
    for vector in vectors["vectors"].as_array().expect("vectors") {
        let seed_bytes = hex::decode(vector["seed_hex"].as_str().expect("seed")).expect("hex");
        let seed = Seed::from_slice(&seed_bytes);
        let signer = SeedSigner::from_seed(Seed::from_slice(&seed_bytes));
        for chain in vector["chains"].as_array().expect("chains") {
            let p = path(chain["path"].as_str().expect("path"));
            let account = signer.get_account(&p).expect("derivable");
            assert_eq!(
                xpub_of(&account).to_string(),
                chain["xpub"].as_str().expect("xpub"),
                "{p}"
            );
            let (mut xpriv, _) = derive_xpriv(&secp, &seed, &p).expect("derivable");
            assert_eq!(
                xpriv.to_string(),
                chain["xprv"].as_str().expect("xprv"),
                "{p}"
            );
            xpriv.private_key.non_secure_erase();
            chains += 1;
        }
    }
    // Vectors 1 to 4 list 6 + 6 + 2 + 3 chains.
    assert_eq!(chains, 17);
}

#[test]
fn bip39_positive_vectors_give_seed_and_root_key() {
    let vectors = json(BIP39);
    let positives = vectors["positive"].as_array().expect("positive");
    assert_eq!(positives.len(), 16);
    for vector in positives {
        let words = words_from_phrase(vector["mnemonic"].as_str().expect("mnemonic"));
        let passphrase = vector["passphrase"].as_str().expect("passphrase");
        let mnemonic = words.to_mnemonic().expect("valid mnemonic");
        let seed = Seed::from_mnemonic(&mnemonic, &Passphrase::from_bytes(passphrase.into()))
            .expect("utf-8");
        assert_eq!(
            hex::encode(seed.as_bytes()),
            vector["seed_hex"].as_str().expect("seed"),
            "{}",
            vector["id"]
        );
        let root = Xpriv::new_master(NetworkKind::Main, seed.as_bytes()).expect("master");
        assert_eq!(
            root.to_string(),
            vector["root_xprv"].as_str().expect("xprv"),
            "{}",
            vector["id"]
        );

        // The public entry point must agree with the internal seed.
        let signer = SeedSigner::new(&words, Passphrase::from_bytes(passphrase.into()))
            .expect("valid mnemonic");
        let account = signer.get_account(&path("m")).expect("master");
        assert_eq!(
            account.public_key,
            root.private_key
                .public_key(&Secp256k1::signing_only())
                .serialize()
        );
        assert_eq!(account.chain_code, root.chain_code.to_bytes());
    }
}

#[test]
fn bip39_negative_vectors_and_derived_cases_are_rejected() {
    let vectors = json(BIP39);
    let negatives = vectors["negative"].as_array().expect("negative");
    assert!(!negatives.is_empty());
    for vector in negatives {
        let words = words_from_phrase(vector["mnemonic"].as_str().expect("mnemonic"));
        assert_eq!(
            SeedSigner::new(&words, Passphrase::from_bytes(b"TREZOR".to_vec())).err(),
            Some(SeedError::InvalidWordCount),
            "{}",
            vector["id"]
        );
    }

    // Changing the final word of a valid 12-word vector breaks its checksum.
    let first = &vectors["positive"][0];
    let mut words = words_from_phrase(first["mnemonic"].as_str().expect("mnemonic"));
    let last = *words.as_slice().last().expect("12 words");
    words.pop();
    words.push(last ^ 1).expect("index in range");
    assert_eq!(
        SeedSigner::new(&words, Passphrase::none()).err(),
        Some(SeedError::InvalidChecksum)
    );

    assert_eq!(
        SeedSigner::new(&WordIndices::new(), Passphrase::none()).err(),
        Some(SeedError::InvalidWordCount)
    );
    let valid = words_from_phrase(first["mnemonic"].as_str().expect("mnemonic"));
    assert_eq!(
        SeedSigner::new(&valid, Passphrase::from_bytes(vec![0xff])).err(),
        Some(SeedError::PassphraseNotUtf8)
    );
}

#[test]
fn passphrase_is_nfkd_normalized() {
    let vectors = json(BIP39);
    let phrase = vectors["positive"][0]["mnemonic"]
        .as_str()
        .expect("mnemonic");
    let composed = SeedSigner::new(
        &words_from_phrase(phrase),
        Passphrase::from_bytes("\u{e9}".into()),
    )
    .expect("valid");
    let decomposed = SeedSigner::new(
        &words_from_phrase(phrase),
        Passphrase::from_bytes("e\u{301}".into()),
    )
    .expect("valid");
    let none = SeedSigner::new(&words_from_phrase(phrase), Passphrase::none()).expect("valid");
    let fp = |s: &SeedSigner| {
        s.get_account(&path("m"))
            .expect("master")
            .master_fingerprint
    };
    assert_eq!(fp(&composed), fp(&decomposed));
    assert_ne!(fp(&composed), fp(&none));
}

#[test]
fn bip84_vector_matches_zpubs_keys_and_addresses() {
    let (vector, signer) = bip84_vector_signer();
    let root = signer.get_account(&path("m")).expect("master");
    assert_eq!(zpub_of(&root), vector["root_zpub"].as_str().expect("zpub"));
    let account_path = path(vector["account_path"].as_str().expect("path"));
    let account = signer.get_account(&account_path).expect("account");
    assert_eq!(account.master_fingerprint, root.master_fingerprint);
    assert_eq!(
        zpub_of(&account),
        vector["account_zpub"].as_str().expect("zpub")
    );
    for entry in vector["addresses"].as_array().expect("addresses") {
        let key = signer
            .get_account(&path(entry["path"].as_str().expect("path")))
            .expect("address key");
        assert_eq!(
            hex::encode(key.public_key),
            entry["pubkey_hex"].as_str().expect("pubkey")
        );
        let compressed = CompressedPublicKey::from_slice(&key.public_key).expect("key");
        assert_eq!(
            Address::p2wpkh(&compressed, Network::Bitcoin).to_string(),
            entry["address"].as_str().expect("address")
        );
    }
}

#[derive(Default)]
struct Collect(Mutex<Vec<ItemResult>>);

impl Collect {
    fn take(&self) -> Vec<ItemResult> {
        std::mem::take(&mut *self.0.lock().expect("lock"))
    }
}

impl SignProgressListener for Collect {
    fn on_item(&self, result: ItemResult) {
        self.0.lock().expect("lock").push(result);
    }
}

fn receive_item(signer: &SeedSigner, id: u32, index: u32, sighash: [u8; 32]) -> SigningItem {
    let p = path("m/84h/0h/0h/0")
        .child(ChildNumber::normal(index).expect("index"))
        .expect("path");
    let key = signer.get_account(&p).expect("key").public_key;
    SigningItem {
        id,
        path: p,
        sighash,
        expected_public_key: key,
        algorithm: SignatureAlgorithm::Ecdsa,
        bip86_output_key: None,
    }
}

fn plan(items: Vec<SigningItem>) -> Result<SigningPlan, PlanError> {
    SigningPlan::new(items)
}

#[test]
fn signs_every_item_with_deterministic_low_s_signatures() {
    let (_, signer) = bip84_vector_signer();
    let items = vec![
        receive_item(&signer, 0, 0, [1; 32]),
        receive_item(&signer, 7, 1, [2; 32]),
    ];
    let plan = plan(items.clone()).expect("plan");
    let listener = Collect::default();
    let outcome = signer.sign(&plan, &listener, &CancellationToken::new());
    assert_eq!(outcome, Ok(SignOutcome::Completed));
    let first = listener.take();
    assert_eq!(first.iter().map(|r| r.id).collect::<Vec<_>>(), [0, 7]);

    let secp = Secp256k1::verification_only();
    for (result, item) in first.iter().zip(&items) {
        let signature = result.outcome.as_ref().expect("signed");
        assert_eq!(signature.algorithm, SignatureAlgorithm::Ecdsa);
        let parsed = ecdsa::Signature::from_der(&signature.bytes).expect("DER");
        let mut normalized = parsed;
        normalized.normalize_s();
        assert_eq!(parsed, normalized, "signature is not low-S");
        let key = secp256k1::PublicKey::from_slice(&item.expected_public_key).expect("key");
        secp.verify_ecdsa(&Message::from_digest(item.sighash), &parsed, &key)
            .expect("signature verifies against the expected key");
    }

    signer
        .sign(&plan, &listener, &CancellationToken::new())
        .expect("second run");
    assert_eq!(listener.take(), first, "RFC 6979 signatures must repeat");
}

#[test]
fn refuses_mismatched_key_and_unsupported_algorithm_per_item() {
    let (_, signer) = bip84_vector_signer();
    let good = receive_item(&signer, 0, 0, [3; 32]);
    let mut wrong_key = receive_item(&signer, 1, 1, [3; 32]);
    wrong_key.expected_public_key = good.expected_public_key;
    let mut schnorr = receive_item(&signer, 2, 2, [3; 32]);
    schnorr.algorithm = SignatureAlgorithm::Schnorr;
    let listener = Collect::default();
    let outcome = signer.sign(
        &plan(vec![good, wrong_key, schnorr]).expect("plan"),
        &listener,
        &CancellationToken::new(),
    );
    assert_eq!(outcome, Ok(SignOutcome::Completed));
    let results = listener.take();
    assert!(results[0].outcome.is_ok());
    assert_eq!(results[1].outcome, Err(ItemFailure::PublicKeyMismatch));
    assert_eq!(results[2].outcome, Err(ItemFailure::UnsupportedAlgorithm));
}

/// Cancels the shared token once the first result arrives.
struct CancelAfterFirst {
    inner: Collect,
    token: CancellationToken,
}

impl SignProgressListener for CancelAfterFirst {
    fn on_item(&self, result: ItemResult) {
        self.inner.on_item(result);
        self.token.cancel();
    }
}

#[test]
fn cancellation_stops_between_items() {
    let (_, signer) = bip84_vector_signer();
    let items: Vec<_> = (0..3)
        .map(|i| receive_item(&signer, i, i, [4; 32]))
        .collect();
    let plan = plan(items).expect("plan");

    let token = CancellationToken::new();
    token.cancel();
    let listener = Collect::default();
    assert_eq!(
        signer.sign(&plan, &listener, &token),
        Ok(SignOutcome::Cancelled)
    );
    assert!(listener.take().is_empty());

    let listener = CancelAfterFirst {
        inner: Collect::default(),
        token: CancellationToken::new(),
    };
    assert_eq!(
        signer.sign(&plan, &listener, &listener.token.clone()),
        Ok(SignOutcome::Cancelled)
    );
    assert_eq!(listener.inner.take().len(), 1);
}

#[test]
fn ended_session_refuses_every_call() {
    let (_, signer) = bip84_vector_signer();
    let item = receive_item(&signer, 0, 0, [5; 32]);
    signer.end_session();
    assert_eq!(
        signer.get_account(&path("m")),
        Err(SignerError::SessionEnded)
    );
    let listener = Collect::default();
    assert_eq!(
        signer.sign(
            &plan(vec![item]).expect("plan"),
            &listener,
            &CancellationToken::new()
        ),
        Err(SignerError::SessionEnded)
    );
    assert!(listener.take().is_empty());
    assert_eq!(format!("{signer:?}"), "<redacted>");
}

/// Ends the session from inside the callback, as a shell might on timeout.
struct EndAfterFirst<'a> {
    inner: Collect,
    signer: &'a SeedSigner,
}

impl SignProgressListener for EndAfterFirst<'_> {
    fn on_item(&self, result: ItemResult) {
        self.inner.on_item(result);
        self.signer.end_session();
    }
}

#[test]
fn ending_session_mid_sign_stops_without_deadlock() {
    let (_, signer) = bip84_vector_signer();
    let items: Vec<_> = (0..3)
        .map(|i| receive_item(&signer, i, i, [6; 32]))
        .collect();
    let listener = EndAfterFirst {
        inner: Collect::default(),
        signer: &signer,
    };
    assert_eq!(
        signer.sign(
            &plan(items).expect("plan"),
            &listener,
            &CancellationToken::new()
        ),
        Err(SignerError::SessionEnded)
    );
    assert_eq!(listener.inner.take().len(), 1);
}

#[test]
fn capabilities_declare_ecdsa_p2wpkh() {
    let (_, signer) = bip84_vector_signer();
    let caps = signer.capabilities();
    assert_eq!(caps.backend_id, "seed");
    assert_eq!(
        caps.algorithms,
        [SignatureAlgorithm::Ecdsa, SignatureAlgorithm::Schnorr]
    );
    assert_eq!(
        caps.script_types,
        [
            ScriptType::P2pkh,
            ScriptType::P2shP2wpkh,
            ScriptType::P2wpkh,
            ScriptType::P2tr
        ]
    );
    assert!(DerivationPath::from_str("m/84h/0h/0h").is_ok());
}

fn bip86_vector_signer() -> (Value, SeedSigner) {
    let vector = json(BIP86);
    let words = words_from_phrase(vector["mnemonic"].as_str().expect("mnemonic"));
    let signer = SeedSigner::new(&words, Passphrase::none()).expect("valid mnemonic");
    (vector, signer)
}

fn output_key_of(entry: &Value) -> [u8; 32] {
    hex::decode(entry["output_key_hex"].as_str().expect("output key"))
        .expect("hex")
        .try_into()
        .expect("32 bytes")
}

fn schnorr_item(
    signer: &SeedSigner,
    id: u32,
    index: u32,
    sighash: [u8; 32],
    output_key: [u8; 32],
) -> SigningItem {
    let p = path("m/86h/0h/0h/0")
        .child(ChildNumber::normal(index).expect("index"))
        .expect("path");
    let key = signer.get_account(&p).expect("key").public_key;
    SigningItem {
        id,
        path: p,
        sighash,
        expected_public_key: key,
        algorithm: SignatureAlgorithm::Schnorr,
        bip86_output_key: Some(output_key),
    }
}

#[test]
fn bip86_vectors_match_internal_keys_output_keys_and_addresses() {
    let (vector, signer) = bip86_vector_signer();
    let account_path = path(vector["account_path"].as_str().expect("path"));
    let account = signer.get_account(&account_path).expect("account");
    assert_eq!(
        xpub_of(&account).to_string(),
        vector["account_xpub"].as_str().expect("xpub")
    );
    let secp = Secp256k1::verification_only();
    for entry in vector["addresses"].as_array().expect("addresses") {
        let p = path(entry["path"].as_str().expect("path"));
        let key = signer.get_account(&p).expect("leaf key");
        assert_eq!(
            hex::encode(&key.public_key[1..]),
            entry["internal_key_hex"].as_str().expect("internal key"),
            "{p}"
        );
        // The bitcoin crate applies the BIP341 key-path tweak independently of
        // the backend; the spec vector fixes the expected result, which encodes
        // the tweaked output key inside the bech32m address.
        let internal = XOnlyPublicKey::from_slice(&key.public_key[1..]).expect("x-only key");
        let address = Address::p2tr(&secp, internal, None, Network::Bitcoin).to_string();
        assert_eq!(address, entry["address"].as_str().expect("address"), "{p}");
    }
}

#[test]
fn bip86_key_path_signs_verifiable_schnorr() {
    let (vector, signer) = bip86_vector_signer();
    let output_key = output_key_of(&vector["addresses"][0]);
    let plan = plan(vec![schnorr_item(&signer, 9, 0, [7; 32], output_key)]).expect("plan");
    let listener = Collect::default();
    assert_eq!(
        signer.sign(&plan, &listener, &CancellationToken::new()),
        Ok(SignOutcome::Completed)
    );
    let results = listener.take();
    assert_eq!(results.len(), 1);
    let signature = results[0].outcome.as_ref().expect("signed");
    assert_eq!(signature.algorithm, SignatureAlgorithm::Schnorr);
    assert_eq!(signature.bytes.len(), 64);

    // Independent BIP340 verification against the vector's output key, proving
    // the backend's tweak equals the externally fixed expectation.
    let secp = Secp256k1::verification_only();
    let key = XOnlyPublicKey::from_slice(&output_key).expect("output key");
    secp.verify_schnorr(
        &schnorr::Signature::from_slice(&signature.bytes).expect("64-byte signature"),
        &Message::from_digest([7; 32]),
        &key,
    )
    .expect("signature verifies against the tweaked output key");

    // Signing without aux rand is deterministic; the retry must repeat bytes.
    let listener = Collect::default();
    signer
        .sign(&plan, &listener, &CancellationToken::new())
        .expect("second run");
    let results = listener.take();
    assert_eq!(
        results[0].outcome.as_ref().expect("signed").bytes,
        signature.bytes
    );
}

#[test]
fn wrong_bip86_output_key_and_ecdsa_claims_are_rejected_per_item() {
    let (vector, signer) = bip86_vector_signer();
    let addresses = vector["addresses"].as_array().expect("addresses");
    let good = schnorr_item(&signer, 0, 0, [8; 32], output_key_of(&addresses[0]));
    // Same leaf path, but the item claims the second address's output key.
    let wrong_key = schnorr_item(&signer, 1, 0, [8; 32], output_key_of(&addresses[1]));
    // ECDSA items may not claim a BIP86 output key at all.
    let mut ecdsa_claim = receive_item(&signer, 2, 0, [8; 32]);
    ecdsa_claim.bip86_output_key = Some(output_key_of(&addresses[0]));
    let listener = Collect::default();
    assert_eq!(
        signer.sign(
            &plan(vec![good, wrong_key, ecdsa_claim]).expect("plan"),
            &listener,
            &CancellationToken::new()
        ),
        Ok(SignOutcome::Completed)
    );
    let results = listener.take();
    assert!(results[0].outcome.is_ok());
    assert_eq!(results[1].outcome, Err(ItemFailure::PublicKeyMismatch));
    assert_eq!(results[2].outcome, Err(ItemFailure::UnsupportedAlgorithm));
}

#[test]
fn cancellation_boundaries_around_signing() {
    let (vector, signer) = bip86_vector_signer();
    let addresses = vector["addresses"].as_array().expect("addresses");
    let ecdsa_item = receive_item(&signer, 0, 0, [9; 32]);
    let first = schnorr_item(&signer, 1, 0, [9; 32], output_key_of(&addresses[0]));
    let second = schnorr_item(&signer, 2, 1, [9; 32], output_key_of(&addresses[1]));

    // Cancelling before the plan runs touches no item, Schnorr included.
    let token = CancellationToken::new();
    token.cancel();
    let listener = Collect::default();
    assert_eq!(
        signer.sign(
            &plan(vec![first.clone(), second.clone()]).expect("plan"),
            &listener,
            &token
        ),
        Ok(SignOutcome::Cancelled)
    );
    assert!(listener.take().is_empty());

    // Cancelling after a completed item stops before the next one, whether or
    // not the remaining items are Schnorr.
    let listener = CancelAfterFirst {
        inner: Collect::default(),
        token: CancellationToken::new(),
    };
    assert_eq!(
        signer.sign(
            &plan(vec![ecdsa_item, first.clone(), second.clone()]).expect("plan"),
            &listener,
            &listener.token.clone()
        ),
        Ok(SignOutcome::Cancelled)
    );
    assert_eq!(listener.inner.take().len(), 1);

    // A cancellation arriving after the last callback cannot retract the plan.
    let listener = CancelAfterFirst {
        inner: Collect::default(),
        token: CancellationToken::new(),
    };
    assert_eq!(
        signer.sign(
            &plan(vec![first]).expect("plan"),
            &listener,
            &listener.token.clone()
        ),
        Ok(SignOutcome::Completed)
    );
    assert_eq!(listener.inner.take().len(), 1);
}

#[test]
fn on_demand_build_keeps_words_for_passphrase_retry_and_wipes_on_close() {
    let mut entry = SeedImport::new();
    entry.begin_words(12).expect("12 words");
    for index in [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3] {
        entry.push_word(index).expect("word");
    }
    entry.finish_words().expect("checksum");
    assert_eq!(entry.stage(), ImportStage::AwaitingPassphrase);

    // Invalid UTF-8 passphrase leaves words intact.
    assert!(matches!(
        entry.build_signer_keeping_words(Passphrase::from_bytes(vec![0xff])),
        Err(ImportError::Seed(SeedError::PassphraseNotUtf8))
    ));
    assert_eq!(entry.stage(), ImportStage::AwaitingPassphrase);
    assert_eq!(entry.word_count(), 12);

    // Wrong passphrase derives a temporary signer that is immediately ended, while words stay for retry.
    let wrong = entry
        .build_signer_keeping_words(Passphrase::from_bytes(b"wrong".to_vec()))
        .expect("wrong signer");
    assert!(wrong.is_active());
    let bip84 = path("m/84h/1h/0h");
    let wrong_acct = wrong.get_account(&bip84).expect("wrong account");
    wrong.end_session();
    assert!(!wrong.is_active());
    assert_eq!(entry.stage(), ImportStage::AwaitingPassphrase);
    assert_eq!(entry.word_count(), 12);

    // Retrying with the right passphrase succeeds without re-entering words.
    let right = entry
        .build_signer_keeping_words(Passphrase::none())
        .expect("right signer");
    let right_acct = right.get_account(&bip84).expect("right account");
    assert_ne!(wrong_acct, right_acct);
    right.end_session();
    assert!(!right.is_active());

    entry.close();
    assert_eq!(entry.stage(), ImportStage::Ended);
    assert_eq!(entry.word_count(), 0);
}
