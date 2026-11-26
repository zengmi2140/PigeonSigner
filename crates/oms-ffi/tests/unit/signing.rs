use crate::backend::{CardAuthorization, CardBackend};
use crate::secret::WalletState;
use crate::{
    AccountType, AppNetwork, CardChannel, CardChannelAdapter, CardChannelError, SignProgress,
    SignState, TransactionObserver, WalletSession,
};
use oms_core::{CurrentWallet, SessionTxGuard};
use oms_signer_api::{DerivationPath, InterruptReason, Signer};
use oms_signer_seed_testing::{Faults, TestSeedSigner};
use std::sync::{Arc, Mutex};

const TEST_AUTHENTIKEY: [u8; 33] = [
    0x02, 0x79, 0xbe, 0x66, 0x7e, 0xf9, 0xdc, 0xbb, 0xac, 0x55, 0xa0, 0x62, 0x95, 0xce, 0x87, 0x0b,
    0x07, 0x02, 0x9b, 0xfc, 0xdb, 0x2d, 0xce, 0x28, 0xd9, 0x59, 0xf2, 0x81, 0x5b, 0x16, 0xf8, 0x17,
    0x98,
];

struct NoopChannel;
impl CardChannel for NoopChannel {
    fn transmit(&self, _apdu: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        Ok(vec![0x90, 0x00])
    }
    fn is_connected(&self) -> bool {
        true
    }
    fn set_timeout(&self, _timeout_ms: u32) -> Result<(), CardChannelError> {
        Ok(())
    }
    fn close(&self) {}
}

fn open_card_wallet(
    signer: Arc<TestSeedSigner>,
    network: AppNetwork,
    account: u32,
    kind: AccountType,
) -> Arc<WalletSession> {
    let root: DerivationPath = "m".parse().expect("root path");
    let fingerprint = signer
        .get_account(&root)
        .expect("root account")
        .master_fingerprint;
    let core_network: oms_core::Network = network.into();
    let wallet = CurrentWallet::establish_typed(
        signer.as_ref(),
        fingerprint,
        core_network,
        account,
        kind.into(),
    )
    .expect("wallet matches backend");
    let backend = CardBackend::new(TEST_AUTHENTIKEY);
    let (generation, _) = backend.begin_authorization().expect("auth");
    let channel = CardChannelAdapter::new(Box::new(NoopChannel));
    let _ =
        backend.install_authorization(generation, CardAuthorization::new(signer, channel, || {}));
    Arc::new(WalletSession {
        state: Mutex::new(Some(WalletState {
            account_types: vec![
                AccountType::P2pkh,
                AccountType::P2shP2wpkh,
                AccountType::P2wpkh,
                AccountType::P2tr,
            ],
            backend,
            wallet,
            active: None,
            running: false,
            profile_locked: false,
            tx_guard: SessionTxGuard::new(),
        })),
        revision: std::sync::atomic::AtomicU64::new(0),
        id: crate::signing::next_session_id().expect("session id"),
    })
}

struct Observer(Arc<Mutex<Vec<SignProgress>>>);
impl TransactionObserver for Observer {
    fn on_progress(&self, event: SignProgress) {
        self.0.lock().expect("events").push(event);
    }
}

fn pin_request() -> Arc<crate::PendingCardPin> {
    crate::PendingCardPin::new_for_model(b"1234".to_vec(), crate::CardModel::SatochipV0_12)
        .expect("valid test PIN")
}

fn noop_adapter() -> Arc<CardChannelAdapter> {
    CardChannelAdapter::new(Box::new(NoopChannel))
}

fn tap_sign(
    tx: &crate::Transaction,
    expected_id: u64,
    signer: Arc<dyn Signer>,
    pin: Arc<crate::PendingCardPin>,
    observer: Box<dyn TransactionObserver>,
) -> Result<crate::SignSnapshot, crate::SessionError> {
    tx.run_with_card_using(
        expected_id,
        false,
        noop_adapter(),
        Some(pin),
        observer,
        move |_, channel, _| Ok(CardAuthorization::new(signer, channel, || {})),
    )
}

fn tap_resume(
    tx: &crate::Transaction,
    expected_id: u64,
    signer: Arc<dyn Signer>,
    pin: Option<Arc<crate::PendingCardPin>>,
    observer: Box<dyn TransactionObserver>,
) -> Result<crate::SignSnapshot, crate::SessionError> {
    tx.run_with_card_using(
        expected_id,
        true,
        noop_adapter(),
        pin,
        observer,
        move |_, channel, _| Ok(CardAuthorization::new(signer, channel, || {})),
    )
}

