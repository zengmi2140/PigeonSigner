use crate::backend::{CardAuthorization, CardBackend, SessionBackend, map_card_wallet_error};
use crate::card_family::{CardIdentity, authorize_locked};
use crate::secret::{SessionPin, WalletOperation, WalletState};
use crate::{
    AccountType, AddressChain, AddressMatch, AddressResult, AppNetwork, CardTapAuthorization,
    ImportStep, PendingCardPin, SeedEntry, SessionError, WalletSession, WalletSnapshot,
};
use oms_core::{AddressCheck, CurrentWallet, SessionTxGuard};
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
    pub fn word_target(&self) -> Result<u32, SessionError> {
        Ok(self.lock()?.word_target() as u32)
    }
    pub fn begin_words(&self, count: u32) -> Result<(), SessionError> {
        let count = usize::try_from(count).map_err(|_| SessionError::InvalidWordCount)?;
        Ok(self.lock()?.begin_words(count)?)
    }
    pub fn push_word(&self, index: u16) -> Result<(), SessionError> {
        Ok(self.lock()?.push_word(index)?)
    }
    pub fn replace_word(&self, position: u32, index: u16) -> Result<(), SessionError> {
        let position = usize::try_from(position).map_err(|_| SessionError::InvalidPosition)?;
        Ok(self.lock()?.replace_word(position, index)?)
    }
    pub fn word_at(&self, position: u32) -> Result<u16, SessionError> {
        let position = usize::try_from(position).map_err(|_| SessionError::InvalidPosition)?;
        Ok(self.lock()?.word_at(position)?)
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
        self.confirm_with_type(fingerprint, network, account, crate::AccountType::P2wpkh)
    }

    pub fn confirm_with_type(
        &self,
        fingerprint: Vec<u8>,
        network: AppNetwork,
        account: u32,
        kind: crate::AccountType,
    ) -> Result<Arc<WalletSession>, SessionError> {
        let mut entry = self.lock()?;
        let Ok(fingerprint) = <[u8; 4]>::try_from(fingerprint) else {
            entry.close();
            return Err(SessionError::FingerprintMismatch);
        };
        let signer = entry.confirm_fingerprint(fingerprint)?;
        let wallet = CurrentWallet::establish_typed(
            &signer,
            fingerprint,
            network.into(),
            account,
            kind.into(),
        )?;
        Ok(Arc::new(WalletSession {
            id: crate::signing::next_session_id()?,
            revision: std::sync::atomic::AtomicU64::new(0),
            state: Mutex::new(Some(WalletState {
                account_types: account_types(&signer),
                backend: SessionBackend::Seed(Arc::new(signer)),
                wallet,
                active: None,
                running: false,
                profile_locked: false,
                tx_guard: SessionTxGuard::new(),
            })),
        }))
    }

    /// Binds the signer to the already confirmed complete public policy.
    pub fn confirm_profile(
        &self,
        account: crate::PublicWalletAccount,
    ) -> Result<Arc<WalletSession>, SessionError> {
        let mut entry = self.lock()?;
        let wallet = match crate::public_wallet::restore_current(&account) {
            Ok(wallet) => wallet,
            Err(error) => {
                entry.close();
                return Err(error);
            }
        };
        let signer = entry
            .confirm_fingerprint(wallet.master_fingerprint())
            .map_err(|error| match error {
                oms_signer_seed::ImportError::FingerprintMismatch => {
                    SessionError::WalletAccountMismatch
                }
                other => other.into(),
            })?;
        if let Err(error) = wallet.verify_backend(&signer) {
            signer.end_session();
            return Err(match error {
                oms_core::WalletError::BackendAccountMismatch
                | oms_core::WalletError::FingerprintMismatch => SessionError::WalletAccountMismatch,
                other => other.into(),
            });
        }
        let account_types = account_types(&signer);
        if !account_types.contains(&account.account_type) {
            signer.end_session();
            return Err(SessionError::InvalidAccount);
        }
        Ok(Arc::new(WalletSession {
            id: crate::signing::next_session_id()?,
            revision: std::sync::atomic::AtomicU64::new(0),
            state: Mutex::new(Some(WalletState {
                account_types,
                backend: SessionBackend::Seed(Arc::new(signer)),
                wallet,
                active: None,
                running: false,
                profile_locked: false,
                tx_guard: SessionTxGuard::new(),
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

    pub(crate) fn build_signer_keeping_words(
        &self,
        passphrase: Passphrase,
    ) -> Result<oms_signer_seed::SeedSigner, SessionError> {
        Ok(self.lock()?.build_signer_keeping_words(passphrase)?)
    }
}

#[uniffi::export]
impl PendingCardPin {
    /// Checks the PIN against the named card model. A rejected PIN never
    /// reaches the session: the zeroizing buffer is erased on the way out.
    #[uniffi::constructor]
    pub fn new_for_model(pin: Vec<u8>, model: crate::CardModel) -> Result<Arc<Self>, SessionError> {
        let pin = Zeroizing::new(pin);
        crate::card_family::check_pin_for(model, &pin)?;
        Ok(Arc::new(Self {
            pin: Mutex::new(Some(SessionPin::new(pin))),
        }))
    }

    /// Erases a PIN that is waiting for the user to present a card.
    pub fn cancel(&self) {
        self.pin.lock().unwrap_or_else(|e| e.into_inner()).take();
    }
}

impl PendingCardPin {
    pub(crate) fn take(&self) -> Result<SessionPin, SessionError> {
        self.pin
            .lock()
            .map_err(|_| SessionError::Internal)?
            .take()
            .ok_or(SessionError::InvalidState)
    }
}

#[uniffi::export]
impl WalletSession {
    /// Creates the wallet from a fresh tap already authorized against the
    /// session's card identity, which the wallet then keeps locked.
    #[uniffi::constructor]
    pub fn new_card_from_authorization(
        authorization: Arc<CardTapAuthorization>,
        fingerprint: Vec<u8>,
        network: AppNetwork,
        account: u32,
    ) -> Result<Arc<Self>, SessionError> {
        let Ok(fingerprint) = <[u8; 4]>::try_from(fingerprint) else {
            let (tap, _, _) = authorization.take()?;
            tap.close(true);
            return Err(SessionError::FingerprintMismatch);
        };
        Self::read_card_account(
            authorization,
            network,
            account,
            AccountType::P2wpkh,
            Some(fingerprint),
        )
    }

    #[uniffi::constructor]
    pub fn new_card_candidate(
        authorization: Arc<CardTapAuthorization>,
        network: AppNetwork,
        account: u32,
        account_type: AccountType,
    ) -> Result<Arc<Self>, SessionError> {
        Self::read_card_account(authorization, network, account, account_type, None)
    }

    /// Opens a saved registered card profile with no card tap or PIN.
    /// The card's locked identity and complete account are re-verified on the
    /// single signing tap after transaction review is confirmed.
    #[uniffi::constructor]
    pub fn open_card_profile(
        account: crate::PublicWalletAccount,
        model: crate::CardModel,
        expected_identity: Vec<u8>,
    ) -> Result<Arc<Self>, SessionError> {
        let identity = crate::card_family::registered_identity(model, &expected_identity)?;
        let wallet = crate::public_wallet::restore_current(&account)?;
        let account_types = crate::card_family::model_info(model).account_types;
        if !account_types.contains(&account.account_type) {
            return Err(SessionError::InvalidAccount);
        }
        Ok(Arc::new(Self {
            id: crate::signing::next_session_id()?,
            revision: std::sync::atomic::AtomicU64::new(0),
            state: Mutex::new(Some(WalletState {
                account_types,
                backend: SessionBackend::Card(CardBackend::locked(identity, None)),
                wallet,
                active: None,
                running: false,
                profile_locked: true,
                tx_guard: SessionTxGuard::new(),
            })),
        }))
    }

    /// Opens a saved `SeedOnDemand` profile with no mnemonic or seed in memory.
    /// Signing derives and verifies the account on demand, then wipes the seed immediately.
    #[uniffi::constructor]
    pub fn open_seed_profile(
        account: crate::PublicWalletAccount,
    ) -> Result<Arc<Self>, SessionError> {
        let wallet = crate::public_wallet::restore_current(&account)?;
        let account_types = vec![
            AccountType::P2pkh,
            AccountType::P2shP2wpkh,
            AccountType::P2wpkh,
            AccountType::P2tr,
            AccountType::P2wsh,
        ];
        if !account_types.contains(&account.account_type) {
            return Err(SessionError::InvalidAccount);
        }
        Ok(Arc::new(Self {
            id: crate::signing::next_session_id()?,
            revision: std::sync::atomic::AtomicU64::new(0),
            state: Mutex::new(Some(WalletState {
                account_types,
                backend: SessionBackend::SeedOnDemand {
                    active_signer: Mutex::new(None),
                },
                wallet,
                active: None,
                running: false,
                profile_locked: true,
                tx_guard: SessionTxGuard::new(),
            })),
        }))
    }
}

impl WalletSession {
    fn read_card_account(
        tap: Arc<CardTapAuthorization>,
        network: AppNetwork,
        account: u32,
        account_type: AccountType,
        fingerprint: Option<[u8; 4]>,
    ) -> Result<Arc<Self>, SessionError> {
        let (authorization, identity, pin) = tap.take()?;
        drop(pin);
        let supported_types = card_account_types(identity.model(), authorization.signer.as_ref());
        if fingerprint.is_none() && !supported_types.contains(&account_type) {
            authorization.close(true);
            return Err(SessionError::InvalidAccount);
        }
        let wallet = CurrentWallet::read_typed(
            authorization.signer.as_ref(),
            network.into(),
            account,
            account_type.into(),
            fingerprint,
        );
        // The setup tap proves the current account but its PIN is not retained for a
        // later transaction; signing always collects a fresh per-transaction PIN.
        authorization.close(true);
        let wallet = wallet.map_err(map_card_wallet_error)?;
        let backend = CardBackend::locked(identity, None);
        Ok(Arc::new(Self {
            id: crate::signing::next_session_id()?,
            revision: std::sync::atomic::AtomicU64::new(0),
            state: Mutex::new(Some(WalletState {
                account_types: supported_types,
                backend: SessionBackend::Card(backend),
                wallet,
                active: None,
                running: false,
                profile_locked: false,
                tx_guard: SessionTxGuard::new(),
            })),
        }))
    }
}

#[uniffi::export]
impl WalletSession {
    /// Starts a new tap authorization for this session's locked card identity.
    /// Any old authorization is invalidated and closed before the new PIN is checked.
    /// A PIN the card accepts is retained only if the locked identity permits it.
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
        self.install_card_authorization_using(channel, Some(pin), |channel, pin, identity| {
            authorize_locked(identity, channel, pin)
        })
    }

    /// Like `install_card_authorization`, but sends the session PIN after the
    /// locked identity has verified the new handshake. Fails without sending
    /// anything when no session PIN is held.
    pub fn install_card_authorization_with_session_pin(
        &self,
        channel: Arc<crate::CardChannelAdapter>,
    ) -> Result<(), SessionError> {
        self.install_card_authorization_using(channel, None, |channel, pin, identity| {
            authorize_locked(identity, channel, pin)
        })
    }

    pub fn has_card_session_pin(&self) -> Result<bool, SessionError> {
        let guard = self.lock()?;
        let state = guard.as_ref().ok_or(SessionError::SessionEnded)?;
        Ok(state.backend.card()?.has_session_pin())
    }

    /// Whether a live seed signer is currently held in memory for this session.
    /// Always `false` for `SeedOnDemand` profiles outside an in-flight signing call.
    pub fn has_active_seed(&self) -> Result<bool, SessionError> {
        let guard = self.lock()?;
        let state = guard.as_ref().ok_or(SessionError::SessionEnded)?;
        Ok(state.backend.has_active_seed())
    }

    /// Erases the session PIN, e.g. when the app leaves the foreground.
    pub fn forget_card_session_pin(&self) {
        let backend = {
            let guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
            guard.as_ref().and_then(|state| state.backend.card().ok())
        };
        if let Some(backend) = backend {
            backend.forget_pin();
        }
    }
}

/// Whether a failed authorization attempt may keep the retained session PIN.
/// Errors that carry no card or protocol verdict on this tap keep the PIN:
/// `CardChannelFailed` loses the channel before the verdict is known, `Busy`
/// refuses before any PIN APDU is sent, and `InvalidState` / `SessionEnded`
/// mark stale or finished attempts whose erase guards below (live session,
/// current revision, same card, current generation) cannot apply, so a stale
/// failure never erases a newer PIN and an ended session retains nothing
/// usable. Any verdict on the PIN or the card identity — PIN rejected or
/// blocked, identity, wallet or profile mismatch, security failure — erases
/// the PIN so the next tap requires explicit entry.
pub(crate) fn session_pin_survives(error: &SessionError) -> bool {
    matches!(
        error,
        SessionError::CardChannelFailed
            | SessionError::Busy
            | SessionError::InvalidState
            | SessionError::SessionEnded
    )
}

impl WalletSession {
    /// `entered` is a PIN the user just typed; `None` uses the session PIN.
    pub(crate) fn install_card_authorization_using(
        &self,
        channel: Arc<crate::CardChannelAdapter>,
        entered: Option<SessionPin>,
        authorize: impl FnOnce(
            Arc<crate::CardChannelAdapter>,
            &SessionPin,
            &CardIdentity,
        ) -> Result<Arc<CardAuthorization>, SessionError>,
    ) -> Result<(), SessionError> {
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

        let mut entered = entered;
        let mut pending_authorization: Option<Arc<CardAuthorization>> = None;
        let result = (|| {
            let authorization = {
                let session_pin;
                let pin = match &entered {
                    Some(pin) => pin,
                    None => {
                        session_pin = backend.session_pin()?;
                        &*session_pin
                    }
                };
                authorize(Arc::clone(&channel), pin, &backend.identity)?
            };
            if !backend.identity.retains_pin() {
                entered.take();
            }
            pending_authorization = Some(Arc::clone(&authorization));
            wallet
                .verify_backend(authorization.signer.as_ref())
                .map_err(map_card_wallet_error)?;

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
            if let Some(pin) = entered.take() {
                backend.remember_pin(pin);
            }
            Ok(())
        })();
        if let Some(authorization) = pending_authorization {
            authorization.close(true);
        } else if result.is_err() {
            oms_signer_api::CardChannel::close(channel.as_ref());
        }
        if let Err(error) = &result
            && !session_pin_survives(error)
        {
            let guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(state) = guard.as_ref()
                && state.running
                && self.revision.load(Ordering::SeqCst) == revision
                && state
                    .backend
                    .card()
                    .is_ok_and(|card| Arc::ptr_eq(&card, &backend))
                && backend.is_generation_current(generation)
            {
                backend.forget_pin();
            }
        }
        result
    }
}

#[uniffi::export]
impl WalletSession {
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
            account_type: wallet.account_type().into(),
            account_types: state.account_types.clone(),
            fingerprint: wallet.master_fingerprint().to_vec(),
            network: if wallet.network() == oms_core::Network::Bitcoin {
                AppNetwork::Bitcoin
            } else {
                AppNetwork::Signet
            },
            account: wallet.account_number(),
            path: wallet.account_path().to_string(),
            descriptor: wallet
                .descriptor()
                .map_or_else(String::new, ToString::to_string),
        })
    }
    pub fn preview_multisig(&self, text: String) -> Result<crate::MultisigPreview, SessionError> {
        let guard = self.lock()?;
        let state = guard.as_ref().ok_or(SessionError::SessionEnded)?;
        if state.running {
            return Err(SessionError::Busy);
        }
        Ok(crate::MultisigPreview {
            session_id: self.id,
            revision: self.revision.load(Ordering::SeqCst),
            descriptor: state.wallet.preview_multisig(&text)?,
        })
    }

    pub fn preview_multisig_ur_output(
        &self,
        cbor: Vec<u8>,
    ) -> Result<crate::MultisigPreview, SessionError> {
        let guard = self.lock()?;
        let state = guard.as_ref().ok_or(SessionError::SessionEnded)?;
        if state.running {
            return Err(SessionError::Busy);
        }
        Ok(crate::MultisigPreview {
            session_id: self.id,
            revision: self.revision.load(Ordering::SeqCst),
            descriptor: state.wallet.preview_multisig_ur_output(&cbor)?,
        })
    }

    pub fn confirm_multisig(&self, preview: crate::MultisigPreview) -> Result<(), SessionError> {
        let mut guard = self.lock()?;
        let state = guard.as_mut().ok_or(SessionError::SessionEnded)?;
        if state.running {
            return Err(SessionError::Busy);
        }
        if state.profile_locked {
            return Err(SessionError::InvalidState);
        }
        if self.id != preview.session_id || self.revision.load(Ordering::SeqCst) != preview.revision
        {
            return Err(SessionError::InvalidState);
        }
        let mut wallet = state.wallet.clone();
        wallet.confirm_multisig(&preview.descriptor)?;
        self.bump_revision()?;
        if let Some(cancel) = state.active.take() {
            cancel.cancel();
        }
        state.wallet = wallet;
        Ok(())
    }

    pub fn export_account(&self) -> Result<crate::AccountExportView, SessionError> {
        let guard = self.lock()?;
        let state = guard.as_ref().ok_or(SessionError::SessionEnded)?;
        Ok(state.wallet.export_account()?.into())
    }
    pub fn change_account(&self, account: u32) -> Result<(), SessionError> {
        let kind = self.snapshot()?.account_type;
        self.change_account_type(account, kind)
    }
    pub fn change_account_type(
        &self,
        account: u32,
        kind: crate::AccountType,
    ) -> Result<(), SessionError> {
        let (current_wallet, lease, revision) = {
            let mut guard = self.lock()?;
            let state = guard.as_mut().ok_or(SessionError::SessionEnded)?;
            if state.running {
                return Err(SessionError::Busy);
            }
            if state.profile_locked {
                return Err(SessionError::InvalidState);
            }
            if matches!(&state.backend, SessionBackend::Card(card) if card.identity.model() == crate::CardModel::Keycard4)
                && !state.account_types.contains(&kind)
            {
                return Err(SessionError::InvalidAccount);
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
        let wallet = CurrentWallet::establish_typed(
            lease.signer.as_ref(),
            current_wallet.master_fingerprint(),
            current_wallet.network(),
            account,
            kind.into(),
        )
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
        if let Ok(card) = state.backend.card() {
            card.forget_pin();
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
    /// Core searches both chains of the current account (docs/04 section 3 item 6).
    pub fn find_address(&self, scanned: String) -> Result<Option<AddressMatch>, SessionError> {
        let guard = self.lock()?;
        let state = guard.as_ref().ok_or(SessionError::SessionEnded)?;
        crate::public_wallet::find_address(&state.wallet, &scanned)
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
                crate::backend::SessionBackend::Seed(_)
                | crate::backend::SessionBackend::SeedOnDemand { .. } => None,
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

/// Account types the shell may offer after the tap. The Keycard backend signs BIP86, but
/// Android's Keycard entry stays closed in the product build; only the dedicated
/// acceptance build opens it, and the post-tap list still matches the pre-tap
/// `card_model_info` list for every card family (docs/04 section 8.6).
pub(crate) fn card_account_types(
    model: crate::CardModel,
    signer: &dyn oms_signer_api::Signer,
) -> Vec<crate::AccountType> {
    let mut types = account_types(signer);
    if model == crate::CardModel::Keycard4 && !cfg!(feature = "keycard-bip86-acceptance") {
        types.retain(|kind| *kind != crate::AccountType::P2tr);
    }
    types
}

pub(crate) fn account_types(signer: &dyn oms_signer_api::Signer) -> Vec<crate::AccountType> {
    use oms_core::AccountType;
    let caps = signer.capabilities();
    [
        AccountType::P2pkh,
        AccountType::P2shP2wpkh,
        AccountType::P2wpkh,
        AccountType::P2tr,
        AccountType::P2wsh,
    ]
    .into_iter()
    .filter(|kind| caps.script_types.contains(&kind.script_type()))
    .map(Into::into)
    .collect()
}
