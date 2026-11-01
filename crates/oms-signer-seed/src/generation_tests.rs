use std::str::FromStr;

use bitcoin::Network;
use bitcoin::bip32::Xpub;
use oms_signer_api::DerivationPath;
use serde_json::Value;

use crate::{
    CardInitializationMaterial, GeneratedMnemonic, GenerationError, ImportError, ImportStage,
    Passphrase, SeedImport, WordIndices,
};

const VECTORS: &str = include_str!("../../../test-vectors/bip/m7-bip39.json");
const ACCOUNT: &str = include_str!("../../../test-vectors/ian-coleman/m7-account.json");

fn words(indices: &Value) -> WordIndices {
    let mut words = WordIndices::new();
    for index in indices.as_array().expect("indices") {
        words
            .push(index.as_u64().expect("integer") as u16)
            .expect("valid index");
    }
    words
}

fn confirm(draft: &mut GeneratedMnemonic) {
    for position in 0..draft.word_count() {
        draft
            .set_verification_word(position, draft.word_at(position).expect("word"))
            .expect("entry");
    }
    draft.verify_backup().expect("matching full backup");
}

#[test]
fn official_entropy_and_passphrase_vectors_match() {
    let vectors: Value = serde_json::from_str(VECTORS).expect("vectors");
    for case in vectors["cases"].as_array().expect("cases") {
        let entropy = hex::decode(case["entropy_hex"].as_str().expect("entropy")).expect("hex");
        let mut draft = GeneratedMnemonic::from_entropy_for_test(&entropy).expect("valid entropy");
        let indices = case["word_indices"].as_array().expect("indices");
        assert_eq!(draft.word_count(), indices.len());
        for (position, index) in indices.iter().enumerate() {
            assert_eq!(
                draft.word_at(position),
                Ok(index.as_u64().expect("index") as u16)
            );
        }
        confirm(&mut draft);
        let pass = case["passphrase"].as_str().expect("passphrase").as_bytes();
        let material = draft
            .finish(
                Passphrase::from_bytes(pass.into()),
                Passphrase::from_bytes(pass.into()),
                Network::Bitcoin,
                &DerivationPath::from_str("m/84h/0h/0h").expect("path"),
            )
            .expect("material");
        assert_eq!(
            hex::encode(material.seed_for_test()),
            case["seed_hex"].as_str().expect("seed"),
            "{}",
            case["id"]
        );
        assert_eq!(format!("{material:?}"), "<redacted>");
        assert_eq!(format!("{draft:?}"), "<redacted>");
    }
}

#[test]
fn generated_backup_without_passphrase_matches_bip84() {
    let vector: Value = serde_json::from_str(include_str!("../../../test-vectors/bip/bip84.json"))
        .expect("BIP84 vector");
    let mut draft = GeneratedMnemonic::from_entropy_for_test(&[0; 16]).expect("entropy");
    confirm(&mut draft);
    let path = DerivationPath::from_str("m/84h/0h/0h").expect("path");
    let material = draft
        .finish(
            Passphrase::none(),
            Passphrase::none(),
            Network::Bitcoin,
            &path,
        )
        .expect("material");
    assert_eq!(
        hex::encode(material.account().child_0_0_public_key),
        vector["addresses"][0]["pubkey_hex"]
            .as_str()
            .expect("public key")
    );
}

