use bitcoin::hashes::Hash;
use oms_core::{AccountType, Chain, CurrentWallet, Network, read_master_fingerprint};
use oms_signer_seed_testing::TestSeedSigner;

#[test]
fn bip86_official_first_receive() {
    let signer = TestSeedSigner::new();
    let wallet = CurrentWallet::establish_typed(
        &signer,
        read_master_fingerprint(&signer).expect("public fixture or successful test operation"),
        Network::Bitcoin,
        0,
        AccountType::P2tr,
    )
    .expect("public fixture or successful test operation");
    assert_eq!(
        wallet
            .address(Chain::Receive, 0)
            .expect("public fixture or successful test operation")
            .to_string(),
        "bc1p5cyxnuxmeuwuvkwfem96lqzszd02n6xdcjrs20cac6yqjjwudpxqkedrcr"
    );
    assert_eq!(wallet.account_path().to_string(), "m/86h/0h/0h");
}

fn kind(text: &str) -> AccountType {
    match text {
        "p2pkh" => AccountType::P2pkh,
        "p2sh-p2wpkh" => AccountType::P2shP2wpkh,
        "p2wpkh" => AccountType::P2wpkh,
        "p2tr" => AccountType::P2tr,
        _ => panic!("fixture type"),
    }
}
fn fixture() -> serde_json::Value {
    serde_json::from_str(include_str!(
        "../../../test-vectors/psbt/single-sig-core.json"
    ))
    .expect("public fixture or successful test operation")
}
fn wallet(kind: AccountType) -> CurrentWallet {
    let signer = TestSeedSigner::new();
    CurrentWallet::establish_typed(
        &signer,
        read_master_fingerprint(&signer).expect("public fixture or successful test operation"),
        Network::Regtest,
        0,
        kind,
    )
    .expect("public fixture or successful test operation")
}
fn cases() -> Vec<(AccountType, bitcoin::Psbt)> {
    fixture()["cases"]
        .as_array()
        .expect("public fixture or successful test operation")
        .iter()
        .filter(|v| v["mixed"] != true)
        .map(|v| {
            (
                kind(
                    v["type"]
                        .as_str()
                        .expect("public fixture or successful test operation"),
                ),
                v["psbt"]
                    .as_str()
                    .expect("public fixture or successful test operation")
                    .parse()
                    .expect("public fixture or successful test operation"),
            )
        })
        .collect()
}

#[test]
fn external_account_and_address_matrix() {
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/bip/single-sig-accounts.json"
    ))
    .expect("public fixture or successful test operation");
    for case in vectors["cases"]
        .as_array()
        .expect("public fixture or successful test operation")
    {
        let kind = match case["purpose"]
            .as_u64()
            .expect("public fixture or successful test operation")
        {
            44 => AccountType::P2pkh,
            49 => AccountType::P2shP2wpkh,
            84 => AccountType::P2wpkh,
            86 => AccountType::P2tr,
            _ => unreachable!(),
        };
        let signer = TestSeedSigner::new();
        let wallet = CurrentWallet::establish_typed(
            &signer,
            read_master_fingerprint(&signer).expect("public fixture or successful test operation"),
            if case["network"] == "bitcoin" {
                Network::Bitcoin
            } else {
                Network::Signet
            },
            case["account"]
                .as_u64()
                .expect("public fixture or successful test operation") as u32,
            kind,
        )
        .expect("public fixture or successful test operation");
        let export = wallet
            .export_account()
            .expect("public fixture or successful test operation");
        assert_eq!(
            export.text,
            case["text_qr"]
                .as_str()
                .expect("public fixture or successful test operation")
        );
        assert_eq!(export.depth, 3);
        assert_eq!(export.account_type, kind);
        assert_eq!(
            hex::encode(export.public_key),
            case["public_key"]
                .as_str()
                .expect("public fixture or successful test operation")
        );
        assert_eq!(
            hex::encode(export.chain_code),
            case["chain_code"]
                .as_str()
                .expect("public fixture or successful test operation")
        );
        for (chain, name) in [(Chain::Receive, "receive"), (Chain::Change, "change")] {
            for (index, expected) in case[name]
                .as_array()
                .expect("public fixture or successful test operation")
                .iter()
                .enumerate()
            {
                assert_eq!(
                    wallet
                        .address(chain, index as u32)
                        .expect("public fixture or successful test operation")
                        .to_string(),
                    expected
                        .as_str()
                        .expect("public fixture or successful test operation")
                );
            }
        }
    }
}

