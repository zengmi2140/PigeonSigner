//! Transaction safety rules (docs/04 section 3.1) against the SeedSigner and
//! ShieldSigner vectors in `test-vectors/psbt/`.

mod common;

use bitcoin::psbt::Psbt;
use bitcoin::{Amount, ScriptBuf};
use oms_core::{
    CurrentWallet, Destination, Location, Network, TransactionReview, read_master_fingerprint,
    review_psbt,
};
use oms_signer_api::Signer;
use oms_signer_seed_testing::TestSeedSigner;
use serde_json::Value;

const SEEDSIGNER: &str = include_str!("../../../test-vectors/psbt/seedsigner.json");
const SHIELDSIGNER: &str = include_str!("../../../test-vectors/psbt/shieldsigner.json");

fn json(text: &str) -> Value {
    serde_json::from_str(text).expect("vector JSON")
}

fn wallet(signer: &dyn Signer, network: Network, fingerprint: &str) -> CurrentWallet {
    let read = read_master_fingerprint(signer).expect("fingerprint");
    assert_eq!(hex::encode(read), fingerprint, "fixture fingerprint");
    CurrentWallet::establish(signer, read, network, 0).expect("wallet")
}

fn network(name: &str) -> Network {
    match name {
        "bitcoin" => Network::Bitcoin,
        "signet" => Network::Signet,
        "regtest" => Network::Regtest,
        other => panic!("unknown network {other}"),
    }
}

fn seedsigner_wallet(vectors: &Value, name: &str) -> CurrentWallet {
    let fixture = &vectors["wallets"][name];
    let indices: Vec<u16> = fixture["word_indices"]
        .as_array()
        .expect("indices")
        .iter()
        .map(|index| u16::try_from(index.as_u64().expect("index")).expect("u16"))
        .collect();
    let signer = TestSeedSigner::from_word_indices(&indices, b"").expect("fixture seed");
    wallet(
        &signer,
        network(fixture["network"].as_str().expect("network")),
        fixture["master_fingerprint"].as_str().expect("fingerprint"),
    )
}

fn shieldsigner_wallet(vectors: &Value) -> CurrentWallet {
    let fixture = &vectors["wallet"];
    wallet(
        &TestSeedSigner::new(),
        network(fixture["network"].as_str().expect("network")),
        fixture["master_fingerprint"].as_str().expect("fingerprint"),
    )
}

fn u64_field(value: &Value, key: &str) -> Option<u64> {
    value.get(key).map(|v| v.as_u64().expect(key))
}

fn u32_list(value: &Value) -> Vec<u32> {
    value
        .as_array()
        .expect("list")
        .iter()
        .map(|v| u32::try_from(v.as_u64().expect("u64")).expect("u32"))
        .collect()
}

fn check(
    id: &str,
    result: Result<TransactionReview, oms_core::TransactionRejection>,
    expected: &Value,
) {
    match expected["result"].as_str().expect("result") {
        "reject" => {
            let rejection = match result {
                Ok(review) => panic!("{id}: expected rejection, got {review:?}"),
                Err(rejection) => rejection,
            };
            assert_eq!(
                rejection.code(),
                expected["reason"].as_str().expect("reason"),
                "{id}: {rejection}"
            );
            let location = match (u64_field(expected, "input"), u64_field(expected, "output")) {
                (Some(input), _) => Some(Location::Input(u32::try_from(input).expect("u32"))),
                (_, Some(output)) => Some(Location::Output(u32::try_from(output).expect("u32"))),
                _ => None,
            };
            if location.is_some() {
                assert_eq!(rejection.location(), location, "{id}: {rejection}");
            }
            assert!(!rejection.to_string().is_empty());
        }
        "review" => {
            let review = result.unwrap_or_else(|rejection| {
                panic!(
                    "{id}: expected review, got {} ({rejection})",
                    rejection.code()
                )
            });
            check_review(id, &review, expected);
        }
        other => panic!("{id}: unknown result {other}"),
    }
}

fn check_review(id: &str, review: &TransactionReview, expected: &Value) {
    assert_eq!(
        review.signed_inputs(),
        u32_list(&expected["signed_inputs"]),
        "{id}"
    );
    if let Some(foreign) = u64_field(expected, "foreign_inputs") {
        let signed = u32::try_from(review.signed_inputs().len()).expect("u32");
        assert_eq!(u64::from(review.input_count() - signed), foreign, "{id}");
    }
    if let Some(fee) = u64_field(expected, "fee_sat") {
        assert_eq!(review.fee_sat(), fee, "{id} fee");
    }
    if let Some(input) = u64_field(expected, "input_sat") {
        assert_eq!(review.input_sat(), input, "{id} input total");
    }
    if let Some(lock_time) = u64_field(expected, "lock_time") {
        assert_eq!(u64::from(review.lock_time()), lock_time, "{id} lock time");
    }
    let payments = review.payments();
    if let Some(count) = u64_field(expected, "payment_count") {
        assert_eq!(payments.len() as u64, count, "{id} payments");
    }
    if let Some(total) = u64_field(expected, "payment_sat") {
        assert_eq!(
            payments.iter().map(|p| p.amount_sat).sum::<u64>(),
            total,
            "{id}"
        );
    }
    if let Some(own) = u64_field(expected, "own_receive_payments") {
        let counted = payments
            .iter()
            .filter(|p| p.own_receive_index.is_some())
            .count();
        assert_eq!(counted as u64, own, "{id} own receive payments");
    }
    let change = review.change();
    if let Some(count) = u64_field(expected, "change_count") {
        assert_eq!(change.len() as u64, count, "{id} change");
    }
    if let Some(total) = u64_field(expected, "change_sat") {
        assert_eq!(
            change.iter().map(|c| c.amount_sat).sum::<u64>(),
            total,
            "{id}"
        );
    }
    if let Some(listed) = expected.get("payments").and_then(Value::as_array) {
        assert_eq!(payments.len(), listed.len(), "{id}");
        for (payment, want) in payments.iter().zip(listed) {
            assert_eq!(
                payment.destination,
                Destination::Address(want["address"].as_str().expect("address").into()),
                "{id}"
            );
            assert_eq!(
                Some(payment.amount_sat),
                u64_field(want, "amount_sat"),
                "{id}"
            );
        }
    }
    if let Some(listed) = expected.get("change").and_then(Value::as_array) {
        assert_eq!(change.len(), listed.len(), "{id}");
        let mut by_index: Vec<_> = change.iter().collect();
        by_index.sort_by_key(|change| change.index);
        for (change, want) in by_index.into_iter().zip(listed) {
            assert_eq!(
                change.address,
                want["address"].as_str().expect("address"),
                "{id}"
            );
            assert_eq!(
                Some(u64::from(change.index)),
                u64_field(want, "index"),
                "{id}"
            );
            assert_eq!(
                Some(change.amount_sat),
                u64_field(want, "amount_sat"),
                "{id}"
            );
        }
    }
    if let Some(warnings) = expected.get("warnings").and_then(Value::as_array) {
        let got: Vec<&str> = review.warnings().iter().map(|w| w.code()).collect();
        let want: Vec<&str> = warnings.iter().map(|w| w.as_str().expect("code")).collect();
        assert_eq!(got, want, "{id} warnings");
    }
}

