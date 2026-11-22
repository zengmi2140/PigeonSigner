use oms_ffi::{AddressChain, AppNetwork, SeedEntry, SessionError};

fn entry() -> std::sync::Arc<SeedEntry> {
    let entry = SeedEntry::new();
    for index in [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3] {
        entry.push_word(index).expect("BIP84 word index");
    }
    entry
}

#[test]
fn saved_profile_seed_authorization_checks_the_complete_account() {
    let original = entry();
    original.finish_words().unwrap();
    let fingerprint = original.choose_passphrase(vec![]).unwrap();
    let wallet = original
        .confirm(fingerprint, AppNetwork::Signet, 0)
        .unwrap();
    let account = wallet.confirmed_profile_account().unwrap();
    wallet.end_session();

    let matching = entry();
    matching.finish_words().unwrap();
    matching.choose_passphrase(vec![]).unwrap();
    let wallet = matching.confirm_profile(account.clone()).unwrap();
    assert_eq!(wallet.confirmed_profile_account().unwrap(), account);
    wallet.end_session();

    let other = entry();
    other.finish_words().unwrap();
    let fingerprint = other.choose_passphrase(b"other".to_vec()).unwrap();
    let wallet = other.confirm(fingerprint, AppNetwork::Signet, 0).unwrap();
    let other_xpub = wallet.confirmed_profile_account().unwrap().account_xpub;
    wallet.end_session();
    let mismatched = entry();
    mismatched.finish_words().unwrap();
    mismatched.choose_passphrase(vec![]).unwrap();
    let profile = oms_ffi::PublicWalletAccount {
        account_xpub: other_xpub,
        ..account
    };
    assert!(matches!(
        mismatched.confirm_profile(profile),
        Err(SessionError::WalletAccountMismatch)
    ));
    assert!(matches!(mismatched.step(), Ok(oms_ffi::ImportStep::Ended)));
}

#[test]
fn seed_establishes_the_selected_multisig_account_directly() {
    let seed = entry();
    seed.finish_words().unwrap();
    let fingerprint = seed.choose_passphrase(vec![]).unwrap();
    let wallet = seed
        .confirm_with_type(
            fingerprint,
            AppNetwork::Signet,
            3,
            oms_ffi::AccountType::P2wsh,
        )
        .unwrap();
    let snapshot = wallet.snapshot().unwrap();
    assert_eq!(snapshot.account_type, oms_ffi::AccountType::P2wsh);
    assert_eq!(snapshot.account, 3);
    assert_eq!(snapshot.path, "m/48h/1h/3h/2h");
    assert!(snapshot.descriptor.is_empty());
}

