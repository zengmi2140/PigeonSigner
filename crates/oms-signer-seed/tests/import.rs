use oms_signer_seed::{ImportError, ImportStage, Passphrase, SeedError, SeedImport};

fn words() -> SeedImport {
    let mut entry = SeedImport::new();
    for index in [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3] {
        entry.push_word(index).expect("official word index");
    }
    entry
}

#[test]
fn explicit_passphrase_and_fingerprint_gate_the_backend() {
    let mut entry = words();
    assert!(matches!(
        entry.choose_passphrase(Passphrase::none()),
        Err(ImportError::InvalidState)
    ));
    entry.finish_words().unwrap();
    assert_eq!(entry.stage(), ImportStage::AwaitingPassphrase);
    assert!(matches!(
        entry.confirm_fingerprint([0; 4]),
        Err(ImportError::InvalidState)
    ));
    // External BIP84 fixture.
    assert_eq!(
        entry.choose_passphrase(Passphrase::none()).unwrap(),
        [0x73, 0xc5, 0xda, 0x0a]
    );
    assert_eq!(entry.word_count(), 0);
    assert!(entry.push_word(1).is_err());
    let signer = entry.confirm_fingerprint([0x73, 0xc5, 0xda, 0x0a]).unwrap();
    assert_eq!(entry.stage(), ImportStage::Ended);
    assert!(entry.confirm_fingerprint([0x73, 0xc5, 0xda, 0x0a]).is_err());
    signer.end_session();
}

#[test]
fn mismatch_destroys_candidate_and_close_is_terminal() {
    let mut entry = words();
    entry.finish_words().unwrap();
    entry.choose_passphrase(Passphrase::none()).unwrap();
    assert!(matches!(
        entry.confirm_fingerprint([0; 4]),
        Err(ImportError::FingerprintMismatch)
    ));
    assert_eq!(entry.stage(), ImportStage::Ended);
    assert!(entry.choose_passphrase(Passphrase::none()).is_err());
    entry.close();
    assert!(entry.push_word(3).is_err());
}

#[test]
fn malformed_words_and_passphrase_can_be_corrected_before_confirmation() {
    let mut entry = SeedImport::new();
    assert!(entry.push_word(2048).is_err());
    assert!(entry.finish_words().is_err());
    for _ in 0..12 {
        entry.push_word(0).unwrap();
    }
    assert!(entry.finish_words().is_err());
    assert_eq!(entry.word_count(), 12);
    entry.pop_word().unwrap();
    entry.push_word(3).unwrap();
    entry.finish_words().unwrap();
    assert!(
        entry
            .choose_passphrase(Passphrase::from_bytes(vec![255]))
            .is_err()
    );
    assert_eq!(entry.stage(), ImportStage::AwaitingPassphrase);
    entry.choose_passphrase(Passphrase::none()).unwrap();
    entry.close();
    assert_eq!(entry.word_count(), 0);
    assert_eq!(format!("{entry:?}"), "<redacted>");
}

#[test]
fn official_bip39_imports_match_external_root_keys() {
    use bitcoin::bip32::Xpriv;
    use bitcoin::secp256k1::Secp256k1;
    use oms_signer_api::{DerivationPath, Signer};
    let vectors: serde_json::Value =
        serde_json::from_str(include_str!("../../../test-vectors/bip/bip39.json")).unwrap();
    for case in vectors["positive"].as_array().unwrap() {
        let mnemonic = bip39::Mnemonic::parse(case["mnemonic"].as_str().unwrap()).unwrap();
        if !matches!(mnemonic.word_count(), 12 | 24) {
            continue;
        }
        let mut entry = SeedImport::new();
        entry.begin_words(mnemonic.word_count()).unwrap();
        for index in mnemonic.word_indices() {
            entry.push_word(index as u16).unwrap();
        }
        entry.finish_words().unwrap();
        let expected: Xpriv = case["root_xprv"].as_str().unwrap().parse().unwrap();
        let secp = Secp256k1::new();
        let fingerprint = expected.fingerprint(&secp).to_bytes();
        assert_eq!(
            entry
                .choose_passphrase(Passphrase::from_bytes(
                    case["passphrase"].as_str().unwrap().as_bytes().to_vec()
                ))
                .unwrap(),
            fingerprint
        );
        let signer = entry.confirm_fingerprint(fingerprint).unwrap();
        let account = signer
            .get_account(&DerivationPath::new(vec![]).unwrap())
            .unwrap();
        assert_eq!(
            account.public_key,
            expected.private_key.public_key(&secp).serialize()
        );
    }
}

