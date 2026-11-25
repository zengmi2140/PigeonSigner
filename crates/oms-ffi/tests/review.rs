use oms_ffi::{AppNetwork, SeedEntry, SessionError};

#[test]
fn reviewed_transaction_is_frozen_and_bound_to_the_current_wallet() {
    let vectors: serde_json::Value =
        serde_json::from_str(include_str!("../../../test-vectors/psbt/seedsigner.json")).unwrap();
    let case = &vectors["cases"][1];
    let entry = SeedEntry::new();
    for index in vectors["wallets"]["seed"]["word_indices"]
        .as_array()
        .unwrap()
    {
        entry
            .push_word(index.as_u64().unwrap() as u16)
            .expect("external word index");
    }
    entry.finish_words().unwrap();
    let fingerprint = entry.choose_empty_passphrase().unwrap();
    let wallet = entry.confirm(fingerprint, AppNetwork::Signet, 0).unwrap();
    let transaction = wallet
        .clone()
        .import_transaction(case["psbt_base64"].as_str().unwrap().as_bytes().to_vec())
        .unwrap();
    let review = transaction.review().unwrap();
    assert_eq!(
        review.fee_sat,
        case["expected"]["fee_sat"].as_u64().unwrap()
    );
    assert_eq!(review.payments.len(), 1);
    assert_eq!(
        review.payments[0].amount_sat,
        case["expected"]["payment_sat"].as_u64().unwrap()
    );
    assert_eq!(
        review.change[0].amount_sat,
        case["expected"]["change_sat"].as_u64().unwrap()
    );
    assert_eq!(review.payments[0].amount_btc, "0.01000000");
    assert_eq!(review.payments[0].amount_sat_formatted, "1,000,000");
    assert_eq!(review.change[0].amount_sat_formatted, "98,995,000");
    assert!(review.fee_verified);
    assert_eq!(review.fee_sat_formatted, "5,000");
    assert_eq!(review.total_payment_sat, 1_000_000);
    assert_eq!(review.total_payment_btc, "0.01000000");
    assert_eq!(review.total_payment_sat_formatted, "1,000,000");
    assert_eq!(review.total_spend_sat, Some(1_005_000));
    assert_eq!(review.total_spend_btc.as_deref(), Some("0.01005000"));
    assert_eq!(
        review.total_spend_sat_formatted.as_deref(),
        Some("1,005,000")
    );
    assert_eq!(review.fee_percent.as_deref(), Some("0.50%"));
    assert!(review.warnings.is_empty());
    assert_eq!(review.fee_rate, "35.4");
    wallet.change_account(1).unwrap();
    assert!(matches!(
        transaction.review(),
        Err(SessionError::InvalidState)
    ));
    wallet.change_account(0).unwrap();
    assert!(matches!(
        transaction.review(),
        Err(SessionError::InvalidState)
    ));
    let next = wallet
        .clone()
        .import_transaction(case["psbt_base64"].as_str().unwrap().as_bytes().to_vec())
        .unwrap();
    assert!(next.review().unwrap().transaction_id > review.transaction_id);
    let invalid = wallet.clone().import_transaction(vec![0, 1, 2]).unwrap();
    assert!(
        matches!(invalid.review(), Err(SessionError::ReviewRejected { code, reason }) if code == "malformed" && !reason.is_empty())
    );
    assert!(matches!(next.review(), Err(SessionError::InvalidState)));
    assert_eq!(format!("{transaction:?}"), "<redacted>");
    wallet.end_session();
    assert!(matches!(
        transaction.review(),
        Err(SessionError::SessionEnded)
    ));
}

#[test]
fn external_review_fields_survive_the_bridge() {
    let vectors: serde_json::Value =
        serde_json::from_str(include_str!("../../../test-vectors/psbt/seedsigner.json")).unwrap();
    for case in vectors["cases"].as_array().unwrap() {
        let source = &vectors["wallets"][case["wallet"].as_str().unwrap()];
        let entry = SeedEntry::new();
        for index in source["word_indices"].as_array().unwrap() {
            entry
                .push_word(index.as_u64().unwrap() as u16)
                .expect("external word index");
        }
        entry.finish_words().unwrap();
        let raw_passphrase = source["passphrase"].as_str().unwrap();
        let fingerprint = if raw_passphrase.is_empty() {
            entry.choose_empty_passphrase().unwrap()
        } else {
            let input = oms_ffi::PassphraseInput::new();
            for ch in raw_passphrase.chars() {
                input.append_scalar(ch as u32).unwrap();
            }
            let rev = input.begin_review().unwrap();
            entry.choose_passphrase_input(input, rev).unwrap()
        };
        let wallet = entry.confirm(fingerprint, AppNetwork::Signet, 0).unwrap();
        let transaction = wallet
            .clone()
            .import_transaction(case["psbt_base64"].as_str().unwrap().as_bytes().to_vec())
            .unwrap();
        if case["expected"]["result"] == "review" {
            let review = transaction.review().unwrap();
            let expected = &case["expected"];
            assert_eq!(review.fee_sat, expected["fee_sat"].as_u64().unwrap());
            assert_eq!(review.input_sat, expected["input_sat"].as_u64().unwrap());
            assert_eq!(review.network, AppNetwork::Signet);
            assert!(!review.signed_inputs.is_empty());
            assert_eq!(transaction.review().unwrap(), review);
            if let Some(warnings) = expected["warnings"].as_array() {
                assert_eq!(
                    review
                        .warnings
                        .iter()
                        .map(|w| w.code.as_str())
                        .collect::<Vec<_>>(),
                    warnings
                        .iter()
                        .map(|w| w.as_str().unwrap())
                        .collect::<Vec<_>>()
                );
            }
        } else {
            assert!(transaction.review().is_err());
        }
        wallet.end_session();
        assert!(matches!(
            transaction.review(),
            Err(SessionError::SessionEnded)
        ));
    }
}

