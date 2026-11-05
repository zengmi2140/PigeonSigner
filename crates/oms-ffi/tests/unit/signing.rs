use crate::{AppNetwork, SeedEntry, SignProgress, SignState, TransactionObserver};
use oms_core::{FlowState, VerifiedProgress};
use oms_signer_api::{CancellationToken, InterruptReason};
use oms_signer_seed_testing::{Faults, TestSeedSigner};
use std::sync::{Arc, Mutex};

struct Observer(Arc<Mutex<Vec<SignProgress>>>);
impl TransactionObserver for Observer {
    fn on_progress(&self, event: SignProgress) {
        self.0.lock().expect("events").push(event);
    }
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
    let entry = SeedEntry::new();
    for index in &indices {
        entry.push_word(*index).unwrap();
    }
    entry.finish_words().unwrap();
    let fp = entry.choose_passphrase(vec![]).unwrap();
    let wallet = entry.confirm(fp, AppNetwork::Signet, 0).unwrap();
    let tx = wallet
        .import_transaction(case["psbt_base64"].as_str().unwrap().as_bytes().to_vec())
        .unwrap();
    let signer = TestSeedSigner::from_word_indices(&indices, b"")
        .unwrap()
        .with_faults(Faults {
            interrupt_at: Some((1, InterruptReason::Disconnected)),
            ..Faults::default()
        });
    {
        let mut guard = tx.flow.lock().unwrap();
        let flow = guard.as_mut().unwrap();
        flow.confirm().unwrap();
        flow.authorize(&signer).unwrap();
        flow.sign_with_progress(
            &signer,
            &CancellationToken::new(),
            &|_: VerifiedProgress| {},
        )
        .unwrap();
        assert!(matches!(flow.state(), FlowState::Interrupted(_)));
        *tx.status.lock().unwrap() = crate::signing::initial_status(flow, tx.owner.id, tx.revision);
    }
    assert_eq!(tx.status().unwrap().progress.completed, 1);
    assert!(tx.signed_psbt().is_err());
    let events = Arc::new(Mutex::new(vec![]));
    tx.resume(tx.revision, Box::new(Observer(events.clone())))
        .unwrap();
    assert_eq!(tx.status().unwrap().state, SignState::Export);
    let events = events.lock().unwrap();
    assert_eq!(events.len(), 1);
    assert_eq!((events[0].completed, events[0].total), (2, 2));
    assert!(!tx.signed_psbt().unwrap().is_empty());
}

#[test]
fn account_type_switch_invalidates_old_review_and_export() {
    let entry = SeedEntry::new();
    for index in oms_signer_seed_testing::TEST_WORD_INDICES {
        entry.push_word(index).unwrap();
    }
    entry.finish_words().unwrap();
    let fp = entry.choose_passphrase(vec![]).unwrap();
    let wallet = entry.confirm(fp, AppNetwork::Signet, 0).unwrap();
    let cases: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/psbt/single-sig-core.json"
    ))
    .unwrap();
    let mut previous = None;
    for (kind, label) in [
        (crate::AccountType::P2wpkh, "p2wpkh"),
        (crate::AccountType::P2tr, "p2tr"),
        (crate::AccountType::P2pkh, "p2pkh"),
        (crate::AccountType::P2shP2wpkh, "p2sh-p2wpkh"),
    ] {
        wallet.change_account_type(0, kind).unwrap();
        if let Some(tx) = previous.take() {
            let tx: Arc<crate::Transaction> = tx;
            assert!(tx.signed_psbt().is_err());
            assert_eq!(tx.status().unwrap().state, SignState::Closed);
            assert!(
                tx.sign(
                    tx.revision,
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
        tx.sign(tx.revision, Box::new(Observer(events))).unwrap();
        assert!(tx.signed_psbt().is_ok());
        previous = Some(tx);
    }
    wallet
        .change_account_type(1, crate::AccountType::P2tr)
        .unwrap();
    assert_eq!(wallet.snapshot().unwrap().path, "m/86h/1h/1h");
    assert!(previous.unwrap().signed_psbt().is_err());
}
