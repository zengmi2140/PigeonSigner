use crate::secret::WalletState;
use crate::{
    AddressChain, AddressResult, AppNetwork, ImportStep, SeedEntry, SessionError, WalletSession,
    WalletSnapshot,
};
use oms_core::{AddressCheck, CurrentWallet};
use oms_signer_seed::{ImportStage, Passphrase, SeedImport};
use std::sync::{Arc, Mutex, MutexGuard};
use zeroize::Zeroizing;

#[uniffi::export]
impl SeedEntry {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            entry: Mutex::new(SeedImport::new()),
        })
    }
    pub fn step(&self) -> Result<ImportStep, SessionError> {
        Ok(match self.lock()?.stage() {
            ImportStage::EnteringWords => ImportStep::Words,
            ImportStage::AwaitingPassphrase => ImportStep::Passphrase,
            ImportStage::AwaitingFingerprint => ImportStep::Fingerprint,
            ImportStage::Ended => ImportStep::Ended,
        })
    }
    pub fn word_count(&self) -> Result<u32, SessionError> {
        Ok(self.lock()?.word_count() as u32)
    }
    pub fn push_word(&self, index: u16) -> Result<(), SessionError> {
        Ok(self.lock()?.push_word(index)?)
    }
    pub fn pop_word(&self) -> Result<(), SessionError> {
        Ok(self.lock()?.pop_word()?)
    }
    pub fn clear_words(&self) -> Result<(), SessionError> {
        Ok(self.lock()?.clear_words()?)
    }
    pub fn finish_words(&self) -> Result<(), SessionError> {
        Ok(self.lock()?.finish_words()?)
    }
    pub fn scan_frame(&self, luma: Vec<u8>, width: u32, height: u32) -> Result<bool, SessionError> {
        let mut luma = Zeroizing::new(luma);
        Ok(self
            .lock()?
            .scan_frame(std::mem::take(&mut *luma), width, height)?)
    }
    pub fn choose_passphrase(&self, bytes: Vec<u8>) -> Result<Vec<u8>, SessionError> {
        let passphrase = Passphrase::from_bytes(bytes);
        Ok(self.lock()?.choose_passphrase(passphrase)?.to_vec())
    }
    pub fn confirm(
        &self,
        fingerprint: Vec<u8>,
        network: AppNetwork,
        account: u32,
    ) -> Result<Arc<WalletSession>, SessionError> {
        let mut entry = self.lock()?;
        let Ok(fingerprint) = <[u8; 4]>::try_from(fingerprint) else {
            entry.close();
            return Err(SessionError::FingerprintMismatch);
        };
        let signer = entry.confirm_fingerprint(fingerprint)?;
        let wallet = CurrentWallet::establish(&signer, fingerprint, network.into(), account)?;
        Ok(Arc::new(WalletSession {
            id: crate::signing::next_session_id()?,
            revision: std::sync::atomic::AtomicU64::new(0),
            state: Mutex::new(Some(WalletState {
                signer: Arc::new(signer),
                wallet,
                active: None,
                running: false,
            })),
        }))
    }
    pub fn end_import(&self) {
        self.entry.lock().unwrap_or_else(|e| e.into_inner()).close();
    }
}
impl SeedEntry {
    fn lock(&self) -> Result<MutexGuard<'_, SeedImport>, SessionError> {
        self.entry.lock().map_err(|_| SessionError::Internal)
    }
}

#[uniffi::export]
impl WalletSession {
    pub fn snapshot(&self) -> Result<WalletSnapshot, SessionError> {
        let guard = self.lock()?;
        let state = guard.as_ref().ok_or(SessionError::SessionEnded)?;
        let wallet = &state.wallet;
        Ok(WalletSnapshot {
            fingerprint: wallet.master_fingerprint().to_vec(),
            network: if wallet.network() == oms_core::Network::Bitcoin {
                AppNetwork::Bitcoin
            } else {
                AppNetwork::Signet
            },
            account: wallet.account_number(),
            path: wallet.account_path().to_string(),
            descriptor: wallet.descriptor().to_string(),
        })
    }
    pub fn export_account(&self) -> Result<crate::AccountExportView, SessionError> {
        let guard = self.lock()?;
        let state = guard.as_ref().ok_or(SessionError::SessionEnded)?;
        Ok(state.wallet.export_account()?.into())
    }
    pub fn change_account(&self, network: AppNetwork, account: u32) -> Result<(), SessionError> {
        let mut guard = self.lock()?;
        let state = guard.as_mut().ok_or(SessionError::SessionEnded)?;
        if state.running {
            return Err(SessionError::Busy);
        }
        let wallet = state
            .wallet
            .change_account(state.signer.as_ref(), network.into(), account)?;
        self.bump_revision()?;
        if let Some(cancel) = state.active.take() {
            cancel.cancel();
        }
        state.wallet = wallet;
        Ok(())
    }
    pub fn address(&self, chain: AddressChain, index: u32) -> Result<String, SessionError> {
        let guard = self.lock()?;
        let state = guard.as_ref().ok_or(SessionError::SessionEnded)?;
        Ok(state.wallet.address(chain.into(), index)?.to_string())
    }
    pub fn verify_address(
        &self,
        chain: AddressChain,
        index: u32,
        scanned: String,
    ) -> Result<AddressResult, SessionError> {
        let guard = self.lock()?;
        let state = guard.as_ref().ok_or(SessionError::SessionEnded)?;
        let check = state.wallet.verify_address(chain.into(), index, &scanned)?;
        Ok(match check {
            AddressCheck::Match => AddressResult {
                matches: true,
                expected: state.wallet.address(chain.into(), index)?.to_string(),
            },
            AddressCheck::Mismatch { expected } => AddressResult {
                matches: false,
                expected,
            },
        })
    }
    pub fn end_session(&self) {
        let _ = self.terminate(None);
    }
}
impl WalletSession {
    fn lock(&self) -> Result<MutexGuard<'_, Option<WalletState>>, SessionError> {
        self.state.lock().map_err(|_| SessionError::Internal)
    }
}
