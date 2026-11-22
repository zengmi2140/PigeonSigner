//! Flow state machine walk-throughs (docs/04 section 1.1), including the
//! interrupted → re-authorize path, driven by the fault-injecting test signer.

use std::sync::Mutex;

mod common;

use common::{current_wallet, wallet_psbt_bytes};
use oms_core::{Chain, Flow, FlowError, FlowState, Rejection, TransactionRejection, WalletError};
use oms_signer_api::{
    AccountInfo, CancellationToken, Capabilities, DerivationPath, InterruptReason, ItemFailure,
    ItemResult, SignOutcome, SignProgressListener, Signer, SignerError, SigningPlan,
};
use oms_signer_seed_testing::{Faults, TestSeedSigner};

/// Drives a flow from import to the start of signing.
fn flow_at_signing(signer: &dyn Signer, count: u32) -> Flow {
    let wallet = current_wallet(signer);
    let mut flow = Flow::new(wallet.clone());
    assert_eq!(flow.state(), &FlowState::Import);
    flow.import(&wallet_psbt_bytes(&wallet, count))
        .expect("import");
    assert_eq!(flow.state(), &FlowState::Review);
    flow.confirm().expect("confirm");
    assert!(flow.state().backend_has_control());
    flow.authorize(signer).expect("authorize");
    assert_eq!(flow.state(), &FlowState::Signing);
    flow
}

fn verified_ids(flow: &Flow) -> Vec<u32> {
    flow.verified_signatures().keys().copied().collect()
}

#[test]
fn full_flow_reaches_export_with_verified_signatures() {
    let signer = TestSeedSigner::new();
    let mut flow = flow_at_signing(&signer, 3);
    flow.sign(&signer, &CancellationToken::new()).expect("sign");
    assert_eq!(flow.state(), &FlowState::Export);
    assert_eq!(verified_ids(&flow), [0, 1, 2]);
    assert_eq!(flow.discarded_results(), 0);
    flow.close();
    assert_eq!(flow.state(), &FlowState::Closed);
}

/// Records which item ids each `sign` call was asked for.
struct Recording<'a> {
    inner: &'a TestSeedSigner,
    calls: Mutex<Vec<Vec<u32>>>,
}

impl<'a> Recording<'a> {
    fn new(inner: &'a TestSeedSigner) -> Self {
        Self {
            inner,
            calls: Mutex::new(Vec::new()),
        }
    }

    fn calls(&self) -> Vec<Vec<u32>> {
        self.calls.lock().expect("lock").clone()
    }
}

impl Signer for Recording<'_> {
    fn capabilities(&self) -> Capabilities {
        self.inner.capabilities()
    }

    fn get_account(&self, path: &DerivationPath) -> Result<AccountInfo, SignerError> {
        self.inner.get_account(path)
    }

    fn sign(
        &self,
        plan: &SigningPlan,
        listener: &dyn SignProgressListener,
        cancel: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        let ids = plan.items().iter().map(|item| item.id).collect();
        self.calls.lock().expect("lock").push(ids);
        self.inner.sign(plan, listener, cancel)
    }
}

#[test]
fn interrupted_flow_resumes_with_only_unfinished_items() {
    let signer = TestSeedSigner::new().with_faults(Faults {
        interrupt_at: Some((1, InterruptReason::Disconnected)),
        ..Faults::default()
    });
    let recording = Recording::new(&signer);
    let mut flow = flow_at_signing(&recording, 3);
    flow.sign(&recording, &CancellationToken::new())
        .expect("sign");
    assert_eq!(
        flow.state(),
        &FlowState::Interrupted(InterruptReason::Disconnected)
    );
    assert_eq!(verified_ids(&flow), [0]);
    assert_eq!(
        flow.sign(&recording, &CancellationToken::new()),
        Err(FlowError::InvalidTransition(FlowState::Interrupted(
            InterruptReason::Disconnected
        )))
    );

    flow.resume().expect("resume");
    assert_eq!(flow.state(), &FlowState::Authorizing);
    flow.authorize(&recording).expect("re-authorize");
    flow.sign(&recording, &CancellationToken::new())
        .expect("sign");
    assert_eq!(flow.state(), &FlowState::Export);
    assert_eq!(verified_ids(&flow), [0, 1, 2]);
    assert_eq!(recording.calls(), [vec![0, 1, 2], vec![1, 2]]);
}

