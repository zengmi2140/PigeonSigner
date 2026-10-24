use crate::backend::{
    CardAuthorization, CardBackend, SessionBackend, authorize_card, card_identity,
    establish_card_wallet, map_card_wallet_error,
};
use crate::secret::{WalletOperation, WalletState};
use crate::{
    AddressChain, AddressResult, AppNetwork, CardTapAuthorization, ImportStep, PendingCardPin,
    SeedEntry, SessionError, TrustedCardIdentity, WalletSession, WalletSnapshot,
};
use oms_core::{AddressCheck, CurrentWallet};
use oms_signer_seed::{ImportStage, Passphrase, SeedImport};
use std::sync::{Arc, Mutex, MutexGuard, atomic::Ordering};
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
                backend: SessionBackend::Seed(Arc::new(signer)),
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
impl PendingCardPin {
    #[uniffi::constructor]
    pub fn new(pin: Vec<u8>) -> Result<Arc<Self>, SessionError> {
        let mut pin = Zeroizing::new(pin);
        if !(4..=16).contains(&pin.len()) || !pin.iter().all(u8::is_ascii_digit) {
            return Err(SessionError::InvalidPin);
        }
        let secret = oms_signer_satochip::SecretPin::new(std::mem::take(&mut *pin))
            .map_err(|_| SessionError::InvalidPin)?;
        Ok(Arc::new(Self {
            pin: Mutex::new(Some(secret)),
        }))
    }

    /// Erases a PIN that is waiting for the user to present a card.
    pub fn cancel(&self) {
        self.pin.lock().unwrap_or_else(|e| e.into_inner()).take();
    }
}

impl PendingCardPin {
    pub(crate) fn take(&self) -> Result<oms_signer_satochip::SecretPin, SessionError> {
        self.pin
            .lock()
            .map_err(|_| SessionError::Internal)?
            .take()
            .ok_or(SessionError::InvalidState)
    }
}

#[uniffi::export]
impl WalletSession {
    /// Creates a card wallet from an independently confirmed Authentikey and wallet fingerprint.
    /// The PIN is used for this authorization only and is never retained by the session.
    #[uniffi::constructor]
    pub fn new_card(
        channel: Arc<crate::CardChannelAdapter>,
        pin: Arc<PendingCardPin>,
        identity: Arc<TrustedCardIdentity>,
        fingerprint: Vec<u8>,
        network: AppNetwork,
        account: u32,
    ) -> Result<Arc<Self>, SessionError> {
        if <[u8; 4]>::try_from(fingerprint.as_slice()).is_err() {
            pin.cancel();
            oms_signer_api::CardChannel::close(channel.as_ref());
            return Err(SessionError::FingerprintMismatch);
        }
        let authorization = identity.authorize(channel, pin)?;
        Self::new_card_from_authorization(authorization, fingerprint, network, account)
    }

    /// Creates the wallet from a fresh tap already authorized against its confirmed identity.
    #[uniffi::constructor]
    pub fn new_card_from_authorization(
        authorization: Arc<CardTapAuthorization>,
        fingerprint: Vec<u8>,
        network: AppNetwork,
        account: u32,
    ) -> Result<Arc<Self>, SessionError> {
        let (authorization, authentikey) = authorization.take()?;
        let Ok(fingerprint) = <[u8; 4]>::try_from(fingerprint) else {
            authorization.close(true);
            return Err(SessionError::FingerprintMismatch);
        };
        let wallet = match establish_card_wallet(
            authorization.as_ref(),
            fingerprint,
            network.into(),
            account,
        ) {
            Ok(wallet) => wallet,
            Err(error) => {
                authorization.close(true);
                return Err(error);
            }
        };
        // The setup tap proves the current account but is not retained for a
        // later transaction; each signing attempt requires a fresh tap/PIN.
        authorization.close(true);
        let backend = CardBackend::new(authentikey);
        Ok(Arc::new(Self {
            id: crate::signing::next_session_id()?,
            revision: std::sync::atomic::AtomicU64::new(0),
            state: Mutex::new(Some(WalletState {
                backend: SessionBackend::Card(backend),
                wallet,
                active: None,
                running: false,
            })),
        }))
    }