#[test]
fn frame_validation_and_clear_preserve_import_step() {
    let mut entry = words();
    assert!(entry.scan_frame(vec![0; 3], 2, 2).is_err());
    assert_eq!(entry.stage(), ImportStage::EnteringWords);
    entry.clear_words().unwrap();
    assert_eq!(entry.word_count(), 0);
    entry.close();
    assert!(entry.scan_frame(vec![0; 4], 2, 2).is_err());
    assert!(entry.clear_words().is_err());
    assert!(entry.pop_word().is_err());
}

fn vectors(text: &str) -> serde_json::Value {
    serde_json::from_str(text).expect("vector JSON")
}

fn official_indices() -> Vec<(Vec<u16>, String, String)> {
    let vectors = vectors(include_str!("../../../test-vectors/bip/bip39.json"));
    vectors["positive"]
        .as_array()
        .expect("positive vectors")
        .iter()
        .filter_map(|case| {
            let mnemonic = bip39::Mnemonic::parse(case["mnemonic"].as_str().expect("mnemonic"))
                .expect("official mnemonic");
            matches!(mnemonic.word_count(), 12 | 24).then(|| {
                (
                    mnemonic.word_indices().map(|i| i as u16).collect(),
                    case["passphrase"].as_str().expect("passphrase").to_owned(),
                    case["root_xprv"].as_str().expect("root_xprv").to_owned(),
                )
            })
        })
        .collect()
}

fn expected_fingerprint(root_xprv: &str) -> [u8; 4] {
    let expected: bitcoin::bip32::Xpriv = root_xprv.parse().expect("root xprv");
    expected
        .fingerprint(&bitcoin::secp256k1::Secp256k1::new())
        .to_bytes()
}

#[test]
fn replacing_wrong_words_anywhere_restores_the_official_result() {
    for (indices, passphrase, root) in official_indices() {
        let mut entry = SeedImport::new();
        entry.begin_words(indices.len()).unwrap();
        let last = indices.len() - 1;
        let wrong = [0, last / 2, last];
        for (position, &index) in indices.iter().enumerate() {
            let typed = if wrong.contains(&position) {
                (index + 1) % 2048
            } else {
                index
            };
            entry.push_word(typed).unwrap();
        }
        for position in wrong {
            entry.replace_word(position, indices[position]).unwrap();
        }
        for (position, &index) in indices.iter().enumerate() {
            assert_eq!(entry.word_at(position).unwrap(), index);
        }
        entry.finish_words().unwrap();
        assert_eq!(
            entry
                .choose_passphrase(Passphrase::from_bytes(passphrase.into_bytes()))
                .unwrap(),
            expected_fingerprint(&root)
        );
    }
}