#[test]
fn backend_errors_needing_authorization_interrupt_the_flow() {
    let signer = TestSeedSigner::new();
    let mut flow = flow_at_signing(&signer, 2);
    signer.set_faults(Faults {
        sign_error: Some(SignerError::AuthorizationRequired),
        ..Faults::default()
    });
    flow.sign(&signer, &CancellationToken::new()).expect("sign");
    assert_eq!(
        flow.state(),
        &FlowState::Interrupted(InterruptReason::AuthorizationRequired)
    );
    flow.resume().expect("resume");
    flow.authorize(&signer).expect("authorize");
    flow.sign(&signer, &CancellationToken::new()).expect("sign");
    assert_eq!(flow.state(), &FlowState::Export);
}

#[test]
fn reauthorization_with_a_different_backend_is_refused() {
    let signer = TestSeedSigner::new().with_faults(Faults {
        interrupt_at: Some((1, InterruptReason::Disconnected)),
        ..Faults::default()
    });
    let mut flow = flow_at_signing(&signer, 2);
    flow.sign(&signer, &CancellationToken::new()).expect("sign");
    flow.resume().expect("resume");

    let other = TestSeedSigner::with_passphrase(b"another card");
    assert_eq!(
        flow.authorize(&other),
        Err(FlowError::Wallet(WalletError::BackendAccountMismatch))
    );
    assert_eq!(flow.state(), &FlowState::Authorizing);
    assert_eq!(
        flow.sign(&other, &CancellationToken::new()),
        Err(FlowError::InvalidTransition(FlowState::Authorizing))
    );
    flow.authorize(&signer).expect("original backend");
    flow.sign(&signer, &CancellationToken::new()).expect("sign");
    assert_eq!(flow.state(), &FlowState::Export);
}

#[test]
fn backend_refusal_rejects_the_flow() {
    let signer = TestSeedSigner::new();
    let mut flow = flow_at_signing(&signer, 3);
    signer.set_faults(Faults {
        fail_at: Some((1, ItemFailure::DeviceRejected)),
        ..Faults::default()
    });
    flow.sign(&signer, &CancellationToken::new()).expect("sign");
    assert_eq!(
        flow.state(),
        &FlowState::Rejected(Rejection::BackendRefused {
            id: 1,
            failure: ItemFailure::DeviceRejected
        })
    );
}

/// I06 probe: the Satochip backend classifies a mid-plan transport failure as
/// `ItemFailure::Internal` and reports `SignOutcome::Completed`. The rejection
/// dominates the verified progress, so the flow ends terminally even though one
/// signature already passed verification — unlike an interruption, there is no
/// resume; recovery is a fresh flow from re-import.
#[test]
fn internal_failure_after_a_verified_signature_rejects_the_flow_without_resume() {
    let signer = TestSeedSigner::new();
    let mut flow = flow_at_signing(&signer, 2);
    signer.set_faults(Faults {
        fail_at: Some((1, ItemFailure::Internal)),
        ..Faults::default()
    });
    flow.sign(&signer, &CancellationToken::new()).expect("sign");
    assert_eq!(
        flow.state(),
        &FlowState::Rejected(Rejection::BackendRefused {
            id: 1,
            failure: ItemFailure::Internal
        })
    );
    assert_eq!(
        verified_ids(&flow),
        [0],
        "the verified signature is kept for the record but cannot be exported from here"
    );
    assert!(matches!(
        flow.resume(),
        Err(FlowError::InvalidTransition(FlowState::Rejected(_)))
    ));
    flow.close();
    assert_eq!(flow.state(), &FlowState::Closed);

    // The only recovery is a fresh flow: full re-import, review and confirm.
    let mut fresh = flow_at_signing(&signer, 2);
    fresh
        .sign(&signer, &CancellationToken::new())
        .expect("sign");
    assert_eq!(fresh.state(), &FlowState::Export);
}

#[test]
fn cancellation_closes_the_flow_and_drops_late_results() {
    let signer = TestSeedSigner::new();
    let mut flow = flow_at_signing(&signer, 2);
    signer.set_faults(Faults {
        ignore_cancellation: true,
        ..Faults::default()
    });
    let cancel = CancellationToken::new();
    cancel.cancel();
    flow.sign(&signer, &cancel).expect("sign");
    assert_eq!(flow.state(), &FlowState::Closed);
    assert!(flow.verified_signatures().is_empty());
    assert_eq!(flow.discarded_results(), 2);
}

#[derive(Clone, Copy)]
enum Misbehavior {
    /// Signs a different message: valid DER that does not verify.
    WrongMessage,
    /// Delivers every result twice.
    Duplicate,
    /// Skips the last item but reports completion.
    SkipLast,
}

