//! Secret-bearing handles. No secret content is readable or printable through FFI.
use crate::backend::CardBackend;
use oms_core::{CurrentWallet, SessionTxGuard};
use oms_signer_seed::{ExternalEntropy, GeneratedMnemonic, SeedImport};
use std::{
    fmt,
    sync::{Arc, Mutex, Weak, atomic::AtomicBool},
};
use zeroize::{Zeroize, Zeroizing};

pub(crate) struct WalletState {
    pub(crate) account_types: Vec<crate::AccountType>,
    pub backend: Arc<CardBackend>,
    pub wallet: CurrentWallet,
    pub active: Option<oms_signer_api::CancellationToken>,
    pub running: bool,
    pub(crate) profile_locked: bool,
    pub(crate) tx_guard: SessionTxGuard,
}

#[derive(uniffi::Object)]
pub struct WalletSession {
    pub(crate) state: Mutex<Option<WalletState>>,
    pub(crate) revision: std::sync::atomic::AtomicU64,
    pub(crate) id: u64,
}

/// One user-authorized PIN submission. The PIN is consumed once or erased on cancellation/drop.
#[derive(uniffi::Object)]
pub struct PendingCardPin {
    pub(crate) pin: Mutex<Option<SessionPin>>,
}

/// PIN bytes held in Rust for the current card session. Not `Clone`: each tap
/// receives its own one-use copy, and the bytes are erased on drop.
pub(crate) struct SessionPin(Zeroizing<Vec<u8>>);

impl SessionPin {
    pub(crate) fn new(bytes: Zeroizing<Vec<u8>>) -> Self {
        Self(bytes)
    }

    /// A separate copy of the PIN bytes for one card operation; the card
    /// family converts it and the copy is erased on drop.
    pub(crate) fn one_use_copy(&self) -> Zeroizing<Vec<u8>> {
        Zeroizing::new(self.0.to_vec())
    }

    pub(crate) fn matches(&self, other: &Self) -> bool {
        let a = self.0.as_slice();
        let b = other.0.as_slice();
        if a.len() != b.len() {
            return false;
        }
        let mut diff = 0u8;
        for (&x, &y) in a.iter().zip(b.iter()) {
            diff |= x ^ y;
        }
        diff == 0
    }
}

/// Secret passphrase input kept as Unicode scalar values until one confirmed
/// revision is exported as UTF-8 bytes.
#[derive(uniffi::Object)]
pub struct PassphraseInput {
    pub(crate) state: Mutex<PassphraseState>,
}

pub(crate) struct PassphraseState {
    pub(crate) scalars: Zeroizing<Vec<u32>>,
    pub(crate) length: usize,
    pub(crate) status: PassphraseStatus,
    pub(crate) revision: u64,
}

#[derive(PartialEq, Eq)]
pub(crate) enum PassphraseStatus {
    Editing,
    Reviewing,
    Consumed,
    Closed,
}

impl PassphraseState {
    pub(crate) fn new() -> Self {
        Self {
            scalars: Zeroizing::new(vec![0; 32]),
            length: 0,
            status: PassphraseStatus::Editing,
            revision: 0,
        }
    }

    pub(crate) fn bump_revision(&mut self) {
        match self.revision.checked_add(1) {
            Some(next) => self.revision = next,
            None => self.close(),
        }
    }

    pub(crate) fn close(&mut self) {
        self.scalars.as_mut_slice().zeroize();
        self.length = 0;
        self.status = PassphraseStatus::Closed;
    }
}

/// A freshly generated mnemonic for card initialization; only word indices leave it.
#[derive(uniffi::Object)]
pub struct CardInitGeneration {
    pub(crate) generation: Mutex<GenerationState>,
    pub(crate) mode: GenerationMode,
    pub(crate) ended: AtomicBool,
}

#[derive(PartialEq, Eq)]
pub(crate) enum GenerationMode {
    /// Phone randomness only, with the word count the caller asks for.
    PhoneOnly,
    /// Phone randomness only, fixed at 24 words after an explicit fallback.
    PhoneOnlyFixed24,
    /// Phone and card randomness mixed, fixed at 24 words.
    Mixed,
}

