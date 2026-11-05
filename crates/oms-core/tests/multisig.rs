//! Policy and PSBT checks against independent Core 31.1 regtest fixtures (A-125).
use bitcoin::Psbt;
use miniscript::descriptor::checksum::desc_checksum;
use oms_core::{
    AccountType, Chain, CurrentWallet, Flow, FlowState, Network, Rejection, TransactionRejection,
    WalletError, read_master_fingerprint,
};
use oms_signer_api::CancellationToken;
use oms_signer_seed_testing::TestSeedSigner;
use serde_json::Value;

fn cases() -> Vec<Value> {
    serde_json::from_str::<Value>(include_str!(
        "../../../test-vectors/psbt/multisig-core.json"
    ))
    .expect("valid test fixture or successful operation")["cases"]
        .as_array()
        .expect("valid test fixture or successful operation")
        .clone()
}

fn text<'a>(case: &'a Value, key: &str) -> &'a str {
    case[key].as_str().expect("string field in Core vector")
}

fn local_account(case: &Value, signer: &TestSeedSigner, network: Network) -> CurrentWallet {
    let kind = match text(case, "type") {
        "p2sh-multisig" => AccountType::P2shMultisig,
        "p2sh-p2wsh" => AccountType::P2shP2wsh,
        "p2wsh" => AccountType::P2wsh,
        _ => unreachable!(),
    };
    CurrentWallet::establish_typed(
        signer,
        read_master_fingerprint(signer).expect("test signer fingerprint"),
        network,
        case["account"]
            .as_u64()
            .expect("valid test fixture or successful operation") as u32,
        kind,
    )
    .expect("valid test fixture or successful operation")
}

fn check_rejection(wallet: &CurrentWallet, psbt: &Psbt, expected: &str) {
    let mut flow = Flow::new(wallet.clone());
    flow.import(&psbt.serialize())
        .expect("valid test fixture or successful operation");
    match flow.state() {
        FlowState::Rejected(Rejection::Transaction(reason)) => assert_eq!(reason.code(), expected),
        state => panic!("expected {expected}, got {state:?}"),
    }
}

#[test]
fn matched_and_confirmed_policies_derive_core_addresses_and_sign_only_locally() {
    let signer = TestSeedSigner::new();
    let sparrow: Value = serde_json::from_str(include_str!(
        "../../../test-vectors/psbt/multisig-sparrow.json"
    ))
    .expect("Sparrow vector JSON");
    let exports = sparrow["cases"].as_array().expect("Sparrow cases");
    let cases = cases();
    assert_eq!(exports.len(), cases.len());
    for (case, export) in cases.into_iter().zip(exports) {
        let mut wallet = local_account(&case, &signer, Network::Regtest);
        let psbt: Psbt = text(&case, "psbt")
            .parse()
            .expect("valid test fixture or successful operation");
        assert_eq!(
            wallet
                .export_account()
                .expect("valid test fixture or successful operation")
                .text,
            text(&case, "cosigner")
        );
        assert_eq!(
            wallet.address(Chain::Receive, 0),
            Err(WalletError::PolicyRequired)
        );
        let preview = wallet
            .preview_multisig(text(&case, "paired"))
            .expect("valid test fixture or successful operation");
        assert_eq!(
            preview,
            wallet
                .preview_multisig(text(&case, "policy"))
                .expect("valid test fixture or successful operation")
        );
        check_rejection(&wallet, &psbt, "policy_required");
        wallet
            .confirm_multisig(text(export, "policy"))
            .expect("valid test fixture or successful operation");

        for (label, chain) in [("receive", Chain::Receive), ("change", Chain::Change)] {
            for (index, address) in case[label]
                .as_array()
                .expect("valid test fixture or successful operation")
                .iter()
                .enumerate()
            {
                assert_eq!(
                    wallet
                        .address(chain, index as u32)
                        .expect("valid test fixture or successful operation")
                        .to_string(),
                    address
                        .as_str()
                        .expect("valid test fixture or successful operation")
                );
            }
        }
        for (label, chain) in [("receive", Chain::Receive), ("change", Chain::Change)] {
            assert_eq!(
                wallet
                    .address(chain, 0)
                    .expect("Sparrow address")
                    .to_string(),
                text(export, label)
            );
        }
        let mut flow = Flow::new(wallet.clone());
        flow.import(&psbt.serialize())
            .expect("valid test fixture or successful operation");
        let review = flow
            .transaction()
            .expect("valid test fixture or successful operation")
            .review();
        assert_eq!(
            review.change()[0].address,
            case["change"][0]
                .as_str()
                .expect("valid test fixture or successful operation")
        );
        assert_eq!(review.signed_inputs(), [0, 1]);
        assert_eq!(
            review
                .multisig_threshold()
                .expect("valid test fixture or successful operation") as u64,
            case["threshold"]
                .as_u64()
                .expect("valid test fixture or successful operation")
        );
        assert_eq!(
            review.threshold_met_after_signing(),
            if matches!(text(&case, "mode"), "others-first") || case["threshold"] == 1 {
                2
            } else {
                0
            }
        );

        flow.confirm()
            .expect("valid test fixture or successful operation");
        flow.authorize(&signer)
            .expect("valid test fixture or successful operation");
        flow.sign(&signer, &CancellationToken::new())
            .expect("valid test fixture or successful operation");
        let signed = Psbt::deserialize(
            &flow
                .signed_psbt()
                .expect("valid test fixture or successful operation"),
        )
        .expect("valid test fixture or successful operation");
        assert_eq!(
            signed,
            text(&case, "signed")
                .parse::<Psbt>()
                .expect("valid test fixture or successful operation")
        );
        check_rejection(&wallet, &signed, "no_signable_inputs");
    }
}

