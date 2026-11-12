//! Single-sig pinned applet simulator checks, never a physical-card writer.
use super::*;
use oms_core::{
    AccountType, Chain, CurrentWallet, Flow, FlowState, Network, read_master_fingerprint,
};
use oms_signer_api::CancellationToken;
use oms_signer_satochip::{SatochipSigner, SecretPin};

fn exercise(simulator: Arc<crate::simulator::Simulator>, profile: CardModel, vectors: &str) {
    assert!(std::env::var_os("OMS_P8_PHYSICAL_CARD").is_none());
    // Initialize the simulator with the same public BIP39 fixture as Core's vectors.
    let mut words = oms_signer_seed_testing::TEST_WORD_INDICES.to_vec();
    let list = Language::English.word_list();
    let mut console = ScriptedConsole::new(&[], &["", "yes", "", "yes"]);
    for index in words.drain(..).rev() {
        console
            .hidden
            .push_front(list[index as usize].as_bytes().to_vec());
    }
    console.hidden.push_front(b"123456".to_vec());
    console.hidden.push_front(b"123456".to_vec());
    console.hidden.push_back(b"123456".to_vec());
    run(
        &mut console,
        &mut SimulatorCards(simulator.clone()),
        &Options {
            profile,
            ..signet_options()
        },
    )
    .unwrap();
    let backend_profile = crate::backend_profile(profile).unwrap();
    // The pre-tap list the shell reads has to be what this card reports once it
    // is authorized. The simulator is the only place a real Satochip capability
    // set is available for both profiles; the FFI filter is mirrored here
    // because `WalletSession` keeps its list crate-private.
    {
        let channel = CardChannelAdapter::new(Box::new(simulator.tap().unwrap()));
        let (signer, _) = SatochipSigner::authorize_first_use_for_profile(
            channel,
            SecretPin::new(b"123456".to_vec()).unwrap(),
            backend_profile,
        )
        .unwrap();
        let script_types = oms_signer_api::Signer::capabilities(&signer).script_types;
        signer.end_session();
        let offered: Vec<oms_ffi::AccountType> = [
            (
                oms_ffi::AccountType::P2pkh,
                oms_signer_api::ScriptType::P2pkh,
            ),
            (
                oms_ffi::AccountType::P2shP2wpkh,
                oms_signer_api::ScriptType::P2shP2wpkh,
            ),
            (
                oms_ffi::AccountType::P2wpkh,
                oms_signer_api::ScriptType::P2wpkh,
            ),
            (oms_ffi::AccountType::P2tr, oms_signer_api::ScriptType::P2tr),
            // Multisig account types share the raw ECDSA capability.
            (
                oms_ffi::AccountType::P2wsh,
                oms_signer_api::ScriptType::P2wpkh,
            ),
        ]
        .into_iter()
        .filter(|(_, script)| script_types.contains(script))
        .map(|(account, _)| account)
        .collect();
        assert_eq!(
            offered,
            oms_ffi::card_model_info(profile).account_types,
            "{profile:?}: the card's own capabilities must match the pre-tap list"
        );
    }
    let vectors: serde_json::Value = serde_json::from_str(vectors).unwrap();
    for case in vectors["cases"].as_array().unwrap() {
        let text = case["type"].as_str().unwrap();
        let kind = crate::parse_account_type(text).unwrap();
        let account = case["account"].as_u64().unwrap_or_default() as u32;
        let channel = CardChannelAdapter::new(Box::new(simulator.tap().unwrap()));
        let (signer, identity) = SatochipSigner::authorize_first_use_for_profile(
            channel.clone(),
            SecretPin::new(b"123456".to_vec()).unwrap(),
            backend_profile,
        )
        .unwrap();
        let fingerprint = read_master_fingerprint(&signer).unwrap();
        if kind == AccountType::P2tr && profile == CardModel::SatochipV0_12 {
            assert!(
                CurrentWallet::establish_typed(&signer, fingerprint, Network::Regtest, 0, kind)
                    .is_err()
            );
            signer.end_session();
            continue;
        }
        let mut wallet =
            CurrentWallet::establish_typed(&signer, fingerprint, Network::Regtest, account, kind)
                .unwrap();
        let seed = oms_signer_seed_testing::TestSeedSigner::new();
        let mut reference =
            CurrentWallet::establish_typed(&seed, fingerprint, Network::Regtest, account, kind)
                .unwrap();
        if let Some(policy) = case["policy"].as_str() {
            wallet.confirm_multisig(policy).unwrap();
            reference.confirm_multisig(policy).unwrap();
            assert_eq!(
                wallet.export_account().unwrap().text,
                case["cosigner"].as_str().unwrap()
            );
            assert_eq!(
                wallet.address(Chain::Receive, 0).unwrap().to_string(),
                case["receive"][0].as_str().unwrap()
            );
        }
        assert_eq!(wallet.export_account(), reference.export_account());
        assert_eq!(
            wallet.address(Chain::Receive, 0),
            reference.address(Chain::Receive, 0)
        );
        let psbt: bitcoin::Psbt = case["psbt"].as_str().unwrap().parse().unwrap();
        let mut flow = Flow::new(wallet.clone());
        flow.import(&psbt.serialize()).unwrap();
        flow.confirm().unwrap();
        flow.authorize(&signer).unwrap();
        let sign_count = flow.transaction().unwrap().plan().items().len();
        // Close the byte transport after core accepts the first result, like removing the card.
        flow.sign_with_progress(
            &signer,
            &CancellationToken::new(),
            &|p: oms_core::VerifiedProgress| {
                if sign_count > 1 && p.completed == 1 {
                    oms_signer_api::CardChannel::close(channel.as_ref());
                }
            },
        )
        .unwrap();
        if sign_count > 1 {
            assert_eq!(
                flow.state(),
                &FlowState::Interrupted(oms_signer_api::InterruptReason::Disconnected)
            );
            assert_eq!(flow.verified_signatures().len(), 1);
            let fresh = SatochipSigner::authorize(
                CardChannelAdapter::new(Box::new(simulator.tap().unwrap())),
                SecretPin::new(b"123456".to_vec()).unwrap(),
                identity,
            )
            .unwrap();
            flow.resume().unwrap();
            flow.authorize(&fresh).unwrap();
            flow.sign(&fresh, &CancellationToken::new()).unwrap();
            fresh.end_session();
        }
        assert_eq!(flow.state(), &FlowState::Export);
        let records:Vec<_>=flow.transaction().unwrap().plan().items().iter().map(|item| {
                let signature=&flow.verified_signatures()[&item.id];
                serde_json::json!({"algorithm":if kind==AccountType::P2tr {"schnorr"} else {"ecdsa"},"public_key":hex::encode(item.bip86_output_key.map(|key|key.to_vec()).unwrap_or_else(||item.expected_public_key.to_vec())),"sighash":hex::encode(item.sighash),"signature":hex::encode(&signature.bytes)})
            }).collect();
        let python = std::env::var("OMS_REFERENCE_PYTHON").unwrap_or_else(|_| "python3".into());
        let mut judge = std::process::Command::new(python)
            .arg(concat!(
                env!("CARGO_MANIFEST_DIR"),
                "/../../ci/verify-single-sig-signatures.py"
            ))
            .stdin(std::process::Stdio::piped())
            .spawn()
            .unwrap();
        use std::io::Write;
        judge
            .stdin
            .take()
            .unwrap()
            .write_all(&serde_json::to_vec(&records).unwrap())
            .unwrap();
        assert!(judge.wait().unwrap().success());
        println!(
            "SIMULATOR {profile:?} {text} {} inputs {} passed",
            psbt.inputs.len(),
            case["sighash"]
        );
        signer.end_session();
    }
}
const SINGLE_SIG: &str = include_str!("../../../../test-vectors/psbt/single-sig-core.json");
const MULTISIG: &str = include_str!("../../../../test-vectors/psbt/multisig-core.json");

#[test]
#[ignore = "requires pinned 0.12 simulator only; no physical card"]
fn simulator_single_sig_types() {
    exercise(simulator(), CardModel::SatochipV0_12, SINGLE_SIG);
}

#[test]
#[ignore = "requires pinned 0.16 simulator only; no physical card"]
fn simulator_v016_single_sig_types() {
    exercise(modern_simulator(), CardModel::SatochipV0_16, SINGLE_SIG);
}

#[test]
#[ignore = "requires pinned 0.12 simulator only; no physical card"]
fn simulator_multisig_types() {
    exercise(simulator(), CardModel::SatochipV0_12, MULTISIG);
}

#[test]
#[ignore = "requires pinned 0.16 simulator only; no physical card"]
fn simulator_v016_multisig_types() {
    exercise(modern_simulator(), CardModel::SatochipV0_16, MULTISIG);
}