fn base64_bytes(case: &Value) -> Vec<u8> {
    case["psbt_base64"]
        .as_str()
        .expect("psbt_base64")
        .as_bytes()
        .to_vec()
}

fn find<'a>(cases: &'a Value, id: &str) -> &'a Value {
    cases
        .as_array()
        .expect("cases")
        .iter()
        .find(|case| case["id"] == id)
        .unwrap_or_else(|| panic!("no case {id}"))
}

fn usize_field(value: &Value, key: &str) -> usize {
    usize::try_from(value[key].as_u64().expect(key)).expect("usize")
}

fn mutate(psbt: &mut Psbt, mutation: &Value) {
    let delta = || Amount::from_sat(mutation["delta_sat"].as_u64().expect("delta"));
    match mutation["kind"].as_str().expect("kind") {
        "non_witness_utxo_output_value" => {
            let input = &mut psbt.inputs[usize_field(mutation, "input")];
            let previous = input.non_witness_utxo.as_mut().expect("non_witness_utxo");
            previous.output[usize_field(mutation, "output")].value += delta();
        }
        "witness_utxo_value" => {
            let input = &mut psbt.inputs[usize_field(mutation, "input")];
            input.witness_utxo.as_mut().expect("witness_utxo").value += delta();
        }
        "witness_utxo_script" => {
            let input = &mut psbt.inputs[usize_field(mutation, "input")];
            let script = mutation["script_hex"].as_str().expect("script");
            input
                .witness_utxo
                .as_mut()
                .expect("witness_utxo")
                .script_pubkey = ScriptBuf::from_hex(script).expect("script hex");
        }
        "remove_non_witness_utxo" => {
            psbt.inputs[usize_field(mutation, "input")].non_witness_utxo = None;
        }
        "remove_all_utxo" => {
            let input = &mut psbt.inputs[usize_field(mutation, "input")];
            input.non_witness_utxo = None;
            input.witness_utxo = None;
        }
        "outpoint_past_non_witness_outputs" => {
            let index = usize_field(mutation, "input");
            let outputs = psbt.inputs[index]
                .non_witness_utxo
                .as_ref()
                .expect("non_witness_utxo")
                .output
                .len();
            psbt.unsigned_tx.input[index].previous_output.vout =
                u32::try_from(outputs).expect("u32");
        }
        "output_value" => {
            let output = &mut psbt.unsigned_tx.output[usize_field(mutation, "output")];
            output.value = Amount::from_sat(mutation["value_sat"].as_u64().expect("value"));
        }
        other => panic!("unknown mutation {other}"),
    }
}

fn mutated(case: &Value, mutation: &Value) -> Vec<u8> {
    let text = case["psbt_base64"].as_str().expect("psbt_base64");
    let mut psbt: Psbt = text.parse().expect("base case decodes");
    mutate(&mut psbt, mutation);
    psbt.serialize()
}

#[test]
fn seedsigner_cases_match_the_baseline() {
    let vectors = json(SEEDSIGNER);
    let cases = vectors["cases"].as_array().expect("cases");
    assert_eq!(cases.len(), 5);
    for case in cases {
        let id = case["id"].as_str().expect("id");
        let wallet = seedsigner_wallet(&vectors, case["wallet"].as_str().expect("wallet"));
        check(
            id,
            review_psbt(&wallet, &base64_bytes(case)),
            &case["expected"],
        );
    }
}

#[test]
fn seedsigner_mutations_match_the_baseline() {
    let vectors = json(SEEDSIGNER);
    let mutations = vectors["mutations"].as_array().expect("mutations");
    assert_eq!(mutations.len(), 7);
    for mutation in mutations {
        let id = mutation["id"].as_str().expect("id");
        let base = find(&vectors["cases"], mutation["base"].as_str().expect("base"));
        let wallet = seedsigner_wallet(&vectors, base["wallet"].as_str().expect("wallet"));
        let data = mutated(base, &mutation["mutation"]);
        check(id, review_psbt(&wallet, &data), &mutation["expected"]);
    }
}

#[test]
fn shieldsigner_cases_match_the_converted_expectations() {
    let vectors = json(SHIELDSIGNER);
    let wallet = shieldsigner_wallet(&vectors);
    let cases = vectors["cases"].as_array().expect("cases");
    assert_eq!(cases.len(), 72);
    for case in cases {
        let id = case["id"].as_str().expect("id");
        check(
            id,
            review_psbt(&wallet, &base64_bytes(case)),
            &case["expected"],
        );
    }
}

#[test]
fn shieldsigner_mutations_match_the_converted_expectations() {
    let vectors = json(SHIELDSIGNER);
    let wallet = shieldsigner_wallet(&vectors);
    let mutations = vectors["mutations"].as_array().expect("mutations");
    assert_eq!(mutations.len(), 2);
    for mutation in mutations {
        let id = mutation["id"].as_str().expect("id");
        let base = find(&vectors["cases"], mutation["base"].as_str().expect("base"));
        let data = mutated(base, &mutation["mutation"]);
        check(id, review_psbt(&wallet, &data), &mutation["expected"]);
    }
}

/// A PSBT for the SeedSigner wallet reviewed by another wallet proves nothing.
#[test]
fn another_wallet_owns_no_input() {
    let vectors = json(SEEDSIGNER);
    let case = find(&vectors["cases"], "payment-and-change");
    let other = seedsigner_wallet(&vectors, "two_input_seed");
    let rejection = review_psbt(&other, &base64_bytes(case)).expect_err("not owned");
    assert_eq!(rejection.code(), "not_owned");
    assert_eq!(rejection.to_string(), "这笔交易不属于当前钱包");
}

