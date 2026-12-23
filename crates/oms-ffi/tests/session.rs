use oms_ffi::{
    AddressChain, AppNetwork, CardInitBackupEntry, CardInitError, CardModel, PassphraseInput,
    PublicWalletAccount, SessionError, WalletSession,
};

fn open_card_profile(network: AppNetwork, account: u32) -> std::sync::Arc<WalletSession> {
    let entry = CardInitBackupEntry::new();
    for index in [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3] {
        entry.push_word(index).expect("BIP84 word index");
    }
    entry.finish_words().expect("checksum");
    let material = entry
        .choose_empty_passphrase(network, account)
        .expect("empty passphrase");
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
fn profile_preserves_the_session_network() {
    for network in [AppNetwork::Bitcoin, AppNetwork::Signet] {
        let wallet = open_card_profile(network, 1);
        let snapshot = wallet.snapshot().unwrap();
        assert_eq!(snapshot.network, network);
        assert_eq!(snapshot.account, 1);
        assert_eq!(
            snapshot.path,
            if network == AppNetwork::Bitcoin {
                "m/84h/0h/1h"
            } else {
                "m/84h/1h/1h"
            }
        );
        wallet.end_session();
    }
}

#[test]
fn wallet_matches_bip84_and_refuses_calls_after_end_session() {
    let session = open_card_profile(AppNetwork::Bitcoin, 0);
    let address = session.address(AddressChain::Receive, 0).unwrap();
    assert_eq!(address, "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu");
    assert_eq!(session.snapshot().unwrap().path, "m/84h/0h/0h");
    session.end_session();
    assert!(matches!(
        session.snapshot(),
        Err(SessionError::SessionEnded)
    ));
    assert_eq!(
        session.address(AddressChain::Receive, 0),
        Err(SessionError::SessionEnded)
    );
}

#[test]
fn invalid_inputs_do_not_leak_or_leave_live_handles() {
    let entry = CardInitBackupEntry::new();
    assert!(matches!(
        entry.push_word(2048),
        Err(CardInitError::WordOutOfRange)
    ));
    for index in [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3] {
        entry.push_word(index).expect("word");
    }
    entry.finish_words().unwrap();
    let bad_input = PassphraseInput::new();
    let bad_confirmation = PassphraseInput::new();
    assert_eq!(
        bad_input.append_scalar(0xd800),
        Err(SessionError::InvalidPassphrase)
    );
    assert!(matches!(
        entry.choose_passphrase_input(bad_input, 0, bad_confirmation, 0, AppNetwork::Bitcoin, 0),
        Err(CardInitError::InvalidState)
    ));
    assert_eq!(format!("{entry:?}"), "<redacted>");
    entry.cancel();
}

#[test]
fn close_races_with_account_reads_without_resurrecting_the_wallet() {
    let wallet = open_card_profile(AppNetwork::Signet, 0);
    assert_eq!(
        wallet.address(AddressChain::Receive, 1 << 31),
        Err(SessionError::InvalidAccount)
    );
    std::thread::scope(|scope| {
        for _ in 0..4 {
            let wallet = &wallet;
            scope.spawn(move || {
                for _ in 0..20 {
                    match wallet.address(AddressChain::Receive, 0) {
                        Ok(address) => assert!(address.starts_with("tb1q")),
                        Err(error) => assert_eq!(error, SessionError::SessionEnded),
                    }
                }
            });
        }
        wallet.end_session();
    });
    assert_eq!(
        wallet.address(AddressChain::Receive, 0),
        Err(SessionError::SessionEnded)
    );
    assert_eq!(format!("{wallet:?}"), "<redacted>");
}

#[test]
fn finds_scanned_address_path_in_the_current_account() {
    let session = open_card_profile(AppNetwork::Signet, 0);
    let change = session.address(AddressChain::Change, 150).unwrap();
    let found = session
        .find_address(format!("bitcoin:{}?amount=1", change.to_uppercase()))
        .unwrap()
        .expect("own change address");
    assert_eq!(found.chain, AddressChain::Change);
    assert_eq!(found.index, 150);
    assert_eq!(found.path, "m/84h/1h/0h/1/150");
    assert_eq!(found.address, change);
    let outside = session.address(AddressChain::Receive, 200).unwrap();
    assert_eq!(session.find_address(outside), Ok(None));
    assert_eq!(
        session.find_address("not an address".into()),
        Err(SessionError::InvalidAddress)
    );
    session.end_session();
    assert_eq!(
        session.find_address(change),
        Err(SessionError::SessionEnded)
    );
}

#[test]
fn backup_entry_supports_word_count_switch_and_positional_edits() {
    let entry = CardInitBackupEntry::new();
    assert!(matches!(
        entry.begin_words(18),
        Err(CardInitError::InvalidWordCount)
    ));
    entry.begin_words(24).unwrap();
    entry.push_word(9).unwrap();
    entry.resize_word_target(12).unwrap();
    assert_eq!(entry.word_count().unwrap(), 1);
    assert_eq!(entry.word_at(0).unwrap(), 9);
    entry.resize_word_target(24).unwrap();
    assert_eq!(entry.word_count().unwrap(), 1);
    assert_eq!(entry.word_at(0).unwrap(), 9);
    entry.begin_words(12).unwrap();
    assert_eq!(entry.word_count().unwrap(), 0);
    let official = [0u16, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3];
    for (position, &index) in official.iter().enumerate() {
        let typed = if position == 0 || position == 11 {
            100
        } else {
            index
        };
        entry.push_word(typed).unwrap();
    }
    assert!(matches!(
        entry.push_word(0),
        Err(CardInitError::TooManyWords)
    ));
    assert!(matches!(
        entry.replace_word(12, 0),
        Err(CardInitError::InvalidPosition)
    ));
    assert!(matches!(
        entry.word_at(12),
        Err(CardInitError::InvalidPosition)
    ));
    assert!(matches!(
        entry.replace_word(0, 2048),
        Err(CardInitError::WordOutOfRange)
    ));
    entry.replace_word(0, 0).unwrap();
    entry.replace_word(11, 3).unwrap();
    for (position, &index) in official.iter().enumerate() {
        assert_eq!(entry.word_at(position as u32).unwrap(), index);
    }
    entry.finish_words().unwrap();
    assert!(matches!(entry.word_at(0), Err(CardInitError::InvalidState)));
    let material = entry
        .choose_empty_passphrase(AppNetwork::Bitcoin, 0)
        .unwrap();
    assert_eq!(
        material.account().master_fingerprint,
        vec![0x73, 0xc5, 0xda, 0x0a]
    );
}

#[test]
fn backup_entry_checksum_failure_keeps_words_for_correction() {
    let entry = CardInitBackupEntry::new();
    for _ in 0..12 {
        entry.push_word(0).unwrap();
    }
    assert!(matches!(
        entry.finish_words(),
        Err(CardInitError::InvalidChecksum)
    ));
    assert_eq!(entry.word_count().unwrap(), 12);
    assert_eq!(entry.word_at(11).unwrap(), 0);
    entry.replace_word(11, 3).unwrap();
    entry.finish_words().unwrap();
    assert!(matches!(entry.step(), Ok(oms_ffi::ImportStep::Passphrase)));

    let cleared = CardInitBackupEntry::new();
    for _ in 0..12 {
        cleared.push_word(0).unwrap();
    }
    assert!(matches!(
        cleared.finish_words(),
        Err(CardInitError::InvalidChecksum)
    ));
    cleared.clear_words().unwrap();
    assert_eq!(cleared.word_count().unwrap(), 0);
    assert!(matches!(
        cleared.word_at(0),
        Err(CardInitError::InvalidPosition)
    ));
}
