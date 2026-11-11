//! FFI ownership of the selected signer and the card's replaceable tap authorization.

use crate::secret::SessionPin;
use crate::{CardChannelAdapter, CardProfile, SessionError};
use oms_signer_api::{
    AccountInfo, CancellationToken, Capabilities, CardChannel as SignerCardChannel, ChannelError,
    DerivationPath, InterruptReason, ItemResult, SignOutcome, SignProgressListener, Signer,
    SignerError, SigningPlan,
};
use oms_signer_satochip::{ConfirmedCardIdentity, SatochipError, SatochipSigner, SecretPin};
use oms_signer_seed::SeedSigner;
use std::sync::{
    Arc, Mutex,
    atomic::{AtomicU64, Ordering},
};

pub(crate) enum SessionBackend {
    Seed(Arc<SeedSigner>),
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
            Self::Card(card) => card.lease(),
        }
    }

    pub(crate) fn end_session(&self, operation_running: bool) {
        match self {
            Self::Seed(signer) => signer.end_session(),
            Self::Card(card) => {
                card.forget_pin();
                card.close_authorization(!operation_running);
            }
        }
    }

    pub(crate) fn card(&self) -> Result<Arc<CardBackend>, SessionError> {
        match self {
            Self::Card(card) => Ok(Arc::clone(card)),
            Self::Seed(_) => Err(SessionError::InvalidState),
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

pub(crate) struct CardBackend {
    pub(crate) trusted_authentikey: [u8; 33],
    pub(crate) profile: CardProfile,
    generation: Arc<AtomicU64>,
    authorization: Mutex<AuthorizationState>,
    session_pin: Mutex<Option<SessionPin>>,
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
        Self::with_profile(trusted_authentikey, session_pin, CardProfile::V0_12)
    }

    pub(crate) fn with_profile(
        trusted_authentikey: [u8; 33],
        session_pin: Option<SessionPin>,
        profile: CardProfile,
    ) -> Arc<Self> {
        Arc::new(Self {
            trusted_authentikey,
            profile,
            generation: Arc::new(AtomicU64::new(0)),
            authorization: Mutex::new(AuthorizationState::default()),
            session_pin: Mutex::new(session_pin),
        })
    }

    /// A fresh one-use copy of the session PIN for exactly one tap.
    pub(crate) fn session_secret_pin(&self) -> Result<SecretPin, SessionError> {
        self.session_pin
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
            .ok_or(SessionError::CardAuthorizationRequired)?
            .secret_pin()
    }

    pub(crate) fn remember_pin(&self, pin: SessionPin) {
        *self.session_pin.lock().unwrap_or_else(|e| e.into_inner()) = Some(pin);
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

pub(crate) fn authorize_card(
    channel: Arc<CardChannelAdapter>,
    pin: SecretPin,
    identity: ConfirmedCardIdentity,
) -> Result<Arc<CardAuthorization>, SessionError> {
    let signer_channel: Arc<dyn SignerCardChannel> = channel.clone();
    let signer = match SatochipSigner::authorize(signer_channel, pin, identity) {
        Ok(signer) => Arc::new(signer),
        Err(error) => {
            channel.close();
            return Err(map_locked_authorization_error(error));
        }
    };
    let signer_for_close = Arc::clone(&signer);
    let signer: Arc<dyn Signer> = signer;
    Ok(CardAuthorization::new(signer, channel, move || {
        signer_for_close.end_session();
    }))
}

pub(crate) fn authorize_card_first_use(
    channel: Arc<CardChannelAdapter>,
    pin: SecretPin,
    profile: CardProfile,
) -> Result<(Arc<CardAuthorization>, [u8; 33]), SessionError> {
    let signer_channel: Arc<dyn SignerCardChannel> = channel.clone();
    let (signer, identity) = match SatochipSigner::authorize_first_use_for_profile(
        signer_channel,
        pin,
        profile.into(),
    ) {
        Ok((signer, identity)) => (Arc::new(signer), identity),
        Err(error) => {
            channel.close();
            return Err(map_card_error(error));
        }
    };
    let signer_for_close = Arc::clone(&signer);
    let signer: Arc<dyn Signer> = signer;
    Ok((
        CardAuthorization::new(signer, channel, move || {
            signer_for_close.end_session();
        }),
        identity.authentikey(),
    ))
}

pub(crate) fn card_identity(
    trusted_authentikey: &[u8],
    profile: CardProfile,
) -> Result<([u8; 33], ConfirmedCardIdentity), SessionError> {
    let bytes =
        <[u8; 33]>::try_from(trusted_authentikey).map_err(|_| SessionError::InvalidCardIdentity)?;
    let identity =
        ConfirmedCardIdentity::from_trusted_authentikey_for_profile(&bytes, profile.into())
            .map_err(map_card_error)?;
    Ok((bytes, identity))
}

/// Before the PIN, a locked authorization checks only the handshake signature
/// against the locked Authentikey, so a signature failure there means the
/// presented card is not the locked one.
pub(crate) fn map_locked_authorization_error(error: SatochipError) -> SessionError {
    match error {
        SatochipError::InvalidSignature => SessionError::InvalidCardIdentity,
        other => map_card_error(other),
    }
}

pub(crate) fn map_card_error(error: SatochipError) -> SessionError {
    match error {
        SatochipError::InvalidPinLength => SessionError::InvalidPin,
        SatochipError::AppletUnavailable => SessionError::CardAppletUnavailable,
        SatochipError::InvalidAuthentikey | SatochipError::IdentityMismatch => {
            SessionError::InvalidCardIdentity
        }
        SatochipError::Uninitialized | SatochipError::SetupIncomplete => {
            SessionError::CardUninitialized
        }
        SatochipError::ProfileMismatch => SessionError::CardProfileMismatch,
        SatochipError::NfcDisabled => SessionError::CardNfcDisabled,
        SatochipError::UnsupportedApplet
        | SatochipError::UnsupportedProtocol
        | SatochipError::SecureChannelNotRequired => SessionError::CardUnsupportedProfile,
        SatochipError::TwoFactorEnabled => SessionError::CardTwoFactorEnabled,
        SatochipError::WrongPin => SessionError::CardPinRejected,
        SatochipError::PinBlocked => SessionError::CardPinBlocked,
        SatochipError::AuthorizationRequired => SessionError::CardAuthorizationRequired,
        SatochipError::Channel(
            ChannelError::NotConnected
            | ChannelError::Disconnected
            | ChannelError::Timeout
            | ChannelError::Transport,
        ) => SessionError::CardChannelFailed,
        SatochipError::DerivedKeyExpired
        | SatochipError::DeprecatedCommand
        | SatochipError::InvalidExtendedKey
        | SatochipError::InvalidSignature
        | SatochipError::PublicKeyMismatch
        | SatochipError::InvalidResponse
        | SatochipError::CardRejected(_)
        | SatochipError::Random
        | SatochipError::UnsupportedAlgorithm => SessionError::CardSecurityFailure,
        SatochipError::SessionEnded => SessionError::SessionEnded,
        _ => SessionError::CardAuthorizationFailed,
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
