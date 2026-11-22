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
        let entry = SeedEntry::new();
        for index in oms_signer_seed_testing::TEST_WORD_INDICES {
            entry.push_word(index).unwrap();
        }
        entry.finish_words().unwrap();
        let fp = entry.choose_passphrase(vec![]).unwrap();
        entry.confirm(fp, AppNetwork::Bitcoin, 0).unwrap()
    };

    // 1. Strict policy rejects multi-input SegWit v0 without non_witness_utxo.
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

    // 2. Compatible mode marks fee_verified = false and includes warning; signing records txid.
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
    compat_tx
        .sign(compat_tx.revision, Box::new(Observer(events)))
        .unwrap();
    assert!(compat_tx.signed_psbt().is_ok());

    // 3. Same session rejects re-importing the same unverified txid.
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

    // 4. Fresh session starts with an empty guard (stateless across sessions).
    let fresh_wallet = open_session();
    let fresh_tx = fresh_wallet
        .clone()
        .import_transaction_with_policy(psbt_bytes, false, false)
        .unwrap();
    assert!(!fresh_tx.review().unwrap().fee_verified);
    fresh_wallet.end_session();
}

#[test]
fn seed_on_demand_profile_reviews_offline_retries_mismatch_and_burns_seed_after_export() {
    use crate::{ImportStep, SessionError, WalletSession};

    let entry = SeedEntry::new();
    for index in oms_signer_seed_testing::TEST_WORD_INDICES {
        entry.push_word(index).unwrap();
    }
    entry.finish_words().unwrap();
    let fp = entry.choose_passphrase(vec![]).unwrap();
    let original = entry.confirm(fp, AppNetwork::Signet, 0).unwrap();
    assert_eq!(original.has_active_seed(), Ok(true));

    let single_cases: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/psbt/single-sig-core.json"
    ))
    .unwrap();
    let multisig_core: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/psbt/multisig-core.json"
    ))
    .unwrap();
    let multisig_sparrow: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/psbt/multisig-sparrow.json"
    ))
    .unwrap();

    for (kind, label) in [
        (crate::AccountType::P2pkh, "p2pkh"),
        (crate::AccountType::P2shP2wpkh, "p2sh-p2wpkh"),
        (crate::AccountType::P2wpkh, "p2wpkh"),
        (crate::AccountType::P2tr, "p2tr"),
    ] {
        original.change_account_type(0, kind).unwrap();
        let profile = original.confirmed_profile_account().unwrap();
        let psbt_bytes = single_cases["cases"]
            .as_array()
            .unwrap()
            .iter()
            .find(|v| v["type"] == label)
            .unwrap()["psbt"]
            .as_str()
            .unwrap()
            .as_bytes()
            .to_vec();

        let wallet = WalletSession::open_seed_profile(profile).unwrap();
        assert_eq!(wallet.has_active_seed(), Ok(false));
        assert_eq!(wallet.change_account(1), Err(SessionError::InvalidState));

        let tx = wallet.clone().import_transaction(psbt_bytes).unwrap();
        let review = tx.review().unwrap();
        assert_eq!(
            tx.confirm(review.transaction_id).unwrap().state,
            SignState::Authorizing
        );
        assert_eq!(
            tx.cancel_authorization(review.transaction_id)
                .unwrap()
                .state,
            SignState::Review
        );
        assert_eq!(
            tx.confirm(review.transaction_id).unwrap().state,
            SignState::Authorizing
        );

        // Wrong mnemonic (valid checksum, different seed) rejects with WalletAccountMismatch and holds no seed.
        let other_vectors: serde_json::Value = serde_json::from_str(include_str!(
            "../../../../test-vectors/psbt/seedsigner.json"
        ))
        .unwrap();
        let wrong_entry = SeedEntry::new();
        for w in other_vectors["wallets"]["two_input_seed"]["word_indices"]
            .as_array()
            .unwrap()
        {
            wrong_entry.push_word(w.as_u64().unwrap() as u16).unwrap();
        }
        wrong_entry.finish_words().unwrap();
        assert_eq!(
            tx.sign_with_seed(
                review.transaction_id,
                wrong_entry.clone(),
                vec![],
                Box::new(Observer(Arc::new(Mutex::new(vec![])))),
            ),
            Err(SessionError::WalletAccountMismatch)
        );
        assert_eq!(wallet.has_active_seed(), Ok(false));
        assert_eq!(tx.status().unwrap().state, SignState::Authorizing);
        assert_eq!(wrong_entry.step(), Ok(ImportStep::Passphrase));
        wrong_entry.end_import();

        // Right mnemonic + wrong passphrase rejects while retaining entered words for retry.
        let retry_entry = SeedEntry::new();
        for index in oms_signer_seed_testing::TEST_WORD_INDICES {
            retry_entry.push_word(index).unwrap();
        }
        retry_entry.finish_words().unwrap();
        assert_eq!(
            tx.sign_with_seed(
                review.transaction_id,
                retry_entry.clone(),
                b"wrong-passphrase".to_vec(),
                Box::new(Observer(Arc::new(Mutex::new(vec![])))),
            ),
            Err(SessionError::WalletAccountMismatch)
        );
        assert_eq!(wallet.has_active_seed(), Ok(false));
        assert_eq!(tx.status().unwrap().state, SignState::Authorizing);
        assert_eq!(retry_entry.step(), Ok(ImportStep::Passphrase));
        assert_eq!(retry_entry.word_count(), Ok(12));

        // Retry with right passphrase on the same SeedEntry succeeds and burns seed + entry.
        let events = Arc::new(Mutex::new(vec![]));
        let snapshot = tx
            .sign_with_seed(
                review.transaction_id,
                retry_entry.clone(),
                vec![],
                Box::new(Observer(events.clone())),
            )
            .unwrap();
        assert_eq!(snapshot.state, SignState::Export);
        assert_eq!(snapshot.progress.completed, snapshot.progress.total);
        assert!(!events.lock().unwrap().is_empty());
        assert!(!tx.signed_psbt().unwrap().is_empty());
        assert_eq!(wallet.has_active_seed(), Ok(false));
        assert_eq!(retry_entry.step(), Ok(ImportStep::Ended));
        assert_eq!(retry_entry.word_count(), Ok(0));

        wallet.end_session();
        assert_eq!(wallet.has_active_seed(), Err(SessionError::SessionEnded));
    }
    original.end_session();

    // P2WSH multisig SeedOnDemand profile (using regtest test vectors).
    let ms_case = multisig_core["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|c| c["type"] == "p2wsh")
        .unwrap();
    let ms_export = multisig_sparrow["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|c| c["type"] == "p2wsh")
        .unwrap();
    let ms_entry = SeedEntry::new();
    for index in oms_signer_seed_testing::TEST_WORD_INDICES {
        ms_entry.push_word(index).unwrap();
    }
    ms_entry.finish_words().unwrap();
    let ms_fp = ms_entry.choose_passphrase(vec![]).unwrap();
    let ms_live = ms_entry
        .confirm_with_type(ms_fp, AppNetwork::Signet, 0, crate::AccountType::P2wsh)
        .unwrap();
    let ms_account_export = ms_live.export_account().unwrap();
    let ms_profile = crate::PublicWalletAccount {
        network: AppNetwork::Signet,
        account_type: crate::AccountType::P2wsh,
        derivation_path: ms_account_export.origin,
        master_fingerprint: ms_account_export
            .fingerprint
            .iter()
            .map(|b| format!("{b:02X}"))
            .collect(),
        account_xpub: ms_account_export.xpub,
        multisig_descriptor: Some(ms_export["policy"].as_str().unwrap().to_owned()),
    };
    ms_live.end_session();

    let ms_wallet = WalletSession::open_seed_profile(ms_profile).unwrap();
    assert_eq!(ms_wallet.has_active_seed(), Ok(false));
    let ms_tx = ms_wallet
        .clone()
        .import_transaction(ms_case["psbt"].as_str().unwrap().as_bytes().to_vec())
        .unwrap();
    let ms_review = ms_tx.review().unwrap();
    ms_tx.confirm(ms_review.transaction_id).unwrap();

    // Stateless `sign()` must be rejected on SeedOnDemand profiles.
    assert_eq!(
        ms_tx.sign(
            ms_review.transaction_id,
            Box::new(Observer(Arc::new(Mutex::new(vec![]))))
        ),
        Err(SessionError::InvalidState)
    );

    let ms_seed_entry = SeedEntry::new();
    for index in oms_signer_seed_testing::TEST_WORD_INDICES {
        ms_seed_entry.push_word(index).unwrap();
    }
    ms_seed_entry.finish_words().unwrap();
    let ms_snap = ms_tx
        .sign_with_seed(
            ms_review.transaction_id,
            ms_seed_entry.clone(),
            vec![],
            Box::new(Observer(Arc::new(Mutex::new(vec![])))),
        )
        .unwrap();
    assert_eq!(ms_snap.state, SignState::Export);
    assert!(!ms_tx.signed_psbt().unwrap().is_empty());
    assert_eq!(ms_wallet.has_active_seed(), Ok(false));
    assert_eq!(ms_seed_entry.step(), Ok(ImportStep::Ended));
    assert_eq!(ms_seed_entry.word_count(), Ok(0));
    ms_wallet.end_session();
}