fn checked(body: &str) -> String {
    format!(
        "{body}#{}",
        desc_checksum(body).expect("ASCII descriptor body")
    )
}

#[test]
fn rejects_untrusted_or_unsupported_configurations() {
    let cases = cases();
    let case = &cases[0];
    let signer = TestSeedSigner::new();
    let mut wallet = local_account(case, &signer, Network::Regtest);
    let valid = text(case, "policy");
    let (body, _) = valid
        .split_once('#')
        .expect("valid test fixture or successful operation");
    let keys: Vec<_> = body
        .split_once(',')
        .expect("valid test fixture or successful operation")
        .1
        .trim_end_matches(')')
        .split(',')
        .collect();
    let duplicate = format!("sh(sortedmulti(2,{0},{0}))", keys[0]);
    let too_many = format!(
        "sh(sortedmulti(2,{0},{1},{2},{0},{1},{2}))",
        keys[0], keys[1], keys[2]
    );
    let missing_local = format!("sh(sortedmulti(2,{},{}))", keys[1], keys[2]);
    for invalid in [
        body.to_owned(),
        format!("{body}#aaaaaaaa"),
        checked(&duplicate),
        checked(&too_many),
        checked(&missing_local),
        checked(&body.replace("sortedmulti(2", "sortedmulti(0")),
        checked(&body.replace("sortedmulti(2", "sortedmulti(4")),
        checked(&body.replace("sortedmulti", "multi")),
        checked(&body.replace("/<0;1>/*", "/<1;0>/*")),
        checked(&body.replace("/<0;1>/*", "/<0;1>/*h")),
        checked(&body.replace("[73c5da0a", "[11111111")),
        checked(&body.replace("/45h]", "/46h]")),
        checked(&body.replace("tpub", "tprv")),
        format!("{valid}{}", " ".repeat(2048)),
        text(&cases[1], "policy").into(),
    ] {
        assert!(wallet.preview_multisig(&invalid).is_err(), "{invalid}");
    }
    assert!(
        local_account(case, &signer, Network::Bitcoin)
            .preview_multisig(valid)
            .is_err()
    );
    wallet
        .confirm_multisig(valid)
        .expect("valid test fixture or successful operation");
    let mut old_flow = Flow::new(wallet.clone());
    let altered = checked(&body.replace("sortedmulti(2", "sortedmulti(1"));
    let candidate = wallet
        .preview_multisig(&altered)
        .expect("valid test fixture or successful operation");
    let psbt: Psbt = text(case, "psbt")
        .parse()
        .expect("valid test fixture or successful operation");
    old_flow
        .import(&psbt.serialize())
        .expect("valid test fixture or successful operation");
    wallet
        .confirm_multisig(&candidate)
        .expect("valid test fixture or successful operation");
    check_rejection(&wallet, &psbt, "forged_claim");
    assert_ne!(old_flow.wallet(), &wallet);
}

