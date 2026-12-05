//! One-shot factory reset on a card that already proved its identity.
//!
//! The pinned applet answers `FACTORY RESET` in plaintext, outside the secure channel,
//! and does not require a PIN: it clears the master key, PIN, PUK, secure-channel keys
//! and stored data, and keeps the identity certificate and private key. Nothing here
//! can decide that the card belongs to the user; it compares the identity declared on
//! this connection with the one locked during inspection and requires a fresh
//! handshake before the single command. A lost response leaves the result unknown, and
//! only a read-only check of the same identity may follow.

use std::sync::atomic::{AtomicBool, AtomicU8, Ordering};
use std::sync::{Arc, Mutex, TryLockError};

use oms_signer_api::{CardChannel, ChannelError};

use crate::apdu::SW_OK;
use crate::identify::{CardPresence, Identification, identify, identify_presence};
use crate::{KeycardError, SecureChannel, TrustAnchors};

/// The applet command that clears the card's wallet, credentials and channel keys.
pub const INS_FACTORY_RESET: u8 = 0xFD;
const CLA_GP: u8 = 0x80;
const P1_FACTORY_RESET: u8 = 0xAA;
const P2_FACTORY_RESET: u8 = 0x55;

/// One `FACTORY RESET`, plaintext and without data: case 1, no Lc and no Le.
pub fn factory_reset_command() -> [u8; 4] {
    [
        CLA_GP,
        INS_FACTORY_RESET,
        P1_FACTORY_RESET,
        P2_FACTORY_RESET,
    ]
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ResetStep {
    AwaitingInspection,
    AwaitingConfirmation,
    AwaitingReset,
    AwaitingVerification,
    AlreadyBlank,
    NotBlank,
    Completed,
    Ended,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum ResetOutcome {
    NotSent,
    ResultUnknown,
    ResetReported,
    VerifiedBlank,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum ResetError {
    #[error("reset session is not ready for this operation")]
    NotReady,
    #[error("another reset operation is in progress")]
    Busy,
    #[error("reset session ended")]
    Ended,
    #[error("reset confirmation declined")]
    Declined,
    #[error("the card holds no identity to reset")]
    NoIdentity,
    #[error("no compatible Keycard applet")]
    AppletUnavailable,
    #[error("the card does not advertise factory reset")]
    Unsupported,
    #[error("the card identity does not match the locked identity")]
    IdentityMismatch,
    #[error("invalid reset response")]
    InvalidResponse,
    #[error("reset channel failed")]
    Channel(#[from] ChannelError),
    #[error("internal reset error")]
    Internal,
}

/// What the card reports after a reset, read without any write command.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ResetReadback {
    /// PIN not set and no wallet: the state a completed reset leaves behind.
    pub blank: bool,
    pub pin_set: bool,
    pub has_wallet: bool,
}

struct State {
    step: ResetStep,
    identity: Option<[u8; crate::COMPRESSED_PUBLIC_KEY_LEN]>,
}

pub struct ResetSession {
    state: Mutex<State>,
    ended: AtomicBool,
    outcome: AtomicU8,
    expected_identity: Option<[u8; crate::COMPRESSED_PUBLIC_KEY_LEN]>,
}

impl Default for ResetSession {
    fn default() -> Self {
        Self::new()
    }
}

impl ResetSession {
    pub fn new() -> Self {
        Self {
            state: Mutex::new(State {
                step: ResetStep::AwaitingInspection,
                identity: None,
            }),
            ended: AtomicBool::new(false),
            outcome: AtomicU8::new(ResetOutcome::NotSent as u8),
            expected_identity: None,
        }
    }

    /// Bind inspection and reset to the identity selected before opening the flow.
    pub fn new_for_identity(identity: [u8; crate::COMPRESSED_PUBLIC_KEY_LEN]) -> Self {
        Self {
            expected_identity: Some(identity),
            ..Self::new()
        }
    }

    pub fn progress(&self) -> Result<ResetStep, ResetError> {
        if self.ended.load(Ordering::SeqCst) {
            return Ok(ResetStep::Ended);
        }
        Ok(self.lock()?.step)
    }

    pub fn outcome(&self) -> ResetOutcome {
        match self.outcome.load(Ordering::SeqCst) {
            0 => ResetOutcome::NotSent,
            1 => ResetOutcome::ResultUnknown,
            2 => ResetOutcome::ResetReported,
            3 => ResetOutcome::VerifiedBlank,
            _ => ResetOutcome::ResultUnknown,
        }
    }

    /// First tap: reads the state and locks the identity this reset will target.
    pub fn inspect(&self, channel: Arc<dyn CardChannel>) -> Result<ResetStep, ResetError> {
        let mut state = self.lock()?;
        self.require_active()?;
        if state.step != ResetStep::AwaitingInspection {
            return Err(ResetError::NotReady);
        }
        let identification = match identify_presence(channel.as_ref(), &TrustAnchors::default())
            .map_err(map_error)?
        {
            CardPresence::NoIdentity => return Err(ResetError::NoIdentity),
            CardPresence::Identified(identification) => *identification,
        };
        if self
            .expected_identity
            .is_some_and(|expected| identification.identity().identity_public_key() != &expected)
        {
            return Err(ResetError::IdentityMismatch);
        }
        if !identification.application().capabilities().factory_reset() {
            return Err(ResetError::Unsupported);
        }
        if readback(&identification).blank {
            state.step = ResetStep::AlreadyBlank;
            return Ok(state.step);
        }
        state.identity = Some(*identification.identity().identity_public_key());
        state.step = ResetStep::AwaitingConfirmation;
        Ok(state.step)
    }

    pub fn confirm(&self, accepted: bool) -> Result<(), ResetError> {
        let mut state = self.lock()?;
        self.require_active()?;
        if state.step != ResetStep::AwaitingConfirmation {
            return Err(ResetError::NotReady);
        }
        if !accepted {
            drop(state);
            self.cancel();
            return Ok(());
        }
        state.step = ResetStep::AwaitingReset;
        Ok(())
    }

    /// Reset tap: same identity, fresh handshake, then one plaintext reset.
    pub fn reset_tap(&self, channel: Arc<dyn CardChannel>) -> Result<ResetStep, ResetError> {
        self.reset_tap_with_random(channel, &mut crate::SystemRandom)
    }

    pub(crate) fn reset_tap_with_random(
        &self,
        channel: Arc<dyn CardChannel>,
        random: &mut impl crate::RandomSource,
    ) -> Result<ResetStep, ResetError> {
        let mut state = self.lock()?;
        self.require_active()?;
        if state.step != ResetStep::AwaitingReset {
            return Err(ResetError::NotReady);
        }
        let expected = state.identity.ok_or(ResetError::Internal)?;
        let identification =
            identify(channel.as_ref(), &TrustAnchors::default()).map_err(map_error)?;
        if identification.identity().identity_public_key() != &expected {
            return Err(ResetError::IdentityMismatch);
        }
        if !identification.application().capabilities().factory_reset() {
            return Err(ResetError::Unsupported);
        }
        let transport = SecureChannel::open_with_random(channel, &identification, random)
            .map_err(map_error)?
            .release();
        self.require_active()?;
        // From here the card may already be cleared, whatever the response says.
        self.outcome
            .store(ResetOutcome::ResultUnknown as u8, Ordering::SeqCst);
        let response = transport
            .transmit(&factory_reset_command())
            .map_err(|error| {
                state.step = ResetStep::AwaitingVerification;
                ResetError::Channel(error)
            })?;
        if response != SW_OK.to_be_bytes() {
            state.step = ResetStep::AwaitingVerification;
            return Err(ResetError::InvalidResponse);
        }
        self.outcome
            .store(ResetOutcome::ResetReported as u8, Ordering::SeqCst);
        state.step = ResetStep::AwaitingVerification;
        Ok(state.step)
    }

    /// Verification tap: read-only, same identity and a fresh handshake.
    pub fn prepare_interrupted_readback(&self) -> Result<(), ResetError> {
        let mut state = self.lock()?;
        self.require_active()?;
        if self.outcome() == ResetOutcome::NotSent {
            return Err(ResetError::NotReady);
        }
        state.step = ResetStep::AwaitingVerification;
        Ok(())
    }

    pub fn verify(&self, channel: Arc<dyn CardChannel>) -> Result<ResetStep, ResetError> {
        self.verify_with_random(channel, &mut crate::SystemRandom)
    }

    pub(crate) fn verify_with_random(
        &self,
        channel: Arc<dyn CardChannel>,
        random: &mut impl crate::RandomSource,
    ) -> Result<ResetStep, ResetError> {
        let mut state = self.lock()?;
        self.require_active()?;
        if !matches!(
            state.step,
            ResetStep::AwaitingVerification | ResetStep::NotBlank
        ) {
            return Err(ResetError::NotReady);
        }
        let expected = state.identity.ok_or(ResetError::Internal)?;
        let readback = verify_reset_readback_with_random(channel, &expected, random)?;
        if readback.blank {
            self.outcome
                .store(ResetOutcome::VerifiedBlank as u8, Ordering::SeqCst);
            state.step = ResetStep::Completed;
        } else {
            state.step = ResetStep::NotBlank;
        }
        Ok(state.step)
    }

    pub fn cancel(&self) {
        self.ended.store(true, Ordering::SeqCst);
        if let Ok(mut state) = self.state.lock() {
            state.step = ResetStep::Ended;
        }
    }

    fn lock(&self) -> Result<std::sync::MutexGuard<'_, State>, ResetError> {
        match self.state.try_lock() {
            Ok(guard) => Ok(guard),
            Err(TryLockError::WouldBlock) => Err(ResetError::Busy),
            Err(TryLockError::Poisoned(_)) => Err(ResetError::Internal),
        }
    }

    fn require_active(&self) -> Result<(), ResetError> {
        if self.ended.load(Ordering::SeqCst) {
            return Err(ResetError::Ended);
        }
        Ok(())
    }
}

/// Read-only check of the card's state on the expected identity. Never writes.
pub fn verify_reset_readback(
    channel: Arc<dyn CardChannel>,
    expected: &[u8; crate::COMPRESSED_PUBLIC_KEY_LEN],
) -> Result<ResetReadback, ResetError> {
    verify_reset_readback_with_random(channel, expected, &mut crate::SystemRandom)
}

pub(crate) fn verify_reset_readback_with_random(
    channel: Arc<dyn CardChannel>,
    expected: &[u8; crate::COMPRESSED_PUBLIC_KEY_LEN],
    random: &mut impl crate::RandomSource,
) -> Result<ResetReadback, ResetError> {
    let identification = identify(channel.as_ref(), &TrustAnchors::default()).map_err(map_error)?;
    if identification.identity().identity_public_key() != expected {
        return Err(ResetError::IdentityMismatch);
    }
    drop(SecureChannel::open_with_random(channel, &identification, random).map_err(map_error)?);
    Ok(readback(&identification))
}

fn readback(identification: &Identification) -> ResetReadback {
    let application = identification.application();
    ResetReadback {
        blank: !application.initialized() && application.key_uid().is_none(),
        pin_set: application.initialized(),
        has_wallet: application.key_uid().is_some(),
    }
}

fn map_error(error: KeycardError) -> ResetError {
    match error {
        KeycardError::Channel(error) => ResetError::Channel(error),
        KeycardError::AppletUnavailable => ResetError::AppletUnavailable,
        KeycardError::UnsupportedVersion(_) => ResetError::Unsupported,
        KeycardError::IdentityMismatch => ResetError::IdentityMismatch,
        _ => ResetError::InvalidResponse,
    }
}
