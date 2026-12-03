use bitcoin::NetworkKind;
use bitcoin::bip32::{ChildNumber as Bip32ChildNumber, Xpriv, Xpub};
use bitcoin::secp256k1::Secp256k1;
use oms_signer_api::{CardChannel, ChannelError, ChildNumber, DerivationPath};
use serde_json::Value;
use std::sync::Arc;
use std::time::Duration;
use zeroize::Zeroizing;

use crate::card_double::Vectors;
use crate::wallet::{ExpectedWalletAccount, verify_wallet_with_random};
use crate::{BIP39_SEED_LEN, CardPin, CardTrust, KeycardError, PendingWallet, WalletSetupStatus};

fn wallet_vectors() -> Value {
    serde_json::from_str(include_str!(
        "../../../test-vectors/keycard/wallet-vectors.json"
    ))
    .expect("wallet vector parses")
}

fn bytes(value: &Value) -> Vec<u8> {
    hex::decode(value.as_str().expect("hex vector")).expect("hex")
}

fn seed() -> Zeroizing<[u8; BIP39_SEED_LEN]> {
    let bytes = bytes(&wallet_vectors()["seed_hex"]);
    Zeroizing::new(bytes.try_into().expect("64-byte BIP39 seed"))
}

/// The account the official BIP84 vector requires, derived with the approved library.
/// The vector's public fields are asserted here so the expectation cannot drift from it.
fn expected_account(identity: [u8; 33]) -> ExpectedWalletAccount {
    let vector = wallet_vectors();
    let secp = Secp256k1::new();
    let seed = seed();
    let master = Xpriv::new_master(NetworkKind::Main, seed.as_slice()).expect("master");
    assert_eq!(
        master.private_key.public_key(&secp).serialize().as_slice(),
        bytes(&vector["root"]["public_key"])
    );
    assert_eq!(
        master.chain_code.to_bytes().as_slice(),
        bytes(&vector["root"]["chain_code"])
    );
    let children = [
        Bip32ChildNumber::from_hardened_idx(84).unwrap(),
        Bip32ChildNumber::from_hardened_idx(0).unwrap(),
        Bip32ChildNumber::from_hardened_idx(0).unwrap(),
    ];
    let account_private = master.derive_priv(&secp, &children).expect("account key");
    let account = Xpub::from_priv(&secp, &account_private);
    assert_eq!(
        account.public_key.serialize().as_slice(),
        bytes(&vector["account"]["public_key"])
    );
    assert_eq!(
        account.chain_code.to_bytes().as_slice(),
        bytes(&vector["account"]["chain_code"])
    );
    let child = account
        .derive_pub(
            &secp,
            &[
                Bip32ChildNumber::from_normal_idx(0).unwrap(),
                Bip32ChildNumber::from_normal_idx(0).unwrap(),
            ],
        )
        .expect("child key");
    assert_eq!(
        child.public_key.serialize().as_slice(),
        bytes(&vector["child"]["public_key"])
    );
    ExpectedWalletAccount {
        identity_public_key: identity,
        path: DerivationPath::new(vec![
            ChildNumber::hardened(84).unwrap(),
            ChildNumber::hardened(0).unwrap(),
            ChildNumber::hardened(0).unwrap(),
        ])
        .expect("BIP84 path"),
        master_fingerprint: crate::account::fingerprint(
            &master.private_key.public_key(&secp).serialize(),
        ),
        account_xpub: account.encode(),
        child_0_0_public_key: child.public_key.serialize(),
    }
}

fn wallet(identity: [u8; 33]) -> PendingWallet {
    PendingWallet::new(Box::new(seed()), expected_account(identity))
}

fn pin() -> CardPin {
    Vectors::load().pin()
}

/// Every authorization needs the fixed handshake randomness the double answers.
fn write(
    wallet: &PendingWallet,
    card: &std::sync::Arc<crate::card_double::SimulatedCard>,
    vectors: &Vectors,
    before_send: impl FnOnce() -> bool,
) -> Result<WalletSetupStatus, KeycardError> {
    wallet.write_with_random(
        card.clone(),
        &vectors.trust(),
        &pin(),
        &mut vectors.random(),
        before_send,
    )
}

fn verify(
    wallet: &PendingWallet,
    card: &std::sync::Arc<crate::card_double::SimulatedCard>,
    vectors: &Vectors,
) -> Result<WalletSetupStatus, KeycardError> {
    verify_wallet_with_random(
        card.clone(),
        &vectors.trust(),
        &pin(),
        wallet.expected(),
        &mut vectors.random(),
    )
}