pub(crate) struct GenerationState {
    pub mnemonic: Option<GeneratedMnemonic>,
    pub card: Option<ExternalEntropy>,
}

/// Opaque one-use ownership transfer. No entropy bytes cross UniFFI.
#[derive(uniffi::Object)]
pub struct CardEntropyHandle {
    pub(crate) state: Mutex<EntropyState>,
}

pub(crate) enum EntropyState {
    Available(ExternalEntropy),
    Consumed(Weak<CardInitGeneration>),
    Discarded,
    Ended,
}

#[derive(Default)]
pub(crate) struct SetupEntropy {
    pub ended: bool,
    pub handle: Option<Arc<CardEntropyHandle>>,
    pub write_session: Option<Weak<CardInitSession>>,
    pub generation: Option<Weak<CardInitGeneration>>,
    pub generated: bool,
    pub round: u64,
}

/// Existing-backup keyboard entry for card initialization.
#[derive(uniffi::Object)]
pub struct CardInitBackupEntry {
    pub(crate) entry: Mutex<SeedImport>,
}

/// Seed and independently derived public account, waiting for a card PIN.
#[derive(uniffi::Object)]
pub struct CardInitMaterial {
    pub(crate) seed: Mutex<Option<Box<Zeroizing<[u8; 64]>>>>,
    pub(crate) expected: oms_signer_satochip::ExpectedCardAccount,
    pub(crate) account: crate::CardInitAccount,
}

/// One card initialization session; separate from every signing session.
#[derive(uniffi::Object)]
pub struct CardInitSession {
    pub(crate) card: Box<dyn crate::initialization::InitializationCard>,
    pub(crate) account: crate::CardInitAccount,
    /// Released once the first tap resolves; see `CardInitMaterial::begin`.
    pub(crate) retained: Mutex<Option<Arc<CardInitMaterial>>>,
}

/// Card-only setup session; it never holds a seed or expected wallet.
#[derive(uniffi::Object)]
pub struct CardSetupSession {
    pub(crate) card: oms_signer_satochip::InitializationSession,
    pub(crate) entropy: Mutex<SetupEntropy>,
}

pub(crate) struct WalletOperation<'a>(&'a WalletSession);

impl<'a> WalletOperation<'a> {
    pub(crate) fn new(owner: &'a WalletSession) -> Self {
        Self(owner)
    }
}

impl Drop for WalletOperation<'_> {
    fn drop(&mut self) {
        let mut state = self.0.state.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(state) = state.as_mut() {
            state.running = false;
        }
    }
}

