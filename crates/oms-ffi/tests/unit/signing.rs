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
