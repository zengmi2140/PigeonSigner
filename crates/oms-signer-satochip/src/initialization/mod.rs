//! Initialization has its own status policy and never enters the Signer path.

mod connect;
mod entropy;
mod lifecycle;
mod protocol;
mod write;

use std::fmt;
use std::sync::{Arc, Mutex, MutexGuard, TryLockError, Weak};

use bitcoin::secp256k1::PublicKey;
use oms_signer_api::{CardChannel, ChannelError, DerivationPath};
use zeroize::Zeroizing;

use crate::random::SystemRandom;
use crate::secret::{CardRandom, InitializationSecrets, SecretBuffer};
use crate::secure_channel::SecureChannel;
use crate::{CardProfile, SatochipError, SecretPin};

use lifecycle::{
    AUTHORIZATION_TAKEN, Connection, ENDED, IMPORT_SENT, Lifecycle, MATCHED, PIN_SENT, SETUP_SENT,
    Tap, lock,
};
use protocol::{is_communication_error, read_status_state, validate_expected};

#[cfg(test)]
pub(crate) use protocol::setup_payload;

#[cfg(test)]
use crate::RandomSource;
#[cfg(test)]
use bitcoin::bip32::Xpub;
#[cfg(test)]
use lifecycle::RANDOM_TAKEN;
#[cfg(test)]
pub(crate) use protocol::parse_initialization_status;
#[cfg(test)]
use std::sync::atomic::{AtomicBool, Ordering};
#[cfg(test)]
use std::time::Duration;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CardRandomAvailability {
    Collected,
    Disabled,
    Blocked,
    Unavailable,
    Failed,
    NotApplicable,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum InitializationCardState {
    NeedsSetup,
    NeedsSeed,
    Seeded,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum InitializationPinKind {
    New,
    Existing,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum InitializationProgress {
    AwaitingCard,
    AwaitingIdentity,
    AwaitingRiskConfirmation,
    ReadyToWrite,
    Completed,
    Ended,
}

/// Cancellation never rolls back persistent card changes.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum InitializationTermination {
    SeedNotSent,
    ResultUnknownKeepBackup,
    ReadbackMatched,
}

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum InitializationError {
    #[error("initialization backend failed: {0}")]
    Backend(#[from] SatochipError),
    #[error("invalid initialization response")]
    InvalidResponse,
    #[error("card already contains a seed")]
    AlreadySeeded,
    #[error("SETUP may be partially written; stop and diagnose with external tools")]
    PartialSetup,
    #[error("card state changed; identify the card and enter the appropriate PIN again")]
    CardStateChanged,
    #[error("expected account is invalid or exceeds the card path limit")]
    InvalidExpectedAccount,
    #[error("card readback differs; do not use this card")]
    ReadbackMismatch,
    #[error("card rejected PIN; remaining attempts: {remaining}")]
    WrongPin { remaining: u8 },
    #[error("another initialization operation is in progress")]
    Busy,
    #[error("initialization session ended")]
    Ended,
    #[error("initialization step is not ready")]
    NotReady,
    #[error("initialization risk confirmation declined")]
    RiskDeclined,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum InitializationIdentityProbe {
    /// Card is already seeded; handshake probing was skipped.
    AlreadySeeded,
    /// Card matched a candidate Authentikey in the caller's registry without sending a PIN.
    Matched { authentikey: [u8; 33] },
    /// 0.16 recovered a handshake Authentikey that is not yet in the registry.
    UnregisteredV0_16 { authentikey: [u8; 33] },
    /// 0.12 did not match any registered key and cannot expose its key before PIN.
    UnregisteredV0_12,
}

/// One read-only initialization inspect plus zero-PIN handshake identity probe.
/// Never sends PIN or writes to the card; always closes `channel`.
pub fn inspect_initialization_card_with_identity(
    channel: &dyn CardChannel,
    expected_profile: Option<CardProfile>,
    registered: &[(CardProfile, [u8; 33])],
) -> Result<
    (
        CardProfile,
        InitializationCardState,
        InitializationIdentityProbe,
    ),
    InitializationError,
> {
    for (_, bytes) in registered {
        if let Err(error) = crate::identity::parse_compressed_public_key(bytes) {
            channel.close();
            return Err(error.into());
        }
    }
    let result = (|| {
        let (status, state) = read_status_state(channel, expected_profile)?;
        if state == InitializationCardState::Seeded {
            return Ok((
                status.profile,
                state,
                InitializationIdentityProbe::AlreadySeeded,
            ));
        }
        let mut random = SystemRandom;
        let outcome =
            crate::signer::probe_identity_for_status(channel, &mut random, &status, registered)?;
        let identity_probe = match outcome {
            crate::SatochipProbeOutcome::Matched { authentikey, .. } => {
                InitializationIdentityProbe::Matched { authentikey }
            }
            crate::SatochipProbeOutcome::UnregisteredV0_16 { authentikey } => {
                InitializationIdentityProbe::UnregisteredV0_16 { authentikey }
            }
            crate::SatochipProbeOutcome::UnregisteredV0_12 => {
                InitializationIdentityProbe::UnregisteredV0_12
            }
        };
        Ok((status.profile, state, identity_probe))
    })();
    channel.close();
    result
}

/// Public expectations supplied by the Rust assembly layer, independently of the card.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ExpectedCardAccount {
    pub path: DerivationPath,
    pub account_xpub: [u8; 78],
    pub child_0_0_public_key: [u8; 33],
}

pub(super) struct State {
    pub(super) progress: InitializationProgress,
    pub(super) secure: Option<SecureChannel>,
    pub(super) identity: Option<PublicKey>,
    pub(super) risk_confirmed: bool,
    pub(super) seeded: bool,
    pub(super) import_confirmed: bool,
    pub(super) random_policy: u8,
    pub(super) random_availability: Option<CardRandomAvailability>,
    pub(super) random_failure: Option<InitializationError>,
    pub(super) phone_only_confirmed: bool,
}

/// One non-restartable secret session. A CardChannel belongs to one tap only.
/// Public operations reject simultaneous or repeated triggers. Cancellation
/// clears retained secrets before asking the platform to close the tap.
/// In-flight buffers are dropped when transmit returns; close latency is
/// platform-defined (PC/SC may wait for its in-flight call).
pub struct InitializationSession {
    expected: Option<ExpectedCardAccount>,
    expected_authentikey: Option<PublicKey>,
    profile: CardProfile,
    card_random: Mutex<Option<CardRandom>>,
    pin_kind: InitializationPinKind,
    state: Mutex<State>,
    secrets: Mutex<Option<InitializationSecrets>>,
    active: Mutex<Option<Arc<Connection>>>,
    lifecycle: Lifecycle,
    continuation: Mutex<Option<Weak<Self>>>,
}

impl InitializationSession {
    pub fn new(
        seed: Box<Zeroizing<[u8; 64]>>,
        pin: SecretPin,
        pin_kind: InitializationPinKind,
        expected: ExpectedCardAccount,
    ) -> Result<Self, InitializationError> {
        Self::new_for_profile(seed, pin, pin_kind, expected, CardProfile::V0_12)
    }

    pub fn new_for_profile(
        seed: Box<Zeroizing<[u8; 64]>>,
        pin: SecretPin,
        pin_kind: InitializationPinKind,
        expected: ExpectedCardAccount,
        profile: CardProfile,
    ) -> Result<Self, InitializationError> {
        Self::new_for_profile_with_expected_identity(seed, pin, pin_kind, expected, profile, None)
    }

    /// Creates an initialization session that optionally binds the card's
    /// expected authentikey before any PIN is sent.
    ///
    /// Protocol constraint by profile for unseeded (`NeedsSeed`) cards:
    /// - **Satochip 0.16**: supports reading the authentikey unauthenticated
    ///   before PIN verification; callers with a pre-identified card should
    ///   pass `Some(authentikey)` so `connect()` rejects a swapped card before
    ///   sending `INS_VERIFY_PIN`.
    /// - **Satochip 0.12**: firmware requires `INS_VERIFY_PIN` before the
    ///   authentikey can be read, so an unrecorded card on its first tap passes
    ///   `None` here and verifies the identity explicitly after the first tap.
    pub fn new_for_profile_with_expected_identity(
        seed: Box<Zeroizing<[u8; 64]>>,
        pin: SecretPin,
        pin_kind: InitializationPinKind,
        expected: ExpectedCardAccount,
        profile: CardProfile,
        expected_authentikey: Option<[u8; 33]>,
    ) -> Result<Self, InitializationError> {
        validate_expected(&expected)?;
        let expected_authentikey = expected_authentikey
            .map(|bytes| crate::identity::parse_compressed_public_key(&bytes))
            .transpose()?;
        Ok(Self::create(
            pin,
            pin_kind,
            Some(seed),
            Some(expected),
            expected_authentikey,
            profile,
        ))
    }

    /// Prepare a card without generating or holding seed material.
    pub fn new_setup(pin: SecretPin, pin_kind: InitializationPinKind) -> Self {
        Self::new_setup_for_profile(pin, pin_kind, CardProfile::V0_12)
    }

    pub fn new_setup_for_profile(
        pin: SecretPin,
        pin_kind: InitializationPinKind,
        profile: CardProfile,
    ) -> Self {
        Self::create(pin, pin_kind, None, None, None, profile)
    }

    pub fn new_setup_for_profile_with_expected_identity(
        pin: SecretPin,
        pin_kind: InitializationPinKind,
        profile: CardProfile,
        expected_authentikey: Option<[u8; 33]>,
    ) -> Result<Self, InitializationError> {
        let expected_authentikey = expected_authentikey
            .map(|bytes| crate::identity::parse_compressed_public_key(&bytes))
            .transpose()?;
        Ok(Self::create(
            pin,
            pin_kind,
            None,
            None,
            expected_authentikey,
            profile,
        ))
    }

    fn create(
        pin: SecretPin,
        pin_kind: InitializationPinKind,
        seed: Option<Box<Zeroizing<[u8; 64]>>>,
        expected: Option<ExpectedCardAccount>,
        expected_authentikey: Option<PublicKey>,
        profile: CardProfile,
    ) -> Self {
        Self {
            expected,
            expected_authentikey,
            profile,
            card_random: Mutex::new(None),
            pin_kind,
            state: Mutex::new(State {
                progress: InitializationProgress::AwaitingCard,
                secure: None,
                identity: None,
                risk_confirmed: false,
                seeded: false,
                import_confirmed: false,
                random_policy: 0,
                random_failure: None,
                phone_only_confirmed: false,
                random_availability: None,
            }),
            secrets: Mutex::new(Some(InitializationSecrets { seed, pin })),
            active: Mutex::new(None),
            lifecycle: Lifecycle::new(),
            continuation: Mutex::new(None),
        }
    }

    pub fn progress(&self) -> Result<InitializationProgress, InitializationError> {
        if self.lifecycle.has(ENDED) {
            return Ok(InitializationProgress::Ended);
        }
        Ok(self.lock_state()?.progress)
    }

    pub fn has_session_pin(&self) -> bool {
        !self.lifecycle.has(ENDED) && lock(&self.secrets).is_some()
    }

    /// Public compressed Authentikey verified during this initialization session,
    /// if already bound.
    pub fn identity_public_key(&self) -> Option<[u8; 33]> {
        self.state
            .lock()
            .ok()
            .and_then(|state| state.identity.map(|key| key.serialize()))
    }

    /// Consume setup authorization once, preserving its identity in the write session.
    pub fn begin_write(
        &self,
        seed: Box<Zeroizing<[u8; 64]>>,
        expected: ExpectedCardAccount,
    ) -> Result<Arc<Self>, InitializationError> {
        validate_expected(&expected)?;
        let mut state = self.lock_state()?;
        self.require_active()?;
        if self.expected.is_some()
            || state.progress != InitializationProgress::Completed
            || state.identity.is_none()
        {
            return Err(InitializationError::NotReady);
        }
        let mut secrets = lock(&self.secrets);
        if secrets.is_none()
            || self.lifecycle.has(AUTHORIZATION_TAKEN)
            || !self.lifecycle.mark(AUTHORIZATION_TAKEN)
        {
            return Err(InitializationError::NotReady);
        }
        let mut continuation = lock(&self.continuation);
        self.require_active()?;
        let owned = secrets.take().ok_or(InitializationError::NotReady)?;
        let mut next = Self::create(
            owned.into_pin(),
            InitializationPinKind::Existing,
            Some(seed),
            Some(expected),
            state.identity,
            self.profile,
        );
        next.lifecycle.1 = Arc::clone(&self.lifecycle.1);
        let next = Arc::new(next);
        *continuation = Some(Arc::downgrade(&next));
        {
            let mut next_state = next.lock_state()?;
            next_state.identity = state.identity;
        }
        lock(&self.card_random).take();
        self.close_tap(&mut state);
        self.lifecycle.finish();
        state.progress = InitializationProgress::Ended;
        next.require_active()?;
        Ok(next)
    }

    /// Whether a SETUP command was dispatched, including an unknown result.
    pub fn setup_sent(&self) -> bool {
        self.lifecycle.has(SETUP_SENT)
    }

    pub fn cancel(&self) -> InitializationTermination {
        self.lifecycle.end();
        lock(&self.secrets).take();
        lock(&self.card_random).take();
        if let Some(next) = lock(&self.continuation)
            .take()
            .and_then(|next| next.upgrade())
        {
            next.cancel();
        }
        let channel = { lock(&self.active).take() };
        if let Some(channel) = channel {
            channel.close();
        }
        if let Ok(mut state) = self.state.try_lock() {
            state.secure.take();
            state.progress = InitializationProgress::Ended;
        }
        self.termination()
    }

    pub fn termination(&self) -> InitializationTermination {
        if self.lifecycle.has(MATCHED) {
            InitializationTermination::ReadbackMatched
        } else if self.lifecycle.has(IMPORT_SENT) {
            InitializationTermination::ResultUnknownKeepBackup
        } else {
            InitializationTermination::SeedNotSent
        }
    }

    pub(super) fn pin_copy(&self) -> Result<SecretBuffer, InitializationError> {
        let secrets = lock(&self.secrets);
        Ok(SecretBuffer::new(
            secrets
                .as_ref()
                .ok_or(InitializationError::Ended)?
                .pin
                .as_slice()
                .to_vec(),
        ))
    }

    pub(super) fn lock_state(&self) -> Result<MutexGuard<'_, State>, InitializationError> {
        match self.state.try_lock() {
            Ok(state) => Ok(state),
            Err(TryLockError::WouldBlock) => Err(InitializationError::Busy),
            Err(TryLockError::Poisoned(error)) => {
                let mut state = error.into_inner();
                self.end_locked(&mut state);
                Err(InitializationError::Ended)
            }
        }
    }

    pub(super) fn require_active(&self) -> Result<(), InitializationError> {
        if self.lifecycle.has(ENDED) {
            Err(InitializationError::Ended)
        } else {
            Ok(())
        }
    }

    pub(super) fn finish_operation<T>(
        &self,
        state: &mut State,
        result: Result<T, InitializationError>,
    ) -> Result<T, InitializationError> {
        if self.lifecycle.has(ENDED) {
            self.end_locked(state);
            return Err(InitializationError::Ended);
        }
        match &result {
            Err(error)
                if state.random_availability == Some(CardRandomAvailability::Failed)
                    && is_communication_error(error) =>
            {
                self.close_tap(state);
                state.progress = InitializationProgress::AwaitingRiskConfirmation;
            }
            Err(InitializationError::Backend(SatochipError::Channel(error)))
                if *error != ChannelError::Transport || self.lifecycle.has(IMPORT_SENT) =>
            {
                if state.identity.is_none() && self.lifecycle.has(PIN_SENT) {
                    self.end_locked(state);
                } else {
                    self.close_tap(state);
                    state.progress = InitializationProgress::AwaitingCard;
                }
            }
            Err(_) => self.end_locked(state),
            Ok(_) => {}
        }
        result
    }

    pub(super) fn close_tap(&self, state: &mut State) {
        let channel = { lock(&self.active).take() };
        if let Some(channel) = channel {
            let tap = Tap {
                channel: channel.as_ref(),
                lifecycle: &self.lifecycle,
                sent: None,
            };
            if let Some(mut secure) = state.secure.take() {
                secure.close(&tap);
            } else {
                tap.close();
            }
        }
        state.secure.take();
    }

    pub(super) fn end_locked(&self, state: &mut State) {
        self.close_tap(state);
        self.lifecycle.end();
        lock(&self.secrets).take();
        lock(&self.card_random).take();
        state.progress = InitializationProgress::Ended;
    }
}

impl Drop for InitializationSession {
    fn drop(&mut self) {
        self.cancel();
    }
}

impl fmt::Debug for InitializationSession {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

#[cfg(test)]
mod cancellation_race_tests {
    use super::*;
    use std::sync::atomic::AtomicUsize;

    struct CloseProbe(AtomicUsize);
    impl CardChannel for CloseProbe {
        fn transmit(&self, _: &[u8]) -> Result<Vec<u8>, ChannelError> {
            Err(ChannelError::NotConnected)
        }
        fn is_connected(&self) -> bool {
            true
        }
        fn set_timeout(&self, _: Duration) -> Result<(), ChannelError> {
            Ok(())
        }
        fn close(&self) {
            self.0.fetch_add(1, Ordering::SeqCst);
        }
    }
    #[test]
    fn canceled_lifecycle_cannot_later_mark_dispatch_or_success() {
        for before in [0, SETUP_SENT, IMPORT_SENT, MATCHED, RANDOM_TAKEN] {
            let lifecycle = Lifecycle::new();
            assert!(lifecycle.mark(before));
            lifecycle.end();
            for late in [0, SETUP_SENT, IMPORT_SENT, MATCHED, RANDOM_TAKEN] {
                assert!(!lifecycle.mark(late));
                assert_eq!(lifecycle.0.load(Ordering::SeqCst), before | ENDED);
            }
        }
    }

    #[test]
    fn worker_closes_tap_when_it_wins_cleanup_after_cancel_mark() {
        let vector: serde_json::Value = serde_json::from_str(include_str!(
            "../../../../test-vectors/satochip/m7-readback.json"
        ))
        .unwrap();
        let account = vector["account_tpub"]
            .as_str()
            .unwrap()
            .parse::<Xpub>()
            .unwrap();
        let zero = bitcoin::bip32::ChildNumber::Normal { index: 0 };
        let child = account
            .derive_pub(
                &bitcoin::secp256k1::Secp256k1::verification_only(),
                &[zero, zero],
            )
            .unwrap();
        let session = InitializationSession::new(
            Box::new(Zeroizing::new([0; 64])),
            SecretPin::new(vec![1; 4]).unwrap(),
            InitializationPinKind::Existing,
            ExpectedCardAccount {
                path: "m/84h/1h/0h".parse().unwrap(),
                account_xpub: account.encode(),
                child_0_0_public_key: child.public_key.serialize(),
            },
        )
        .unwrap();
        let channel = Arc::new(CloseProbe(AtomicUsize::new(0)));
        *lock(&session.active) = Some(Arc::new(Connection {
            channel: channel.clone(),
            closed: AtomicBool::new(false),
        }));
        // Exact interleaving: cancel marks ended; the worker wins active.take;
        // cancel resumes and finds no active tap. The worker must close it.
        session.lifecycle.end();
        {
            let mut state = session.lock_state().unwrap();
            session.end_locked(&mut state);
        }
        session.cancel();
        assert_eq!(channel.0.load(Ordering::SeqCst), 1);
    }
}

#[cfg(test)]
#[path = "../initialization_v016_tests.rs"]
mod v016_tests;
