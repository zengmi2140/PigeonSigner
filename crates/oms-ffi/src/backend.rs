//! FFI ownership of the selected signer and the card's replaceable tap authorization.

use crate::card_family::CardIdentity;
use crate::secret::SessionPin;
use crate::{CardChannelAdapter, SessionError};
use oms_signer_api::CardChannel as _;
use oms_signer_api::{
    AccountInfo, CancellationToken, Capabilities, DerivationPath, InterruptReason, ItemResult,
    SignOutcome, SignProgressListener, Signer, SignerError, SigningPlan,
};
use oms_signer_seed::SeedSigner;
use std::sync::{
    Arc, Mutex, Weak,
    atomic::{AtomicU64, Ordering},
};

pub(crate) enum SessionBackend {
    Seed(Arc<SeedSigner>),
    SeedOnDemand {
        active_signer: Mutex<Option<Weak<SeedSigner>>>,
    },
    Card(Arc<CardBackend>),
}

impl SessionBackend {
    pub(crate) fn lease(&self) -> Result<SignerLease, SessionError> {
        match self {
            Self::Seed(signer) => {
                let signer: Arc<dyn Signer> = signer.clone();
                Ok(SignerLease {
                    signer,
                    epoch: None,
                })
            }
            Self::SeedOnDemand { .. } => Err(SessionError::InvalidState),
            Self::Card(card) => card.lease(),
        }
    }

    pub(crate) fn end_session(&self, operation_running: bool) {
        match self {
            Self::Seed(signer) => signer.end_session(),
            Self::SeedOnDemand { active_signer } => {
                let active = active_signer
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .take()
                    .and_then(|weak| weak.upgrade());
                if let Some(signer) = active {
                    signer.end_session();
                }
            }
            Self::Card(card) => {
                card.forget_pin();
                card.close_authorization(!operation_running);
            }
        }
    }

    pub(crate) fn card(&self) -> Result<Arc<CardBackend>, SessionError> {
        match self {
            Self::Card(card) => Ok(Arc::clone(card)),
            Self::Seed(_) | Self::SeedOnDemand { .. } => Err(SessionError::InvalidState),
        }
    }

    pub(crate) fn is_seed_on_demand(&self) -> bool {
        matches!(self, Self::SeedOnDemand { .. })
    }

    pub(crate) fn has_active_seed(&self) -> bool {
        match self {
            Self::Seed(signer) => signer.is_active(),
            Self::SeedOnDemand { active_signer } => active_signer
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .as_ref()
                .and_then(Weak::upgrade)
                .is_some_and(|signer| signer.is_active()),
            Self::Card(_) => false,
        }
    }

    pub(crate) fn install_ephemeral_seed(
        &self,
        signer: &Arc<SeedSigner>,
    ) -> Result<(), SessionError> {
        let Self::SeedOnDemand { active_signer } = self else {
            return Err(SessionError::InvalidState);
        };
        *active_signer.lock().unwrap_or_else(|e| e.into_inner()) = Some(Arc::downgrade(signer));
        Ok(())
    }

    pub(crate) fn clear_ephemeral_seed(&self) {
        if let Self::SeedOnDemand { active_signer } = self {
            active_signer
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .take();
        }
    }
}

pub(crate) struct SignerLease {
    pub(crate) signer: Arc<dyn Signer>,
    epoch: Option<AuthorizationEpoch>,
}

impl SignerLease {
    pub(crate) fn is_current(&self) -> bool {
        self.epoch
            .as_ref()
            .is_none_or(AuthorizationEpoch::is_current)
    }

    pub(crate) fn is_card(&self) -> bool {
        self.epoch.is_some()
    }
}

#[derive(Clone)]
struct AuthorizationEpoch {
    generation: Arc<AtomicU64>,
    expected: u64,
}

impl AuthorizationEpoch {
    fn is_current(&self) -> bool {
        self.generation.load(Ordering::SeqCst) == self.expected
    }
}

pub(crate) struct CardAuthorization {
    pub(crate) signer: Arc<dyn Signer>,
    channel: Arc<CardChannelAdapter>,
    end_signer: Arc<dyn Fn() + Send + Sync>,
}

impl CardAuthorization {
    pub(crate) fn new(
        signer: Arc<dyn Signer>,
        channel: Arc<CardChannelAdapter>,
        end_signer: impl Fn() + Send + Sync + 'static,
    ) -> Arc<Self> {
        Arc::new(Self {
            signer,
            channel,
            end_signer: Arc::new(end_signer),
        })
    }

    /// Close the platform transport before touching signer state, which may be in I/O.
    pub(crate) fn close(&self, wait_for_signer: bool) {
        self.close_channel();
        if wait_for_signer {
            self.end_signer();
        }
    }

    fn close_channel(&self) {
        self.channel.close();
    }

    fn end_signer(&self) {
        (self.end_signer)();
    }
}

struct InstalledAuthorization {
    generation: u64,
    authorization: Arc<CardAuthorization>,
}