#[test]
fn public_multisig_reviews_a_core_psbt_without_a_signer() {
    use oms_ffi::{AccountType, AddressChain, PublicWallet, PublicWalletAccount};
    let vector: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/psbt/multisig-core.json"
    ))
    .unwrap();
    let case = vector["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|case| case["type"] == "p2wsh")
        .unwrap();
    let xpub = case["cosigner"]
        .as_str()
        .unwrap()
        .split_once(']')
        .unwrap()
        .1;
    let account = PublicWalletAccount {
        network: AppNetwork::Signet,
        account_type: AccountType::P2wsh,
        derivation_path: "m/48h/1h/0h/2h".into(),
        master_fingerprint: "73C5DA0A".into(),
        account_xpub: xpub.into(),
        multisig_descriptor: Some(case["policy"].as_str().unwrap().into()),
    };
    let wallet = PublicWallet::restore(account.clone()).unwrap();
    assert_eq!(wallet.export_account().unwrap().xpub, xpub);
    let receive = case["receive"][0]
        .as_str()
        .unwrap()
        .replacen("bcrt1", "tb1", 1);
    // The witness program is the same on Signet and regtest. Their Bech32
    // checksums differ, so compare the payload only against the Core vector.
    let address = wallet.address(AddressChain::Receive, 0).unwrap();
    assert_eq!(address[..address.len() - 6], receive[..receive.len() - 6]);
    for chain in [AddressChain::Receive, AddressChain::Change] {
        for index in [0, 199] {
            let address = wallet.address(chain, index).unwrap();
            let found = wallet
                .find_address(format!("bitcoin:{address}?amount=1"))
                .unwrap()
                .unwrap();
            assert_eq!((found.chain, found.index), (chain, index));
        }
        let outside = wallet.address(chain, 200).unwrap();
        assert_eq!(wallet.find_address(outside).unwrap(), None);
    }
    assert_eq!(
        wallet.find_address("invalid".into()),
        Err(SessionError::InvalidAddress)
    );
    let psbt = case["psbt"].as_str().unwrap().as_bytes().to_vec();
    let review = wallet.review(psbt, true).unwrap();
    assert_eq!(review.session_id, 0);
    assert_eq!(review.transaction_id, 0);
    assert_eq!(
        review.multisig_threshold,
        Some(case["threshold"].as_u64().unwrap() as u32)
    );
    assert_eq!(review.fee_sat, 100_000);
    assert!(matches!(
        wallet.review(vec![0, 1, 2], false),
        Err(SessionError::ReviewRejected { .. })
    ));
    assert!(matches!(
        PublicWallet::restore(PublicWalletAccount {
            multisig_descriptor: None,
            ..account
        }),
        Err(SessionError::InvalidAccount)
    ));
    assert_eq!(
        oms_ffi::detect_qr_text_network_hint("tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx".into()),
        Some(AppNetwork::Signet)
    );
    assert_eq!(
        oms_ffi::detect_qr_text_network_hint("bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4".into()),
        Some(AppNetwork::Bitcoin)
    );
    assert_eq!(
        oms_ffi::detect_psbt_network_hint(case["psbt"].as_str().unwrap().as_bytes().to_vec()),
        Some(AppNetwork::Signet)
    );
}

#[test]
fn unverified_multi_input_review_snapshot_omits_total_spend_and_fee_percent() {
    let vectors: serde_json::Value =
        serde_json::from_str(include_str!("../../../test-vectors/psbt/shieldsigner.json")).unwrap();
    let case = vectors["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|case| case["id"] == "NORMAL-4_multi_input")
        .unwrap();
    let entry = SeedEntry::new();
    for _ in 0..11 {
        entry.push_word(0).unwrap();
    }
    entry.push_word(3).unwrap();
    entry.finish_words().unwrap();
    let fingerprint = entry.choose_empty_passphrase().unwrap();
    let wallet = entry.confirm(fingerprint, AppNetwork::Bitcoin, 0).unwrap();
    let tx = wallet
        .clone()
        .import_transaction(case["psbt_base64"].as_str().unwrap().as_bytes().to_vec())
        .unwrap();
    let review = tx.review().unwrap();
    assert!(!review.fee_verified);
    assert_eq!(
        review.total_payment_sat,
        review.payments.iter().map(|p| p.amount_sat).sum::<u64>()
    );
    assert!(!review.total_payment_btc.is_empty());
    assert!(!review.total_payment_sat_formatted.is_empty());
    assert!(!review.fee_sat_formatted.is_empty());
    assert_eq!(review.total_spend_sat, None);
    assert_eq!(review.total_spend_btc, None);
    assert_eq!(review.total_spend_sat_formatted, None);
    assert_eq!(review.fee_percent, None);
    wallet.end_session();
}
