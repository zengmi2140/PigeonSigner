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
            self.wallet.change_account(AppNetwork::Signet, 1),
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