#[test]
fn changing_account_preserves_the_session_network() {
    for network in [AppNetwork::Bitcoin, AppNetwork::Signet] {
        let seed = entry();
        seed.finish_words().unwrap();
        let fingerprint = seed.choose_passphrase(vec![]).unwrap();
        let wallet = seed.confirm(fingerprint, network, 0).unwrap();
        wallet.change_account(1).unwrap();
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
fn wallet_requires_confirmation_and_matches_bip84() {
    let entry = entry();
    assert_eq!(
        entry.choose_passphrase(vec![]),
        Err(SessionError::InvalidState)
    );
    entry.finish_words().unwrap();
    let fingerprint = entry.choose_passphrase(vec![]).unwrap();
    assert_eq!(fingerprint, [0x73, 0xc5, 0xda, 0x0a]);
    let session = entry.confirm(fingerprint, AppNetwork::Bitcoin, 0).unwrap();
    let address = session.address(AddressChain::Receive, 0).unwrap();
    assert_eq!(address, "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu");
    assert!(
        session
            .verify_address(
                AddressChain::Receive,
                0,
                format!("bitcoin:{address}?amount=1")
            )
            .unwrap()
            .matches
    );
    assert!(
        !session
            .verify_address(AddressChain::Receive, 1, address)
            .unwrap()
            .matches
    );
    assert_eq!(session.snapshot().unwrap().path, "m/84h/0h/0h");
    session.change_account(1).unwrap();
    assert!(
        session
            .address(AddressChain::Receive, 0)
            .unwrap()
            .starts_with("bc1q")
    );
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
fn invalid_inputs_and_mismatch_do_not_leak_or_leave_live_handles() {
    let entry = entry();
    assert_eq!(entry.push_word(2048), Err(SessionError::WordOutOfRange));
    entry.finish_words().unwrap();
    assert_eq!(
        entry.choose_passphrase(vec![255]),
        Err(SessionError::InvalidPassphrase)
    );
    entry.choose_passphrase(vec![]).unwrap();
    assert!(matches!(
        entry.confirm(vec![0; 4], AppNetwork::Bitcoin, 0),
        Err(SessionError::FingerprintMismatch)
    ));
    assert_eq!(entry.push_word(3), Err(SessionError::InvalidState));
    assert_eq!(format!("{entry:?}"), "<redacted>");
    entry.end_import();
}

#[test]
fn close_races_with_account_reads_without_resurrecting_the_wallet() {
    let entry = entry();
    entry.finish_words().unwrap();
    let fingerprint = entry.choose_passphrase(vec![]).unwrap();
    let wallet = entry.confirm(fingerprint, AppNetwork::Signet, 0).unwrap();
    assert_eq!(
        wallet.change_account(1 << 31),
        Err(SessionError::InvalidAccount)
    );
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
fn malformed_confirmation_and_invalid_initial_account_end_import() {
    for invalid_account in [false, true] {
        let entry = entry();
        entry.finish_words().unwrap();
        let fingerprint = entry.choose_passphrase(vec![]).unwrap();
        let result = if invalid_account {
            entry.confirm(fingerprint, AppNetwork::Bitcoin, 1 << 31)
        } else {
            entry.confirm(vec![0; 3], AppNetwork::Bitcoin, 0)
        };
        let error = result.unwrap_err();
        assert_eq!(
            error,
            if invalid_account {
                SessionError::InvalidAccount
            } else {
                SessionError::FingerprintMismatch
            }
        );
        assert_eq!(entry.push_word(3), Err(SessionError::InvalidState));
    }
}

#[test]
fn finds_scanned_address_path_in_the_current_account() {
    let entry = entry();
    entry.finish_words().unwrap();
    let fingerprint = entry.choose_passphrase(vec![]).unwrap();
    let session = entry.confirm(fingerprint, AppNetwork::Signet, 0).unwrap();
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
fn seed_entry_supports_word_count_switch_and_positional_edits() {
    let entry = SeedEntry::new();
    assert_eq!(entry.word_target(), Ok(12));
    assert_eq!(entry.begin_words(18), Err(SessionError::InvalidWordCount));
    entry.begin_words(24).unwrap();
    entry.push_word(9).unwrap();
    entry.begin_words(12).unwrap();
    assert_eq!((entry.word_count(), entry.word_target()), (Ok(0), Ok(12)));
    // External BIP84 mnemonic, entered with the first and last words wrong.
    let official = [0u16, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3];
    for (position, &index) in official.iter().enumerate() {
        let typed = if position == 0 || position == 11 {
            100
        } else {
            index
        };
        entry.push_word(typed).unwrap();
    }
    assert_eq!(entry.push_word(0), Err(SessionError::TooManyWords));
    assert_eq!(
        entry.replace_word(12, 0),
        Err(SessionError::InvalidPosition)
    );
    assert_eq!(entry.word_at(12), Err(SessionError::InvalidPosition));
    assert_eq!(
        entry.replace_word(0, 2048),
        Err(SessionError::WordOutOfRange)
    );
    entry.replace_word(0, 0).unwrap();
    entry.replace_word(11, 3).unwrap();
    for (position, &index) in official.iter().enumerate() {
        assert_eq!(entry.word_at(position as u32), Ok(index));
    }
    entry.finish_words().unwrap();
    assert_eq!(entry.word_at(0), Err(SessionError::InvalidState));
    assert_eq!(
        entry.choose_passphrase(vec![]).unwrap(),
        [0x73, 0xc5, 0xda, 0x0a]
    );
}

#[test]
fn seed_entry_checksum_failure_keeps_words_for_correction() {
    let entry = SeedEntry::new();
    for _ in 0..12 {
        entry.push_word(0).unwrap();
    }
    assert_eq!(entry.finish_words(), Err(SessionError::InvalidChecksum));
    assert_eq!(entry.word_count(), Ok(12));
    assert_eq!(entry.word_at(11), Ok(0));
    entry.replace_word(11, 3).unwrap();
    entry.finish_words().unwrap();
    assert!(matches!(entry.step(), Ok(oms_ffi::ImportStep::Passphrase)));

    let cleared = SeedEntry::new();
    for _ in 0..12 {
        cleared.push_word(0).unwrap();
    }
    assert_eq!(cleared.finish_words(), Err(SessionError::InvalidChecksum));
    cleared.clear_words().unwrap();
    assert_eq!(cleared.word_count(), Ok(0));
    assert_eq!(cleared.word_at(0), Err(SessionError::InvalidPosition));
}
