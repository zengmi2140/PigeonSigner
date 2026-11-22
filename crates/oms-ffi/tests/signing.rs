use oms_ffi::{AppNetwork, SeedEntry, SignProgress, SignState, TransactionObserver, WalletSession};
use std::sync::{Arc, Mutex};

fn fixture() -> (Arc<WalletSession>, Vec<u8>) {
    let v: serde_json::Value =
        serde_json::from_str(include_str!("../../../test-vectors/psbt/seedsigner.json"))
            .expect("fixture");
    let entry = SeedEntry::new();
    for word in v["wallets"]["seed"]["word_indices"]
        .as_array()
        .expect("words")
    {
        entry
            .push_word(word.as_u64().expect("index") as u16)
            .expect("word");
    }
    entry.finish_words().expect("checksum");
    let fp = entry.choose_passphrase(vec![]).expect("passphrase");
    (
        entry.confirm(fp, AppNetwork::Signet, 0).expect("wallet"),
        v["cases"][1]["psbt_base64"]
            .as_str()
            .expect("psbt")
            .as_bytes()
            .to_vec(),
    )
}
struct Observer {
    transaction: Arc<oms_ffi::Transaction>,
    wallet: Arc<WalletSession>,
    events: Arc<Mutex<Vec<SignProgress>>>,
    cancel: bool,
}
impl TransactionObserver for Observer {
    fn on_progress(&self, progress: SignProgress) {
        self.events.lock().expect("events").push(progress);
        self.wallet.snapshot().expect("reentrant wallet read");
        self.transaction.review().expect("reentrant frozen review");
        assert_eq!(
            self.transaction.signed_psbt(),
            Err(oms_ffi::SessionError::Busy)
        );
        assert_eq!(
            self.wallet.change_account(1),
            Err(oms_ffi::SessionError::Busy)
        );
        assert!(matches!(
            self.wallet.clone().import_transaction(vec![]),
            Err(oms_ffi::SessionError::Busy)
        ));
        assert_eq!(
            self.transaction
                .sign(progress_id(&self.transaction), Box::new(NoEvents)),
            Err(oms_ffi::SessionError::Busy)
        );
        if self.cancel {
            self.wallet.end_session();
        }
    }
}
#[test]
fn signing_exports_only_after_verified_progress() {
    let (wallet, psbt) = fixture();
    let tx = wallet.clone().import_transaction(psbt).unwrap();
    assert!(tx.signed_psbt().is_err());
    let review = tx.review().unwrap();
    let events = Arc::new(Mutex::new(vec![]));
    tx.sign(
        review.transaction_id,
        Box::new(Observer {
            transaction: tx.clone(),
            wallet,
            events: events.clone(),
            cancel: false,
        }),
    )
    .unwrap();
    assert_eq!(tx.status().unwrap().state, SignState::Export);
    assert_eq!(events.lock().unwrap()[0].completed, 1);
    assert!(!tx.signed_psbt().unwrap().is_empty());
}
#[test]
fn callback_can_end_session_without_waiting_for_signing_lock() {
    let (wallet, psbt) = fixture();
    let tx = wallet.clone().import_transaction(psbt).unwrap();
    let review = tx.review().unwrap();
    let events = Arc::new(Mutex::new(vec![]));
    tx.sign(
        review.transaction_id,
        Box::new(Observer {
            transaction: tx.clone(),
            wallet,
            events,
            cancel: true,
        }),
    )
    .unwrap();
    assert_eq!(tx.status().unwrap().state, SignState::Closed);
    assert!(tx.signed_psbt().is_err());
}