#[test]
fn reentry_requires_every_word_and_reports_first_mismatch() {
    let mut draft = GeneratedMnemonic::from_entropy_for_test(&[0x7f; 16]).expect("draft");
    let path = DerivationPath::from_str("m/84h/1h/0h").expect("path");
    assert_eq!(
        draft.verify_backup(),
        Err(GenerationError::BackupIncomplete)
    );
    assert_eq!(
        draft.set_verification_word(1, draft.word_at(1).expect("word")),
        Err(GenerationError::BackupOutOfOrder)
    );
    assert!(matches!(
        draft.finish(
            Passphrase::none(),
            Passphrase::none(),
            Network::Signet,
            &path
        ),
        Err(GenerationError::BackupNotVerified)
    ));
    for position in 0..draft.word_count() {
        let word = draft.word_at(position).expect("word");
        draft
            .set_verification_word(
                position,
                if position == 4 || position == 7 {
                    word ^ 1
                } else {
                    word
                },
            )
            .expect("entry");
    }
    assert_eq!(
        draft.verify_backup(),
        Err(GenerationError::BackupMismatch { position: 4 })
    );
    draft
        .set_verification_word(4, draft.word_at(4).expect("word"))
        .expect("correction");
    assert_eq!(
        draft.verify_backup(),
        Err(GenerationError::BackupMismatch { position: 7 })
    );
    draft
        .set_verification_word(7, draft.word_at(7).expect("word"))
        .expect("correction");
    draft.verify_backup().expect("verified");
    draft
        .set_verification_word(0, draft.word_at(0).expect("word"))
        .expect("edit invalidates");
    assert!(matches!(
        draft.finish(
            Passphrase::none(),
            Passphrase::none(),
            Network::Signet,
            &path
        ),
        Err(GenerationError::BackupNotVerified)
    ));
    assert_eq!(
        draft.verify_backup(),
        Err(GenerationError::BackupIncomplete)
    );
    confirm(&mut draft);
    assert!(matches!(
        draft.finish(
            Passphrase::from_bytes(b"one".to_vec()),
            Passphrase::from_bytes(b"two".to_vec()),
            Network::Signet,
            &path
        ),
        Err(GenerationError::PassphraseMismatch)
    ));
    let _material = draft
        .finish(
            Passphrase::none(),
            Passphrase::none(),
            Network::Signet,
            &path,
        )
        .expect("finish");
    assert_eq!(draft.word_at(0), Err(GenerationError::Ended));
    assert_eq!(draft.regenerate(12), Err(GenerationError::Ended));
}

#[test]
fn entropy_failures_and_regeneration_invalidate_prior_confirmation() {
    assert!(matches!(
        GeneratedMnemonic::from_entropy_for_test(&[0; 15]),
        Err(GenerationError::InvalidEntropyLength)
    ));
    assert!(matches!(
        GeneratedMnemonic::generate_for_test(12, |bytes| {
            bytes.fill(0x55);
            Err(())
        }),
        Err(GenerationError::RandomUnavailable)
    ));
    let mut draft = GeneratedMnemonic::from_entropy_for_test(&[0x7f; 16]).expect("draft");
    confirm(&mut draft);
    assert_eq!(
        draft.regenerate_for_test(24, |_| Err(())),
        Err(GenerationError::RandomUnavailable)
    );
    assert_eq!(draft.word_at(0), Err(GenerationError::Ended));
    let mut draft = GeneratedMnemonic::from_entropy_for_test(&[0x7f; 16]).expect("draft");
    confirm(&mut draft);
    draft
        .regenerate_for_test(24, |buffer| {
            buffer.fill(0x80);
            Ok(())
        })
        .expect("24 words");
    assert_eq!(draft.word_count(), 24);
    assert_eq!(
        draft.verify_backup(),
        Err(GenerationError::BackupIncomplete)
    );
}

#[test]
fn cancelling_generation_ends_the_handle() {
    let mut draft = GeneratedMnemonic::from_entropy_for_test(&[0x7f; 16]).expect("draft");
    confirm(&mut draft);
    draft.cancel();
    assert_eq!(draft.word_at(0), Err(GenerationError::Ended));
    assert_eq!(draft.verify_backup(), Err(GenerationError::Ended));
    assert_eq!(draft.regenerate(12), Err(GenerationError::Ended));
    draft.cancel();
}

#[test]
fn generated_sessions_check_positions_and_use_system_entropy() {
    assert!(matches!(
        GeneratedMnemonic::generate(18),
        Err(GenerationError::InvalidWordCount)
    ));
    for count in [12, 24] {
        let mut draft = GeneratedMnemonic::generate(count).expect("system entropy");
        assert_eq!(draft.word_count(), count);
        assert_eq!(draft.word_at(count), Err(GenerationError::InvalidPosition));
        assert_eq!(
            draft.set_verification_word(count, 0),
            Err(GenerationError::InvalidPosition)
        );
        assert_eq!(
            draft.set_verification_word(0, 2048),
            Err(GenerationError::InvalidWordIndex)
        );
        confirm(&mut draft);
        draft.regenerate(count).expect("new entropy");
        assert_eq!(
            draft.verify_backup(),
            Err(GenerationError::BackupIncomplete)
        );
    }
}