/// The same keys on another network are a different wallet (coin type 1h vs regtest addresses).
#[test]
fn network_of_the_current_wallet_is_enforced() {
    let vectors = json(SHIELDSIGNER);
    let case = find(&vectors["cases"], "NORMAL-1_p2wpkh");
    let signer = TestSeedSigner::new();
    let fingerprint = read_master_fingerprint(&signer).expect("fingerprint");
    let signet =
        CurrentWallet::establish(&signer, fingerprint, Network::Signet, 0).expect("wallet");
    let rejection = review_psbt(&signet, &base64_bytes(case)).expect_err("wrong network");
    assert_eq!(rejection.code(), "path_outside_wallet");
}

/// Every field of docs/04 section 3.2 comes from the core's review data.
#[test]
fn review_carries_every_confirmation_field() {
    use bitcoin::absolute::LockTime;
    use bitcoin::psbt::Output;
    use bitcoin::{Amount, TxOut};
    use oms_core::{Chain, Flow, FlowState, OutputKind, Warning, format_btc};

    let signer = TestSeedSigner::new();
    let wallet = common::current_wallet(&signer);
    let mut psbt = common::wallet_psbt(&wallet, 2);
    psbt.unsigned_tx.lock_time = LockTime::from_height(250_000).expect("height");
    // Split the payment: 150,000 external, 40,000 change at index 5, 9,000 to our receive index 3.
    psbt.unsigned_tx.output[0].value = Amount::from_sat(150_000);
    let change = wallet.address(Chain::Change, 5).expect("address");
    let own = wallet.address(Chain::Receive, 3).expect("address");
    psbt.unsigned_tx.output.push(TxOut {
        value: Amount::from_sat(40_000),
        script_pubkey: change.script_pubkey(),
    });
    psbt.unsigned_tx.output.push(TxOut {
        value: Amount::from_sat(9_000),
        script_pubkey: own.script_pubkey(),
    });
    psbt.outputs.push(Output {
        bip32_derivation: common::claim(&wallet, Chain::Change, 5),
        ..Output::default()
    });
    psbt.outputs.push(Output {
        bip32_derivation: common::claim(&wallet, Chain::Receive, 3),
        ..Output::default()
    });

    let mut flow = Flow::new(wallet.clone());
    flow.import(&psbt.serialize()).expect("import");
    assert_eq!(flow.state(), &FlowState::Review);
    let review = flow.transaction().expect("reviewed").review();
    assert_eq!(review.network(), Network::Signet);
    assert_eq!((review.input_count(), review.output_count()), (2, 3));
    assert_eq!(review.lock_time(), 250_000);
    assert_eq!(review.input_sat(), 200_000);
    assert_eq!(review.fee_sat(), 1_000);
    // 2-in/3-out P2WPKH: 10.5 + 2 * 68 + 3 * 31 vB, rounded up.
    assert_eq!(review.vsize(), 240);
    assert_eq!(review.fee_rate_tenths(), 41);
    assert_eq!(review.signed_inputs(), [0, 1]);
    assert!(!review.fee_verified());
    assert_eq!(review.warnings(), [Warning::UnverifiedInputAmounts]);

    let payments = review.payments();
    assert_eq!(payments.len(), 2);
    assert_eq!(payments[0].kind, OutputKind::P2wpkh);
    assert_eq!(payments[0].kind.label(), "P2WPKH");
    assert_eq!(payments[0].own_receive_index, None);
    assert_eq!(format_btc(payments[0].amount_sat), "0.00150000");
    assert_eq!(
        payments[1].destination,
        Destination::Address(own.to_string())
    );
    assert_eq!(payments[1].own_receive_index, Some(3));
    let change_outputs = review.change();
    assert_eq!(change_outputs.len(), 1);
    assert_eq!(change_outputs[0].address, change.to_string());
    assert_eq!((change_outputs[0].output, change_outputs[0].index), (1, 5));
    assert_eq!(format_btc(21_000_000 * 100_000_000), "21000000.00000000");

    assert_eq!(
        Warning::ForeignInputs(2).to_string(),
        "有 2 个输入不属于当前钱包，本机不会为它们签名"
    );
    assert_eq!(
        Warning::ChangeIndexFar {
            output: 1,
            index: 500
        }
        .to_string(),
        "第 2 个输出的找零索引 500 过远，钱包软件可能找不到这笔找零"
    );
}

/// A wallet input that is already finalized is refused, not silently re-signed.
#[test]
fn finalized_wallet_input_is_refused() {
    let signer = TestSeedSigner::new();
    let wallet = common::current_wallet(&signer);
    let mut psbt = common::wallet_psbt(&wallet, 1);
    psbt.inputs[0].final_script_witness = Some(bitcoin::Witness::from_slice(&[[1u8; 72]]));
    let rejection = review_psbt(&wallet, &psbt.serialize()).expect_err("finalized");
    assert_eq!(rejection.code(), "already_finalized");
    assert_eq!(rejection.location(), Some(Location::Input(0)));
}

