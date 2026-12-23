use oms_ffi::{
    AppNetwork, CardInitBackupEntry, CardModel, PassphraseInput, PublicWalletAccount, SessionError,
    WalletSession,
};

fn open_p2wpkh_profile(
    indices: &[u16],
    passphrase: &str,
    network: AppNetwork,
    account: u32,
) -> std::sync::Arc<WalletSession> {
    let entry = CardInitBackupEntry::new();
    entry.begin_words(indices.len() as u32).expect("word count");
    for &index in indices {
        entry.push_word(index).expect("external word index");
    }
    entry.finish_words().expect("checksum");
    let material = if passphrase.is_empty() {
        entry
            .choose_empty_passphrase(network, account)
            .expect("empty passphrase")
    } else {
        let typed = || {
            let input = PassphraseInput::new();
            for ch in passphrase.chars() {
                input.append_scalar(ch as u32).expect("scalar");
            }
            let revision = input.begin_review().expect("review");
            (input, revision)
        };
        let (input, revision) = typed();
        let (confirmation, confirmation_revision) = typed();
        entry
            .choose_passphrase_input(
                input,
                revision,
                confirmation,
                confirmation_revision,
                network,
                account,
            )
            .expect("passphrase")
    };
    let expected = material.account();
    let master_fingerprint: String = expected
        .master_fingerprint
        .iter()
        .map(|b| format!("{b:02X}"))
        .collect();
    let public_account = PublicWalletAccount {
        network,
        account_type: oms_ffi::AccountType::P2wpkh,
        derivation_path: expected.path,
        master_fingerprint,
        account_xpub: expected.account_xpub,
        multisig_descriptor: None,
    };
    let authentikey = vec![
        0x02, 0x79, 0xbe, 0x66, 0x7e, 0xf9, 0xdc, 0xbb, 0xac, 0x55, 0xa0, 0x62, 0x95, 0xce, 0x87,
        0x0b, 0x07, 0x02, 0x9b, 0xfc, 0xdb, 0x2d, 0xce, 0x28, 0xd9, 0x59, 0xf2, 0x81, 0x5b, 0x16,
        0xf8, 0x17, 0x98,
    ];
    WalletSession::open_card_profile(public_account, CardModel::SatochipV0_16, authentikey)
        .expect("open card profile")
}

#[test]
fn reviewed_transaction_is_frozen_and_bound_to_the_current_wallet() {
    let vectors: serde_json::Value =
        serde_json::from_str(include_str!("../../../test-vectors/psbt/seedsigner.json")).unwrap();
    let case = &vectors["cases"][1];
    let indices: Vec<u16> = vectors["wallets"]["seed"]["word_indices"]
        .as_array()
        .unwrap()
        .iter()
        .map(|w| w.as_u64().unwrap() as u16)
        .collect();
    let wallet = open_p2wpkh_profile(&indices, "", AppNetwork::Signet, 0);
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
    let next = wallet
        .clone()
        .import_transaction(case["psbt_base64"].as_str().unwrap().as_bytes().to_vec())
        .unwrap();
    assert!(next.review().unwrap().transaction_id > review.transaction_id);
    assert!(matches!(
        transaction.review(),
        Err(SessionError::InvalidState)
    ));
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
        let indices: Vec<u16> = source["word_indices"]
            .as_array()
            .unwrap()
            .iter()
            .map(|w| w.as_u64().unwrap() as u16)
            .collect();
        let raw_passphrase = source["passphrase"].as_str().unwrap();
        let wallet = open_p2wpkh_profile(&indices, raw_passphrase, AppNetwork::Signet, 0);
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
    let pending_account = PublicWalletAccount {
        multisig_descriptor: None,
        ..account
    };
    let pending = PublicWallet::restore(pending_account.clone()).unwrap();
    assert_eq!(
        pending.export_account().unwrap().xpub,
        pending_account.account_xpub
    );
    assert!(pending.address(AddressChain::Receive, 0).is_err());
    assert!(
        pending
            .review(case["psbt"].as_str().unwrap().as_bytes().to_vec(), false)
            .is_err()
    );
    let registered_key = vec![
        0x02, 0x79, 0xbe, 0x66, 0x7e, 0xf9, 0xdc, 0xbb, 0xac, 0x55, 0xa0, 0x62, 0x95, 0xce, 0x87,
        0x0b, 0x07, 0x02, 0x9b, 0xfc, 0xdb, 0x2d, 0xce, 0x28, 0xd9, 0x59, 0xf2, 0x81, 0x5b, 0x16,
        0xf8, 0x17, 0x98,
    ];
    let bound =
        WalletSession::open_card_profile(pending_account, CardModel::SatochipV0_16, registered_key)
            .unwrap();
    let preview = bound
        .preview_multisig(case["policy"].as_str().unwrap().into())
        .unwrap();
    assert_eq!(
        bound.confirm_multisig(preview),
        Err(SessionError::InvalidState)
    );
    let psbt = case["psbt"].as_str().unwrap().as_bytes().to_vec();
    let unconfirmed = bound.clone().import_transaction(psbt.clone()).unwrap();
    assert!(matches!(
        unconfirmed.review(),
        Err(SessionError::ReviewRejected { .. })
    ));
    drop(unconfirmed);
    let limited = bound
        .import_transaction_with_policy(psbt, true, true)
        .unwrap();
    let review = limited.review().unwrap();
    assert!(review.change.is_empty());
    assert_eq!(review.multisig_threshold, None);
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
    let wallet = open_p2wpkh_profile(
        &[0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3],
        "",
        AppNetwork::Bitcoin,
        0,
    );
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