#[test]
fn the_write_sends_the_vector_seed_once_and_reads_back_the_official_account() {
    let vectors = Vectors::load();
    let card = vectors.card().without_wallet();
    let wallet = wallet(vectors.trusted_card());
    assert_eq!(
        write(&wallet, &card, &vectors, || true),
        Ok(WalletSetupStatus { has_wallet: true })
    );

    let load_keys = card.load_key_commands();
    assert_eq!(load_keys.len(), 1, "exactly one LOAD KEY");
    let command = &load_keys[0];
    assert_eq!(&command[..5], &[0x80, 0xD0, 0x03, 0x00, 64]);
    assert_eq!(
        &command[5..],
        seed().as_slice(),
        "the payload is the BIP39 seed"
    );
    assert!(card.has_wallet());
    let uid = card.wallet_key_uid().expect("wallet key");
    assert_eq!(uid.as_slice(), bytes(&wallet_vectors()["key_uid"]));

    // The PIN and the authenticated status precede the seed on the same channel.
    let commands = card.commands();
    let pin_at = commands.iter().position(|c| c[1] == 0x20).expect("PIN");
    let status_at = commands.iter().position(|c| c[1] == 0xF2).expect("status");
    let seed_at = commands.iter().position(|c| c[1] == 0xD0).expect("seed");
    assert!(pin_at < status_at && status_at < seed_at);
    assert_eq!(commands[pin_at].len(), 5 + 6);
}

#[test]
fn the_first_readback_has_no_pending_seed() {
    struct ReadbackCheck {
        card: Arc<crate::card_double::SimulatedCard>,
        wallet: Arc<PendingWallet>,
    }

    impl CardChannel for ReadbackCheck {
        fn transmit(&self, command: &[u8]) -> Result<Vec<u8>, ChannelError> {
            if self.card.has_wallet() {
                assert!(
                    !self.wallet.has_pending_seed(),
                    "seed survived into readback"
                );
            }
            self.card.transmit(command)
        }

        fn is_connected(&self) -> bool {
            self.card.is_connected()
        }

        fn set_timeout(&self, timeout: Duration) -> Result<(), ChannelError> {
            self.card.set_timeout(timeout)
        }

        fn close(&self) {
            self.card.close();
        }
    }

    let vectors = Vectors::load();
    let card = vectors.card().without_wallet();
    let wallet = Arc::new(wallet(vectors.trusted_card()));
    let checked = Arc::new(ReadbackCheck {
        card,
        wallet: wallet.clone(),
    });
    assert_eq!(
        wallet.write_with_random(
            checked,
            &vectors.trust(),
            &pin(),
            &mut vectors.random(),
            || true
        ),
        Ok(WalletSetupStatus { has_wallet: true })
    );
}

#[test]
fn a_card_that_already_holds_a_wallet_receives_no_load_key() {
    let vectors = Vectors::load();
    let card = vectors.card().with_wallet(seed().as_slice());
    let wallet = wallet(vectors.trusted_card());
    assert_eq!(
        write(&wallet, &card, &vectors, || true),
        Err(KeycardError::AlreadySeeded)
    );
    assert!(card.load_key_commands().is_empty());
    assert_eq!(
        card.wallet_key_uid(),
        Some(
            bytes(&wallet_vectors()["key_uid"])
                .try_into()
                .expect("key uid")
        )
    );
}

#[test]
fn a_different_card_receives_no_pin_and_no_seed() {
    let vectors = Vectors::load();
    let card = vectors.card();
    let wallet = wallet([0x02; 33]);
    assert_eq!(
        write(&wallet, &card, &vectors, || true),
        Err(KeycardError::IdentityMismatch)
    );
    assert!(card.verify_pin_commands().is_empty());
    assert!(card.load_key_commands().is_empty());
}

#[test]
fn a_card_without_a_pin_receives_no_pin_and_no_seed() {
    let vectors = Vectors::load();
    let card = vectors.card().without_pin();
    let wallet = wallet(vectors.trusted_card());
    assert_eq!(
        write(&wallet, &card, &vectors, || true),
        Err(KeycardError::NotInitialized)
    );
    assert!(card.verify_pin_commands().is_empty());
    assert!(card.load_key_commands().is_empty());
}