#[test]
fn ffi_resume_retains_verified_prefix_and_reauthorizes_with_live_wallet() {
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/psbt/seedsigner.json"
    ))
    .unwrap();
    let case = &vectors["cases"][0];
    assert_eq!(case["id"], "two-inputs");
    let indices: Vec<u16> = vectors["wallets"]["two_input_seed"]["word_indices"]
        .as_array()
        .unwrap()
        .iter()
        .map(|w| w.as_u64().unwrap() as u16)
        .collect();
    let signer = Arc::new(TestSeedSigner::from_word_indices(&indices, b"").unwrap());
    let wallet = open_card_wallet(
        Arc::clone(&signer),
        AppNetwork::Signet,
        0,
        AccountType::P2wpkh,
    );
    let tx = wallet
        .clone()
        .import_transaction(case["psbt_base64"].as_str().unwrap().as_bytes().to_vec())
        .unwrap();
    let faulty_signer = Arc::new(
        TestSeedSigner::from_word_indices(&indices, b"")
            .unwrap()
            .with_faults(Faults {
                interrupt_at: Some((1, InterruptReason::Disconnected)),
                ..Faults::default()
            }),
    );
    tx.confirm(tx.revision).unwrap();
    let first_snap = tap_sign(
        &tx,
        tx.revision,
        faulty_signer,
        pin_request(),
        Box::new(Observer(Arc::new(Mutex::new(vec![])))),
    )
    .unwrap();
    assert_eq!(first_snap.state, SignState::Interrupted);
    assert_eq!(tx.status().unwrap().progress.completed, 1);
    assert!(tx.signed_psbt().is_err());
    assert_eq!(wallet.has_card_session_pin(), Ok(true));
    let events = Arc::new(Mutex::new(vec![]));
    let resume_snap = tap_resume(
        &tx,
        tx.revision,
        signer,
        None,
        Box::new(Observer(events.clone())),
    )
    .unwrap();
    assert_eq!(resume_snap.state, SignState::Export);
    assert_eq!(tx.status().unwrap().state, SignState::Export);
    assert_eq!(wallet.has_card_session_pin(), Ok(false));
    let events = events.lock().unwrap();
    assert_eq!(events.len(), 1);
    assert_eq!((events[0].completed, events[0].total), (2, 2));
    assert!(!tx.signed_psbt().unwrap().is_empty());
}

fn install_test_auth(wallet: &WalletSession, signer: Arc<TestSeedSigner>) {
    let guard = wallet.state.lock().expect("wallet state");
    let backend = Arc::clone(&guard.as_ref().expect("active wallet").backend);
    let (generation, _) = backend.begin_authorization().expect("auth");
    let channel = CardChannelAdapter::new(Box::new(NoopChannel));
    let _ =
        backend.install_authorization(generation, CardAuthorization::new(signer, channel, || {}));
}

#[test]
fn account_type_switch_invalidates_old_review_and_export() {
    let signer = Arc::new(TestSeedSigner::new());
    let wallet = open_card_wallet(
        Arc::clone(&signer),
        AppNetwork::Signet,
        0,
        AccountType::P2wpkh,
    );
    let cases: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/psbt/single-sig-core.json"
    ))
    .unwrap();
    let mut previous = None;
    for (kind, label) in [
        (AccountType::P2wpkh, "p2wpkh"),
        (AccountType::P2tr, "p2tr"),
        (AccountType::P2pkh, "p2pkh"),
        (AccountType::P2shP2wpkh, "p2sh-p2wpkh"),
    ] {
        install_test_auth(&wallet, Arc::clone(&signer));
        wallet.change_account_type(0, kind).unwrap();
        if let Some(tx) = previous.take() {
            let tx: Arc<crate::Transaction> = tx;
            assert!(tx.signed_psbt().is_err());
            assert_eq!(tx.status().unwrap().state, SignState::Closed);
            assert!(tx.confirm(tx.revision).is_err());
            assert!(
                tx.sign_with_card(
                    tx.revision,
                    noop_adapter(),
                    pin_request(),
                    Box::new(Observer(Arc::new(Mutex::new(vec![]))))
                )
                .is_err()
            );
        }
        assert_eq!(wallet.snapshot().unwrap().account_type, kind);
        let case = cases["cases"]
            .as_array()
            .unwrap()
            .iter()
            .find(|v| v["type"] == label)
            .unwrap();
        let tx = wallet
            .clone()
            .import_transaction(case["psbt"].as_str().unwrap().as_bytes().to_vec())
            .unwrap();
        let events = Arc::new(Mutex::new(vec![]));
        tx.confirm(tx.revision).unwrap();
        tap_sign(
            &tx,
            tx.revision,
            Arc::clone(&signer) as Arc<dyn Signer>,
            pin_request(),
            Box::new(Observer(events)),
        )
        .unwrap();
        assert!(tx.signed_psbt().is_ok());
        previous = Some(tx);
    }
    install_test_auth(&wallet, Arc::clone(&signer));
    wallet.change_account_type(1, AccountType::P2tr).unwrap();
    assert_eq!(wallet.snapshot().unwrap().path, "m/86h/1h/1h");
    assert!(previous.unwrap().signed_psbt().is_err());
}