struct Misbehaving {
    inner: TestSeedSigner,
    mode: Misbehavior,
}

struct Repeat<'a>(&'a dyn SignProgressListener);

impl SignProgressListener for Repeat<'_> {
    fn on_item(&self, result: ItemResult) {
        self.0.on_item(result.clone());
        self.0.on_item(result);
    }
}

impl Signer for Misbehaving {
    fn capabilities(&self) -> Capabilities {
        self.inner.capabilities()
    }

    fn get_account(&self, path: &DerivationPath) -> Result<AccountInfo, SignerError> {
        self.inner.get_account(path)
    }

    fn sign(
        &self,
        plan: &SigningPlan,
        listener: &dyn SignProgressListener,
        cancel: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        match self.mode {
            Misbehavior::WrongMessage => {
                let mut items = plan.items().to_vec();
                for item in &mut items {
                    item.sighash[0] ^= 0xff;
                }
                let altered = SigningPlan::new(items).expect("plan");
                self.inner.sign(&altered, listener, cancel)
            }
            Misbehavior::Duplicate => self.inner.sign(plan, &Repeat(listener), cancel),
            Misbehavior::SkipLast => {
                let items = plan.items()[..plan.items().len() - 1].to_vec();
                let shorter = SigningPlan::new(items).expect("plan");
                self.inner.sign(&shorter, listener, cancel)
            }
        }
    }
}

fn run_misbehaving(mode: Misbehavior) -> Flow {
    let signer = Misbehaving {
        inner: TestSeedSigner::new(),
        mode,
    };
    let mut flow = flow_at_signing(&signer, 2);
    flow.sign(&signer, &CancellationToken::new()).expect("sign");
    flow
}

#[test]
fn signatures_that_do_not_verify_reject_the_flow() {
    let flow = run_misbehaving(Misbehavior::WrongMessage);
    assert_eq!(
        flow.state(),
        &FlowState::Rejected(Rejection::InvalidSignature { id: 0 })
    );
    assert!(flow.verified_signatures().is_empty());
}

#[test]
fn repeated_results_are_discarded() {
    let flow = run_misbehaving(Misbehavior::Duplicate);
    assert_eq!(flow.state(), &FlowState::Export);
    assert_eq!(flow.discarded_results(), 2);
}

#[test]
fn completion_without_every_signature_is_rejected() {
    let flow = run_misbehaving(Misbehavior::SkipLast);
    assert_eq!(
        flow.state(),
        &FlowState::Rejected(Rejection::MissingSignatures)
    );
}

#[test]
fn invalid_transitions_leave_state_unchanged() {
    let signer = TestSeedSigner::new();
    let wallet = current_wallet(&signer);
    let mut flow = Flow::new(wallet.clone());
    assert_eq!(
        flow.confirm(),
        Err(FlowError::InvalidTransition(FlowState::Import))
    );
    assert_eq!(
        flow.authorize(&signer),
        Err(FlowError::InvalidTransition(FlowState::Import))
    );
    assert_eq!(
        flow.resume(),
        Err(FlowError::InvalidTransition(FlowState::Import))
    );
    let psbt = wallet_psbt_bytes(&wallet, 1);
    flow.import(&psbt).expect("import");
    assert_eq!(
        flow.import(&psbt),
        Err(FlowError::InvalidTransition(FlowState::Review))
    );
    assert_eq!(
        flow.sign(&signer, &CancellationToken::new()),
        Err(FlowError::InvalidTransition(FlowState::Review))
    );
    assert_eq!(flow.state(), &FlowState::Review);
    flow.close();
    assert_eq!(flow.state(), &FlowState::Closed);
}

#[test]
fn import_rejection_and_empty_plans() {
    let signer = TestSeedSigner::new();
    let wallet = current_wallet(&signer);
    let mut flow = Flow::new(wallet.clone());
    flow.reject_import("not a PSBT".into()).expect("reject");
    assert_eq!(
        flow.state(),
        &FlowState::Rejected(Rejection::InvalidTransaction("not a PSBT".into()))
    );

    let other = TestSeedSigner::with_passphrase(b"another wallet");
    let mut flow = Flow::new(wallet.clone());
    flow.import(&wallet_psbt_bytes(&current_wallet(&other), 2))
        .expect("import");
    assert_eq!(
        flow.state(),
        &FlowState::Rejected(Rejection::Transaction(TransactionRejection::NotOwned))
    );
    assert!(flow.transaction().is_none());

    let mut flow = Flow::new(wallet.clone());
    flow.import(b"not a PSBT").expect("import");
    assert!(matches!(
        flow.state(),
        FlowState::Rejected(Rejection::Transaction(TransactionRejection::Malformed(_)))
    ));

    let mut flow = Flow::new(wallet.clone());
    flow.import(&wallet_psbt_bytes(&wallet, 2)).expect("import");
    let items = flow.transaction().expect("reviewed").plan().items();
    assert_eq!(items[1].id, 1);
    assert_eq!(items[1].path.to_string(), "m/84h/1h/0h/1/1");
    assert_eq!(
        items[1].expected_public_key,
        wallet.public_key(Chain::Change, 1).expect("key")
    );
}