#[derive(uniffi::Object)]
pub struct Transaction {
    pub(crate) owner: Arc<WalletSession>,
    pub(crate) revision: u64,
    pub(crate) flow: Mutex<Option<oms_core::Flow>>,
    pub(crate) cached_review: Result<crate::ReviewSnapshot, crate::SessionError>,
    pub(crate) cancel: oms_signer_api::CancellationToken,
    pub(crate) status: Mutex<crate::SignSnapshot>,
}
impl fmt::Debug for Transaction {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

impl fmt::Debug for WalletSession {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}
impl fmt::Debug for PendingCardPin {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}
impl fmt::Debug for SessionPin {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}
impl fmt::Debug for PassphraseInput {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}
impl fmt::Debug for PassphraseState {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}
impl fmt::Debug for PassphraseStatus {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}
impl fmt::Debug for WalletState {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}
impl fmt::Debug for CardInitGeneration {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}
impl fmt::Debug for CardInitBackupEntry {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}
impl fmt::Debug for CardInitMaterial {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}
impl fmt::Debug for CardInitSession {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}
impl fmt::Debug for CardSetupSession {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}
impl Drop for CardInitGeneration {
    fn drop(&mut self) {
        self.cancel();
    }
}
impl Drop for CardInitBackupEntry {
    fn drop(&mut self) {
        self.entry
            .get_mut()
            .unwrap_or_else(|e| e.into_inner())
            .close();
    }
}
impl Drop for CardInitMaterial {
    fn drop(&mut self) {
        self.seed
            .get_mut()
            .unwrap_or_else(|e| e.into_inner())
            .take();
    }
}
impl Drop for CardInitSession {
    fn drop(&mut self) {
        self.release_material();
        self.card.cancel();
    }
}
impl Drop for WalletSession {
    fn drop(&mut self) {
        self.end_session();
    }
}
impl Drop for PendingCardPin {
    fn drop(&mut self) {
        self.pin.get_mut().unwrap_or_else(|e| e.into_inner()).take();
    }
}
impl Drop for PassphraseInput {
    fn drop(&mut self) {
        self.state
            .get_mut()
            .unwrap_or_else(|e| e.into_inner())
            .close();
    }
}

impl fmt::Debug for GenerationState {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}
impl fmt::Debug for EntropyState {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}
impl fmt::Debug for SetupEntropy {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}
impl fmt::Debug for CardEntropyHandle {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}
impl Drop for CardEntropyHandle {
    fn drop(&mut self) {
        *self.state.get_mut().unwrap_or_else(|e| e.into_inner()) = EntropyState::Discarded;
    }
}
impl Drop for CardSetupSession {
    fn drop(&mut self) {
        self.cancel();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn handle_debug_is_redacted() {
        let session = WalletSession {
            state: Mutex::new(None),
            id: 0,
            revision: std::sync::atomic::AtomicU64::new(0),
        };
        assert_eq!(format!("{session:?}"), "<redacted>");
    }

    struct WipeProbe<'a>(&'a std::cell::Cell<bool>);

    impl Zeroize for WipeProbe<'_> {
        fn zeroize(&mut self) {
            self.0.set(true);
        }
    }

    impl Drop for WipeProbe<'_> {
        fn drop(&mut self) {
            assert!(self.0.get(), "inner value dropped before wipe");
        }
    }

    #[test]
    fn zeroizing_wrapper_wipes_before_drop() {
        // Session PINs and their one-use copies rely on this wrapper contract.
        let wiped = std::cell::Cell::new(false);
        drop(Zeroizing::new(WipeProbe(&wiped)));
        assert!(wiped.get());
    }

    #[test]
    fn one_use_pin_copy_is_separate_and_wipes_without_touching_the_session_pin() {
        let pin = SessionPin::new(Zeroizing::new(b"123456".to_vec()));
        let same = SessionPin::new(Zeroizing::new(b"123456".to_vec()));
        let diff_last = SessionPin::new(Zeroizing::new(b"123457".to_vec()));
        let diff_len = SessionPin::new(Zeroizing::new(b"12345".to_vec()));
        assert!(pin.matches(&same));
        assert!(!pin.matches(&diff_last));
        assert!(!pin.matches(&diff_len));
        let mut copy: Zeroizing<Vec<u8>> = pin.one_use_copy();
        assert_eq!(copy.as_slice(), b"123456");
        assert_ne!(copy.as_ptr(), pin.0.as_ptr());
        // `Zeroizing`'s drop runs exactly this before freeing the buffer.
        copy.zeroize();
        assert!(copy.is_empty());
        assert_eq!(pin.0.as_slice(), b"123456");
        assert_eq!(format!("{pin:?}"), "<redacted>");
    }

    fn hex_key() -> Vec<u8> {
        vec![
            0x02, 0x79, 0xbe, 0x66, 0x7e, 0xf9, 0xdc, 0xbb, 0xac, 0x55, 0xa0, 0x62, 0x95, 0xce,
            0x87, 0x0b, 0x07, 0x02, 0x9b, 0xfc, 0xdb, 0x2d, 0xce, 0x28, 0xd9, 0x59, 0xf2, 0x81,
            0x5b, 0x16, 0xf8, 0x17, 0x98,
        ]
    }

    #[test]
    fn live_wallet_state_debug_is_redacted() {
        let entry = CardInitBackupEntry::new();
        for index in [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3] {
            entry.push_word(index).expect("BIP84 word index");
        }
        entry.finish_words().expect("BIP84 checksum");
        let material = entry
            .choose_empty_passphrase(crate::AppNetwork::Bitcoin, 0)
            .expect("explicit no passphrase");
        let expected = material.account();
        let master_fingerprint: String = expected
            .master_fingerprint
            .iter()
            .map(|b| format!("{b:02X}"))
            .collect();
        let account = crate::PublicWalletAccount {
            network: expected.network,
            account_type: crate::AccountType::P2wpkh,
            derivation_path: expected.path,
            master_fingerprint,
            account_xpub: expected.account_xpub,
            multisig_descriptor: None,
        };
        let wallet =
            WalletSession::open_card_profile(account, crate::CardModel::SatochipV0_16, hex_key())
                .expect("BIP84 card profile");
        let state = wallet.state.lock().expect("not poisoned");
        assert_eq!(
            format!("{:?}", state.as_ref().expect("live wallet")),
            "<redacted>"
        );
    }
}