#[test]
fn segwit_v0_two_pass_fee_deception() {
    use bitcoin::absolute::LockTime;
    use bitcoin::hashes::Hash;
    use bitcoin::psbt::{Input, Output, Psbt};
    use bitcoin::sighash::{EcdsaSighashType, SighashCache};
    use bitcoin::transaction::Version;
    use bitcoin::{
        Amount, OutPoint, ScriptBuf, Sequence, Transaction, TxIn, TxOut, Txid, WPubkeyHash, Witness,
    };
    use oms_core::{
        AccountType, Flow, FlowState, Rejection, ReviewPolicy, SessionTxGuard,
        TransactionRejection, Warning, review_psbt_with_policy,
    };
    use oms_signer_api::{CancellationToken, InterruptReason};
    use oms_signer_seed_testing::Faults;

    let signer = TestSeedSigner::new();
    let wallet = common::current_wallet(&signer);
    let real_sat = 500_000u64;
    let fake_sat = 1_000u64;
    let output_sat = 499_000u64; // Real total fee = 501,000 sat (> 50%), displayed fee = 2,000 sat.

    let unsigned = Transaction {
        version: Version::TWO,
        lock_time: LockTime::ZERO,
        input: (0..2u32)
            .map(|i| TxIn {
                previous_output: OutPoint {
                    txid: Txid::hash(&i.to_le_bytes()),
                    vout: i,
                },
                script_sig: ScriptBuf::new(),
                sequence: Sequence::ENABLE_RBF_NO_LOCKTIME,
                witness: Witness::new(),
            })
            .collect(),
        output: vec![TxOut {
            value: Amount::from_sat(output_sat),
            script_pubkey: ScriptBuf::new_p2wpkh(&WPubkeyHash::hash(b"recipient")),
        }],
    };

    let make_pass = |in0_sat: u64, in1_sat: u64| -> Vec<u8> {
        let mut psbt = Psbt::from_unsigned_tx(unsigned.clone()).expect("psbt");
        for (i, sat) in [(0u32, in0_sat), (1u32, in1_sat)] {
            let chain = common::chain_of(i);
            psbt.inputs[i as usize] = Input {
                witness_utxo: Some(TxOut {
                    value: Amount::from_sat(sat),
                    script_pubkey: wallet.address(chain, i).expect("addr").script_pubkey(),
                }),
                bip32_derivation: common::claim(&wallet, chain, i),
                ..Input::default()
            };
        }
        psbt.outputs = vec![Output::default()];
        psbt.serialize()
    };

    let pass_a = make_pass(real_sat, fake_sat);
    let pass_b = make_pass(fake_sat, real_sat);

    // 1. Strict mode rejects missing non_witness_utxo on multi-input SegWit v0 upfront.
    let strict = ReviewPolicy {
        allow_unverified_multisig: false,
        require_non_witness_utxo: true,
    };
    let strict_err = review_psbt_with_policy(&wallet, &pass_a, strict).expect_err("strict rejects");
    assert_eq!(
        strict_err,
        TransactionRejection::MissingFullPreviousTx { input: 0 }
    );
    assert_eq!(strict_err.code(), "missing_full_prevtx");

    // 2. Compatible mode downgrades fee verification and emits UnverifiedInputAmounts.
    let mut guard = SessionTxGuard::new();
    let mut discarded = Flow::new(wallet.clone());
    discarded
        .import_with_policy(&pass_a, ReviewPolicy::default(), Some(&guard))
        .expect("import");
    assert_eq!(discarded.state(), &FlowState::Review);
    // Discarding without signing does NOT record the txid.
    guard.record_flow(&discarded);

    // 3. Re-scanning and signing pass A succeeds and produces a valid real signature for input 0.
    let mut flow_a = Flow::new(wallet.clone());
    flow_a
        .import_with_policy(&pass_a, ReviewPolicy::default(), Some(&guard))
        .expect("import");
    let review_a = flow_a.transaction().expect("reviewed").review();
    assert!(!review_a.fee_verified());
    assert_eq!(review_a.fee_sat(), 2_000);
    assert_eq!(review_a.warnings(), [Warning::UnverifiedInputAmounts]);

    flow_a.confirm().expect("confirm");
    flow_a.authorize(&signer).expect("auth");
    flow_a
        .sign(&signer, &CancellationToken::new())
        .expect("sign");
    assert_eq!(flow_a.state(), &FlowState::Export);
    let sig_a0 = flow_a.verified_signatures().get(&0).expect("sig 0");
    let mut cache = SighashCache::new(&unsigned);
    let real_sighash_0 = cache
        .p2wpkh_signature_hash(
            0,
            &wallet
                .address(common::chain_of(0), 0)
                .unwrap()
                .script_pubkey(),
            Amount::from_sat(real_sat),
            EcdsaSighashType::All,
        )
        .expect("sighash");
    let key_0 = bitcoin::secp256k1::PublicKey::from_slice(
        &wallet.public_key(common::chain_of(0), 0).unwrap(),
    )
    .unwrap();
    let parsed_0 = bitcoin::secp256k1::ecdsa::Signature::from_der(&sig_a0.bytes).unwrap();
    bitcoin::secp256k1::Secp256k1::verification_only()
        .verify_ecdsa(
            &bitcoin::secp256k1::Message::from_digest(real_sighash_0.to_byte_array()),
            &parsed_0,
            &key_0,
        )
        .expect("pass A input 0 signature is valid against real 500,000 sat UTXO");
    guard.record_flow(&flow_a);

    // 4. Pass B (same txid, swapped witness_utxo amounts) is rejected in the same session.
    let mut flow_b = Flow::new(wallet.clone());
    flow_b
        .import_with_policy(&pass_b, ReviewPolicy::default(), Some(&guard))
        .expect("import");
    assert_eq!(
        flow_b.state(),
        &FlowState::Rejected(Rejection::Transaction(
            TransactionRejection::ConflictingUtxoAmounts
        ))
    );

    // 5. Re-importing the exact same unverified PSBT (identical amounts) is also blocked.
    let mut flow_repeat = Flow::new(wallet.clone());
    flow_repeat
        .import_with_policy(&pass_a, ReviewPolicy::default(), Some(&guard))
        .expect("import");
    assert_eq!(
        flow_repeat.state(),
        &FlowState::Rejected(Rejection::Transaction(
            TransactionRejection::RepeatedUnverifiedTx
        ))
    );

    // 6. Resuming the SAME interrupted flow after signing >= 1 input is unaffected,
    //    while re-importing a new flow for that txid after partial signing is blocked.
    let mut guard_resume = SessionTxGuard::new();
    let faulty = TestSeedSigner::new().with_faults(Faults {
        interrupt_at: Some((1, InterruptReason::Disconnected)),
        ..Faults::default()
    });
    let mut flow_resume = Flow::new(wallet.clone());
    flow_resume
        .import_with_policy(&pass_a, ReviewPolicy::default(), Some(&guard_resume))
        .expect("import");
    flow_resume.confirm().expect("confirm");
    flow_resume.authorize(&faulty).expect("auth");
    flow_resume
        .sign(&faulty, &CancellationToken::new())
        .expect("sign");
    assert!(matches!(flow_resume.state(), FlowState::Interrupted(_)));
    guard_resume.record_flow(&flow_resume);
    flow_resume.resume().expect("resume");
    flow_resume.authorize(&signer).expect("re-auth");
    flow_resume
        .sign(&signer, &CancellationToken::new())
        .expect("complete sign");
    assert_eq!(flow_resume.state(), &FlowState::Export);

    let mut fresh_after_partial = Flow::new(wallet);
    fresh_after_partial
        .import_with_policy(&pass_b, ReviewPolicy::default(), Some(&guard_resume))
        .expect("import");
    assert_eq!(
        fresh_after_partial.state(),
        &FlowState::Rejected(Rejection::Transaction(
            TransactionRejection::ConflictingUtxoAmounts
        ))
    );
    let _ = AccountType::P2wpkh;
}