#[test]
fn refuses_mutated_multisig_scripts_utxos_signatures_and_change() {
    let signer = TestSeedSigner::new();
    for (case, expected) in
        cases()
            .into_iter()
            .take(3)
            .zip(["missing_utxo", "unexpected_script", "unexpected_script"])
    {
        let mut wallet = local_account(&case, &signer, Network::Regtest);
        wallet
            .confirm_multisig(text(&case, "policy"))
            .expect("valid test fixture or successful operation");
        let mut psbt: Psbt = text(&case, "psbt")
            .parse()
            .expect("valid test fixture or successful operation");
        for input in &mut psbt.inputs {
            input.partial_sigs.clear();
        }
        let mut modified = psbt.clone();
        if wallet.account_type() == AccountType::P2shMultisig {
            modified.inputs[0].witness_utxo =
                modified.inputs[0].non_witness_utxo.as_ref().map(|tx| {
                    tx.output[modified.unsigned_tx.input[0].previous_output.vout as usize].clone()
                });
            modified.inputs[0].non_witness_utxo = None;
        } else {
            modified.inputs[0].witness_script = Some(bitcoin::ScriptBuf::new());
        }
        check_rejection(&wallet, &modified, expected);

        let mut modified = psbt.clone();
        modified.inputs[0].final_script_sig = Some(bitcoin::ScriptBuf::new());
        check_rejection(&wallet, &modified, "already_finalized");

        let mut modified = psbt.clone();
        let changed_output = modified.unsigned_tx.output[0].script_pubkey.clone();
        modified.unsigned_tx.output[1].script_pubkey = changed_output;
        check_rejection(&wallet, &modified, "forged_claim");

        let mut modified: Psbt = text(&case, "signed")
            .parse()
            .expect("valid test fixture or successful operation");
        modified.unsigned_tx.lock_time = bitcoin::absolute::LockTime::from_consensus(1);
        check_rejection(&wallet, &modified, "invalid_partial_signature");

        let mut modified = psbt.clone();
        modified.outputs[1].bip32_derivation.clear();
        let review = oms_core::review_psbt(&wallet, &modified.serialize())
            .expect("valid test fixture or successful operation");
        assert!(review.change().is_empty());
        assert_eq!(review.payments().len(), 2);
    }
}

#[test]
fn unverified_native_multisig_requires_opt_in_and_shows_all_outputs() {
    let case = &cases()[2];
    let signer = TestSeedSigner::new();
    let wallet = local_account(case, &signer, Network::Regtest);
    let psbt: Psbt = text(case, "psbt").parse().expect("native multisig vector");
    check_rejection(&wallet, &psbt, "policy_required");

    let mut flow = Flow::new(wallet.clone());
    flow.import_unverified_multisig(&psbt.serialize())
        .expect("import");
    let transaction = flow.transaction().expect("review after opt-in");
    assert_eq!(transaction.review().signed_inputs(), [0, 1]);
    assert!(transaction.review().change().is_empty());
    assert_eq!(transaction.review().payments().len(), psbt.outputs.len());
    let hinted = transaction
        .review()
        .payments()
        .iter()
        .filter(|p| p.suspected_change)
        .count();
    assert_eq!(hinted, 1, "the Core vector has one change output");
    let mut no_hints = psbt.clone();
    for output in &mut no_hints.outputs {
        output.bip32_derivation.clear();
    }
    let mut hint_flow = Flow::new(wallet.clone());
    hint_flow
        .import_unverified_multisig(&no_hints.serialize())
        .expect("import without hints");
    assert!(
        hint_flow
            .transaction()
            .expect("review")
            .review()
            .payments()
            .iter()
            .all(|p| !p.suspected_change)
    );
    let mut wrong_script = psbt.clone();
    for output in &mut wrong_script.outputs {
        output.witness_script = Some(bitcoin::ScriptBuf::new());
    }
    let mut hint_flow = Flow::new(wallet.clone());
    hint_flow
        .import_unverified_multisig(&wrong_script.serialize())
        .expect("untrusted output hints");
    assert!(
        hint_flow
            .transaction()
            .expect("review")
            .review()
            .payments()
            .iter()
            .all(|p| !p.suspected_change)
    );
    flow.confirm().expect("confirm");
    flow.authorize(&signer).expect("authorize local account");
    flow.sign(&signer, &CancellationToken::new()).expect("sign");
    assert_eq!(
        Psbt::deserialize(&flow.signed_psbt().expect("export")).expect("signed PSBT"),
        text(case, "signed")
            .parse::<Psbt>()
            .expect("Core vector result")
    );

    let mut tampered = psbt;
    tampered.inputs[0].witness_script = Some(bitcoin::ScriptBuf::new());
    let mut flow = Flow::new(wallet);
    flow.import_unverified_multisig(&tampered.serialize())
        .expect("import");
    assert!(matches!(
        flow.state(),
        FlowState::Rejected(Rejection::Transaction(
            TransactionRejection::UnexpectedScript { .. }
        ))
    ));
}