#[test]
fn ffi_unverified_fee_degrades_strict_rejects_and_same_session_blocks_reimport() {
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/psbt/shieldsigner.json"
    ))
    .unwrap();
    let case = vectors["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|v| v["id"] == "NORMAL-4_multi_input")
        .unwrap();
    let psbt_bytes = case["psbt_base64"].as_str().unwrap().as_bytes().to_vec();

    let open_session = || {
        open_card_wallet(
            Arc::new(TestSeedSigner::new()),
            AppNetwork::Bitcoin,
            0,
            AccountType::P2wpkh,
        )
    };

    let wallet = open_session();
    let strict_tx = wallet
        .clone()
        .import_transaction_with_policy(psbt_bytes.clone(), false, true)
        .unwrap();
    let err = strict_tx.review().unwrap_err();
    assert!(matches!(
        err,
        crate::SessionError::ReviewRejected { ref code, .. } if code == "missing_full_prevtx"
    ));

    let compat_tx = wallet
        .clone()
        .import_transaction_with_policy(psbt_bytes.clone(), false, false)
        .unwrap();
    let review = compat_tx.review().unwrap();
    assert!(!review.fee_verified);
    assert!(
        review
            .warnings
            .iter()
            .any(|w| w.code == "unverified_input_amounts")
    );
    let events = Arc::new(Mutex::new(vec![]));
    compat_tx.confirm(compat_tx.revision).unwrap();
    tap_sign(
        &compat_tx,
        compat_tx.revision,
        Arc::new(TestSeedSigner::new()),
        pin_request(),
        Box::new(Observer(events)),
    )
    .unwrap();
    assert!(compat_tx.signed_psbt().is_ok());

    let repeat_tx = wallet
        .clone()
        .import_transaction_with_policy(psbt_bytes.clone(), false, false)
        .unwrap();
    let repeat_err = repeat_tx.review().unwrap_err();
    assert!(matches!(
        repeat_err,
        crate::SessionError::ReviewRejected { ref code, .. } if code == "repeated_unverified_tx"
    ));
    wallet.end_session();

    let fresh_wallet = open_session();
    let fresh_tx = fresh_wallet
        .clone()
        .import_transaction_with_policy(psbt_bytes, false, false)
        .unwrap();
    assert!(!fresh_tx.review().unwrap().fee_verified);
    fresh_wallet.end_session();
}

fn fixture() -> (Arc<TestSeedSigner>, Arc<WalletSession>, Vec<u8>) {
    let v: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/psbt/seedsigner.json"
    ))
    .expect("fixture");
    let indices: Vec<u16> = v["wallets"]["seed"]["word_indices"]
        .as_array()
        .expect("words")
        .iter()
        .map(|w| w.as_u64().expect("index") as u16)
        .collect();
    let signer = Arc::new(TestSeedSigner::from_word_indices(&indices, b"").expect("signer"));
    (
        Arc::clone(&signer),
        open_card_wallet(signer, AppNetwork::Signet, 0, AccountType::P2wpkh),
        v["cases"][1]["psbt_base64"]
            .as_str()
            .expect("psbt")
            .as_bytes()
            .to_vec(),
    )
}

struct SessionObserver {
    transaction: Arc<crate::Transaction>,
    wallet: Arc<WalletSession>,
    events: Arc<Mutex<Vec<SignProgress>>>,
    cancel: bool,
}
impl TransactionObserver for SessionObserver {
    fn on_progress(&self, progress: SignProgress) {
        self.events.lock().expect("events").push(progress);
        self.wallet.snapshot().expect("reentrant wallet read");
        self.transaction.review().expect("reentrant frozen review");
        assert_eq!(
            self.transaction.signed_psbt(),
            Err(crate::SessionError::Busy)
        );
        assert_eq!(
            self.wallet.change_account(1),
            Err(crate::SessionError::Busy)
        );
        assert!(matches!(
            self.wallet.clone().import_transaction(vec![]),
            Err(crate::SessionError::Busy)
        ));
        assert_eq!(
            self.transaction.sign_with_card(
                progress_id(&self.transaction),
                noop_adapter(),
                pin_request(),
                Box::new(NoEvents)
            ),
            Err(crate::SessionError::Busy)
        );
        if self.cancel {
            self.wallet.end_session();
        }
    }
}

