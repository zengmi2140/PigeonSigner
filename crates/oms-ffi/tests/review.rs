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
    let fingerprint = entry.choose_passphrase(vec![]).unwrap();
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
    assert!(review.warnings.is_empty());
    assert_eq!(review.fee_rate, "35.4");
    wallet.change_account(AppNetwork::Signet, 1).unwrap();
    assert!(matches!(
        transaction.review(),
        Err(SessionError::InvalidState)
    ));
    wallet.change_account(AppNetwork::Signet, 0).unwrap();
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
        let fingerprint = entry
            .choose_passphrase(source["passphrase"].as_str().unwrap().as_bytes().to_vec())
            .unwrap();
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