struct NoEvents;
impl TransactionObserver for NoEvents {
    fn on_progress(&self, _: SignProgress) {
        panic!("unexpected progress");
    }
}
#[test]
fn stale_transaction_cannot_sign_or_end_replacement_session() {
    let (wallet, psbt) = fixture();
    let old = wallet.clone().import_transaction(psbt.clone()).unwrap();
    let old_id = old.review().unwrap().transaction_id;
    let current = wallet.clone().import_transaction(psbt).unwrap();
    assert_eq!(
        old.sign(old_id, Box::new(NoEvents)),
        Err(oms_ffi::SessionError::InvalidState)
    );
    assert_eq!(old.cancel(), Err(oms_ffi::SessionError::InvalidState));
    assert_eq!(old.status().unwrap().state, SignState::Closed);
    assert!(current.review().is_ok());
    assert!(wallet.snapshot().is_ok());
    current.discard_review().unwrap();
    assert!(current.review().is_err());
    assert_eq!(current.status().unwrap().state, SignState::Closed);
    assert!(wallet.snapshot().is_ok());
}
#[test]
fn wrong_confirmation_and_duplicate_signing_are_rejected() {
    let (wallet, psbt) = fixture();
    let tx = wallet.clone().import_transaction(psbt).unwrap();
    let review = tx.review().unwrap();
    assert_eq!(
        tx.sign(review.transaction_id + 1, Box::new(NoEvents)),
        Err(oms_ffi::SessionError::InvalidState)
    );
    assert_eq!(
        tx.resume(review.transaction_id, Box::new(NoEvents)),
        Err(oms_ffi::SessionError::InvalidState)
    );
    tx.sign(
        review.transaction_id,
        Box::new(Observer {
            transaction: tx.clone(),
            wallet,
            events: Arc::new(Mutex::new(vec![])),
            cancel: false,
        }),
    )
    .unwrap();
    assert_eq!(
        tx.sign(review.transaction_id, Box::new(NoEvents)),
        Err(oms_ffi::SessionError::InvalidState)
    );
    assert_eq!(
        tx.resume(review.transaction_id, Box::new(NoEvents)),
        Err(oms_ffi::SessionError::InvalidState)
    );
    let (another, another_psbt) = fixture();
    assert_ne!(
        review.session_id,
        another
            .import_transaction(another_psbt)
            .unwrap()
            .review()
            .unwrap()
            .session_id
    );
}

fn progress_id(transaction: &oms_ffi::Transaction) -> u64 {
    transaction.review().expect("active review").transaction_id
}
struct BlockingObserver {
    entered: std::sync::mpsc::Sender<()>,
    release: Mutex<std::sync::mpsc::Receiver<()>>,
}
impl TransactionObserver for BlockingObserver {
    fn on_progress(&self, _: SignProgress) {
        self.entered.send(()).expect("test receiver");
        self.release
            .lock()
            .expect("release lock")
            .recv()
            .expect("release");
    }
}
#[test]
fn independent_thread_can_cancel_while_native_callback_is_in_flight() {
    let (wallet, psbt) = fixture();
    let tx = wallet.clone().import_transaction(psbt).unwrap();
    let id = tx.review().unwrap().transaction_id;
    let (entered_tx, entered_rx) = std::sync::mpsc::channel();
    let (release_tx, release_rx) = std::sync::mpsc::channel();
    let worker_tx = tx.clone();
    let worker = std::thread::spawn(move || {
        worker_tx.sign(
            id,
            Box::new(BlockingObserver {
                entered: entered_tx,
                release: Mutex::new(release_rx),
            }),
        )
    });
    entered_rx
        .recv_timeout(std::time::Duration::from_secs(5))
        .unwrap();
    let (ended_tx, ended_rx) = std::sync::mpsc::channel();
    let closer = std::thread::spawn(move || {
        wallet.end_session();
        ended_tx.send(()).unwrap();
    });
    let ended = ended_rx.recv_timeout(std::time::Duration::from_secs(2));
    release_tx.send(()).unwrap();
    assert!(ended.is_ok(), "closing must not wait for callback or Flow");
    closer.join().unwrap();
    worker.join().unwrap().unwrap();
    assert_eq!(tx.status().unwrap().state, SignState::Closed);
    assert!(tx.signed_psbt().is_err());
}

