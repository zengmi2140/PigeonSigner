//! Signature merge and trim (docs/zh-CN/04-interfaces.md PSBT verification): the exported PSBT holds
//! the unsigned transaction and one verified DER + SIGHASH_ALL low-S signature
//! per wallet input, nothing else.

mod common;

use bitcoin::hashes::Hash as _;
use bitcoin::psbt::{Input, Output, Psbt};
use bitcoin::secp256k1::{Message, Secp256k1};
use bitcoin::sighash::{EcdsaSighashType, SighashCache};
use common::{current_wallet, wallet_psbt};
use oms_core::{Flow, FlowError, FlowState, Warning};
use oms_signer_api::{CancellationToken, Signer};
use oms_signer_seed_testing::TestSeedSigner;

fn sign_all(signer: &dyn Signer, psbt: &Psbt) -> Flow {
    let mut flow = Flow::new(current_wallet(signer));
    flow.import(&psbt.serialize()).expect("import");
    assert_eq!(
        flow.signed_psbt(),
        Err(FlowError::InvalidTransition(FlowState::Review))
    );
    flow.confirm().expect("confirm");
    flow.authorize(signer).expect("authorize");
    flow.sign(signer, &CancellationToken::new()).expect("sign");
    assert_eq!(flow.state(), &FlowState::Export);
    flow
}

/// Checks the exported PSBT against an independent BIP143 computation on the original.
fn check_export(original: &Psbt, exported: &[u8], signed: &[usize]) {
    let exported = Psbt::deserialize(exported).expect("exported PSBT decodes");
    assert_eq!(exported.unsigned_tx, original.unsigned_tx);
    assert!(exported.xpub.is_empty() && exported.unknown.is_empty());
    assert!(
        exported
            .outputs
            .iter()
            .all(|output| *output == Output::default())
    );
    let secp = Secp256k1::verification_only();
    let mut cache = SighashCache::new(&original.unsigned_tx);
    for (index, (input, source)) in exported.inputs.iter().zip(&original.inputs).enumerate() {
        let only_signatures = Input {
            partial_sigs: input.partial_sigs.clone(),
            ..Input::default()
        };
        assert_eq!(
            *input, only_signatures,
            "input {index} carries only signatures"
        );
        if !signed.contains(&index) {
            assert!(input.partial_sigs.is_empty(), "input {index} is not ours");
            continue;
        }
        assert_eq!(input.partial_sigs.len(), 1);
        let (key, signature) = input.partial_sigs.iter().next().expect("signature");
        assert!(
            source.bip32_derivation.contains_key(&key.inner),
            "wallet key"
        );
        assert_eq!(signature.sighash_type, EcdsaSighashType::All);
        assert_eq!(signature.to_vec().last(), Some(&0x01));
        let mut normalized = signature.signature;
        normalized.normalize_s();
        assert_eq!(normalized, signature.signature, "low-S");
        let utxo = source.witness_utxo.as_ref().expect("utxo");
        let sighash = cache
            .p2wpkh_signature_hash(
                index,
                &utxo.script_pubkey,
                utxo.value,
                EcdsaSighashType::All,
            )
            .expect("sighash");
        secp.verify_ecdsa(
            &Message::from_digest(sighash.to_byte_array()),
            &signature.signature,
            &key.inner,
        )
        .expect("signature verifies against the original transaction");
    }
}

#[test]
fn export_contains_only_verified_signatures() {
    let signer = TestSeedSigner::new();
    let wallet = current_wallet(&signer);
    let original = wallet_psbt(&wallet, 3);
    let flow = sign_all(&signer, &original);
    check_export(&original, &flow.signed_psbt().expect("export"), &[0, 1, 2]);
}

#[test]
fn foreign_inputs_are_left_unsigned() {
    let signer = TestSeedSigner::new();
    let wallet = current_wallet(&signer);
    let mut original = wallet_psbt(&wallet, 3);
    original.inputs[1].bip32_derivation.clear();
    let flow = sign_all(&signer, &original);
    let review = flow.transaction().expect("reviewed").review();
    assert_eq!(review.signed_inputs(), [0, 2]);
    assert!(!review.fee_verified());
    assert_eq!(
        review.warnings(),
        [Warning::UnverifiedInputAmounts, Warning::ForeignInputs(1)]
    );
    check_export(&original, &flow.signed_psbt().expect("export"), &[0, 2]);
}
