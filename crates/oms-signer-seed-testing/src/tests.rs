use std::sync::Mutex;
use std::time::Instant;

use oms_signer_api::{ChildNumber, SignatureAlgorithm, SigningItem};

use super::*;

/// BIP84 test vector: first receive address key of the test mnemonic.
const RECEIVE_0_PUBKEY: &str = "0330d54fd0dd420a6e5f8d3624f5f3482cae350f79d5f0753bf5beef9c2d91af3c";

#[derive(Default)]
struct Collect(Mutex<Vec<ItemResult>>);

impl Collect {
    fn ids(&self) -> Vec<(u32, bool)> {
        self.0
            .lock()
            .expect("lock")
            .iter()
            .map(|r| (r.id, r.outcome.is_ok()))
            .collect()
    }
}

impl SignProgressListener for Collect {
    fn on_item(&self, result: ItemResult) {
        self.0.lock().expect("lock").push(result);
    }
}

fn plan(signer: &TestSeedSigner, count: u32) -> SigningPlan {
    let base: DerivationPath = "m/84h/0h/0h/0".parse().expect("path");
    let items = (0..count)
        .map(|i| {
            let path = base
                .child(ChildNumber::normal(i).expect("index"))
                .expect("path");
            SigningItem {
                id: i * 10,
                expected_public_key: signer.get_account(&path).expect("key").public_key,
                path,
                sighash: [9; 32],
                algorithm: SignatureAlgorithm::Ecdsa,
                bip86_output_key: None,
            }
        })
        .collect();
    SigningPlan::new(items).expect("plan")
}

#[test]
fn fixed_mnemonic_is_the_bip84_vector() {
    let signer = TestSeedSigner::new();
    let key = signer
        .get_account(&"m/84h/0h/0h/0/0".parse().expect("path"))
        .expect("key");
    let hex: String = key.public_key.iter().map(|b| format!("{b:02x}")).collect();
    assert_eq!(hex, RECEIVE_0_PUBKEY);
    assert_eq!(TEST_MNEMONIC.split(' ').count(), TEST_WORD_INDICES.len());

    let other = TestSeedSigner::with_passphrase(b"other wallet");
    let root: DerivationPath = "m".parse().expect("path");
    assert_ne!(
        other.get_account(&root).expect("root").master_fingerprint,
        signer.get_account(&root).expect("root").master_fingerprint
    );
}

#[test]
fn interrupt_fires_once_then_resume_completes() {
    let signer = TestSeedSigner::new();
    let plan = plan(&signer, 3);
    signer.set_faults(Faults {
        interrupt_at: Some((2, InterruptReason::Disconnected)),
        ..Faults::default()
    });
    let listener = Collect::default();
    assert_eq!(
        signer.sign(&plan, &listener, &CancellationToken::new()),
        Ok(SignOutcome::Interrupted(InterruptReason::Disconnected))
    );
    assert_eq!(listener.ids(), [(0, true), (10, true)]);

    let rest = SigningPlan::new(plan.items()[2..].to_vec()).expect("plan");
    assert_eq!(
        signer.sign(&rest, &listener, &CancellationToken::new()),
        Ok(SignOutcome::Completed)
    );
    assert_eq!(listener.ids(), [(0, true), (10, true), (20, true)]);
}

#[test]
fn fail_at_reports_one_failure_and_continues() {
    let signer = TestSeedSigner::new().with_faults(Faults {
        fail_at: Some((1, ItemFailure::DeviceRejected)),
        ..Faults::default()
    });
    let plan = plan(&signer, 3);
    let listener = Collect::default();
    assert_eq!(
        signer.sign(&plan, &listener, &CancellationToken::new()),
        Ok(SignOutcome::Completed)
    );
    assert_eq!(listener.ids(), [(0, true), (10, false), (20, true)]);
}

#[test]
fn call_level_errors_fire_once() {
    let signer = TestSeedSigner::new().with_faults(Faults {
        sign_error: Some(SignerError::AuthorizationRequired),
        account_error: Some(SignerError::Disconnected),
        ..Faults::default()
    });
    let root: DerivationPath = "m".parse().expect("path");
    assert_eq!(signer.get_account(&root), Err(SignerError::Disconnected));
    let plan = plan(&signer, 1);
    let listener = Collect::default();
    assert_eq!(
        signer.sign(&plan, &listener, &CancellationToken::new()),
        Err(SignerError::AuthorizationRequired)
    );
    assert!(listener.ids().is_empty());
    assert_eq!(
        signer.sign(&plan, &listener, &CancellationToken::new()),
        Ok(SignOutcome::Completed)
    );
}

#[test]
fn delay_and_ignored_cancellation_produce_late_results() {
    let signer = TestSeedSigner::new();
    let plan = plan(&signer, 2);
    signer.set_faults(Faults {
        ignore_cancellation: true,
        delay_per_item: Some(Duration::from_millis(20)),
        ..Faults::default()
    });
    let cancel = CancellationToken::new();
    cancel.cancel();
    let listener = Collect::default();
    let start = Instant::now();
    assert_eq!(
        signer.sign(&plan, &listener, &cancel),
        Ok(SignOutcome::Completed)
    );
    assert!(start.elapsed() >= Duration::from_millis(40));
    assert_eq!(listener.ids(), [(0, true), (10, true)]);

    signer.set_faults(Faults::default());
    let listener = Collect::default();
    assert_eq!(
        signer.sign(&plan, &listener, &cancel),
        Ok(SignOutcome::Cancelled)
    );
    assert!(listener.ids().is_empty());
}

#[test]
fn ended_session_propagates() {
    let signer = TestSeedSigner::new();
    signer.end_session();
    assert_eq!(
        signer.get_account(&"m".parse().expect("path")),
        Err(SignerError::SessionEnded)
    );
}