#[test]
fn psbt_prevout_conflicts() {
    use bitcoin::absolute::LockTime;
    use bitcoin::hashes::Hash;
    use bitcoin::psbt::{Input, Output, Psbt};
    use bitcoin::transaction::Version;
    use bitcoin::{
        Amount, OutPoint, ScriptBuf, Sequence, Transaction, TxIn, TxOut, Txid, WPubkeyHash, Witness,
    };
    use oms_core::{
        AccountType, Chain, Flow, FlowState, ReviewPolicy, SessionTxGuard, TransactionRejection,
        Warning, review_psbt_with_policy,
    };
    use oms_signer_api::CancellationToken;

    let signer = TestSeedSigner::new();
    let strict = ReviewPolicy {
        allow_unverified_multisig: false,
        require_non_witness_utxo: true,
    };

    // 1. Single-input P2WPKH without non_witness_utxo is fee-verified and allowed in strict mode.
    let wpkh_wallet = common::current_wallet(&signer);
    let single = common::wallet_psbt_bytes(&wpkh_wallet, 1);
    let single_review = review_psbt_with_policy(&wpkh_wallet, &single, strict).expect("single ok");
    assert!(single_review.fee_verified());
    assert!(single_review.warnings().is_empty());

    // 2. Multi-input Taproot (P2TR DEFAULT) without non_witness_utxo is fee-verified and allowed in strict mode.
    let fp = read_master_fingerprint(&signer).expect("fp");
    let p2tr_wallet =
        CurrentWallet::establish_typed(&signer, fp, Network::Signet, 0, AccountType::P2tr)
            .expect("p2tr");
    let p2tr_unsigned = Transaction {
        version: Version::TWO,
        lock_time: LockTime::ZERO,
        input: (0..2u32)
            .map(|i| TxIn {
                previous_output: OutPoint {
                    txid: Txid::hash(&i.to_le_bytes()),
                    vout: i,
                },
                script_sig: ScriptBuf::new(),
                sequence: Sequence::ENABLE_RBF_NO_LOCKTIME,
                witness: Witness::new(),
            })
            .collect(),
        output: vec![TxOut {
            value: Amount::from_sat(199_000),
            script_pubkey: ScriptBuf::new_p2wpkh(&WPubkeyHash::hash(b"recipient")),
        }],
    };
    let mut p2tr_psbt = Psbt::from_unsigned_tx(p2tr_unsigned).expect("psbt");
    for i in 0..2u32 {
        let chain = common::chain_of(i);
        let pubkey = bitcoin::secp256k1::PublicKey::from_slice(
            &p2tr_wallet.public_key(chain, i).expect("pk"),
        )
        .expect("pk");
        let (xonly, _) = pubkey.x_only_public_key();
        let path = bitcoin::bip32::DerivationPath::from(vec![
            bitcoin::bip32::ChildNumber::from_hardened_idx(86).unwrap(),
            bitcoin::bip32::ChildNumber::from_hardened_idx(1).unwrap(),
            bitcoin::bip32::ChildNumber::from_hardened_idx(0).unwrap(),
            bitcoin::bip32::ChildNumber::from_normal_idx(if chain == Chain::Receive {
                0
            } else {
                1
            })
            .unwrap(),
            bitcoin::bip32::ChildNumber::from_normal_idx(i).unwrap(),
        ]);
        let mut origins = std::collections::BTreeMap::new();
        origins.insert(
            xonly,
            (Vec::new(), (bitcoin::bip32::Fingerprint::from(fp), path)),
        );
        p2tr_psbt.inputs[i as usize] = Input {
            witness_utxo: Some(TxOut {
                value: Amount::from_sat(100_000),
                script_pubkey: p2tr_wallet.address(chain, i).unwrap().script_pubkey(),
            }),
            tap_key_origins: origins,
            ..Input::default()
        };
    }
    p2tr_psbt.outputs = vec![Output::default()];
    let p2tr_review =
        review_psbt_with_policy(&p2tr_wallet, &p2tr_psbt.serialize(), strict).expect("p2tr ok");
    assert!(p2tr_review.fee_verified());
    assert!(p2tr_review.warnings().is_empty());

    // 3a. Two owned P2WPKH inputs: alternating missing non_witness_utxo on input 0 or input 1
    // MUST NOT be treated as proven (regression for OMS-01: owned.len() >= 2 yields a valid
    // on-chain signature on the non_witness_utxo input even if the witness_utxo-only input lies).
    let prev_tx_1 = Transaction {
        version: Version::TWO,
        lock_time: LockTime::ZERO,
        input: vec![TxIn::default()],
        output: vec![TxOut {
            value: Amount::from_sat(100_000),
            script_pubkey: wpkh_wallet
                .address(common::chain_of(1), 1)
                .unwrap()
                .script_pubkey(),
        }],
    };
    let prev_tx_0 = Transaction {
        version: Version::TWO,
        lock_time: LockTime::ZERO,
        input: vec![TxIn::default()],
        output: vec![TxOut {
            value: Amount::from_sat(100_000),
            script_pubkey: wpkh_wallet
                .address(common::chain_of(0), 0)
                .unwrap()
                .script_pubkey(),
        }],
    };
    let two_tx = Transaction {
        version: Version::TWO,
        lock_time: LockTime::ZERO,
        input: vec![
            TxIn {
                previous_output: OutPoint {
                    txid: prev_tx_0.compute_txid(),
                    vout: 0,
                },
                ..TxIn::default()
            },
            TxIn {
                previous_output: OutPoint {
                    txid: prev_tx_1.compute_txid(),
                    vout: 0,
                },
                ..TxIn::default()
            },
        ],
        output: vec![TxOut {
            value: Amount::from_sat(199_000),
            script_pubkey: ScriptBuf::new_p2wpkh(&WPubkeyHash::hash(b"recipient")),
        }],
    };
    let mut psbt_pass_1 = Psbt::from_unsigned_tx(two_tx.clone()).unwrap();
    psbt_pass_1.inputs[0] = Input {
        witness_utxo: Some(prev_tx_0.output[0].clone()),
        bip32_derivation: common::claim(&wpkh_wallet, common::chain_of(0), 0),
        ..Input::default()
    };
    psbt_pass_1.inputs[1] = Input {
        non_witness_utxo: Some(prev_tx_1.clone()),
        witness_utxo: Some(prev_tx_1.output[0].clone()),
        bip32_derivation: common::claim(&wpkh_wallet, common::chain_of(1), 1),
        ..Input::default()
    };
    psbt_pass_1.outputs = vec![Output::default()];
    let pass_1_compat = review_psbt_with_policy(
        &wpkh_wallet,
        &psbt_pass_1.serialize(),
        ReviewPolicy::default(),
    )
    .expect("compatible mode allows with unverified warning");
    assert!(!pass_1_compat.fee_verified());
    assert_eq!(pass_1_compat.total_spend_sat(), None);
    assert_eq!(pass_1_compat.fee_percent(), None);
    assert_eq!(pass_1_compat.warnings(), [Warning::UnverifiedInputAmounts]);
    assert_eq!(
        review_psbt_with_policy(&wpkh_wallet, &psbt_pass_1.serialize(), strict)
            .expect_err("strict rejects two-owned-input tx missing input 0 prevtx"),
        TransactionRejection::MissingFullPreviousTx { input: 0 }
    );

    let mut psbt_pass_2 = Psbt::from_unsigned_tx(two_tx.clone()).unwrap();
    psbt_pass_2.inputs[0] = Input {
        non_witness_utxo: Some(prev_tx_0.clone()),
        witness_utxo: Some(prev_tx_0.output[0].clone()),
        bip32_derivation: common::claim(&wpkh_wallet, common::chain_of(0), 0),
        ..Input::default()
    };
    psbt_pass_2.inputs[1] = Input {
        witness_utxo: Some(prev_tx_1.output[0].clone()),
        bip32_derivation: common::claim(&wpkh_wallet, common::chain_of(1), 1),
        ..Input::default()
    };
    psbt_pass_2.outputs = vec![Output::default()];
    let pass_2_compat = review_psbt_with_policy(
        &wpkh_wallet,
        &psbt_pass_2.serialize(),
        ReviewPolicy::default(),
    )
    .expect("compatible mode allows pass 2 with unverified warning");
    assert!(!pass_2_compat.fee_verified());
    assert_eq!(pass_2_compat.warnings(), [Warning::UnverifiedInputAmounts]);
    assert_eq!(
        review_psbt_with_policy(&wpkh_wallet, &psbt_pass_2.serialize(), strict)
            .expect_err("strict rejects two-owned-input tx missing input 1 prevtx"),
        TransactionRejection::MissingFullPreviousTx { input: 1 }
    );

    // 3b. Positive case: ONLY 1 input is owned (input 0, witness_utxo only) while foreign input 1
    // carries a real non_witness_utxo -> cryptographically proven (owned.len() == 1 && sole == 0).
    let mut psbt_single_owned_missing = Psbt::from_unsigned_tx(two_tx.clone()).unwrap();
    psbt_single_owned_missing.inputs[0] = Input {
        witness_utxo: Some(prev_tx_0.output[0].clone()),
        bip32_derivation: common::claim(&wpkh_wallet, common::chain_of(0), 0),
        ..Input::default()
    };
    psbt_single_owned_missing.inputs[1] = Input {
        non_witness_utxo: Some(prev_tx_1.clone()),
        witness_utxo: Some(prev_tx_1.output[0].clone()),
        ..Input::default()
    };
    psbt_single_owned_missing.outputs = vec![Output::default()];
    let sole_owned_review =
        review_psbt_with_policy(&wpkh_wallet, &psbt_single_owned_missing.serialize(), strict)
            .expect("single owned input with all foreign inputs carrying prevtx is proven");
    assert!(sole_owned_review.fee_verified());
    assert_eq!(sole_owned_review.warnings(), [Warning::ForeignInputs(1)]);

    // 4. If the sole missing non_witness_utxo input is FOREIGN (not signed by us), it is unverified.
    let mut psbt_foreign_missing = Psbt::from_unsigned_tx(two_tx).unwrap();
    psbt_foreign_missing.inputs[0] = Input {
        non_witness_utxo: Some(prev_tx_0.clone()),
        witness_utxo: Some(prev_tx_0.output[0].clone()),
        bip32_derivation: common::claim(&wpkh_wallet, common::chain_of(0), 0),
        ..Input::default()
    };
    psbt_foreign_missing.inputs[1] = Input {
        witness_utxo: Some(prev_tx_1.output[0].clone()),
        ..Input::default()
    };
    psbt_foreign_missing.outputs = vec![Output::default()];
    let foreign_missing_review = review_psbt_with_policy(
        &wpkh_wallet,
        &psbt_foreign_missing.serialize(),
        ReviewPolicy::default(),
    )
    .expect("compatible allows with warning");
    assert!(!foreign_missing_review.fee_verified());
    assert_eq!(
        foreign_missing_review.warnings(),
        [Warning::UnverifiedInputAmounts, Warning::ForeignInputs(1)]
    );
    assert_eq!(
        review_psbt_with_policy(&wpkh_wallet, &psbt_foreign_missing.serialize(), strict)
            .expect_err("strict rejects foreign missing"),
        TransactionRejection::MissingFullPreviousTx { input: 1 }
    );

    // 5. Verified multi-input tx allows identical re-import in SessionTxGuard, but rejects amount mismatch.
    let mut psbt_both_full = psbt_pass_1;
    psbt_both_full.inputs[0].non_witness_utxo = Some(prev_tx_0);
    let verified_bytes = psbt_both_full.serialize();
    let mut guard = SessionTxGuard::new();
    let mut flow = Flow::new(wpkh_wallet.clone());
    flow.import_with_policy(&verified_bytes, strict, Some(&guard))
        .unwrap();
    assert!(flow.transaction().unwrap().review().fee_verified());
    flow.confirm().unwrap();
    flow.authorize(&signer).unwrap();
    flow.sign(&signer, &CancellationToken::new()).unwrap();
    guard.record_flow(&flow);

    let mut flow_again = Flow::new(wpkh_wallet);
    flow_again
        .import_with_policy(&verified_bytes, strict, Some(&guard))
        .unwrap();
    assert_eq!(flow_again.state(), &FlowState::Review);
}