struct ChainCodeFlippedSigner(TestSeedSigner);

impl Signer for ChainCodeFlippedSigner {
    fn capabilities(&self) -> Capabilities {
        self.0.capabilities()
    }

    fn get_account(&self, path: &DerivationPath) -> Result<AccountInfo, SignerError> {
        let mut account = self.0.get_account(path)?;
        account.chain_code[0] ^= 0x01;
        Ok(account)
    }

    fn sign(
        &self,
        _: &SigningPlan,
        _: &dyn SignProgressListener,
        _: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        panic!("signing must not start after chain-code mismatch");
    }
}

#[test]
fn review_first_confirm_binds_plan_and_cancel_authorization_returns_to_review() {
    use oms_core::{AccountType, CurrentWallet, Network};

    let seed = TestSeedSigner::new();
    let reference = current_wallet(&seed);
    let exported = reference.export_account().expect("export");
    let mfp = exported
        .fingerprint
        .iter()
        .map(|b| format!("{b:02X}"))
        .collect::<String>();
    let public_wallet = CurrentWallet::from_public_account(
        Network::Signet,
        AccountType::P2wpkh,
        &exported.origin,
        &mfp,
        &exported.xpub,
        None,
    )
    .expect("single-sig public account");

    let mut flow = Flow::new(public_wallet.clone());
    flow.import(&wallet_psbt_bytes(&public_wallet, 2))
        .expect("offline review succeeds without signer");
    assert_eq!(flow.state(), &FlowState::Review);
    assert!(flow.signing_plan().is_none());
    assert_eq!(
        flow.authorize(&seed),
        Err(FlowError::InvalidTransition(FlowState::Review))
    );

    flow.confirm().expect("confirm binds signing plan");
    assert_eq!(flow.state(), &FlowState::Authorizing);
    assert_eq!(
        flow.signing_plan().expect("locked signing plan"),
        flow.transaction().expect("reviewed").plan()
    );

    flow.cancel_authorization()
        .expect("cancel before signing returns to review");
    assert_eq!(flow.state(), &FlowState::Review);
    assert!(flow.signing_plan().is_none());

    flow.confirm().expect("re-confirm binds plan");
    let duress = ChainCodeFlippedSigner(TestSeedSigner::new());
    assert_eq!(
        flow.authorize(&duress),
        Err(FlowError::Wallet(WalletError::BackendAccountMismatch))
    );
    assert_eq!(flow.state(), &FlowState::Authorizing);
    assert!(flow.verified_signatures().is_empty());

    flow.authorize(&seed).expect("matching backend");
    flow.sign(&seed, &CancellationToken::new()).expect("sign");
    assert_eq!(flow.state(), &FlowState::Export);
    assert!(flow.signing_plan().is_none());
    assert!(!flow.signed_psbt().expect("export").is_empty());
}

