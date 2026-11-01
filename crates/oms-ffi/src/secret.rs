//! Secret-bearing handles. No secret content is readable or printable through FFI.
use crate::backend::SessionBackend;
use oms_core::CurrentWallet;
use oms_signer_satochip::SecretPin;
use oms_signer_seed::{GeneratedMnemonic, SeedImport};
use std::{
    fmt,
    sync::{Arc, Mutex},
};
use zeroize::Zeroizing;

#[derive(uniffi::Object)]
pub struct SeedEntry {
    pub(crate) entry: Mutex<SeedImport>,
}

pub(crate) struct WalletState {
    pub backend: SessionBackend,
    pub wallet: CurrentWallet,
    pub active: Option<oms_signer_api::CancellationToken>,
    pub running: bool,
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
/// receives its own one-use `SecretPin` copy, and the bytes are erased on drop.
pub(crate) struct SessionPin(Zeroizing<Vec<u8>>);

impl SessionPin {
    pub(crate) fn new(bytes: Zeroizing<Vec<u8>>) -> Self {
        Self(bytes)
    }

    pub(crate) fn secret_pin(&self) -> Result<SecretPin, crate::SessionError> {
        let mut copy = Zeroizing::new(self.0.to_vec());
        SecretPin::new(std::mem::take(&mut *copy)).map_err(|_| crate::SessionError::InvalidPin)
    }

    pub(crate) fn matches(&self, other: &Self) -> bool {
        self.0.as_slice() == other.0.as_slice()
    }
}

/// A freshly generated mnemonic for card initialization; only word indices leave it.
#[derive(uniffi::Object)]
pub struct CardInitGeneration {
    pub(crate) mnemonic: Mutex<GeneratedMnemonic>,
}

/// Existing-backup entry (keyboard or SeedQR) for card initialization.
#[derive(uniffi::Object)]
pub struct CardInitBackupEntry {
    pub(crate) entry: Mutex<SeedImport>,
}

/// Seed and independently derived public account, waiting for a card PIN.
#[derive(uniffi::Object)]
pub struct CardInitMaterial {
    pub(crate) seed: Mutex<Option<Zeroizing<[u8; 64]>>>,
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

impl fmt::Debug for SeedEntry {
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
        self.mnemonic
            .get_mut()
            .unwrap_or_else(|e| e.into_inner())
            .cancel();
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
impl Drop for SeedEntry {
    fn drop(&mut self) {
        self.end_import();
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

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn handle_debug_is_redacted() {
        assert_eq!(format!("{:?}", SeedEntry::new()), "<redacted>");
        let session = WalletSession {
            state: Mutex::new(None),
            id: 0,
            revision: std::sync::atomic::AtomicU64::new(0),
        };
        assert_eq!(format!("{session:?}"), "<redacted>");
    }

    #[test]
    fn live_wallet_state_debug_is_redacted() {
        let entry = SeedEntry::new();
        // Existing public BIP84 fixture, restricted to this test module.
        for index in [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3] {
            entry.push_word(index).expect("BIP84 word index");
        }
        entry.finish_words().expect("BIP84 checksum");
        let fingerprint = entry
            .choose_passphrase(vec![])
            .expect("explicit no passphrase");
        let wallet = entry
            .confirm(fingerprint, crate::AppNetwork::Bitcoin, 0)
            .expect("BIP84 wallet");
        let state = wallet.state.lock().expect("not poisoned");
        assert_eq!(
            format!("{:?}", state.as_ref().expect("live wallet")),
            "<redacted>"
        );
    }
}