#[test]
fn match_psbt_wallet_distinguishes_owned_other_network_and_multisig() {
    use oms_core::{AccountType, PsbtWalletMatch, match_psbt_wallet};
    let signer = TestSeedSigner::new();
    let mfp = read_master_fingerprint(&signer).unwrap();
    let signet_wpkh =
        CurrentWallet::establish_typed(&signer, mfp, Network::Signet, 0, AccountType::P2wpkh)
            .unwrap();
    let mainnet_wpkh =
        CurrentWallet::establish_typed(&signer, mfp, Network::Bitcoin, 0, AccountType::P2wpkh)
            .unwrap();
    let signet_account1 =
        CurrentWallet::establish_typed(&signer, mfp, Network::Signet, 1, AccountType::P2wpkh)
            .unwrap();

    let prev_tx = bitcoin::Transaction {
        version: bitcoin::transaction::Version::TWO,
        lock_time: bitcoin::absolute::LockTime::ZERO,
        input: vec![],
        output: vec![bitcoin::TxOut {
            value: Amount::from_sat(100_000),
            script_pubkey: signet_wpkh
                .address(common::chain_of(0), 0)
                .unwrap()
                .script_pubkey(),
        }],
    };
    let unsigned = bitcoin::Transaction {
        version: bitcoin::transaction::Version::TWO,
        lock_time: bitcoin::absolute::LockTime::ZERO,
        input: vec![bitcoin::TxIn {
            previous_output: bitcoin::OutPoint {
                txid: prev_tx.compute_txid(),
                vout: 0,
            },
            ..bitcoin::TxIn::default()
        }],
        output: vec![bitcoin::TxOut {
            value: Amount::from_sat(99_000),
            script_pubkey: ScriptBuf::new_p2wpkh(
                &<bitcoin::WPubkeyHash as bitcoin::hashes::Hash>::hash(b"dest"),
            ),
        }],
    };
    let mut psbt = Psbt::from_unsigned_tx(unsigned).unwrap();
    psbt.inputs[0].witness_utxo = Some(prev_tx.output[0].clone());
    psbt.inputs[0].bip32_derivation = common::claim(&signet_wpkh, common::chain_of(0), 0);
    let raw = psbt.serialize();

    assert_eq!(
        match_psbt_wallet(&signet_wpkh, &raw).unwrap(),
        PsbtWalletMatch::OwnedSignable
    );
    assert_eq!(
        match_psbt_wallet(&mainnet_wpkh, &raw).unwrap(),
        PsbtWalletMatch::NotMatched
    );
    assert_eq!(
        match_psbt_wallet(&signet_account1, &raw).unwrap(),
        PsbtWalletMatch::NotMatched
    );

    // A finalized input owned by signet_wpkh is OwnedNotSignable.
    psbt.inputs[0].final_script_witness = Some(bitcoin::Witness::from_slice(&[&[1u8], &[2u8]]));
    assert_eq!(
        match_psbt_wallet(&signet_wpkh, &psbt.serialize()).unwrap(),
        PsbtWalletMatch::OwnedNotSignable
    );

    // Forged claim with mismatched script must return NotMatched.
    let mut forged = Psbt::from_unsigned_tx(psbt.unsigned_tx.clone()).unwrap();
    forged.inputs[0].witness_utxo = Some(bitcoin::TxOut {
        value: Amount::from_sat(100_000),
        script_pubkey: signet_account1
            .address(common::chain_of(0), 0)
            .unwrap()
            .script_pubkey(),
    });
    forged.inputs[0].bip32_derivation = common::claim(&signet_wpkh, common::chain_of(0), 0);
    assert_eq!(
        match_psbt_wallet(&signet_wpkh, &forged.serialize()).unwrap(),
        PsbtWalletMatch::NotMatched
    );
}

