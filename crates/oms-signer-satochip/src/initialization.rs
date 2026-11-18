//! Initialization has its own status policy and never enters the Signer path.

use std::fmt;
use std::sync::atomic::{AtomicBool, AtomicU8, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, TryLockError, Weak};
use std::time::Duration;

use bitcoin::bip32::Xpub;
use bitcoin::hashes::{Hash, hash160};
use bitcoin::secp256k1::PublicKey;
use oms_signer_api::{CardChannel, ChannelError, DerivationPath};
use zeroize::Zeroizing;

use crate::apdu::{self, CommandApdu};
use crate::random::SystemRandom;
use crate::secret::{CardRandom, InitializationSecrets, SecretBuffer};
use crate::secure_channel::SecureChannel;
use crate::signer::{parse_authentikey_response, parse_extended_key_response};
use crate::{CardProfile, ProtocolError, RandomSource, SatochipError, SecretPin};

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
        if let Err(error) = crate::backup::parse_compressed_public_key(bytes) {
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

struct State {
    progress: InitializationProgress,
    secure: Option<SecureChannel>,
    identity: Option<PublicKey>,
    risk_confirmed: bool,
    seeded: bool,
    random_policy: u8,
    random_availability: Option<CardRandomAvailability>,
    random_failure: Option<InitializationError>,
    phone_only_confirmed: bool,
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
        seed: Zeroizing<[u8; 64]>,
        pin: SecretPin,
        pin_kind: InitializationPinKind,
        expected: ExpectedCardAccount,
    ) -> Result<Self, InitializationError> {
        Self::new_for_profile(seed, pin, pin_kind, expected, CardProfile::V0_12)
    }

    pub fn new_for_profile(
        seed: Zeroizing<[u8; 64]>,
        pin: SecretPin,
        pin_kind: InitializationPinKind,
        expected: ExpectedCardAccount,
        profile: CardProfile,
    ) -> Result<Self, InitializationError> {
        Self::new_for_profile_with_expected_identity(seed, pin, pin_kind, expected, profile, None)
    }

    pub fn new_for_profile_with_expected_identity(
        seed: Zeroizing<[u8; 64]>,
        pin: SecretPin,
        pin_kind: InitializationPinKind,
        expected: ExpectedCardAccount,
        profile: CardProfile,
        expected_authentikey: Option<[u8; 33]>,
    ) -> Result<Self, InitializationError> {
        validate_expected(&expected)?;
        let expected_authentikey = expected_authentikey
            .map(|bytes| crate::backup::parse_compressed_public_key(&bytes))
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
            .map(|bytes| crate::backup::parse_compressed_public_key(&bytes))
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
        seed: Option<Zeroizing<[u8; 64]>>,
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

    /// Read-only selection for choosing new-PIN versus existing-PIN input.
    /// GET_STATUS is unauthenticated and grants no write permission.
    pub fn inspect(
        channel: &dyn CardChannel,
    ) -> Result<InitializationCardState, InitializationError> {
        Self::inspect_for_profile(channel, CardProfile::V0_12)
    }

    pub fn inspect_for_profile(
        channel: &dyn CardChannel,
        profile: CardProfile,
    ) -> Result<InitializationCardState, InitializationError> {
        let result = select_status(channel, profile).map(|(_, state)| state);
        channel.close();
        result
    }

    /// Read-only selection for an entry flow that does not know the version yet:
    /// the card's own response shape decides the profile, which the caller then
    /// uses for every later step. No PIN, no secure channel, no write.
    pub fn inspect_auto(
        channel: &dyn CardChannel,
    ) -> Result<(CardProfile, InitializationCardState), InitializationError> {
        let result =
            read_status_state(channel, None).map(|(status, state)| (status.profile, state));
        channel.close();
        result
    }

    pub fn progress(&self) -> Result<InitializationProgress, InitializationError> {
        if self.lifecycle.has(ENDED) {
            return Ok(InitializationProgress::Ended);
        }
        Ok(self.lock_state()?.progress)
    }

    /// The first tap stops after PIN for explicit identity verification.
    /// Reconnects authenticate the locked identity before sending any PIN.
    pub fn connect(
        &self,
        channel: Arc<dyn CardChannel>,
    ) -> Result<InitializationProgress, InitializationError> {
        self.connect_with_random(channel, &mut SystemRandom)
    }

    pub(crate) fn connect_with_random(
        &self,
        channel: Arc<dyn CardChannel>,
        random: &mut dyn RandomSource,
    ) -> Result<InitializationProgress, InitializationError> {
        let mut state = self.lock_state()?;
        self.require_active()?;
        if state.progress != InitializationProgress::AwaitingCard {
            return Err(InitializationError::NotReady);
        }
        if self.expected.is_none() && !state.risk_confirmed {
            return Err(InitializationError::NotReady);
        }
        self.connect_locked(&mut state, channel, random)
    }

    fn connect_locked(
        &self,
        state: &mut State,
        channel: Arc<dyn CardChannel>,
        random: &mut dyn RandomSource,
    ) -> Result<InitializationProgress, InitializationError> {
        let channel = Arc::new(Connection {
            channel,
            closed: AtomicBool::new(false),
        });
        {
            let mut active = lock(&self.active);
            self.require_active()?;
            *active = Some(channel.clone());
        }
        let tap = Tap {
            channel: channel.as_ref(),
            lifecycle: &self.lifecycle,
            sent: None,
        };
        let result = self.connect_inner(state, &tap, random);
        self.finish_operation(state, result)
    }

    fn connect_inner(
        &self,
        state: &mut State,
        tap: &Tap<'_>,
        random: &mut dyn RandomSource,
    ) -> Result<InitializationProgress, InitializationError> {
        let (card_status, status) = select_status(tap, self.profile)?;
        state.random_policy = card_status.random_policy;
        if status == InitializationCardState::Seeded
            && !(self.lifecycle.has(IMPORT_SENT) && state.identity.is_some())
        {
            return Err(InitializationError::AlreadySeeded);
        }
        let needs_setup = status == InitializationCardState::NeedsSetup;
        if needs_setup && (self.lifecycle.has(SETUP_SENT) || state.identity.is_some()) {
            return Err(InitializationError::PartialSetup);
        }
        if (needs_setup && self.pin_kind == InitializationPinKind::Existing)
            || (!needs_setup
                && self.pin_kind == InitializationPinKind::New
                && !self.lifecycle.has(SETUP_SENT))
        {
            return Err(InitializationError::CardStateChanged);
        }
        let expected_key = state.identity.or(self.expected_authentikey);
        state.secure = Some(
            SecureChannel::open_initialization(
                tap,
                random,
                expected_key.as_ref(),
                needs_setup,
                self.profile,
            )
            .map_err(|error| {
                if expected_key.is_some() && matches!(error, ProtocolError::Signature) {
                    InitializationError::Backend(SatochipError::IdentityMismatch)
                } else {
                    map_protocol(error)
                }
            })?,
        );
        if needs_setup {
            let pin = self.pin_copy()?;
            let setup = setup_payload(pin.as_slice(), random)?;
            let setup_tap = Tap {
                sent: Some(SETUP_SENT),
                ..*tap
            };
            let response = state
                .secure
                .as_mut()
                .ok_or(InitializationError::NotReady)?
                .transact_with_random(
                    &setup_tap,
                    random,
                    &CommandApdu::new(apdu::CLA_SATOCHIP, 0x2A, 0, 0, setup.as_slice()),
                )
                .map_err(map_protocol);
            drop(setup);
            drop(pin);
            if !response?.as_slice().is_empty() {
                return Err(InitializationError::InvalidResponse);
            }
        }
        let pin = self.pin_copy()?;
        let pin_tap = Tap {
            sent: Some(PIN_SENT),
            ..*tap
        };
        let response = state
            .secure
            .as_mut()
            .ok_or(InitializationError::NotReady)?
            .transact_with_random(
                &pin_tap,
                random,
                &CommandApdu::new(
                    apdu::CLA_SATOCHIP,
                    apdu::INS_VERIFY_PIN,
                    0,
                    0,
                    pin.as_slice(),
                ),
            )
            .map_err(map_protocol);
        drop(pin);
        if !response?.as_slice().is_empty() {
            return Err(InitializationError::InvalidResponse);
        }
        state.seeded = status == InitializationCardState::Seeded;
        state.progress = if state.identity.is_none() {
            InitializationProgress::AwaitingIdentity
        } else if state.risk_confirmed {
            InitializationProgress::ReadyToWrite
        } else {
            InitializationProgress::AwaitingRiskConfirmation
        };
        Ok(state.progress)
    }

    /// Bind the two card identity responses to this tap's handshake. This
    /// establishes session-only trust and does not authenticate card origin.
    pub fn verify_identity(&self) -> Result<InitializationProgress, InitializationError> {
        let mut state = self.lock_state()?;
        self.require_active()?;
        if state.progress != InitializationProgress::AwaitingIdentity {
            return Err(InitializationError::NotReady);
        }
        let channel = lock(&self.active)
            .clone()
            .ok_or(InitializationError::NotReady)?;
        let tap = Tap {
            channel: channel.as_ref(),
            lifecycle: &self.lifecycle,
            sent: None,
        };
        let result = (|| {
            let secure = state.secure.as_mut().ok_or(InitializationError::NotReady)?;
            let first_ins = if self.profile == CardProfile::V0_16 {
                0xAD
            } else {
                0x98
            };
            let first = secure
                .transact(
                    &tap,
                    &CommandApdu::new(apdu::CLA_SATOCHIP, first_ins, 0, 0, &[]),
                )
                .map_err(map_protocol)?;
            let first_identity = if self.profile == CardProfile::V0_16 {
                parse_authentikey_response(first.as_slice())?
            } else {
                parse_pki(first.as_slice())?
            };
            let second = secure
                .transact(
                    &tap,
                    &CommandApdu::new(
                        apdu::CLA_SATOCHIP,
                        if first_ins == 0xAD { 0x98 } else { 0xAD },
                        0,
                        0,
                        &[],
                    ),
                )
                .map_err(map_protocol)?;
            let authentikey = if self.profile == CardProfile::V0_16 {
                parse_pki(second.as_slice())?
            } else {
                parse_authentikey_response(second.as_slice())?
            };
            if first_identity != authentikey
                || self
                    .expected_authentikey
                    .is_some_and(|expected| expected != authentikey)
            {
                return Err(SatochipError::IdentityMismatch.into());
            }
            if !secure.identity_verified() {
                secure.bind_identity(&tap, &authentikey).map_err(|error| {
                    if matches!(error, ProtocolError::Signature) {
                        InitializationError::Backend(SatochipError::IdentityMismatch)
                    } else {
                        map_protocol(error)
                    }
                })?;
            }
            self.require_active()?;
            state.identity = Some(authentikey);
            state.progress = InitializationProgress::AwaitingRiskConfirmation;
            if self.expected.is_none() {
                self.close_tap(&mut state);
                state.progress = InitializationProgress::Completed;
                return Ok(state.progress);
            }
            Ok(state.progress)
        })();
        self.finish_operation(&mut state, result)
    }

    pub fn confirm_risk(&self, accepted: bool) -> Result<(), InitializationError> {
        let mut state = self.lock_state()?;
        self.require_active()?;
        if state.progress != InitializationProgress::AwaitingRiskConfirmation
            || self.expected.is_none()
        {
            return Err(InitializationError::NotReady);
        }
        if !accepted {
            self.end_locked(&mut state);
            return Err(InitializationError::RiskDeclined);
        }
        state.risk_confirmed = true;
        state.progress = InitializationProgress::ReadyToWrite;
        Ok(())
    }

    /// Authorize a setup-only session before any card commands are sent.
    pub fn confirm_setup_risk(&self, accepted: bool) -> Result<(), InitializationError> {
        let mut state = self.lock_state()?;
        self.require_active()?;
        if self.expected.is_some() || state.progress != InitializationProgress::AwaitingCard {
            return Err(InitializationError::NotReady);
        }
        if !accepted {
            self.end_locked(&mut state);
            return Err(InitializationError::RiskDeclined);
        }
        state.risk_confirmed = true;
        Ok(())
    }

    /// A pending card-random choice uses AwaitingRiskConfirmation until explicitly
    /// confirmed for phone-only generation or completed for an import.
    pub fn card_random_availability(&self) -> Result<CardRandomAvailability, InitializationError> {
        let state = self.lock_state()?;
        self.require_active()?;
        state
            .random_availability
            .ok_or(InitializationError::NotReady)
    }

    pub fn card_random_failure(&self) -> Result<Option<InitializationError>, InitializationError> {
        let state = self.lock_state()?;
        self.require_active()?;
        Ok(state.random_failure.clone())
    }

    /// Only a non-communication failure permits replacing the erased retry PIN.
    pub fn set_card_random_retry_pin(&self, pin: SecretPin) -> Result<(), InitializationError> {
        let state = self.lock_state()?;
        if self.expected.is_some()
            || state.identity.is_none()
            || !matches!(
                state.progress,
                InitializationProgress::Completed
                    | InitializationProgress::AwaitingRiskConfirmation
            )
        {
            return Err(InitializationError::NotReady);
        }
        let mut secrets = lock(&self.secrets);
        self.require_active()?;
        if secrets.is_some() {
            return Err(InitializationError::NotReady);
        }
        *secrets = Some(InitializationSecrets { seed: None, pin });
        Ok(())
    }

    /// Start a new generation round on a fresh tap; never reuse prior entropy.
    pub fn fetch_card_random(
        &self,
        channel: Arc<dyn CardChannel>,
    ) -> Result<InitializationProgress, InitializationError> {
        self.fetch_card_random_with_random(channel, &mut SystemRandom)
    }

    pub(crate) fn fetch_card_random_with_random(
        &self,
        channel: Arc<dyn CardChannel>,
        random: &mut dyn RandomSource,
    ) -> Result<InitializationProgress, InitializationError> {
        {
            let mut state = self.lock_state()?;
            self.require_active()?;
            if self.expected.is_some()
                || state.progress != InitializationProgress::Completed
                || state.identity.is_none()
            {
                return Err(InitializationError::NotReady);
            }
            lock(&self.card_random).take();
            state.random_availability = Some(CardRandomAvailability::Failed);
            state.random_failure = None;
            state.phone_only_confirmed = false;
            state.progress = InitializationProgress::AwaitingRiskConfirmation;
        }
        self.retry_card_random_with_random(channel, random)
    }

    /// Discard only this generation round; the setup authorization remains live.
    pub fn discard_generation(&self) -> Result<(), InitializationError> {
        let mut state = self.lock_state()?;
        self.require_active()?;
        if self.expected.is_some()
            || state.identity.is_none()
            || !matches!(
                state.progress,
                InitializationProgress::Completed
                    | InitializationProgress::AwaitingRiskConfirmation
            )
        {
            return Err(InitializationError::NotReady);
        }
        self.close_tap(&mut state);
        lock(&self.card_random).take();
        state.random_availability = None;
        state.random_failure = None;
        state.phone_only_confirmed = false;
        state.progress = InitializationProgress::Completed;
        Ok(())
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
        seed: Zeroizing<[u8; 64]>,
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

    pub fn retry_card_random(
        &self,
        channel: Arc<dyn CardChannel>,
    ) -> Result<InitializationProgress, InitializationError> {
        self.retry_card_random_with_random(channel, &mut SystemRandom)
    }

    fn require_random_retry(&self, state: &State) -> Result<(), InitializationError> {
        self.require_active()?;
        if self.expected.is_some()
            || state.progress != InitializationProgress::AwaitingRiskConfirmation
            || state.identity.is_none()
            || state.random_availability != Some(CardRandomAvailability::Failed)
        {
            return Err(InitializationError::NotReady);
        }
        Ok(())
    }

    pub(crate) fn retry_card_random_with_random(
        &self,
        channel: Arc<dyn CardChannel>,
        random: &mut dyn RandomSource,
    ) -> Result<InitializationProgress, InitializationError> {
        let mut state = self.lock_state()?;
        self.require_random_retry(&state)?;
        if lock(&self.secrets).is_none() {
            return Err(InitializationError::NotReady);
        }
        if let Err(error) = self.connect_locked(&mut state, channel, random) {
            if !self.lifecycle.has(ENDED) && is_communication_error(&error) {
                state.progress = InitializationProgress::AwaitingRiskConfirmation;
                state.random_failure = Some(error.clone());
            }
            return Err(error);
        }
        let channel = lock(&self.active)
            .clone()
            .ok_or(InitializationError::NotReady)?;
        let tap = Tap {
            channel: channel.as_ref(),
            lifecycle: &self.lifecycle,
            sent: None,
        };
        let result = self.collect_card_random(&mut state, &tap, random);
        self.finish_operation(&mut state, result)
    }

    fn collect_card_random(
        &self,
        state: &mut State,
        tap: &Tap<'_>,
        random: &mut dyn RandomSource,
    ) -> Result<InitializationProgress, InitializationError> {
        let result = match self.profile {
            CardProfile::V0_12 => {
                let mut host_challenge = Zeroizing::new([0u8; 32]);
                let response = match random.fill_bytes(&mut host_challenge[..]) {
                    Ok(()) => state
                        .secure
                        .as_mut()
                        .ok_or(InitializationError::NotReady)?
                        .transact_with_random(
                            tap,
                            random,
                            &CommandApdu::new(
                                apdu::CLA_SATOCHIP,
                                apdu::INS_CHALLENGE_RESPONSE_PKI,
                                0,
                                0,
                                &host_challenge[..],
                            ),
                        ),
                    Err(error) => Err(error),
                };
                match response {
                    Ok(bytes) => {
                        let identity = state.identity.ok_or(InitializationError::NotReady)?;
                        parse_pki_challenge_response(bytes.as_slice(), &host_challenge, &identity)
                            .map(|value| (CardRandomAvailability::Collected, Some(value)))
                    }
                    Err(ProtocolError::StatusWord(0x6D00 | 0x6A81 | 0x9C4A)) => {
                        Ok((CardRandomAvailability::Unavailable, None))
                    }
                    Err(error) => Err(map_protocol(error)),
                }
            }
            CardProfile::V0_16 => match state.random_policy {
                1 => Ok((CardRandomAvailability::Disabled, None)),
                2 => Ok((CardRandomAvailability::Blocked, None)),
                _ => {
                    let response = state
                        .secure
                        .as_mut()
                        .ok_or(InitializationError::NotReady)?
                        .transact(
                            tap,
                            &CommandApdu::new(apdu::CLA_SATOCHIP, apdu::INS_GET_RANDOM, 32, 0, &[]),
                        );
                    match response {
                        Ok(bytes) => CardRandom::from_slice(bytes.as_slice())
                            .map(|value| (CardRandomAvailability::Collected, Some(value)))
                            .ok_or(InitializationError::InvalidResponse),
                        Err(ProtocolError::StatusWord(0x9C4A)) => {
                            Ok((CardRandomAvailability::Unavailable, None))
                        }
                        Err(error) => Err(map_protocol(error)),
                    }
                }
            },
        };
        self.require_active()?;
        state.random_failure = None;
        let availability = match result {
            Ok((availability, value)) => {
                let mut stored = lock(&self.card_random);
                self.require_active()?;
                *stored = value;
                availability
            }
            Err(error) => {
                if !is_communication_error(&error) {
                    lock(&self.secrets).take();
                }
                state.random_failure = Some(error);
                CardRandomAvailability::Failed
            }
        };
        self.close_tap(state);
        state.random_availability = Some(availability);
        state.progress = if availability == CardRandomAvailability::Collected {
            InitializationProgress::Completed
        } else {
            InitializationProgress::AwaitingRiskConfirmation
        };
        Ok(state.progress)
    }

    pub fn confirm_phone_only(
        &self,
        accepted: bool,
    ) -> Result<InitializationProgress, InitializationError> {
        let mut state = self.lock_state()?;
        self.require_random_choice(&state)?;
        if !accepted {
            return Err(InitializationError::RiskDeclined);
        }
        let progress = self.finish_random_choice(&mut state)?;
        state.phone_only_confirmed = true;
        Ok(progress)
    }

    pub fn phone_only_confirmed(&self) -> Result<bool, InitializationError> {
        let state = self.lock_state()?;
        self.require_active()?;
        Ok(state.progress == InitializationProgress::Completed && state.phone_only_confirmed)
    }

    /// Importing an existing backup needs no phone-only generation approval.
    pub fn finish_setup_for_import(&self) -> Result<InitializationProgress, InitializationError> {
        let mut state = self.lock_state()?;
        self.require_active()?;
        if self.expected.is_none() && state.progress == InitializationProgress::Completed {
            lock(&self.card_random).take();
            state.phone_only_confirmed = false;
            return Ok(state.progress);
        }
        self.require_random_choice(&state)?;
        self.finish_random_choice(&mut state)
    }

    fn require_random_choice(&self, state: &State) -> Result<(), InitializationError> {
        self.require_active()?;
        if self.expected.is_some()
            || state.progress != InitializationProgress::AwaitingRiskConfirmation
            || state.random_availability.is_none()
        {
            return Err(InitializationError::NotReady);
        }
        Ok(())
    }

    fn finish_random_choice(
        &self,
        state: &mut State,
    ) -> Result<InitializationProgress, InitializationError> {
        self.close_tap(state);
        lock(&self.card_random).take();
        self.require_active()?;
        state.phone_only_confirmed = false;
        state.progress = InitializationProgress::Completed;
        Ok(state.progress)
    }

    /// Transfer once, only after collection completed the first stage.
    pub fn take_card_random(&self) -> Result<CardRandom, InitializationError> {
        let state = self.lock_state()?;
        let mut random = lock(&self.card_random);
        self.require_active()?;
        if state.progress != InitializationProgress::Completed {
            return Err(InitializationError::NotReady);
        }
        if random.is_none() {
            return Err(InitializationError::NotReady);
        }
        // Linearize transfer against cancel before moving secret ownership.
        if !self.lifecycle.mark(RANDOM_TAKEN) {
            return Err(InitializationError::Ended);
        }
        random.take().ok_or(InitializationError::NotReady)
    }

    /// Whether a SETUP command was dispatched, including an unknown result.
    pub fn setup_sent(&self) -> bool {
        self.lifecycle.has(SETUP_SENT)
    }

    /// Sends IMPORT at most once per tap, then independently compares account
    /// public key, chain code, parent fingerprint and the /0/0 child public key.
    pub fn write_and_verify(&self) -> Result<InitializationProgress, InitializationError> {
        let mut state = self.lock_state()?;
        self.require_active()?;
        if self.expected.is_none()
            || state.progress != InitializationProgress::ReadyToWrite
            || !state.risk_confirmed
        {
            return Err(InitializationError::NotReady);
        }
        let channel = lock(&self.active)
            .clone()
            .ok_or(InitializationError::NotReady)?;
        let tap = Tap {
            channel: channel.as_ref(),
            lifecycle: &self.lifecycle,
            sent: None,
        };
        let result = self.write_inner(&mut state, &tap);
        self.finish_operation(&mut state, result)
    }

    fn write_inner(
        &self,
        state: &mut State,
        tap: &Tap<'_>,
    ) -> Result<InitializationProgress, InitializationError> {
        let identity = state.identity.ok_or(InitializationError::NotReady)?;
        let secure = state.secure.as_mut().ok_or(InitializationError::NotReady)?;
        if !state.seeded {
            let seed = {
                let secrets = lock(&self.secrets);
                Zeroizing::new(
                    **secrets
                        .as_ref()
                        .ok_or(InitializationError::Ended)?
                        .seed
                        .as_ref()
                        .ok_or(InitializationError::NotReady)?,
                )
            };
            let import_tap = Tap {
                sent: Some(IMPORT_SENT),
                ..*tap
            };
            let response = secure
                .transact(
                    &import_tap,
                    &CommandApdu::new(apdu::CLA_SATOCHIP, 0x6C, 64, 0, &seed[..]),
                )
                .map_err(map_protocol);
            drop(seed);
            let returned_identity = parse_authentikey_response(response?.as_slice())?;
            if returned_identity != identity {
                return Err(SatochipError::IdentityMismatch.into());
            }
            state.seeded = true;
        }
        let expected_account = self
            .expected
            .as_ref()
            .ok_or(InitializationError::NotReady)?;
        let expected = Xpub::decode(&expected_account.account_xpub)
            .map_err(|_| InitializationError::InvalidExpectedAccount)?;
        let account = derive(secure, tap, &expected_account.path, &identity)?;
        if account.public_key != expected.public_key
            || account.chain_code != expected.chain_code.to_bytes()
        {
            return Err(InitializationError::ReadbackMismatch);
        }
        if !expected_account.path.children().is_empty() {
            let path = DerivationPath::new(
                expected_account.path.children()[..expected_account.path.children().len() - 1]
                    .to_vec(),
            )
            .map_err(|_| InitializationError::InvalidExpectedAccount)?;
            let parent = derive(secure, tap, &path, &identity)?;
            let hash = hash160::Hash::hash(&parent.public_key.serialize()).to_byte_array();
            if hash[..4] != expected.parent_fingerprint.to_bytes() {
                return Err(InitializationError::ReadbackMismatch);
            }
        }
        let mut children = expected_account.path.children().to_vec();
        for _ in 0..2 {
            children.push(
                oms_signer_api::ChildNumber::normal(0)
                    .map_err(|_| InitializationError::InvalidExpectedAccount)?,
            );
        }
        let path = DerivationPath::new(children)
            .map_err(|_| InitializationError::InvalidExpectedAccount)?;
        let child = derive(secure, tap, &path, &identity)?;
        if child.public_key.serialize() != expected_account.child_0_0_public_key {
            return Err(InitializationError::ReadbackMismatch);
        }
        if !self.lifecycle.mark(MATCHED) {
            return Err(InitializationError::Ended);
        }
        lock(&self.secrets).take();
        self.close_tap(state);
        state.progress = InitializationProgress::Completed;
        Ok(state.progress)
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

    fn pin_copy(&self) -> Result<SecretBuffer, InitializationError> {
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

    fn lock_state(&self) -> Result<MutexGuard<'_, State>, InitializationError> {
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

    fn require_active(&self) -> Result<(), InitializationError> {
        if self.lifecycle.has(ENDED) {
            Err(InitializationError::Ended)
        } else {
            Ok(())
        }
    }

    fn finish_operation<T>(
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
            Err(InitializationError::Backend(SatochipError::Channel(
                ChannelError::Disconnected | ChannelError::NotConnected | ChannelError::Timeout,
            ))) => {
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

    fn close_tap(&self, state: &mut State) {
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

    fn end_locked(&self, state: &mut State) {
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

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

const ENDED: u8 = 1;
const SETUP_SENT: u8 = 2;
const IMPORT_SENT: u8 = 4;
const MATCHED: u8 = 8;
const PIN_SENT: u8 = 16;
const RANDOM_TAKEN: u8 = 32;
const AUTHORIZATION_TAKEN: u8 = 64;

/// Cancellation, dispatch and success share one atomic ordering. A canceled
/// session cannot later change "seed not sent" into "seed sent" or "matched".
struct Lifecycle(AtomicU8, Arc<Mutex<bool>>);

impl Lifecycle {
    fn new() -> Self {
        Self(AtomicU8::new(0), Arc::new(Mutex::new(false)))
    }
    fn has(&self, flag: u8) -> bool {
        self.0.load(Ordering::SeqCst) & flag != 0 || (flag & ENDED != 0 && *lock(&self.1))
    }
    fn mark(&self, flag: u8) -> bool {
        // Release the shared gate before any platform call. Cancellation can
        // close in-flight work, but no new dispatch may reserve after it wins.
        let revoked = lock(&self.1);
        if *revoked {
            return false;
        }
        self.0
            .try_update(Ordering::SeqCst, Ordering::SeqCst, |flags| {
                (flags & ENDED == 0).then_some(flags | flag)
            })
            .is_ok()
    }
    fn end(&self) {
        let mut revoked = lock(&self.1);
        *revoked = true;
        self.finish();
    }
    fn finish(&self) {
        self.0.fetch_or(ENDED, Ordering::SeqCst);
    }
}

struct Tap<'a> {
    channel: &'a dyn CardChannel,
    lifecycle: &'a Lifecycle,
    sent: Option<u8>,
}

impl CardChannel for Tap<'_> {
    fn transmit(&self, command: &[u8]) -> Result<Vec<u8>, ChannelError> {
        if !self.lifecycle.mark(self.sent.unwrap_or(0)) {
            return Err(ChannelError::Disconnected);
        }
        let response = self.channel.transmit(command);
        if self.lifecycle.has(ENDED) {
            return Err(ChannelError::Disconnected);
        }
        response
    }
    fn is_connected(&self) -> bool {
        !self.lifecycle.has(ENDED) && self.channel.is_connected()
    }
    fn set_timeout(&self, timeout: Duration) -> Result<(), ChannelError> {
        self.channel.set_timeout(timeout)
    }
    fn close(&self) {
        self.channel.close();
    }
}

/// All close paths share ownership of one tap, including late error cleanup.
struct Connection {
    channel: Arc<dyn CardChannel>,
    closed: AtomicBool,
}

impl CardChannel for Connection {
    fn transmit(&self, command: &[u8]) -> Result<Vec<u8>, ChannelError> {
        if self.closed.load(Ordering::SeqCst) {
            return Err(ChannelError::NotConnected);
        }
        self.channel.transmit(command)
    }
    fn is_connected(&self) -> bool {
        !self.closed.load(Ordering::SeqCst) && self.channel.is_connected()
    }
    fn set_timeout(&self, timeout: Duration) -> Result<(), ChannelError> {
        self.channel.set_timeout(timeout)
    }
    fn close(&self) {
        if !self.closed.swap(true, Ordering::SeqCst) {
            self.channel.close();
        }
    }
}

#[cfg(test)]
pub(crate) fn parse_initialization_status(
    status: &[u8],
) -> Result<InitializationCardState, InitializationError> {
    let status =
        crate::profile::CardStatus::parse(CardProfile::V0_12, status).map_err(map_status)?;
    validate_initialization_status(&status)
}

fn map_status(error: SatochipError) -> InitializationError {
    match error {
        SatochipError::InvalidResponse => InitializationError::InvalidResponse,
        other => other.into(),
    }
}

fn validate_initialization_status(
    status: &crate::profile::CardStatus,
) -> Result<InitializationCardState, InitializationError> {
    if status.two_factor {
        return Err(SatochipError::TwoFactorEnabled.into());
    }
    if !status.secure_channel {
        return Err(SatochipError::SecureChannelNotRequired.into());
    }
    match (status.seeded, status.setup) {
        (true, false) => Err(InitializationError::InvalidResponse),
        (true, true) => Ok(InitializationCardState::Seeded),
        (false, true) => Ok(InitializationCardState::NeedsSeed),
        _ => Ok(InitializationCardState::NeedsSetup),
    }
}

fn select_status(
    channel: &dyn CardChannel,
    profile: CardProfile,
) -> Result<(crate::profile::CardStatus, InitializationCardState), InitializationError> {
    read_status_state(channel, Some(profile))
}

/// Reads the status with an expected profile when one is known, and without an
/// expectation when the caller still has to learn it. The status is
/// unauthenticated and only selects a branch (04 section 5.1).
fn read_status_state(
    channel: &dyn CardChannel,
    expected: Option<CardProfile>,
) -> Result<(crate::profile::CardStatus, InitializationCardState), InitializationError> {
    let status = match expected {
        Some(profile) => crate::profile::select(channel, profile),
        None => crate::profile::read_status(channel),
    }
    .map_err(map_status)?;
    let state = validate_initialization_status(&status)?;
    if status.nfc_policy != 0 {
        return Err(SatochipError::NfcDisabled.into());
    }
    Ok((status, state))
}

fn parse_pki(bytes: &[u8]) -> Result<PublicKey, InitializationError> {
    if bytes.len() != 65 || bytes[0] != 0x04 {
        return Err(SatochipError::InvalidAuthentikey.into());
    }
    PublicKey::from_slice(bytes).map_err(|_| SatochipError::InvalidAuthentikey.into())
}

const PKI_CHALLENGE_PREFIX: &[u8] = b"Challenge:";

fn parse_pki_challenge_response(
    bytes: &[u8],
    host_challenge: &[u8; 32],
    identity: &PublicKey,
) -> Result<CardRandom, InitializationError> {
    if bytes.len() < 34 {
        return Err(InitializationError::InvalidResponse);
    }
    let sig_len = usize::from(u16::from_be_bytes([bytes[32], bytes[33]]));
    if sig_len == 0 || bytes.len() != 34 + sig_len {
        return Err(InitializationError::InvalidResponse);
    }
    let mut message = Zeroizing::new(Vec::with_capacity(PKI_CHALLENGE_PREFIX.len() + 64));
    message.extend_from_slice(PKI_CHALLENGE_PREFIX);
    message.extend_from_slice(&bytes[..32]);
    message.extend_from_slice(host_challenge);
    crate::secure_channel::verify_signature(message.as_slice(), &bytes[34..], identity)
        .map_err(map_protocol)?;
    CardRandom::from_slice(&bytes[..32]).ok_or(InitializationError::InvalidResponse)
}

fn is_communication_error(error: &InitializationError) -> bool {
    matches!(
        error,
        InitializationError::Backend(SatochipError::Channel(
            ChannelError::Disconnected
                | ChannelError::NotConnected
                | ChannelError::Timeout
                | ChannelError::Transport
        ))
    )
}

fn map_protocol(error: ProtocolError) -> InitializationError {
    if let ProtocolError::StatusWord(status @ 0x63C0..=0x63CF) = error {
        InitializationError::WrongPin {
            remaining: (status & 0xF) as u8,
        }
    } else {
        SatochipError::from_protocol(error).into()
    }
}

pub(crate) fn setup_payload(
    pin: &[u8],
    random: &mut dyn RandomSource,
) -> Result<SecretBuffer, InitializationError> {
    if !(4..=16).contains(&pin.len()) {
        return Err(SatochipError::InvalidPinLength.into());
    }
    let mut random_bytes = Zeroizing::new([0u8; 48]);
    random
        .fill_bytes(&mut random_bytes[..])
        .map_err(map_protocol)?;
    let mut payload = SecretBuffer::new(Vec::with_capacity(88));
    let bytes = payload.as_mut_vec();
    bytes.push(8);
    bytes.extend_from_slice(b"Muscle00");
    bytes.extend_from_slice(&[5, 1, pin.len() as u8]);
    bytes.extend_from_slice(pin);
    bytes.push(16);
    bytes.extend_from_slice(&random_bytes[..16]);
    bytes.extend_from_slice(&[1, 1, 16]);
    bytes.extend_from_slice(&random_bytes[16..32]);
    bytes.push(16);
    bytes.extend_from_slice(&random_bytes[32..]);
    bytes.extend_from_slice(&[0, 32, 0, 0, 1, 1, 1]);
    Ok(payload)
}

fn validate_expected(expected: &ExpectedCardAccount) -> Result<(), InitializationError> {
    let xpub = Xpub::decode(&expected.account_xpub)
        .map_err(|_| InitializationError::InvalidExpectedAccount)?;
    if expected.path.children().len() > 8
        || usize::from(xpub.depth) != expected.path.children().len()
        || expected
            .path
            .children()
            .last()
            .is_some_and(|child| child.to_u32() != u32::from(xpub.child_number))
        || (xpub.depth == 0
            && (xpub.parent_fingerprint.to_bytes() != [0; 4] || u32::from(xpub.child_number) != 0))
    {
        return Err(InitializationError::InvalidExpectedAccount);
    }
    let zero = bitcoin::bip32::ChildNumber::Normal { index: 0 };
    let child = xpub
        .derive_pub(
            &bitcoin::secp256k1::Secp256k1::verification_only(),
            &[zero, zero],
        )
        .map_err(|_| InitializationError::InvalidExpectedAccount)?;
    if child.public_key.serialize() != expected.child_0_0_public_key {
        return Err(InitializationError::InvalidExpectedAccount);
    }
    Ok(())
}

fn derive(
    secure: &mut SecureChannel,
    channel: &dyn CardChannel,
    path: &DerivationPath,
    identity: &PublicKey,
) -> Result<crate::signer::ExtendedKey, InitializationError> {
    let mut bytes = Vec::with_capacity(path.children().len() * 4);
    for child in path.children() {
        bytes.extend_from_slice(&child.to_u32().to_be_bytes());
    }
    let response = secure
        .transact(
            channel,
            &CommandApdu::new(
                apdu::CLA_SATOCHIP,
                apdu::INS_BIP32_GET_EXTENDED_KEY,
                path.children().len() as u8,
                0,
                &bytes,
            ),
        )
        .map_err(map_protocol)?;
    Ok(parse_extended_key_response(response.as_slice(), identity)?)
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
            "../../../test-vectors/satochip/m7-readback.json"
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
            Zeroizing::new([0; 64]),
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
#[path = "initialization_v016_tests.rs"]
mod v016_tests;