#[derive(Default)]
struct AuthorizationState {
    active: Option<InstalledAuthorization>,
    pending: Option<(u64, Arc<CardChannelAdapter>)>,
}

pub(crate) struct RevokedAuthorization {
    active: Option<Arc<CardAuthorization>>,
    pending_channel: Option<Arc<CardChannelAdapter>>,
}

impl RevokedAuthorization {
    pub(crate) fn close(self, wait_for_signer: bool) {
        if let Some(authorization) = self.active.as_ref() {
            authorization.close_channel();
        }
        if let Some(channel) = self.pending_channel {
            channel.close();
        }
        if wait_for_signer && let Some(authorization) = self.active {
            authorization.end_signer();
        }
    }
}

struct ScopedSessionPin {
    pin: Arc<SessionPin>,
    tx_revision: Option<u64>,
}

pub(crate) struct CardBackend {
    pub(crate) identity: CardIdentity,
    generation: Arc<AtomicU64>,
    authorization: Mutex<AuthorizationState>,
    // Shared rather than copied so a tap borrows the PIN without duplicating
    // its bytes before the card family has rebuilt the locked identity.
    // A signing-resume PIN also binds strictly to the interrupted transaction revision.
    session_pin: Mutex<Option<ScopedSessionPin>>,
}

impl CardBackend {
    #[cfg(test)]
    pub(crate) fn new(trusted_authentikey: [u8; 33]) -> Arc<Self> {
        Self::with_session_pin(trusted_authentikey, None)
    }

    #[cfg(test)]
    pub(crate) fn with_session_pin(
        trusted_authentikey: [u8; 33],
        session_pin: Option<SessionPin>,
    ) -> Arc<Self> {
        Self::with_model(
            trusted_authentikey,
            session_pin,
            crate::CardModel::SatochipV0_12,
        )
    }

    #[cfg(test)]
    pub(crate) fn with_model(
        trusted_authentikey: [u8; 33],
        session_pin: Option<SessionPin>,
        model: crate::CardModel,
    ) -> Arc<Self> {
        Self::locked(
            CardIdentity::Satochip {
                model,
                authentikey: trusted_authentikey,
                unknown: false,
            },
            session_pin,
        )
    }

    pub(crate) fn locked(identity: CardIdentity, session_pin: Option<SessionPin>) -> Arc<Self> {
        let scoped = session_pin
            .filter(|_| identity.retains_pin())
            .map(|pin| ScopedSessionPin {
                pin: Arc::new(pin),
                tx_revision: None,
            });
        Arc::new(Self {
            identity,
            generation: Arc::new(AtomicU64::new(0)),
            authorization: Mutex::new(AuthorizationState::default()),
            session_pin: Mutex::new(scoped),
        })
    }

    /// The session PIN for non-signing card operations (e.g. account switching).
    pub(crate) fn session_pin(&self) -> Result<Arc<SessionPin>, SessionError> {
        self.session_pin
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
            .map(|entry| Arc::clone(&entry.pin))
            .ok_or(SessionError::CardAuthorizationRequired)
    }

    /// The session PIN bound exclusively to `tx_revision` after an interrupted signing tap.
    /// A PIN retained for a different revision is cleared and rejected.
    pub(crate) fn session_pin_for_transaction(
        &self,
        tx_revision: u64,
    ) -> Result<Arc<SessionPin>, SessionError> {
        let mut guard = self.session_pin.lock().unwrap_or_else(|e| e.into_inner());
        match guard.as_ref() {
            Some(entry) if entry.tx_revision == Some(tx_revision) => Ok(Arc::clone(&entry.pin)),
            Some(_) => {
                guard.take();
                Err(SessionError::CardAuthorizationRequired)
            }
            None => Err(SessionError::CardAuthorizationRequired),
        }
    }

    pub(crate) fn remember_pin(&self, pin: SessionPin) {
        let mut guard = self.session_pin.lock().unwrap_or_else(|e| e.into_inner());
        if self.identity.retains_pin() {
            *guard = Some(ScopedSessionPin {
                pin: Arc::new(pin),
                tx_revision: None,
            });
        } else {
            guard.take();
        }
    }

    pub(crate) fn remember_pin_for_transaction(&self, pin: Arc<SessionPin>, tx_revision: u64) {
        let mut guard = self.session_pin.lock().unwrap_or_else(|e| e.into_inner());
        if self.identity.retains_pin() {
            *guard = Some(ScopedSessionPin {
                pin,
                tx_revision: Some(tx_revision),
            });
        } else {
            guard.take();
        }
    }

    pub(crate) fn forget_pin(&self) {
        self.session_pin
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take();
    }

    pub(crate) fn has_session_pin(&self) -> bool {
        self.session_pin
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .is_some()
    }