#[test]
fn public_p2wsh_multisig_reviews_offline_and_blocks_cancel_after_partial_interrupt() {
    use oms_core::{AccountType, CurrentWallet, Network};

    let core_json: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/psbt/multisig-core.json"
    ))
    .expect("multisig-core.json");
    let sparrow_json: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/psbt/multisig-sparrow.json"
    ))
    .expect("multisig-sparrow.json");
    let case = core_json["cases"]
        .as_array()
        .expect("cases")
        .iter()
        .find(|c| c["type"] == "p2wsh")
        .expect("p2wsh case");
    let export = sparrow_json["cases"]
        .as_array()
        .expect("sparrow cases")
        .iter()
        .find(|c| c["type"] == "p2wsh")
        .expect("p2wsh sparrow case");

    let seed = TestSeedSigner::new();
    let fp = oms_core::read_master_fingerprint(&seed).expect("fp");
    let live = CurrentWallet::establish_typed(&seed, fp, Network::Regtest, 0, AccountType::P2wsh)
        .expect("p2wsh");
    let exported = live.export_account().expect("export");
    let mfp = exported
        .fingerprint
        .iter()
        .map(|b| format!("{b:02X}"))
        .collect::<String>();
    let public_multisig = CurrentWallet::from_public_account(
        Network::Regtest,
        AccountType::P2wsh,
        &exported.origin,
        &mfp,
        &exported.xpub,
        Some(export["policy"].as_str().expect("policy")),
    )
    .expect("confirmed public multisig");

    let psbt: bitcoin::Psbt = case["psbt"].as_str().expect("psbt").parse().expect("psbt");
    let mut flow = Flow::new(public_multisig);
    flow.import(&psbt.serialize())
        .expect("offline p2wsh review");
    assert_eq!(flow.state(), &FlowState::Review);
    assert!(flow.signing_plan().is_none());

    let failing = TestSeedSigner::new().with_faults(Faults {
        interrupt_at: Some((1, InterruptReason::Disconnected)),
        ..Faults::default()
    });
    flow.confirm().expect("confirm");
    assert!(flow.signing_plan().is_some());
    flow.authorize(&failing).expect("authorize");
    flow.sign(&failing, &CancellationToken::new())
        .expect("interrupt after first input");
    assert!(matches!(
        flow.state(),
        FlowState::Interrupted(InterruptReason::Disconnected)
    ));
    assert_eq!(verified_ids(&flow), [0]);
    assert!(matches!(
        flow.cancel_authorization(),
        Err(FlowError::InvalidTransition(_))
    ));

    flow.resume().expect("resume");
    assert!(matches!(
        flow.cancel_authorization(),
        Err(FlowError::InvalidTransition(FlowState::Authorizing))
    ));
    flow.authorize(&seed).expect("re-authorize");
    flow.sign(&seed, &CancellationToken::new()).expect("finish");
    assert_eq!(flow.state(), &FlowState::Export);
    assert!(flow.signing_plan().is_none());
}

#[test]
fn public_single_sig_profiles_review_offline_reject_mismatch_and_sign_all_types() {
    use oms_core::{AccountType, CurrentWallet, Network};

    let cases: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/psbt/single-sig-core.json"
    ))
    .expect("single-sig-core.json");
    let seed = TestSeedSigner::new();
    let wrong_seed = TestSeedSigner::from_word_indices(&[0; 12], b"wrong");
    let fp = oms_core::read_master_fingerprint(&seed).expect("fp");

    for (kind, label) in [
        (AccountType::P2pkh, "p2pkh"),
        (AccountType::P2shP2wpkh, "p2sh-p2wpkh"),
        (AccountType::P2wpkh, "p2wpkh"),
        (AccountType::P2tr, "p2tr"),
    ] {
        let live = CurrentWallet::establish_typed(&seed, fp, Network::Signet, 0, kind)
            .expect("live wallet");
        let exported = live.export_account().expect("export");
        let mfp = exported
            .fingerprint
            .iter()
            .map(|b| format!("{b:02X}"))
            .collect::<String>();
        let public_wallet = CurrentWallet::from_public_account(
            Network::Signet,
            kind,
            &exported.origin,
            &mfp,
            &exported.xpub,
            None,
        )
        .expect("public single-sig account");
        let case = cases["cases"]
            .as_array()
            .expect("cases")
            .iter()
            .find(|c| c["type"] == label)
            .expect("fixture case");
        let psbt: bitcoin::Psbt = case["psbt"].as_str().expect("psbt").parse().expect("psbt");

        let mut flow = Flow::new(public_wallet);
        flow.import(&psbt.serialize()).expect("offline review");
        assert_eq!(flow.state(), &FlowState::Review);
        flow.confirm().expect("confirm plan");
        assert_eq!(flow.state(), &FlowState::Authorizing);

        if let Ok(wrong) = &wrong_seed {
            let err = flow.authorize(wrong).unwrap_err();
            assert!(matches!(
                err,
                FlowError::Wallet(
                    WalletError::FingerprintMismatch | WalletError::BackendAccountMismatch
                )
            ));
            assert_eq!(flow.state(), &FlowState::Authorizing);
            assert!(flow.verified_signatures().is_empty());
        }

        flow.authorize(&seed).expect("matching seed");
        flow.sign(&seed, &CancellationToken::new())
            .expect("sign single-sig");
        assert_eq!(flow.state(), &FlowState::Export);
        assert!(!flow.signed_psbt().expect("export").is_empty());
    }
}
