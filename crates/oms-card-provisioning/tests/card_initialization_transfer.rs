//! Card initialization seed ownership transfer, using a public fixture.

use bitcoin::Network;
use oms_card_provisioning::{CardInitializationMaterial, Passphrase, WordIndices};
use oms_signer_api::DerivationPath;
use serde_json::Value;

#[test]
fn card_seed_transfer_is_owned_and_matches_the_public_vector() {
    let vectors: Value =
        serde_json::from_str(include_str!("../../../test-vectors/bip/m7-bip39.json"))
            .expect("vectors");
    let vector = &vectors["cases"][0];
    let mut words = WordIndices::new();
    for index in vector["word_indices"].as_array().expect("word indices") {
        words
            .push(index.as_u64().expect("index") as u16)
            .expect("word");
    }
    let path: DerivationPath = "m/84h/0h/0h".parse().expect("path");
    let material = CardInitializationMaterial::from_backup(
        words,
        Passphrase::from_bytes(b"TREZOR".to_vec()),
        Network::Bitcoin,
        &path,
    )
    .expect("material");
    let seed = material.into_card_initialization_seed();
    assert_eq!(
        hex::encode(seed.as_slice()),
        vector["seed_hex"].as_str().expect("seed")
    );
}