    /// Invalidates the current handle before returning it for close outside the wallet lock.
    pub(crate) fn begin_authorization(&self) -> Result<(u64, RevokedAuthorization), SessionError> {
        let previous = self
            .generation
            .try_update(Ordering::SeqCst, Ordering::SeqCst, |n| n.checked_add(1))
            .map_err(|_| SessionError::Internal)?;
        let generation = previous + 1;
        let mut state = self.authorization.lock().unwrap_or_else(|e| e.into_inner());
        Ok((
            generation,
            RevokedAuthorization {
                active: state.active.take().map(|installed| installed.authorization),
                pending_channel: state.pending.take().map(|(_, channel)| channel),
            },
        ))
    }

    pub(crate) fn track_pending_channel(
        &self,
        generation: u64,
        channel: Arc<CardChannelAdapter>,
    ) -> Result<(), Arc<CardChannelAdapter>> {
        let mut state = self.authorization.lock().unwrap_or_else(|e| e.into_inner());
        if self.generation.load(Ordering::SeqCst) != generation {
            return Err(channel);
        }
        state.pending = Some((generation, channel));
        Ok(())
    }

    pub(crate) fn install_authorization(
        &self,
        generation: u64,
        authorization: Arc<CardAuthorization>,
    ) -> Result<(), Arc<CardAuthorization>> {
        let mut state = self.authorization.lock().unwrap_or_else(|e| e.into_inner());
        if self.generation.load(Ordering::SeqCst) != generation {
            return Err(authorization);
        }
        if state
            .pending
            .as_ref()
            .is_some_and(|(pending_generation, _)| *pending_generation != generation)
        {
            return Err(authorization);
        }
        state.pending = None;
        state.active = Some(InstalledAuthorization {
            generation,
            authorization,
        });
        Ok(())
    }

    pub(crate) fn lease(&self) -> Result<SignerLease, SessionError> {
        let state = self.authorization.lock().unwrap_or_else(|e| e.into_inner());
        let installed = state
            .active
            .as_ref()
            .ok_or(SessionError::CardAuthorizationRequired)?;
        let expected = self.generation.load(Ordering::SeqCst);
        if installed.generation != expected {
            return Err(SessionError::CardAuthorizationRequired);
        }
        let epoch = AuthorizationEpoch {
            generation: Arc::clone(&self.generation),
            expected,
        };
        let signer: Arc<dyn Signer> = Arc::new(GenerationBoundSigner {
            inner: Arc::clone(&installed.authorization.signer),
            epoch: epoch.clone(),
        });
        Ok(SignerLease {
            signer,
            epoch: Some(epoch),
        })
    }

    pub(crate) fn close_authorization(&self, wait_for_signer: bool) {
        if let Ok((_, revoked)) = self.begin_authorization() {
            revoked.close(wait_for_signer);
        }
    }

    pub(crate) fn is_generation_current(&self, generation: u64) -> bool {
        self.generation.load(Ordering::SeqCst) == generation
    }
}

struct GenerationBoundSigner {
    inner: Arc<dyn Signer>,
    epoch: AuthorizationEpoch,
}

impl Signer for GenerationBoundSigner {
    fn capabilities(&self) -> Capabilities {
        self.inner.capabilities()
    }

    fn get_account(&self, path: &DerivationPath) -> Result<AccountInfo, SignerError> {
        if !self.epoch.is_current() {
            return Err(SignerError::Disconnected);
        }
        let account = self.inner.get_account(path)?;
        if !self.epoch.is_current() {
            return Err(SignerError::Disconnected);
        }
        Ok(account)
    }

    fn sign(
        &self,
        plan: &SigningPlan,
        listener: &dyn SignProgressListener,
        cancel: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        if !self.epoch.is_current() {
            return Ok(SignOutcome::Interrupted(InterruptReason::Disconnected));
        }
        let listener = GenerationBoundListener {
            inner: listener,
            epoch: &self.epoch,
        };
        let outcome = self.inner.sign(plan, &listener, cancel);
        if !self.epoch.is_current() {
            return Ok(SignOutcome::Interrupted(InterruptReason::Disconnected));
        }
        outcome
    }
}

struct GenerationBoundListener<'a> {
    inner: &'a dyn SignProgressListener,
    epoch: &'a AuthorizationEpoch,
}

impl SignProgressListener for GenerationBoundListener<'_> {
    fn on_item(&self, result: ItemResult) {
        if self.epoch.is_current() {
            self.inner.on_item(result);
        }
    }
}

pub(crate) fn map_card_signer_error(error: SignerError) -> SessionError {
    match error {
        SignerError::AuthorizationRequired => SessionError::CardAuthorizationRequired,
        SignerError::Disconnected | SignerError::Timeout => SessionError::CardChannelFailed,
        SignerError::SessionEnded => SessionError::SessionEnded,
        _ => SessionError::CardSecurityFailure,
    }
}

pub(crate) fn map_card_wallet_error(error: oms_core::WalletError) -> SessionError {
    match error {
        oms_core::WalletError::FingerprintMismatch
        | oms_core::WalletError::BackendAccountMismatch
        | oms_core::WalletError::AccountPathMismatch => SessionError::CardWalletMismatch,
        oms_core::WalletError::Backend(error) => map_card_signer_error(error),
        other => SessionError::from(other),
    }
}