#[test]
fn switching_word_count_discards_entry_and_accepts_the_new_count() {
    let m7 = vectors(include_str!("../../../test-vectors/bip/m7-bip39.json"));
    let case = m7["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|case| case["word_indices"].as_array().unwrap().len() == 12)
        .unwrap();
    let mut entry = SeedImport::new();
    assert_eq!(entry.word_target(), 12);
    entry.begin_words(24).unwrap();
    for _ in 0..5 {
        entry.push_word(7).unwrap();
    }
    entry.begin_words(12).unwrap();
    assert_eq!((entry.word_count(), entry.word_target()), (0, 12));
    assert!(matches!(
        entry.word_at(0),
        Err(ImportError::Seed(SeedError::InvalidPosition))
    ));
    for index in case["word_indices"].as_array().unwrap() {
        entry.push_word(index.as_u64().unwrap() as u16).unwrap();
    }
    entry.finish_words().unwrap();
    assert_eq!(entry.stage(), ImportStage::AwaitingPassphrase);
}

#[test]
fn invalid_positions_counts_and_steps_are_rejected_without_changing_entry() {
    let mut entry = SeedImport::new();
    entry.push_word(5).unwrap();
    assert!(matches!(
        entry.replace_word(1, 0),
        Err(ImportError::Seed(SeedError::InvalidPosition))
    ));
    assert!(matches!(
        entry.word_at(1),
        Err(ImportError::Seed(SeedError::InvalidPosition))
    ));
    assert!(matches!(
        entry.replace_word(0, 2048),
        Err(ImportError::Seed(SeedError::WordIndexOutOfRange))
    ));
    assert_eq!((entry.word_count(), entry.word_at(0).unwrap()), (1, 5));
    // Too few words is a caller error and must not clear the entry.
    assert!(matches!(
        entry.finish_words(),
        Err(ImportError::Seed(SeedError::InvalidWordCount))
    ));
    assert_eq!(entry.word_count(), 1);
    for _ in 1..12 {
        entry.push_word(5).unwrap();
    }
    assert!(matches!(
        entry.push_word(5),
        Err(ImportError::Seed(SeedError::TooManyWords))
    ));
    let negative = vectors(include_str!("../../../test-vectors/bip/bip39.json"));
    for case in negative["negative"].as_array().unwrap() {
        let count = case["mnemonic"].as_str().unwrap().split(' ').count();
        assert!(matches!(
            entry.begin_words(count),
            Err(ImportError::Seed(SeedError::InvalidWordCount))
        ));
        assert_eq!(entry.word_count(), 12);
    }
    entry.close();
    assert!(matches!(
        entry.begin_words(12),
        Err(ImportError::InvalidState)
    ));
    assert!(matches!(
        entry.replace_word(0, 1),
        Err(ImportError::InvalidState)
    ));
    assert!(matches!(entry.word_at(0), Err(ImportError::InvalidState)));
}

#[test]
fn completed_entry_waits_and_wrong_checksum_keeps_words_for_correction() {
    let (mut indices, _, _) = official_indices()
        .into_iter()
        .find(|(indices, _, _)| indices.len() == 24)
        .unwrap();
    let expected_last = *indices.last().unwrap();
    let mut entry = SeedImport::new();
    entry.begin_words(24).unwrap();
    // The lowest bit of the last word belongs to the checksum, so flipping it must fail.
    *indices.last_mut().unwrap() ^= 1;
    for &index in &indices {
        entry.push_word(index).unwrap();
    }
    assert_eq!(entry.stage(), ImportStage::EnteringWords);
    assert!(matches!(
        entry.finish_words(),
        Err(ImportError::Seed(SeedError::InvalidChecksum))
    ));
    assert_eq!((entry.word_count(), entry.word_target()), (24, 24));
    assert_eq!(entry.stage(), ImportStage::EnteringWords);
    assert_eq!(entry.word_at(23).unwrap(), expected_last ^ 1);
    entry.replace_word(23, expected_last).unwrap();
    entry.finish_words().unwrap();
    assert_eq!(entry.stage(), ImportStage::AwaitingPassphrase);
}

#[test]
fn resize_word_target_preserves_up_to_12_and_wipes_beyond_12() {
    let mut entry = SeedImport::new();
    for index in 0..8u16 {
        entry.push_word(index).unwrap();
    }
    entry.resize_word_target(24).unwrap();
    assert_eq!((entry.word_count(), entry.word_target()), (8, 24));
    for pos in 0..8 {
        assert_eq!(entry.word_at(pos).unwrap(), pos as u16);
    }

    // Shrinking back to 12 with <= 12 entered words keeps them intact.
    entry.resize_word_target(12).unwrap();
    assert_eq!((entry.word_count(), entry.word_target()), (8, 12));
    for pos in 0..8 {
        assert_eq!(entry.word_at(pos).unwrap(), pos as u16);
    }

    // Expanding to 24 and filling 13 words, then shrinking to 12 clears all words.
    entry.resize_word_target(24).unwrap();
    for index in 8..13u16 {
        entry.push_word(index).unwrap();
    }
    assert_eq!(entry.word_count(), 13);
    entry.resize_word_target(12).unwrap();
    assert_eq!((entry.word_count(), entry.word_target()), (0, 12));
    assert!(matches!(
        entry.resize_word_target(18),
        Err(ImportError::Seed(SeedError::InvalidWordCount))
    ));
}