#[test]
fn signing_exports_only_after_verified_progress() {
    let (signer, wallet, psbt) = fixture();
    let tx = wallet.clone().import_transaction(psbt).unwrap();
    assert!(tx.signed_psbt().is_err());
    let review = tx.review().unwrap();
    tx.confirm(review.transaction_id).unwrap();
    let events = Arc::new(Mutex::new(vec![]));
    tap_sign(
        &tx,
        review.transaction_id,
        signer,
        pin_request(),
        Box::new(SessionObserver {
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
    let (signer, wallet, psbt) = fixture();
    let tx = wallet.clone().import_transaction(psbt).unwrap();
    let review = tx.review().unwrap();
    tx.confirm(review.transaction_id).unwrap();
    let events = Arc::new(Mutex::new(vec![]));
    tap_sign(
        &tx,
        review.transaction_id,
        signer,
        pin_request(),
        Box::new(SessionObserver {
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
    let (_, wallet, psbt) = fixture();
    let old = wallet.clone().import_transaction(psbt.clone()).unwrap();
    let old_id = old.review().unwrap().transaction_id;
    let current = wallet.clone().import_transaction(psbt).unwrap();
    assert_eq!(old.confirm(old_id), Err(crate::SessionError::InvalidState));
    assert_eq!(
        old.sign_with_card(old_id, noop_adapter(), pin_request(), Box::new(NoEvents)),
        Err(crate::SessionError::InvalidState)
    );
    assert_eq!(old.cancel(), Err(crate::SessionError::InvalidState));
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
    let (signer, wallet, psbt) = fixture();
    let tx = wallet.clone().import_transaction(psbt).unwrap();
    let review = tx.review().unwrap();
    assert_eq!(
        tx.confirm(review.transaction_id + 1),
        Err(crate::SessionError::InvalidState)
    );
    assert_eq!(
        tx.sign_with_card(
            review.transaction_id,
            noop_adapter(),
            pin_request(),
            Box::new(NoEvents)
        ),
        Err(crate::SessionError::InvalidState)
    );
    assert_eq!(
        tx.resume_with_card(
            review.transaction_id,
            noop_adapter(),
            None,
            Box::new(NoEvents)
        ),
        Err(crate::SessionError::InvalidState)
    );
    tx.confirm(review.transaction_id).unwrap();
    assert_eq!(
        tx.sign_with_card(
            review.transaction_id + 1,
            noop_adapter(),
            pin_request(),
            Box::new(NoEvents)
        ),
        Err(crate::SessionError::InvalidState)
    );
    assert_eq!(
        tx.resume_with_card(
            review.transaction_id,
            noop_adapter(),
            None,
            Box::new(NoEvents)
        ),
        Err(crate::SessionError::InvalidState)
    );
    tap_sign(
        &tx,
        review.transaction_id,
        signer,
        pin_request(),
        Box::new(SessionObserver {
            transaction: tx.clone(),
            wallet,
            events: Arc::new(Mutex::new(vec![])),
            cancel: false,
        }),
    )
    .unwrap();
    assert_eq!(
        tx.confirm(review.transaction_id),
        Err(crate::SessionError::InvalidState)
    );
    assert_eq!(
        tx.sign_with_card(
            review.transaction_id,
            noop_adapter(),
            pin_request(),
            Box::new(NoEvents)
        ),
        Err(crate::SessionError::InvalidState)
    );
    assert_eq!(
        tx.resume_with_card(
            review.transaction_id,
            noop_adapter(),
            None,
            Box::new(NoEvents)
        ),
        Err(crate::SessionError::InvalidState)
    );
    let (_, another, another_psbt) = fixture();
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

fn progress_id(transaction: &crate::Transaction) -> u64 {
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
    let (signer, wallet, psbt) = fixture();
    let tx = wallet.clone().import_transaction(psbt).unwrap();
    let id = tx.review().unwrap().transaction_id;
    tx.confirm(id).unwrap();
    let (entered_tx, entered_rx) = std::sync::mpsc::channel();
    let (release_tx, release_rx) = std::sync::mpsc::channel();
    let worker_tx = tx.clone();
    let worker = std::thread::spawn(move || {
        tap_sign(
            &worker_tx,
            id,
            signer,
            pin_request(),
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
    let signer = Arc::new(TestSeedSigner::new());
    let wallet = open_card_wallet(
        Arc::clone(&signer),
        AppNetwork::Signet,
        0,
        AccountType::P2wpkh,
    );
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/psbt/multisig-core.json"
    ))
    .unwrap();
    let case = vectors["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|case| case["type"] == "p2wsh")
        .unwrap();
    let policy = case["policy"].as_str().unwrap().to_owned();
    let bytes = case["psbt"].as_str().unwrap().as_bytes().to_vec();
    wallet.change_account_type(0, AccountType::P2wsh).unwrap();
    assert!(wallet.snapshot().unwrap().descriptor.is_empty());

    let stale = wallet.preview_multisig(policy.clone()).unwrap();
    let refused = wallet.clone().import_transaction(bytes.clone()).unwrap();
    assert!(matches!(
        refused.review(),
        Err(crate::SessionError::ReviewRejected { code, .. }) if code == "policy_required"
    ));
    assert_eq!(
        wallet.confirm_multisig(stale),
        Err(crate::SessionError::InvalidState)
    );
    let preview = wallet.preview_multisig(policy.clone()).unwrap();
    wallet.confirm_multisig(preview).unwrap();

    let old = wallet.clone().import_transaction(bytes.clone()).unwrap();
    let id = old.review().unwrap().transaction_id;
    let preview = wallet.preview_multisig(policy).unwrap();
    wallet.confirm_multisig(preview).unwrap();
    assert!(old.confirm(id).is_err());
    assert!(
        old.sign_with_card(id, noop_adapter(), pin_request(), Box::new(NoEvents))
            .is_err()
    );

    let current = wallet.clone().import_transaction(bytes).unwrap();
    let review = current.review().unwrap();
    assert_eq!(review.multisig_threshold, Some(2));
    current.confirm(review.transaction_id).unwrap();
    let events = Arc::new(Mutex::new(vec![]));
    tap_sign(
        &current,
        review.transaction_id,
        signer,
        pin_request(),
        Box::new(SessionObserver {
            transaction: current.clone(),
            wallet,
            events: events.clone(),
            cancel: false,
        }),
    )
    .unwrap();
    assert!(!events.lock().unwrap().is_empty());
    assert_eq!(events.lock().unwrap().len(), review.signed_inputs.len());
    assert!(!current.signed_psbt().unwrap().is_empty());
}

#[test]
fn card_wallet_establishes_the_selected_multisig_account_directly() {
    let wallet = open_card_wallet(
        Arc::new(TestSeedSigner::new()),
        AppNetwork::Signet,
        3,
        AccountType::P2wsh,
    );
    let snapshot = wallet.snapshot().unwrap();
    assert_eq!(snapshot.account_type, AccountType::P2wsh);
    assert_eq!(snapshot.account, 3);
    assert_eq!(snapshot.path, "m/48h/1h/3h/2h");
    assert!(snapshot.descriptor.is_empty());
}

#[test]
fn multisig_session_reviews_and_signs_without_rescanning_policy() {
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/psbt/multisig-core.json"
    ))
    .unwrap();
    let case = vectors["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|case| case["type"] == "p2wsh")
        .unwrap();
    let signer = Arc::new(TestSeedSigner::new());
    let wallet = open_card_wallet(
        Arc::clone(&signer),
        AppNetwork::Signet,
        0,
        AccountType::P2wsh,
    );
    let preview = wallet
        .preview_multisig(case["policy"].as_str().unwrap().into())
        .unwrap();
    wallet.confirm_multisig(preview).unwrap();

    let tx = wallet
        .clone()
        .import_transaction(case["psbt"].as_str().unwrap().as_bytes().to_vec())
        .unwrap();
    let review = tx.review().unwrap();
    assert_eq!(review.multisig_threshold, Some(2));
    assert!(!review.change.is_empty());
    tx.confirm(review.transaction_id).unwrap();
    let events = Arc::new(Mutex::new(vec![]));
    tap_sign(
        &tx,
        review.transaction_id,
        signer,
        pin_request(),
        Box::new(SessionObserver {
            transaction: tx.clone(),
            wallet,
            events: events.clone(),
            cancel: false,
        }),
    )
    .unwrap();
    assert!(!events.lock().unwrap().is_empty());
    assert!(!tx.signed_psbt().unwrap().is_empty());
}
