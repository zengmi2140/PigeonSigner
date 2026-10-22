mod common;
use oms_core::{Flow, FlowState, VerifiedProgress};
use oms_signer_api::{CancellationToken, InterruptReason};
use oms_signer_seed_testing::{Faults, TestSeedSigner};
use std::sync::Mutex;

#[test]
fn progress_counts_verified_signatures_across_resume() {
    let signer = TestSeedSigner::new().with_faults(Faults {
        interrupt_at: Some((1, InterruptReason::Disconnected)),
        ..Faults::default()
    });
    let wallet = common::current_wallet(&signer);
    let mut flow = Flow::new(wallet.clone());
    flow.import(&common::wallet_psbt_bytes(&wallet, 3)).unwrap();
    flow.confirm().unwrap();
    flow.authorize(&signer).unwrap();
    let events = Mutex::new(Vec::new());
    let observe = |p: VerifiedProgress| events.lock().expect("events").push(p);
    flow.sign_with_progress(&signer, &CancellationToken::new(), &observe)
        .unwrap();
    assert!(matches!(flow.state(), FlowState::Interrupted(_)));
    assert_eq!(
        *events.lock().unwrap(),
        vec![VerifiedProgress {
            completed: 1,
            total: 3
        }]
    );
    flow.resume().unwrap();
    flow.authorize(&signer).unwrap();
    flow.sign_with_progress(&signer, &CancellationToken::new(), &observe)
        .unwrap();
    assert_eq!(
        *events.lock().unwrap(),
        (1..=3)
            .map(|completed| VerifiedProgress {
                completed,
                total: 3
            })
            .collect::<Vec<_>>()
    );
    assert_eq!(flow.state(), &FlowState::Export);
}

#[test]
fn observer_can_cancel_before_the_next_signature() {
    let signer = TestSeedSigner::new().with_faults(Faults {
        ignore_cancellation: true,
        ..Faults::default()
    });
    let wallet = common::current_wallet(&signer);
    let mut flow = Flow::new(wallet.clone());
    flow.import(&common::wallet_psbt_bytes(&wallet, 3)).unwrap();
    flow.confirm().unwrap();
    flow.authorize(&signer).unwrap();
    let cancel = CancellationToken::new();
    let events = Mutex::new(Vec::new());
    flow.sign_with_progress(&signer, &cancel, &|p| {
        events.lock().expect("events").push(p);
        cancel.cancel();
    })
    .unwrap();
    assert_eq!(events.lock().unwrap().len(), 1);
    assert_eq!(flow.state(), &FlowState::Closed);
    assert!(flow.signed_psbt().is_err());
}
