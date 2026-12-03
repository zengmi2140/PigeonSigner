use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};

use oms_signer_keycard::{KeycardError, WalletSetupStatus};

use crate::keycard_wallet::{KeycardWalletSetup, WalletCard};
use crate::{
    AppNetwork, CardChannel, CardChannelAdapter, CardChannelError, CardInitBackupEntry,
    CardInitError, CardInitGeneration, CardInitMaterial, fetch_keycard_card_entropy,
};

fn wallet_vector() -> serde_json::Value {
    serde_json::from_str(include_str!(
        "../../../../test-vectors/keycard/wallet-vectors.json"
    ))
    .expect("wallet vector parses")
}

fn hex(text: &str) -> Vec<u8> {
    (0..text.len())
        .step_by(2)
        .map(|index| u8::from_str_radix(&text[index..index + 2], 16).expect("hex"))
        .collect()
}

fn imported_material() -> Arc<CardInitMaterial> {
    let entry = CardInitBackupEntry::new();
    entry.begin_words(12).unwrap();
    for index in oms_signer_seed_testing::TEST_WORD_INDICES {
        entry.push_word(index).unwrap();
    }
    entry.finish_words().unwrap();
    entry
        .choose_empty_passphrase(AppNetwork::Bitcoin, 0)
        .expect("BIP84 backup material")
}

fn trusted() -> Vec<u8> {
    vec![0x02; 33]
}

/// Records one accepted transport; the fake card ignores its contents.
struct Channel {
    closed: AtomicBool,
}

impl Channel {
    fn new() -> Arc<Self> {
        Arc::new(Self {
            closed: AtomicBool::new(false),
        })
    }

    fn adapter(self: &Arc<Self>) -> Arc<CardChannelAdapter> {
        CardChannelAdapter::new(Box::new(self.clone()))
    }
}

impl CardChannel for Arc<Channel> {
    fn transmit(&self, _data: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        Err(CardChannelError::Transport)
    }

    fn is_connected(&self) -> bool {
        !self.closed.load(Ordering::SeqCst)
    }

    fn set_timeout(&self, _timeout_ms: u32) -> Result<(), CardChannelError> {
        Ok(())
    }

    fn close(&self) {
        self.closed.store(true, Ordering::SeqCst);
    }
}

#[derive(Clone, Copy)]
enum Write {
    Ok,
    WrongPinOnce,
    InvalidPinOnce,
    ChannelBeforeSendOnce,
    FailBeforeSend(KeycardError),
    FailAfterSend(KeycardError),
}

#[derive(Clone, Copy)]
enum Verify {
    Ok,
    Fail(KeycardError),
}

struct FakeWallet {
    write: Mutex<Write>,
    verify: Mutex<Verify>,
    writes: AtomicU32,
    verifies: AtomicU32,
    gates: Mutex<Vec<bool>>,
    pins: Mutex<Vec<(bool, bool)>>,
}

impl FakeWallet {
    fn new(write: Write, verify: Verify) -> Arc<Self> {
        Arc::new(Self {
            write: Mutex::new(write),
            verify: Mutex::new(verify),
            writes: AtomicU32::new(0),
            verifies: AtomicU32::new(0),
            gates: Mutex::new(Vec::new()),
            pins: Mutex::new(Vec::new()),
        })
    }

    fn writes(&self) -> u32 {
        self.writes.load(Ordering::SeqCst)
    }

    fn verifies(&self) -> u32 {
        self.verifies.load(Ordering::SeqCst)
    }

    fn gates(&self) -> Vec<bool> {
        self.gates.lock().unwrap().clone()
    }

    fn pins(&self) -> Vec<(bool, bool)> {
        self.pins.lock().unwrap().clone()
    }
}