#[test]
fn restored_backup_rejects_invalid_mnemonic_and_invalid_utf8() {
    let path = DerivationPath::from_str("m/84h/1h/0h").expect("path");
    assert!(matches!(
        CardInitializationMaterial::from_backup(
            WordIndices::new(),
            Passphrase::none(),
            Network::Signet,
            &path
        ),
        Err(GenerationError::Seed(crate::SeedError::InvalidWordCount))
    ));
    let vector: Value = serde_json::from_str(ACCOUNT).expect("account vector");
    let mut invalid = words(&vector["input_word_indices"]);
    invalid.pop();
    let final_word = vector["input_word_indices"][11].as_u64().expect("index") as u16;
    invalid.push(final_word ^ 1).expect("index");
    assert!(matches!(
        CardInitializationMaterial::from_backup(
            invalid,
            Passphrase::none(),
            Network::Signet,
            &path
        ),
        Err(GenerationError::Seed(crate::SeedError::InvalidChecksum))
    ));
    assert!(matches!(
        CardInitializationMaterial::from_backup(
            words(&vector["input_word_indices"]),
            Passphrase::from_bytes(vec![0xff]),
            Network::Signet,
            &path
        ),
        Err(GenerationError::Seed(crate::SeedError::PassphraseNotUtf8))
    ));
}

#[test]
fn initialization_rejects_paths_too_deep_for_the_required_child() {
    let vector: Value = serde_json::from_str(ACCOUNT).expect("account vector");
    let path = DerivationPath::from_str(&format!("m{}", "/0".repeat(254))).expect("valid path");
    assert!(matches!(
        CardInitializationMaterial::from_backup(
            words(&vector["input_word_indices"]),
            Passphrase::none(),
            Network::Signet,
            &path
        ),
        Err(GenerationError::DerivationFailed)
    ));
}

#[test]
fn existing_backup_matches_external_account() {
    let vector: Value = serde_json::from_str(ACCOUNT).expect("account vector");
    let path = DerivationPath::from_str("m/84h/1h/0h").expect("path");
    let material = CardInitializationMaterial::from_backup(
        words(&vector["input_word_indices"]),
        Passphrase::none(),
        Network::Signet,
        &path,
    )
    .expect("backup");
    let account = material.account();
    assert_eq!(account.network, Network::Signet);
    assert_eq!(account.path, path);
    assert_eq!(
        hex::encode(account.master_fingerprint),
        vector["coleman_result"]["master_fingerprint"]
            .as_str()
            .expect("fingerprint")
    );
    let xpub = Xpub::decode(&account.account_xpub).expect("xpub");
    assert_eq!(
        xpub.to_string(),
        vector["coleman_result"]["account_tpub"]
            .as_str()
            .expect("xpub")
    );
    assert_eq!(
        hex::encode(account.child_0_0_public_key),
        vector["coleman_result"]["child_0_0_public_key"]
            .as_str()
            .expect("child")
    );
}

#[test]
fn seed_import_can_finish_for_card_initialization_only_after_words() {
    let vector: Value = serde_json::from_str(ACCOUNT).expect("account vector");
    let path = DerivationPath::from_str("m/84h/1h/0h").expect("path");
    let mut import = SeedImport::new();
    assert!(matches!(
        import.finish_card_initialization(Passphrase::none(), Network::Signet, &path),
        Err(ImportError::InvalidState)
    ));
    for index in vector["input_word_indices"].as_array().expect("indices") {
        import
            .push_word(index.as_u64().expect("integer") as u16)
            .expect("word");
    }
    import.finish_words().expect("checksum");
    let material = import
        .finish_card_initialization(Passphrase::none(), Network::Signet, &path)
        .expect("material");
    assert_eq!(import.stage(), ImportStage::Ended);
    assert!(import.words.storage_is_zero());
    assert!(import.signer.is_none());
    let account = material.account();
    assert_eq!(
        hex::encode(account.master_fingerprint),
        vector["coleman_result"]["master_fingerprint"]
            .as_str()
            .expect("fingerprint")
    );
    assert_eq!(
        account.account_xpub_text().expect("xpub text"),
        vector["coleman_result"]["account_tpub"]
            .as_str()
            .expect("tpub")
    );
    assert!(matches!(
        import.finish_card_initialization(Passphrase::none(), Network::Signet, &path),
        Err(ImportError::InvalidState)
    ));
}

#[test]
fn seed_import_card_initialization_failure_still_ends_the_import() {
    let vector: Value = serde_json::from_str(ACCOUNT).expect("account vector");
    let mut import = SeedImport::new();
    for index in vector["input_word_indices"].as_array().expect("indices") {
        import
            .push_word(index.as_u64().expect("integer") as u16)
            .expect("word");
    }
    import.finish_words().expect("checksum");
    let too_deep = DerivationPath::from_str(&format!("m{}", "/0".repeat(254))).expect("path");
    assert!(matches!(
        import.finish_card_initialization(Passphrase::none(), Network::Signet, &too_deep),
        Err(ImportError::Seed(crate::SeedError::Internal))
    ));
    assert_eq!(import.stage(), ImportStage::Ended);
    assert!(import.words.storage_is_zero());
}