    /// Starts a new tap authorization for this session's previously confirmed card identity.
    /// Any old authorization is invalidated and closed before the new PIN is checked.
    pub fn install_card_authorization(
        &self,
        channel: Arc<crate::CardChannelAdapter>,
        pin: Arc<PendingCardPin>,
    ) -> Result<(), SessionError> {
        let pin = match pin.take() {
            Ok(pin) => pin,
            Err(error) => {
                oms_signer_api::CardChannel::close(channel.as_ref());
                return Err(error);
            }
        };
        let setup = (|| {
            let mut guard = self.state.lock().map_err(|_| SessionError::Internal)?;
            let state = guard.as_mut().ok_or(SessionError::SessionEnded)?;
            if state.running {
                return Err(SessionError::Busy);
            }
            let backend = state.backend.card()?;
            let (generation, previous) = backend.begin_authorization()?;
            backend
                .track_pending_channel(generation, Arc::clone(&channel))
                .map_err(|_| SessionError::InvalidState)?;
            state.running = true;
            Ok((
                backend,
                state.wallet.clone(),
                self.revision.load(Ordering::SeqCst),
                generation,
                previous,
            ))
        })();
        let (backend, wallet, revision, generation, previous) = match setup {
            Ok(setup) => setup,
            Err(error) => {
                oms_signer_api::CardChannel::close(channel.as_ref());
                return Err(error);
            }
        };
        let _operation = WalletOperation::new(self);
        previous.close(true);

        let mut pending_authorization: Option<Arc<CardAuthorization>> = None;
        let result = (|| {
            let (_, identity) = card_identity(&backend.trusted_authentikey)?;
            let authorization = authorize_card(Arc::clone(&channel), pin, identity)?;
            pending_authorization = Some(Arc::clone(&authorization));
            wallet.verify_backend(authorization.signer.as_ref())?;

            let mut guard = self.state.lock().map_err(|_| SessionError::Internal)?;
            let state = guard.as_mut().ok_or(SessionError::SessionEnded)?;
            if !state.running
                || self.revision.load(Ordering::SeqCst) != revision
                || !Arc::ptr_eq(&state.backend.card()?, &backend)
                || !backend.is_generation_current(generation)
            {
                return Err(SessionError::InvalidState);
            }
            backend
                .install_authorization(generation, authorization)
                .map_err(|_| SessionError::InvalidState)?;
            pending_authorization = None;
            Ok(())
        })();
        if let Some(authorization) = pending_authorization {
            authorization.close(true);
        } else if result.is_err() {
            oms_signer_api::CardChannel::close(channel.as_ref());
        }
        result
    }

    /// Revokes the active card tap without ending the wallet or transaction flow.
    pub fn close_card_authorization(&self) -> Result<(), SessionError> {
        let (backend, operation_running) = {
            let guard = self.state.lock().map_err(|_| SessionError::Internal)?;
            let state = guard.as_ref().ok_or(SessionError::SessionEnded)?;
            (state.backend.card()?, state.running)
        };
        backend.close_authorization(!operation_running);
        Ok(())
    }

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
        let (current_wallet, lease, revision) = {
            let mut guard = self.lock()?;
            let state = guard.as_mut().ok_or(SessionError::SessionEnded)?;
            if state.running {
                return Err(SessionError::Busy);
            }
            let lease = state.backend.lease()?;
            state.running = true;
            (
                state.wallet.clone(),
                lease,
                self.revision.load(Ordering::SeqCst),
            )
        };
        let _operation = WalletOperation::new(self);
        let wallet = current_wallet
            .change_account(lease.signer.as_ref(), network.into(), account)
            .map_err(|error| {
                if lease.is_card() {
                    map_card_wallet_error(error)
                } else {
                    SessionError::from(error)
                }
            })?;
        if !lease.is_current() {
            return Err(SessionError::InvalidState);
        }
        let mut guard = self.lock()?;
        let state = guard.as_mut().ok_or(SessionError::SessionEnded)?;
        if !state.running || self.revision.load(Ordering::SeqCst) != revision {
            return Err(SessionError::InvalidState);
        }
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
    /// Revokes a card tap after its signer call has returned, when it is safe to
    /// close the transport and release the signer synchronously.
    pub(crate) fn close_card_authorization_after_operation(&self) {
        let backend = {
            let guard = self.state.lock().unwrap_or_else(|error| error.into_inner());
            guard.as_ref().and_then(|state| match &state.backend {
                crate::backend::SessionBackend::Card(backend) => Some(Arc::clone(backend)),
                crate::backend::SessionBackend::Seed(_) => None,
            })
        };
        if let Some(backend) = backend {
            backend.close_authorization(true);
        }
    }

    fn lock(&self) -> Result<MutexGuard<'_, Option<WalletState>>, SessionError> {
        self.state.lock().map_err(|_| SessionError::Internal)
    }
}