/// Pending PIN / PUK credential bytes staged between keyboard entry and the single
/// card tap submission, wiped on submit, cancel, Tier B background wipe, or drop.
#[derive(Default)]
pub(crate) struct CardCredentialSecrets {
    pub(crate) old_pin: Option<Zeroizing<Vec<u8>>>,
    pub(crate) puk: Option<Zeroizing<Vec<u8>>>,
    pub(crate) new_pin: Option<Zeroizing<Vec<u8>>>,
    pub(crate) verify_pin: Option<Zeroizing<Vec<u8>>>,
}

impl CardCredentialSecrets {
    pub(crate) fn clear(&mut self) {
        if let Some(mut old_pin) = self.old_pin.take() {
            old_pin.zeroize();
        }
        if let Some(mut puk) = self.puk.take() {
            puk.zeroize();
        }
        if let Some(mut new_pin) = self.new_pin.take() {
            new_pin.zeroize();
        }
        if let Some(mut verify_pin) = self.verify_pin.take() {
            verify_pin.zeroize();
        }
        #[cfg(test)]
        assert!(
            self.old_pin.is_none()
                && self.puk.is_none()
                && self.new_pin.is_none()
                && self.verify_pin.is_none()
        );
    }

    pub(crate) fn clear_new_pin(&mut self) {
        if let Some(mut new_pin) = self.new_pin.take() {
            new_pin.zeroize();
        }
    }

    pub(crate) fn has_staged(&self) -> bool {
        self.old_pin.is_some()
            || self.puk.is_some()
            || self.new_pin.is_some()
            || self.verify_pin.is_some()
    }
}

impl fmt::Debug for CardCredentialSecrets {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

impl Drop for CardCredentialSecrets {
    fn drop(&mut self) {
        self.clear();
    }
}

#[cfg(test)]
mod card_credential_secret_tests {
    use super::*;

    #[test]
    fn card_credential_secrets_redact_and_clear_on_drop() {
        let mut secrets = CardCredentialSecrets::default();
        secrets.old_pin = Some(Zeroizing::new(b"123456".to_vec()));
        secrets.new_pin = Some(Zeroizing::new(b"654321".to_vec()));
        assert!(secrets.has_staged());
        assert_eq!(format!("{secrets:?}"), "<redacted>");
        secrets.clear_new_pin();
        assert!(secrets.old_pin.is_some());
        assert!(secrets.new_pin.is_none());
        secrets.clear();
        assert!(!secrets.has_staged());
        secrets.puk = Some(Zeroizing::new(b"987654321098".to_vec()));
        secrets.verify_pin = Some(Zeroizing::new(b"654321".to_vec()));
        assert!(secrets.has_staged());
        assert_eq!(format!("{secrets:?}"), "<redacted>");
        drop(secrets);
    }
}
