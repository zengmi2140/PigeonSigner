//! Policy and PSBT checks against independent Core 31.1 regtest fixtures (A-125).
use bitcoin::Psbt;
use miniscript::descriptor::checksum::desc_checksum;
use oms_core::{
    AccountType, Chain, CurrentWallet, Flow, FlowState, Network, Rejection, ReviewPolicy,
    TransactionRejection, WalletError, Warning, read_master_fingerprint, review_psbt_with_policy,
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

fn cbor_uint(n: u64, out: &mut Vec<u8>) {
    cbor_head(0, n, out);
}

fn cbor_tag(tag: u64, out: &mut Vec<u8>) {
    cbor_head(6, tag, out);
}

fn cbor_bytes(bytes: &[u8], out: &mut Vec<u8>) {
    cbor_head(2, bytes.len() as u64, out);
    out.extend_from_slice(bytes);
}

fn cbor_head(major: u8, val: u64, out: &mut Vec<u8>) {
    let prefix = major << 5;
    if val < 24 {
        out.push(prefix | val as u8);
    } else if val <= u8::MAX as u64 {
        out.push(prefix | 24);
        out.push(val as u8);
    } else if val <= u16::MAX as u64 {
        out.push(prefix | 25);
        out.extend_from_slice(&(val as u16).to_be_bytes());
    } else if val <= u32::MAX as u64 {
        out.push(prefix | 26);
        out.extend_from_slice(&(val as u32).to_be_bytes());
    } else {
        out.push(prefix | 27);
        out.extend_from_slice(&val.to_be_bytes());
    }
}

fn cbor_bool(v: bool, out: &mut Vec<u8>) {
    out.push(if v { 0xf5 } else { 0xf4 });
}

fn encode_keypath(path_parts: &[(u32, bool)], fp: [u8; 4], out: &mut Vec<u8>) {
    cbor_tag(304, out);
    cbor_head(5, 3, out); // map of 3
    cbor_uint(1, out);
    cbor_head(4, (path_parts.len() * 2) as u64, out);
    for &(index, hardened) in path_parts {
        cbor_uint(u64::from(index), out);
        cbor_bool(hardened, out);
    }
    cbor_uint(2, out);
    cbor_uint(u64::from(u32::from_be_bytes(fp)), out);
    cbor_uint(3, out);
    cbor_uint(path_parts.len() as u64, out);
}

fn encode_multipath_children(out: &mut Vec<u8>) {
    cbor_tag(304, out);
    cbor_head(5, 1, out);
    cbor_uint(1, out);
    // PairPathComponent(0,false,1,false) followed by WildcardPathComponent(false):
    // [ [0, false, 1, false], [], false ]
    cbor_head(4, 3, out);
    cbor_head(4, 4, out);
    cbor_uint(0, out);
    cbor_bool(false, out);
    cbor_uint(1, out);
    cbor_bool(false, out);
    cbor_head(4, 0, out);
    cbor_bool(false, out);
}

fn encode_hdkey_from_descriptor_xpub(
    xpub_str: &str,
    origin_fp: [u8; 4],
    origin_parts: &[(u32, bool)],
    network: Option<u64>,
    include_children: bool,
    out: &mut Vec<u8>,
) {
    let xpub: bitcoin::bip32::Xpub = xpub_str.parse().expect("valid test xpub");
    cbor_tag(303, out);
    let len = 5 + usize::from(network.is_some()) + usize::from(include_children);
    cbor_head(5, len as u64, out);
    cbor_uint(2, out); // is_private
    cbor_bool(false, out);
    cbor_uint(3, out); // key_data
    cbor_bytes(&xpub.public_key.serialize(), out);
    cbor_uint(4, out); // chain_code
    cbor_bytes(xpub.chain_code.as_bytes(), out);
    if let Some(net) = network {
        cbor_uint(5, out); // use_info
        cbor_tag(305, out);
        cbor_head(5, 2, out);
        cbor_uint(1, out);
        cbor_uint(0, out);
        cbor_uint(2, out);
        cbor_uint(net, out);
    }
    cbor_uint(6, out); // origin
    encode_keypath(origin_parts, origin_fp, out);
    if include_children {
        cbor_uint(7, out); // children
        encode_multipath_children(out);
    }
    cbor_uint(8, out); // parent_fingerprint
    cbor_uint(
        u64::from(u32::from_be_bytes(xpub.parent_fingerprint.to_bytes())),
        out,
    );
}

#[test]
fn accepts_bsms_1_0_and_enforces_first_address_and_restrictions() {
    let signer = TestSeedSigner::new();
    for case in cases() {
        let mut wallet = local_account(&case, &signer, Network::Regtest);
        let policy = text(&case, "policy");
        let (body, _) = policy.split_once('#').expect("policy checksum");
        let first_receive = case["receive"][0].as_str().expect("first address");
        let canonical = wallet
            .preview_multisig(policy)
            .expect("canonical core policy");
        let template_body = body
            .replace("/<0;1>/*", "/**")
            .replace("h/", "'/")
            .replace("h]", "']");
        let bsms_unrestricted =
            format!("BSMS 1.0\r\n{template_body}\r\nNo path restrictions\r\n{first_receive}\r\n");
        let preview = wallet
            .preview_multisig(&bsms_unrestricted)
            .expect("valid BSMS 1.0 without checksum");
        let preview_h = wallet
            .preview_multisig(&format!(
                "BSMS 1.0\n{}\nNo path restrictions\n{first_receive}",
                body.replace("/<0;1>/*", "/**")
            ))
            .expect("valid BSMS 1.0 h notation");
        assert_eq!(preview, canonical);
        assert_eq!(preview_h, canonical);

        let bsms_restricted = format!("BSMS 1.0\n{policy}\n/0/*,/1/*\n{first_receive}");
        assert_eq!(
            wallet
                .preview_multisig(&bsms_restricted)
                .expect("valid BSMS 1.0 with checksum and restrictions"),
            canonical
        );

        // Wrong first address must be rejected.
        let second_receive = case["receive"][1].as_str().expect("second address");
        let bad_addr = format!("BSMS 1.0\n{template_body}\nNo path restrictions\n{second_receive}");
        assert_eq!(
            wallet.preview_multisig(&bad_addr),
            Err(WalletError::InvalidPolicy)
        );

        // Unsupported restriction or version or bad checksum must be rejected.
        let bad_restriction = format!("BSMS 1.0\n{template_body}\n/0/*,/2/*\n{first_receive}");
        assert_eq!(
            wallet.preview_multisig(&bad_restriction),
            Err(WalletError::InvalidPolicy)
        );
        let bad_version =
            format!("BSMS 2.0\n{template_body}\nNo path restrictions\n{first_receive}");
        assert_eq!(
            wallet.preview_multisig(&bad_version),
            Err(WalletError::InvalidPolicy)
        );
        let bad_checksum =
            format!("BSMS 1.0\n{body}#00000000\nNo path restrictions\n{first_receive}");
        assert_eq!(
            wallet.preview_multisig(&bad_checksum),
            Err(WalletError::InvalidPolicy)
        );
        let extra_line = format!("{bsms_restricted}\nextra");
        assert_eq!(
            wallet.preview_multisig(&extra_line),
            Err(WalletError::InvalidPolicy)
        );

        wallet
            .confirm_multisig(&preview)
            .expect("confirm canonical");
        assert_eq!(
            wallet.address(Chain::Receive, 0).expect("addr").to_string(),
            first_receive
        );
    }
}

#[test]
fn accepts_and_validates_ur_crypto_output_multisig_policies() {
    let signer = TestSeedSigner::new();
    for (idx, case) in cases().into_iter().enumerate() {
        let mut wallet = local_account(&case, &signer, Network::Regtest);
        let policy = text(&case, "policy");
        let (body, _) = policy.split_once('#').expect("policy checksum");
        let after_sorted = body.split_once("sortedmulti(").expect("sortedmulti").1;
        let inner = after_sorted.trim_end_matches(')');
        let mut parts = inner.split(',');
        let k: u64 = parts.next().expect("k").parse().expect("u64");
        let key_exprs: Vec<&str> = parts.collect();

        let script_tags: &[u64] = match text(&case, "type") {
            "p2sh-multisig" => &[400, 407],
            "p2sh-p2wsh" => &[400, 401, 407],
            "p2wsh" => &[401, 407],
            _ => unreachable!(),
        };

        let build_cbor = |tags: &[u64], network: Option<u64>, include_children: bool| -> Vec<u8> {
            let mut out = Vec::new();
            for &t in tags {
                cbor_tag(t, &mut out);
            }
            cbor_head(5, 2, &mut out); // MultiKey map
            cbor_uint(1, &mut out);
            cbor_uint(k, &mut out);
            cbor_uint(2, &mut out);
            cbor_head(4, key_exprs.len() as u64, &mut out);
            for expr in &key_exprs {
                let (origin_part, rest) = expr.split_once(']').expect("origin");
                let origin_inner = origin_part.strip_prefix('[').expect("[");
                let (fp_hex, path_str) = origin_inner.split_once('/').expect("/");
                let fp_bytes: [u8; 4] = hex::decode(fp_hex).expect("hex").try_into().expect("4");
                let origin_parts: Vec<(u32, bool)> = path_str
                    .split('/')
                    .map(|seg| {
                        if let Some(num) = seg.strip_suffix('h') {
                            (num.parse().expect("u32"), true)
                        } else {
                            (seg.parse().expect("u32"), false)
                        }
                    })
                    .collect();
                let xpub_str = rest.split_once('/').expect("xpub").0;
                encode_hdkey_from_descriptor_xpub(
                    xpub_str,
                    fp_bytes,
                    &origin_parts,
                    network,
                    include_children,
                    &mut out,
                );
            }
            out
        };

        // Valid with children and use_info=1 (testnet)
        let canonical = wallet
            .preview_multisig(policy)
            .expect("canonical core policy");
        let cbor_full = build_cbor(script_tags, Some(1), true);
        let preview = wallet
            .preview_multisig_ur_output(&cbor_full)
            .expect("valid crypto-output");
        assert_eq!(preview, canonical);

        // Valid with omitted children (defaults to /<0;1>/*) when network matches
        let cbor_no_children = build_cbor(script_tags, Some(1), false);
        assert_eq!(
            wallet
                .preview_multisig_ur_output(&cbor_no_children)
                .expect("valid without children"),
            canonical
        );

        // Unsorted multi (406) must be rejected
        let mut bad_multi_tags = script_tags.to_vec();
        *bad_multi_tags.last_mut().expect("last") = 406;
        assert!(
            wallet
                .preview_multisig_ur_output(&build_cbor(&bad_multi_tags, Some(1), true))
                .is_err()
        );

        // Wrong network use_info (0 = mainnet on regtest) must be rejected
        assert!(
            wallet
                .preview_multisig_ur_output(&build_cbor(script_tags, Some(0), true))
                .is_err()
        );

        // Trailing garbage must be rejected
        let mut trailing = cbor_full.clone();
        trailing.push(0x00);
        assert!(wallet.preview_multisig_ur_output(&trailing).is_err());

        // Taproot (409) rejected
        assert!(
            wallet
                .preview_multisig_ur_output(&build_cbor(&[409, 407], Some(1), true))
                .is_err()
        );

        // Confirms seamlessly via existing confirm_multisig
        if idx == 2 {
            wallet
                .confirm_multisig(&preview)
                .expect("confirm ur policy");
            assert_eq!(
                wallet.address(Chain::Receive, 0).expect("addr").to_string(),
                case["receive"][0].as_str().expect("addr")
            );
        }
    }
}

#[test]
fn multisig_two_owned_inputs_with_single_missing_prevtx_never_claim_verified_fee() {
    let signer = TestSeedSigner::new();
    let strict = ReviewPolicy {
        allow_unverified_multisig: false,
        require_non_witness_utxo: true,
    };
    for case in cases() {
        let kind = text(&case, "type");
        if !matches!(kind, "p2wsh" | "p2sh-p2wsh") {
            continue;
        }
        let mut wallet = local_account(&case, &signer, Network::Regtest);
        let preview = wallet.preview_multisig(text(&case, "policy")).unwrap();
        wallet.confirm_multisig(&preview).unwrap();

        let base: Psbt = text(&case, "psbt").parse().unwrap();
        assert!(base.inputs.len() >= 2);

        // Ensure all inputs start with witness_utxo + non_witness_utxo so removing one leaves a
        // valid SegWit v0 input missing only non_witness_utxo.
        let mut full = base.clone();
        for (i, inp) in full.inputs.iter_mut().enumerate() {
            if inp.witness_utxo.is_none() {
                let prev = inp.non_witness_utxo.as_ref().expect("core fixture prevtx");
                let vout = full.unsigned_tx.input[i].previous_output.vout as usize;
                inp.witness_utxo = Some(prev.output[vout].clone());
            }
        }
        let full_review =
            review_psbt_with_policy(&wallet, &full.serialize(), strict).expect("all full ok");
        assert_eq!(full_review.signed_inputs(), [0, 1]);
        assert!(full_review.fee_verified());

        for missing_idx in 0..full.inputs.len() {
            let mut partial = full.clone();
            partial.inputs[missing_idx].non_witness_utxo = None;
            let compat =
                review_psbt_with_policy(&wallet, &partial.serialize(), ReviewPolicy::default())
                    .expect("compatible allows with unverified warning");
            assert!(!compat.fee_verified());
            assert!(compat.warnings().contains(&Warning::UnverifiedInputAmounts));
            assert_eq!(
                review_psbt_with_policy(&wallet, &partial.serialize(), strict)
                    .expect_err("strict rejects single missing prevtx on multi-owned multisig"),
                TransactionRejection::MissingFullPreviousTx {
                    input: missing_idx as u32
                }
            );
        }
    }
}