#[test]
fn review_summary_totals_sats_formatting_and_unverified_fee_boundaries() {
    use bitcoin::psbt::Output;
    use oms_core::{AccountType, format_sats};

    assert_eq!(format_sats(0), "0");
    assert_eq!(format_sats(999), "999");
    assert_eq!(format_sats(1_000), "1,000");
    assert_eq!(format_sats(123_456), "123,456");
    assert_eq!(format_sats(5_000_000), "5,000,000");
    assert_eq!(format_sats(2_100_000_000_000_000), "2,100,000,000,000,000");

    let signer = TestSeedSigner::new();
    let mfp = read_master_fingerprint(&signer).unwrap();
    let wallet =
        CurrentWallet::establish_typed(&signer, mfp, Network::Signet, 0, AccountType::P2wpkh)
            .unwrap();
    let dest_a = ScriptBuf::new_p2wpkh(&<bitcoin::WPubkeyHash as bitcoin::hashes::Hash>::hash(
        b"recipient-a",
    ));
    let dest_b = ScriptBuf::new_p2wpkh(&<bitcoin::WPubkeyHash as bitcoin::hashes::Hash>::hash(
        b"recipient-b",
    ));
    let own_script_0 = wallet
        .address(common::chain_of(0), 0)
        .unwrap()
        .script_pubkey();
    let own_script_1 = wallet
        .address(common::chain_of(0), 1)
        .unwrap()
        .script_pubkey();
    let change_script = wallet
        .address(common::chain_of(1), 0)
        .unwrap()
        .script_pubkey();

    let prev_0 = bitcoin::Transaction {
        version: bitcoin::transaction::Version::TWO,
        lock_time: bitcoin::absolute::LockTime::ZERO,
        input: vec![],
        output: vec![bitcoin::TxOut {
            value: Amount::from_sat(1_000_000),
            script_pubkey: own_script_0,
        }],
    };
    let prev_1 = bitcoin::Transaction {
        version: bitcoin::transaction::Version::TWO,
        lock_time: bitcoin::absolute::LockTime::ZERO,
        input: vec![],
        output: vec![bitcoin::TxOut {
            value: Amount::from_sat(500_000),
            script_pubkey: own_script_1,
        }],
    };

    // 1. Verified multi-payment + OP_RETURN + change: total_spend = total_payment + fee.
    let multi_tx = bitcoin::Transaction {
        version: bitcoin::transaction::Version::TWO,
        lock_time: bitcoin::absolute::LockTime::ZERO,
        input: vec![bitcoin::TxIn {
            previous_output: bitcoin::OutPoint {
                txid: prev_0.compute_txid(),
                vout: 0,
            },
            ..bitcoin::TxIn::default()
        }],
        output: vec![
            bitcoin::TxOut {
                value: Amount::from_sat(600_000),
                script_pubkey: dest_a.clone(),
            },
            bitcoin::TxOut {
                value: Amount::from_sat(399_400),
                script_pubkey: dest_b.clone(),
            },
            bitcoin::TxOut {
                value: Amount::ZERO,
                script_pubkey: ScriptBuf::new_op_return(b"note"),
            },
        ],
    };
    let mut multi_psbt = Psbt::from_unsigned_tx(multi_tx).unwrap();
    multi_psbt.inputs[0].witness_utxo = Some(prev_0.output[0].clone());
    multi_psbt.inputs[0].bip32_derivation = common::claim(&wallet, common::chain_of(0), 0);
    multi_psbt.outputs = vec![Output::default(), Output::default(), Output::default()];
    let multi_review = review_psbt(&wallet, &multi_psbt.serialize()).unwrap();
    assert!(multi_review.fee_verified());
    assert_eq!(multi_review.total_payment_sat(), 999_400);
    assert_eq!(multi_review.total_payment_btc(), "0.00999400");
    assert_eq!(multi_review.total_payment_sat_formatted(), "999,400");
    assert_eq!(multi_review.fee_sat(), 600);
    assert_eq!(multi_review.fee_sat_formatted(), "600");
    assert_eq!(multi_review.total_spend_sat(), Some(1_000_000));
    assert_eq!(
        multi_review.total_spend_btc().as_deref(),
        Some("0.01000000")
    );
    assert_eq!(
        multi_review.total_spend_sat_formatted().as_deref(),
        Some("1,000,000")
    );
    assert_eq!(multi_review.fee_percent().as_deref(), Some("0.06%"));

    // 2. Pure self-change (zero payments) with positive fee: fee is 100.00% of total spend.
    let change_only_tx = bitcoin::Transaction {
        version: bitcoin::transaction::Version::TWO,
        lock_time: bitcoin::absolute::LockTime::ZERO,
        input: vec![bitcoin::TxIn {
            previous_output: bitcoin::OutPoint {
                txid: prev_0.compute_txid(),
                vout: 0,
            },
            ..bitcoin::TxIn::default()
        }],
        output: vec![bitcoin::TxOut {
            value: Amount::from_sat(999_500),
            script_pubkey: change_script.clone(),
        }],
    };
    let mut change_only_psbt = Psbt::from_unsigned_tx(change_only_tx).unwrap();
    change_only_psbt.inputs[0].witness_utxo = Some(prev_0.output[0].clone());
    change_only_psbt.inputs[0].bip32_derivation = common::claim(&wallet, common::chain_of(0), 0);
    change_only_psbt.outputs[0].bip32_derivation = common::claim(&wallet, common::chain_of(1), 0);
    let change_only_review = review_psbt(&wallet, &change_only_psbt.serialize()).unwrap();
    assert!(change_only_review.fee_verified());
    assert!(change_only_review.payments().is_empty());
    assert_eq!(change_only_review.change().len(), 1);
    assert_eq!(change_only_review.total_payment_sat(), 0);
    assert_eq!(change_only_review.total_payment_btc(), "0.00000000");
    assert_eq!(change_only_review.total_payment_sat_formatted(), "0");
    assert_eq!(change_only_review.total_spend_sat(), Some(500));
    assert_eq!(
        change_only_review.total_spend_btc().as_deref(),
        Some("0.00000500")
    );
    assert_eq!(
        change_only_review.total_spend_sat_formatted().as_deref(),
        Some("500")
    );
    assert_eq!(change_only_review.fee_percent().as_deref(), Some("100.00%"));

    // 3. Pure self-change with zero fee: total_spend is 0 so fee_percent must be None.
    let zero_fee_tx = bitcoin::Transaction {
        version: bitcoin::transaction::Version::TWO,
        lock_time: bitcoin::absolute::LockTime::ZERO,
        input: vec![bitcoin::TxIn {
            previous_output: bitcoin::OutPoint {
                txid: prev_0.compute_txid(),
                vout: 0,
            },
            ..bitcoin::TxIn::default()
        }],
        output: vec![bitcoin::TxOut {
            value: Amount::from_sat(1_000_000),
            script_pubkey: change_script,
        }],
    };
    let mut zero_fee_psbt = Psbt::from_unsigned_tx(zero_fee_tx).unwrap();
    zero_fee_psbt.inputs[0].witness_utxo = Some(prev_0.output[0].clone());
    zero_fee_psbt.inputs[0].bip32_derivation = common::claim(&wallet, common::chain_of(0), 0);
    zero_fee_psbt.outputs[0].bip32_derivation = common::claim(&wallet, common::chain_of(1), 0);
    let zero_fee_review = review_psbt(&wallet, &zero_fee_psbt.serialize()).unwrap();
    assert!(zero_fee_review.fee_verified());
    assert_eq!(zero_fee_review.total_spend_sat(), Some(0));
    assert_eq!(zero_fee_review.fee_percent(), None);

    // 4. Unverified multi-input SegWit v0 (missing non_witness_utxo): total_payment_* stays
    // populated, while total_spend_* and fee_percent MUST remain None.
    let unverified_tx = bitcoin::Transaction {
        version: bitcoin::transaction::Version::TWO,
        lock_time: bitcoin::absolute::LockTime::ZERO,
        input: vec![
            bitcoin::TxIn {
                previous_output: bitcoin::OutPoint {
                    txid: prev_0.compute_txid(),
                    vout: 0,
                },
                ..bitcoin::TxIn::default()
            },
            bitcoin::TxIn {
                previous_output: bitcoin::OutPoint {
                    txid: prev_1.compute_txid(),
                    vout: 0,
                },
                ..bitcoin::TxIn::default()
            },
        ],
        output: vec![
            bitcoin::TxOut {
                value: Amount::from_sat(1_000_000),
                script_pubkey: dest_a,
            },
            bitcoin::TxOut {
                value: Amount::from_sat(495_000),
                script_pubkey: dest_b,
            },
        ],
    };
    let mut unverified_psbt = Psbt::from_unsigned_tx(unverified_tx).unwrap();
    unverified_psbt.inputs[0].witness_utxo = Some(prev_0.output[0].clone());
    unverified_psbt.inputs[0].bip32_derivation = common::claim(&wallet, common::chain_of(0), 0);
    unverified_psbt.inputs[1].witness_utxo = Some(prev_1.output[0].clone());
    unverified_psbt.inputs[1].bip32_derivation = common::claim(&wallet, common::chain_of(0), 1);
    unverified_psbt.outputs = vec![Output::default(), Output::default()];
    let unverified_review = review_psbt(&wallet, &unverified_psbt.serialize()).unwrap();
    assert!(!unverified_review.fee_verified());
    assert_eq!(unverified_review.total_payment_sat(), 1_495_000);
    assert_eq!(unverified_review.total_payment_btc(), "0.01495000");
    assert_eq!(unverified_review.total_payment_sat_formatted(), "1,495,000");
    assert_eq!(unverified_review.fee_sat(), 5_000);
    assert_eq!(unverified_review.fee_sat_formatted(), "5,000");
    assert_eq!(unverified_review.total_spend_sat(), None);
    assert_eq!(unverified_review.total_spend_btc(), None);
    assert_eq!(unverified_review.total_spend_sat_formatted(), None);
    assert_eq!(unverified_review.fee_percent(), None);
}