#[test]
fn every_core_fixture_signs_and_resumes() {
    use oms_core::{Flow, FlowState};
    use oms_signer_api::{CancellationToken, InterruptReason};
    use oms_signer_seed_testing::Faults;
    for (kind, psbt) in cases() {
        let signer = TestSeedSigner::new();
        let mut flow = Flow::new(wallet(kind));
        flow.import(&psbt.serialize())
            .expect("public fixture or successful test operation");
        assert!(
            !flow
                .transaction()
                .expect("public fixture or successful test operation")
                .review()
                .change()
                .is_empty()
        );
        flow.confirm()
            .expect("public fixture or successful test operation");
        flow.authorize(&signer)
            .expect("public fixture or successful test operation");
        if psbt.inputs.len() > 1 {
            signer.set_faults(Faults {
                interrupt_at: Some((1, InterruptReason::Disconnected)),
                ..Default::default()
            });
        }
        flow.sign(&signer, &CancellationToken::new())
            .expect("public fixture or successful test operation");
        if psbt.inputs.len() > 1 {
            assert_eq!(
                flow.state(),
                &FlowState::Interrupted(InterruptReason::Disconnected)
            );
            assert_eq!(flow.verified_signatures().len(), 1);
            flow.resume()
                .expect("public fixture or successful test operation");
            flow.authorize(&signer)
                .expect("public fixture or successful test operation");
            flow.sign(&signer, &CancellationToken::new())
                .expect("public fixture or successful test operation");
        }
        assert_eq!(flow.state(), &FlowState::Export);
        let exported = bitcoin::Psbt::deserialize(
            &flow
                .signed_psbt()
                .expect("public fixture or successful test operation"),
        )
        .expect("public fixture or successful test operation");
        for (i, input) in exported.inputs.iter().enumerate() {
            if kind == AccountType::P2tr {
                assert!(input.partial_sigs.is_empty());
                assert_eq!(
                    input
                        .tap_key_sig
                        .expect("public fixture or successful test operation")
                        .sighash_type,
                    psbt.inputs[i]
                        .taproot_hash_ty()
                        .expect("public fixture or successful test operation")
                );
            } else {
                assert_eq!(input.partial_sigs.len(), 1);
            }
        }
    }
}