impl WalletCard for FakeWallet {
    fn write(
        &self,
        _channel: Arc<CardChannelAdapter>,
        pin: &oms_signer_keycard::CardPin,
        before_send: &mut dyn FnMut() -> bool,
    ) -> Result<WalletSetupStatus, KeycardError> {
        let attempt = self.writes.fetch_add(1, Ordering::SeqCst) + 1;
        self.pins
            .lock()
            .unwrap()
            .push((pin.matches(b"246810"), pin.matches(b"135790")));
        let action = *self.write.lock().unwrap();
        if attempt == 1 && matches!(action, Write::WrongPinOnce) {
            self.gates.lock().unwrap().push(false);
            return Err(KeycardError::WrongPin { remaining: 2 });
        }
        if attempt == 1 && matches!(action, Write::InvalidPinOnce) {
            self.gates.lock().unwrap().push(false);
            return Err(KeycardError::InvalidPin);
        }
        if attempt == 1 && matches!(action, Write::ChannelBeforeSendOnce) {
            self.gates.lock().unwrap().push(false);
            return Err(KeycardError::Channel(oms_signer_api::ChannelError::Timeout));
        }
        match action {
            Write::Ok
            | Write::WrongPinOnce
            | Write::InvalidPinOnce
            | Write::ChannelBeforeSendOnce => {
                let gate = before_send();
                self.gates.lock().unwrap().push(gate);
                if !gate {
                    return Err(KeycardError::SessionEnded);
                }
                Ok(WalletSetupStatus { has_wallet: true })
            }
            Write::FailBeforeSend(error) => {
                self.gates.lock().unwrap().push(false);
                Err(error)
            }
            Write::FailAfterSend(error) => {
                let gate = before_send();
                self.gates.lock().unwrap().push(gate);
                Err(error)
            }
        }
    }

    fn verify(
        &self,
        _channel: Arc<CardChannelAdapter>,
        _pin: &oms_signer_keycard::CardPin,
    ) -> Result<WalletSetupStatus, KeycardError> {
        self.verifies.fetch_add(1, Ordering::SeqCst);
        match *self.verify.lock().unwrap() {
            Verify::Ok => Ok(WalletSetupStatus { has_wallet: true }),
            Verify::Fail(error) => Err(error),
        }
    }
}

fn setup(fake: Arc<FakeWallet>) -> Arc<KeycardWalletSetup> {
    KeycardWalletSetup::new_with(
        &imported_material(),
        b"246810".to_vec(),
        trusted(),
        &move |_, _, _| fake.clone(),
    )
    .expect("wallet setup")
}

#[test]
fn the_imported_backup_matches_the_official_bip84_account() {
    let vector = wallet_vector();
    let account = imported_material().account();
    assert_eq!(account.path, vector["account"]["path"]);
    assert_eq!(account.account_xpub, vector["account"]["xpub"]);
    assert_eq!(
        account.child_0_0_public_key,
        hex(vector["child"]["public_key"].as_str().unwrap())
    );
    assert_eq!(account.master_fingerprint.len(), 4);
    assert_eq!(account.network, AppNetwork::Bitcoin);
    assert_eq!(account.account, 0);
}

#[test]
fn a_generated_mnemonic_and_its_reimport_derive_the_same_account() {
    let entropy = crate::CardEntropyHandle::new(oms_card_provisioning::ExternalEntropy::new(
        zeroize::Zeroizing::new([0x5Au8; 32]),
    ));
    let generated = CardInitGeneration::new_mixed(entropy).unwrap();
    let entry = CardInitBackupEntry::new();
    entry.begin_words(24).unwrap();
    for position in 0..24 {
        entry
            .push_word(generated.word_at(position).unwrap())
            .unwrap();
    }
    entry.finish_words().unwrap();
    let imported = entry
        .choose_empty_passphrase(AppNetwork::Bitcoin, 0)
        .unwrap();
    for position in 0..24 {
        generated
            .set_verification_word(position, generated.word_at(position).unwrap())
            .unwrap();
    }
    generated.verify_backup().unwrap();
    let generated = generated
        .finish_without_passphrase(AppNetwork::Bitcoin, 0)
        .unwrap();
    assert_eq!(generated.account(), imported.account());
}

