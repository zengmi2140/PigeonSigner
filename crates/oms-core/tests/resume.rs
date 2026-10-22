//! In-session resume with real PSBTs (docs/04 section 1.1): interruption,
//! refusal, a different backend and cancellation, ending in a complete export
//! or in nothing exported at all.

mod common;

use bitcoin::psbt::Psbt;
use common::{current_wallet, wallet_psbt_bytes};
use oms_core::{Flow, FlowError, FlowState, Rejection, WalletError};
use oms_signer_api::{CancellationToken, InterruptReason, ItemFailure, Signer};
use oms_signer_seed_testing::{Faults, TestSeedSigner};

const INPUTS: u32 = 4;

fn flow_at_signing(signer: &dyn Signer) -> Flow {
    let mut flow = Flow::new(current_wallet(signer));
    flow.import(&wallet_psbt_bytes(flow.wallet(), INPUTS))
        .expect("import");
    flow.confirm().expect("confirm");
    flow.authorize(signer).expect("authorize");
    flow
}

fn signed_inputs(exported: &[u8]) -> Vec<usize> {
    let psbt = Psbt::deserialize(exported).expect("export decodes");
    psbt.inputs
        .iter()
        .enumerate()
        .filter(|(_, input)| input.partial_sigs.len() == 1)
        .map(|(index, _)| index)
        .collect()
}

#[test]
fn interrupted_signing_resumes_and_exports_every_signature() {
    let signer = TestSeedSigner::new();
    let mut flow = flow_at_signing(&signer);
    for (at, reason) in [
        (2, InterruptReason::Disconnected),
        (1, InterruptReason::Timeout),
    ] {
        signer.set_faults(Faults {
            interrupt_at: Some((at, reason)),
            ..Faults::default()
        });
        flow.sign(&signer, &CancellationToken::new()).expect("sign");
        assert_eq!(flow.state(), &FlowState::Interrupted(reason));
        assert_eq!(
            flow.signed_psbt(),
            Err(FlowError::InvalidTransition(FlowState::Interrupted(reason)))
        );
        flow.resume().expect("resume");
        flow.authorize(&signer).expect("re-authorize");
    }
    // 2 signed before the first stop, 1 more before the second, the rest now.
    assert_eq!(flow.verified_signatures().len(), 3);
    flow.sign(&signer, &CancellationToken::new()).expect("sign");
    assert_eq!(flow.state(), &FlowState::Export);
    assert_eq!(
        signed_inputs(&flow.signed_psbt().expect("export")),
        [0, 1, 2, 3]
    );
}

#[test]
fn resume_with_another_seed_is_refused_until_the_original_returns() {
    let signer = TestSeedSigner::new().with_faults(Faults {
        interrupt_at: Some((1, InterruptReason::AuthorizationRequired)),
        ..Faults::default()
    });
    let mut flow = flow_at_signing(&signer);
    flow.sign(&signer, &CancellationToken::new()).expect("sign");
    flow.resume().expect("resume");
    let other = TestSeedSigner::with_passphrase(b"a different seed");
    assert_eq!(
        flow.authorize(&other),
        Err(FlowError::Wallet(WalletError::BackendAccountMismatch))
    );
    assert_eq!(flow.verified_signatures().len(), 1);
    flow.authorize(&signer).expect("original seed");
    flow.sign(&signer, &CancellationToken::new()).expect("sign");
    assert_eq!(
        signed_inputs(&flow.signed_psbt().expect("export")),
        [0, 1, 2, 3]
    );
}

#[test]
fn backend_refusal_after_resume_exports_nothing() {
    let signer = TestSeedSigner::new().with_faults(Faults {
        interrupt_at: Some((1, InterruptReason::Disconnected)),
        ..Faults::default()
    });
    let mut flow = flow_at_signing(&signer);
    flow.sign(&signer, &CancellationToken::new()).expect("sign");
    flow.resume().expect("resume");
    flow.authorize(&signer).expect("re-authorize");
    signer.set_faults(Faults {
        fail_at: Some((1, ItemFailure::PublicKeyMismatch)),
        ..Faults::default()
    });
    flow.sign(&signer, &CancellationToken::new()).expect("sign");
    let state = FlowState::Rejected(Rejection::BackendRefused {
        id: 2,
        failure: ItemFailure::PublicKeyMismatch,
    });
    assert_eq!(flow.state(), &state);
    assert_eq!(flow.signed_psbt(), Err(FlowError::InvalidTransition(state)));
}

#[test]
fn cancellation_during_resume_drops_late_results_and_exports_nothing() {
    let signer = TestSeedSigner::new().with_faults(Faults {
        interrupt_at: Some((1, InterruptReason::Disconnected)),
        ..Faults::default()
    });
    let mut flow = flow_at_signing(&signer);
    flow.sign(&signer, &CancellationToken::new()).expect("sign");
    flow.resume().expect("resume");
    flow.authorize(&signer).expect("re-authorize");
    signer.set_faults(Faults {
        ignore_cancellation: true,
        ..Faults::default()
    });
    let cancel = CancellationToken::new();
    cancel.cancel();
    flow.sign(&signer, &cancel).expect("sign");
    assert_eq!(flow.state(), &FlowState::Closed);
    assert_eq!(flow.discarded_results(), 3);
    assert_eq!(
        flow.signed_psbt(),
        Err(FlowError::InvalidTransition(FlowState::Closed))
    );
    assert_eq!(
        flow.resume(),
        Err(FlowError::InvalidTransition(FlowState::Closed))
    );
}