#[test]
fn utxo_sighash_script_and_origin_mutations_fail_closed() {
    use bitcoin::{Amount, ScriptBuf};
    use oms_core::review_psbt;
    for (kind, psbt) in cases() {
        let wallet = wallet(kind);
        let check = |bad: &bitcoin::Psbt| {
            assert!(review_psbt(&wallet, &bad.serialize()).is_err(), "{kind:?}")
        };
        let mut bad = psbt.clone();
        bad.inputs[0].sighash_type = Some(bitcoin::sighash::EcdsaSighashType::Single.into());
        check(&bad);
        let mut bad = psbt.clone();
        if bad.inputs[0].non_witness_utxo.is_some() {
            bad.unsigned_tx.input[0].previous_output.txid =
                bitcoin::Txid::from_raw_hash(bitcoin::hashes::Hash::all_zeros());
        } else {
            bad.inputs[0].witness_utxo = None;
        }
        check(&bad);
        let mut bad = psbt.clone();
        if let Some(utxo) = bad.inputs[0].witness_utxo.as_mut() {
            utxo.value = Amount::from_sat(1);
        } else {
            bad.inputs[0]
                .non_witness_utxo
                .as_mut()
                .expect("public fixture or successful test operation")
                .output[psbt.unsigned_tx.input[0].previous_output.vout as usize]
                .value = Amount::from_sat(1);
        }
        check(&bad);
        let mut bad = psbt.clone();
        bad.inputs[0].redeem_script = Some(ScriptBuf::new());
        check(&bad);
        if kind == AccountType::P2pkh {
            let mut bad = psbt.clone();
            bad.inputs[0].non_witness_utxo = None;
            check(&bad);
        }
        if kind == AccountType::P2tr {
            let mut bad = psbt.clone();
            bad.inputs[0].tap_merkle_root =
                Some(bitcoin::taproot::TapNodeHash::from_byte_array([1; 32]));
            check(&bad);
            let mut bad = psbt.clone();
            let key = wallet
                .public_key(Chain::Change, 99)
                .expect("public fixture or successful test operation");
            bad.inputs[0].tap_internal_key = Some(
                bitcoin::secp256k1::PublicKey::from_slice(&key)
                    .expect("public fixture or successful test operation")
                    .x_only_public_key()
                    .0,
            );
            check(&bad);
            let mut bad = psbt.clone();
            let (_, source) = bad.inputs[0]
                .tap_key_origins
                .pop_first()
                .expect("public fixture or successful test operation");
            bad.inputs[0].tap_key_origins.insert(
                bitcoin::secp256k1::PublicKey::from_slice(&key)
                    .expect("public fixture or successful test operation")
                    .x_only_public_key()
                    .0,
                source,
            );
            check(&bad);
        } else {
            let mut bad = psbt.clone();
            let (_, source) = bad.inputs[0]
                .bip32_derivation
                .pop_first()
                .expect("public fixture or successful test operation");
            let key = bitcoin::secp256k1::PublicKey::from_slice(
                &wallet
                    .public_key(Chain::Change, 99)
                    .expect("public fixture or successful test operation"),
            )
            .expect("public fixture or successful test operation");
            bad.inputs[0].bip32_derivation.insert(key, source);
            check(&bad);
        }
    }
}

#[test]
fn mixed_foreign_inputs_never_enter_the_signing_plan() {
    use oms_core::{Flow, FlowState, Warning};
    use oms_signer_api::CancellationToken;
    for case in fixture()["cases"]
        .as_array()
        .expect("public fixture or successful test operation")
        .iter()
        .filter(|v| v["mixed"] == true)
    {
        let psbt: bitcoin::Psbt = case["psbt"]
            .as_str()
            .expect("public fixture or successful test operation")
            .parse()
            .expect("public fixture or successful test operation");
        let mut flow = Flow::new(wallet(kind(
            case["type"]
                .as_str()
                .expect("public fixture or successful test operation"),
        )));
        flow.import(&psbt.serialize())
            .expect("public fixture or successful test operation");
        assert_eq!(
            flow.transaction()
                .expect("public fixture or successful test operation")
                .plan()
                .items()
                .len(),
            1
        );
        assert!(
            flow.transaction()
                .expect("public fixture or successful test operation")
                .review()
                .warnings()
                .contains(&Warning::ForeignInputs(1))
        );
        flow.confirm()
            .expect("public fixture or successful test operation");
        flow.authorize(&TestSeedSigner::new())
            .expect("public fixture or successful test operation");
        flow.sign(&TestSeedSigner::new(), &CancellationToken::new())
            .expect("public fixture or successful test operation");
        assert_eq!(flow.state(), &FlowState::Export);
        let result = bitcoin::Psbt::deserialize(
            &flow
                .signed_psbt()
                .expect("public fixture or successful test operation"),
        )
        .expect("public fixture or successful test operation");
        assert!(result.inputs[1].partial_sigs.is_empty() && result.inputs[1].tap_key_sig.is_none());
        let mut missing = psbt.clone();
        missing.inputs[1].witness_utxo = None;
        missing.inputs[1].non_witness_utxo = None;
        assert!(oms_core::review_psbt(flow.wallet(), &missing.serialize()).is_err());
    }
}
