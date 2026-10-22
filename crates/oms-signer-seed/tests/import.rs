use oms_signer_seed::{ImportError, ImportStage, Passphrase, SeedImport};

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
    // External BIP84 fixture, also recorded in preparation/ffi-expectations.json.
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