#[test]
fn the_material_seed_is_taken_once() {
    let material = imported_material();
    let first = KeycardWalletSetup::new(material.clone(), b"246810".to_vec(), trusted());
    assert!(first.is_ok());
    assert!(matches!(
        KeycardWalletSetup::new(material, b"246810".to_vec(), trusted()),
        Err(CardInitError::InvalidState)
    ));
}

#[test]
fn invalid_inputs_are_refused_before_the_seed_is_taken() {
    let material = imported_material();
    assert!(matches!(
        KeycardWalletSetup::new(material.clone(), b"12345".to_vec(), trusted()),
        Err(CardInitError::InvalidPin)
    ));
    assert!(matches!(
        KeycardWalletSetup::new(material.clone(), b"246810".to_vec(), vec![0x02; 32]),
        Err(CardInitError::InvalidCardIdentity)
    ));
    // The seed is still available for a valid attempt.
    assert!(KeycardWalletSetup::new(material, b"246810".to_vec(), trusted()).is_ok());
}

#[test]
fn a_refused_pin_is_replaced_only_before_the_write() {
    let fake = FakeWallet::new(Write::WrongPinOnce, Verify::Ok);
    let setup = setup(fake.clone());
    let channel = Channel::new();
    assert!(matches!(
        setup.write(channel.adapter()),
        Err(CardInitError::WrongPin { remaining: 2 })
    ));
    assert!(matches!(
        setup.write(channel.adapter()),
        Err(CardInitError::InvalidState)
    ));
    assert!(matches!(
        setup.retry(b"12345".to_vec()),
        Err(CardInitError::InvalidPin)
    ));
    setup.retry(b"135790".to_vec()).expect("new PIN");
    assert!(matches!(
        setup.retry(b"000000".to_vec()),
        Err(CardInitError::InvalidState)
    ));
    assert!(setup.write(channel.adapter()).unwrap().has_wallet);
    assert_eq!(fake.writes(), 2);
    assert_eq!(fake.pins(), vec![(true, false), (false, true)]);
}

#[test]
fn an_invalid_pin_refusal_also_clears_the_old_pin_before_reentry() {
    let fake = FakeWallet::new(Write::InvalidPinOnce, Verify::Ok);
    let setup = setup(fake.clone());
    assert!(matches!(
        setup.write(Channel::new().adapter()),
        Err(CardInitError::InvalidPin)
    ));
    assert!(matches!(
        setup.write(Channel::new().adapter()),
        Err(CardInitError::InvalidState)
    ));
    setup.retry(b"135790".to_vec()).expect("replacement PIN");
    assert!(setup.write(Channel::new().adapter()).unwrap().has_wallet);
    assert_eq!(fake.pins(), vec![(true, false), (false, true)]);
}

#[test]
fn a_pin_refusal_with_no_attempts_left_is_terminal() {
    let fake = FakeWallet::new(
        Write::FailBeforeSend(KeycardError::WrongPin { remaining: 0 }),
        Verify::Ok,
    );
    let setup = setup(fake.clone());
    assert!(matches!(
        setup.write(Channel::new().adapter()),
        Err(CardInitError::WrongPin { remaining: 0 })
    ));
    assert!(matches!(
        setup.retry(b"135790".to_vec()),
        Err(CardInitError::InvalidState)
    ));
    assert!(matches!(
        setup.write(Channel::new().adapter()),
        Err(CardInitError::InvalidState)
    ));
    assert_eq!(fake.writes(), 1);
}