#[test]
fn confirming_a_multisig_policy_invalidates_previews_and_pending_signing() {
    let entry = SeedEntry::new();
    for index in oms_signer_seed_testing::TEST_WORD_INDICES {
        entry.push_word(index).expect("public test word");
    }
    entry.finish_words().expect("test seed checksum");
    let fingerprint = entry
        .choose_passphrase(vec![])
        .expect("test seed fingerprint");
    let wallet = entry
        .confirm(fingerprint, AppNetwork::Signet, 0)
        .expect("test wallet");
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/psbt/multisig-core.json"
    ))
    .unwrap();
    let case = &vectors["cases"][0];
    let policy = case["policy"].as_str().unwrap().to_owned();
    let bytes = case["psbt"].as_str().unwrap().as_bytes().to_vec();
    wallet
        .change_account_type(0, oms_ffi::AccountType::P2shMultisig)
        .unwrap();
    assert!(wallet.snapshot().unwrap().descriptor.is_empty());

    let stale = wallet.preview_multisig(policy.clone()).unwrap();
    let refused = wallet.clone().import_transaction(bytes.clone()).unwrap();
    assert!(matches!(
        refused.review(),
        Err(oms_ffi::SessionError::ReviewRejected { code, .. }) if code == "policy_required"
    ));
    assert_eq!(
        wallet.confirm_multisig(stale),
        Err(oms_ffi::SessionError::InvalidState)
    );
    let preview = wallet.preview_multisig(policy.clone()).unwrap();
    wallet.confirm_multisig(preview).unwrap();

    let old = wallet.clone().import_transaction(bytes.clone()).unwrap();
    let id = old.review().unwrap().transaction_id;
    let preview = wallet.preview_multisig(policy).unwrap();
    wallet.confirm_multisig(preview).unwrap();
    assert!(old.sign(id, Box::new(NoEvents)).is_err());

    let current = wallet.clone().import_transaction(bytes).unwrap();
    let review = current.review().unwrap();
    assert_eq!(review.multisig_threshold, Some(2));
    let events = Arc::new(Mutex::new(vec![]));
    current
        .sign(
            review.transaction_id,
            Box::new(Observer {
                transaction: current.clone(),
                wallet,
                events: events.clone(),
                cancel: false,
            }),
        )
        .unwrap();
    assert_eq!(events.lock().unwrap().len(), 2);
    assert!(!current.signed_psbt().unwrap().is_empty());
}

#[test]
fn saved_multisig_profile_reviews_and_signs_without_rescanning_policy() {
    fn ready_entry() -> Arc<SeedEntry> {
        let entry = SeedEntry::new();
        for index in oms_signer_seed_testing::TEST_WORD_INDICES {
            entry.push_word(index).unwrap();
        }
        entry.finish_words().unwrap();
        entry.choose_passphrase(vec![]).unwrap();
        entry
    }
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/psbt/multisig-core.json"
    ))
    .unwrap();
    let case = vectors["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|case| case["type"] == "p2wsh")
        .unwrap();
    let entry = ready_entry();
    let original = entry
        .confirm_with_type(
            vec![0x73, 0xc5, 0xda, 0x0a],
            AppNetwork::Signet,
            0,
            oms_ffi::AccountType::P2wsh,
        )
        .unwrap();
    let preview = original
        .preview_multisig(case["policy"].as_str().unwrap().into())
        .unwrap();
    original.confirm_multisig(preview).unwrap();
    let profile = original.confirmed_profile_account().unwrap();
    original.end_session();

    let restored = ready_entry().confirm_profile(profile).unwrap();
    let tx = restored
        .clone()
        .import_transaction(case["psbt"].as_str().unwrap().as_bytes().to_vec())
        .unwrap();
    let review = tx.review().unwrap();
    assert_eq!(review.multisig_threshold, Some(2));
    assert!(!review.change.is_empty());
    let events = Arc::new(Mutex::new(vec![]));
    tx.sign(
        review.transaction_id,
        Box::new(Observer {
            transaction: tx.clone(),
            wallet: restored,
            events: events.clone(),
            cancel: false,
        }),
    )
    .unwrap();
    assert!(!events.lock().unwrap().is_empty());
    assert!(!tx.signed_psbt().unwrap().is_empty());
}
