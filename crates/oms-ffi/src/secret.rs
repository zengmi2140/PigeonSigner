//! Secret-bearing handles. No secret content is readable or printable through FFI.
use crate::backend::SessionBackend;
use oms_core::CurrentWallet;
use oms_signer_satochip::SecretPin;
use oms_signer_seed::SeedImport;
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