#[test]
fn a_cancelled_setup_never_writes() {
    let fake = FakeWallet::new(Write::Ok, Verify::Ok);
    let setup = setup(fake.clone());
    setup.cancel();
    let channel = Channel::new();
    assert!(matches!(
        setup.retry(b"135790".to_vec()),
        Err(CardInitError::InvalidState)
    ));
    assert!(matches!(
        setup.write(channel.adapter()),
        Err(CardInitError::InvalidState)
    ));
    assert_eq!(fake.writes(), 0);
    assert!(!setup.attempted());
    assert!(matches!(
        setup.verify(channel.adapter()),
        Err(CardInitError::InvalidState)
    ));
    assert_eq!(fake.verifies(), 0);
}

#[test]
fn a_write_that_fails_before_the_seed_keeps_the_same_setup_usable() {
    let fake = FakeWallet::new(
        Write::FailBeforeSend(KeycardError::IdentityMismatch),
        Verify::Ok,
    );
    let setup = setup(fake.clone());
    let channel = Channel::new();
    assert!(matches!(
        setup.write(channel.adapter()),
        Err(CardInitError::InvalidCardIdentity)
    ));
    assert!(!setup.attempted());
    // The right card may be presented with the same PIN and material.
    assert!(matches!(
        setup.write(channel.adapter()),
        Err(CardInitError::InvalidCardIdentity)
    ));
    assert_eq!(fake.writes(), 2);
}

#[test]
fn a_pre_send_channel_failure_keeps_the_same_pin_and_seed_available() {
    let fake = FakeWallet::new(Write::ChannelBeforeSendOnce, Verify::Ok);
    let setup = setup(fake.clone());
    assert!(matches!(
        setup.write(Channel::new().adapter()),
        Err(CardInitError::CardChannelFailed)
    ));
    assert!(!setup.attempted());
    assert!(setup.write(Channel::new().adapter()).unwrap().has_wallet);
    assert_eq!(fake.writes(), 2);
    assert_eq!(fake.pins(), vec![(true, false), (true, false)]);
}

#[test]
fn a_lost_write_result_only_allows_read_only_verification() {
    let fake = FakeWallet::new(
        Write::FailAfterSend(KeycardError::Channel(oms_signer_api::ChannelError::Timeout)),
        Verify::Ok,
    );
    let setup = setup(fake.clone());
    let channel = Channel::new();
    assert!(matches!(
        setup.write(channel.adapter()),
        Err(CardInitError::CardChannelFailed)
    ));
    assert!(setup.attempted());
    assert_eq!(fake.gates(), vec![true]);
    // The seed is never sent again.
    assert!(matches!(
        setup.write(channel.adapter()),
        Err(CardInitError::InvalidState)
    ));
    assert_eq!(fake.writes(), 1);

    let status = setup.verify(channel.adapter()).unwrap();
    assert!(status.has_wallet);
    assert_eq!(fake.verifies(), 1);
    assert!(matches!(
        setup.verify(channel.adapter()),
        Err(CardInitError::InvalidState)
    ));
}

#[test]
fn verification_is_refused_before_any_write_attempt() {
    let fake = FakeWallet::new(Write::Ok, Verify::Ok);
    let setup = setup(fake.clone());
    assert!(matches!(
        setup.verify(Channel::new().adapter()),
        Err(CardInitError::InvalidState)
    ));
    assert_eq!(fake.verifies(), 0);
}

#[test]
fn a_transport_failure_during_verification_allows_another_tap() {
    let fake = FakeWallet::new(
        Write::FailAfterSend(KeycardError::Channel(oms_signer_api::ChannelError::Timeout)),
        Verify::Fail(KeycardError::Channel(oms_signer_api::ChannelError::Timeout)),
    );
    let setup = setup(fake.clone());
    let channel = Channel::new();
    setup.write(channel.adapter()).unwrap_err();
    assert!(matches!(
        setup.verify(channel.adapter()),
        Err(CardInitError::CardChannelFailed)
    ));
    *fake.verify.lock().unwrap() = Verify::Ok;
    assert!(setup.verify(channel.adapter()).unwrap().has_wallet);
    assert_eq!(fake.verifies(), 2);
}