#[test]
fn a_cancelled_write_sends_the_pin_but_never_the_seed() {
    let vectors = Vectors::load();
    let card = vectors.card().without_wallet();
    let wallet = wallet(vectors.trusted_card());
    assert_eq!(
        write(&wallet, &card, &vectors, || false),
        Err(KeycardError::SessionEnded)
    );
    assert_eq!(card.verify_pin_commands().len(), 1);
    assert!(card.load_key_commands().is_empty());
    assert!(!card.has_wallet());
    assert!(wallet.has_pending_seed());
}

#[test]
fn a_different_expected_account_is_reported_after_one_write_and_never_retried() {
    let vectors = Vectors::load();
    let card = vectors.card();
    let mut other = seed();
    other[0] ^= 0x01;
    let other_master = Xpriv::new_master(NetworkKind::Main, other.as_slice()).expect("master");
    let secp = Secp256k1::new();
    let other_account = Xpub::from_priv(
        &secp,
        &other_master
            .derive_priv(
                &secp,
                &[
                    Bip32ChildNumber::from_hardened_idx(84).unwrap(),
                    Bip32ChildNumber::from_hardened_idx(0).unwrap(),
                    Bip32ChildNumber::from_hardened_idx(0).unwrap(),
                ],
            )
            .expect("account"),
    );
    let mut expected = expected_account(vectors.trusted_card());
    expected.account_xpub = other_account.encode();
    let wallet = PendingWallet::new(Box::new(seed()), expected);
    let card = card.without_wallet();
    assert_eq!(
        write(&wallet, &card, &vectors, || true),
        Err(KeycardError::ReadbackMismatch)
    );
    assert_eq!(card.load_key_commands().len(), 1, "nothing is resent");
    assert!(card.has_wallet());
}

#[test]
fn a_lost_load_key_response_is_proved_by_a_new_read_only_authorization() {
    let vectors = Vectors::load();
    let card = vectors.card().without_wallet().losing_load_response();
    let wallet = wallet(vectors.trusted_card());
    assert_eq!(
        write(&wallet, &card, &vectors, || true),
        Err(KeycardError::Channel(oms_signer_api::ChannelError::Timeout))
    );
    assert_eq!(card.load_key_commands().len(), 1);
    assert!(card.has_wallet());
    assert!(!wallet.has_pending_seed());

    let card = card.reconnect();
    assert_eq!(
        verify(&wallet, &card, &vectors),
        Ok(WalletSetupStatus { has_wallet: true })
    );
    assert_eq!(
        card.load_key_commands().len(),
        1,
        "verification never writes"
    );
}

#[test]
fn read_only_verification_reports_an_empty_card_without_writing() {
    let vectors = Vectors::load();
    let card = vectors.card().without_wallet();
    let wallet = wallet(vectors.trusted_card());
    assert_eq!(
        verify(&wallet, &card, &vectors),
        Ok(WalletSetupStatus { has_wallet: false })
    );
    assert!(card.load_key_commands().is_empty());
    assert_eq!(card.verify_pin_commands().len(), 1);
}

#[test]
fn read_only_verification_refuses_a_card_holding_another_wallet() {
    let vectors = Vectors::load();
    let mut other = seed();
    other[0] ^= 0x01;
    let card = vectors.card().with_wallet(other.as_slice());
    let wallet = wallet(vectors.trusted_card());
    assert_eq!(
        verify(&wallet, &card, &vectors),
        Err(KeycardError::ReadbackMismatch)
    );
    assert!(card.load_key_commands().is_empty());
}

#[test]
fn the_pending_seed_is_redacted_and_erased_on_clear() {
    let vectors = Vectors::load();
    let mut wallet = wallet(vectors.trusted_card());
    assert_eq!(format!("{wallet:?}"), "<redacted>");
    assert!(wallet.has_pending_seed());
    wallet.clear();
    assert!(!wallet.has_pending_seed());
}

#[test]
fn a_card_trusted_only_by_its_identity_key_still_needs_the_registered_one() {
    let vectors = Vectors::load();
    let card = vectors.card().without_wallet();
    // The test CA alone never authorizes; the trusted list carries the identity key.
    let anchors = crate::TrustAnchors::default();
    let trusted = [vectors.trusted_card(), [0x02; 33]];
    let trust = CardTrust::new(&anchors, &trusted);
    let wallet = wallet(vectors.trusted_card());
    assert_eq!(
        wallet.write_with_random(card.clone(), &trust, &pin(), &mut vectors.random(), || true),
        Ok(WalletSetupStatus { has_wallet: true })
    );
    assert_eq!(card.load_key_commands().len(), 1);
}