#[test]
fn an_explicit_pin_refusal_during_readback_clears_the_pin_and_ends_verification() {
    let fake = FakeWallet::new(
        Write::FailAfterSend(KeycardError::Channel(oms_signer_api::ChannelError::Timeout)),
        Verify::Fail(KeycardError::WrongPin { remaining: 2 }),
    );
    let setup = setup(fake.clone());
    setup.write(Channel::new().adapter()).unwrap_err();
    assert!(matches!(
        setup.verify(Channel::new().adapter()),
        Err(CardInitError::WrongPin { remaining: 2 })
    ));
    assert!(matches!(
        setup.verify(Channel::new().adapter()),
        Err(CardInitError::InvalidState)
    ));
    assert_eq!(fake.verifies(), 1);
}

#[test]
fn an_already_seeded_card_is_reported_and_the_result_is_final() {
    let fake = FakeWallet::new(
        Write::FailBeforeSend(KeycardError::AlreadySeeded),
        Verify::Ok,
    );
    let setup = setup(fake.clone());
    assert!(matches!(
        setup.write(Channel::new().adapter()),
        Err(CardInitError::AlreadySeeded)
    ));
    assert!(!setup.attempted());
    // A terminal pre-write refusal clears the pending seed and PIN.
    assert!(matches!(
        setup.write(Channel::new().adapter()),
        Err(CardInitError::InvalidState)
    ));
    assert_eq!(fake.writes(), 1);
}

#[test]
fn a_readback_mismatch_ends_the_setup_after_the_one_write() {
    let fake = FakeWallet::new(
        Write::FailAfterSend(KeycardError::ReadbackMismatch),
        Verify::Ok,
    );
    let setup = setup(fake.clone());
    assert!(matches!(
        setup.write(Channel::new().adapter()),
        Err(CardInitError::ReadbackMismatch)
    ));
    assert!(setup.attempted());
    // A confirmed mismatch is terminal; no read-only retry retains the PIN.
    assert!(matches!(
        setup.write(Channel::new().adapter()),
        Err(CardInitError::InvalidState)
    ));
    assert!(matches!(
        setup.verify(Channel::new().adapter()),
        Err(CardInitError::InvalidState)
    ));
    assert_eq!(fake.verifies(), 0);
}

#[test]
fn another_post_send_terminal_error_clears_the_pin_and_ends_the_setup() {
    let fake = FakeWallet::new(
        Write::FailAfterSend(KeycardError::InvalidResponse),
        Verify::Ok,
    );
    let setup = setup(fake.clone());
    assert!(matches!(
        setup.write(Channel::new().adapter()),
        Err(CardInitError::CardSecurityFailure)
    ));
    assert!(setup.attempted());
    assert!(matches!(
        setup.verify(Channel::new().adapter()),
        Err(CardInitError::InvalidState)
    ));
    assert_eq!(fake.verifies(), 0);
}

#[test]
fn a_successful_write_erases_the_setup() {
    let fake = FakeWallet::new(Write::Ok, Verify::Ok);
    let setup = setup(fake.clone());
    assert!(setup.write(Channel::new().adapter()).unwrap().has_wallet);
    assert!(setup.attempted());
    assert!(matches!(
        setup.write(Channel::new().adapter()),
        Err(CardInitError::InvalidState)
    ));
    assert!(matches!(
        setup.verify(Channel::new().adapter()),
        Err(CardInitError::InvalidState)
    ));
}

#[test]
fn a_malformed_identity_fetches_no_entropy_and_touches_no_card() {
    let card = Channel::new();
    let adapter = card.adapter();
    assert_eq!(
        fetch_keycard_card_entropy(adapter.clone(), vec![0x02; 32]).err(),
        Some(CardInitError::InvalidCardIdentity)
    );
    // The fake refuses every command, so reaching it would have reported a channel
    // failure instead; a 32-byte identity is refused before any APDU exists.
    assert!(!card.closed.load(Ordering::SeqCst));
}
