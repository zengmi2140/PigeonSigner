//! Reset assembly retains only an ephemeral platform identifier, never a PIN or seed.

use crate::card_family::satochip::{backend_profile, model_from_profile};
use crate::{CardChannelAdapter, CardModel};
use oms_signer_api::CardChannel;
use oms_signer_keycard::{
    ResetError as KeycardResetError, ResetOutcome as KeycardResetOutcome, ResetSession,
    ResetStep as KeycardResetStep,
};
use oms_signer_satochip::{
    FactoryResetError, FactoryResetOutcome, FactoryResetSession, FactoryResetStep,
};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, TryLockError};

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum CardResetStep {
    AwaitingInspection,
    AwaitingConfirmation,
    AwaitingReset,
    AwaitingVerification,
    AlreadyBlank,
    NotBlank,
    Completed,
    Ended,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum CardResetOutcome {
    NotSent,
    CountdownStarted,
    ResultUnknown,
    ResetReported,
    VerifiedBlank,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct CardResetProgress {
    pub step: CardResetStep,
    pub completed_rounds: u8,
    pub outcome: CardResetOutcome,
    /// Null until an auto Satochip session identified the protocol version.
    pub model: Option<CardModel>,
    pub total_steps: u8,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Error)]
pub enum CardResetError {
    NotReady,
    Busy,
    Ended,
    Declined,
    TargetUnavailable,
    TargetChanged,
    AppletUnavailable,
    UnsupportedVersion,
    VersionMismatch,
    NfcDisabled,
    IdentityMismatch,
    TwoFactorEnabled,
    InvalidResponse,
    ChannelFailed,
    /// The card holds no identity, so there is nothing this reset could address.
    NoIdentity,
    /// The card does not advertise the reset command this family needs.
    UnsupportedCapability,
    Internal,
}
impl std::fmt::Display for CardResetError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}
impl std::error::Error for CardResetError {}

/// One reset flow for the card family the session was built for.
enum ResetBackend {
    Satochip(FactoryResetSession),
    Keycard(ResetSession),
}

impl ResetBackend {
    fn model(&self) -> Option<CardModel> {
        match self {
            Self::Satochip(card) => card.profile().map(model_from_profile),
            Self::Keycard(_) => Some(CardModel::Keycard4),
        }
    }

    fn total_steps(&self) -> u8 {
        match self {
            Self::Satochip(card) => match card.profile() {
                Some(oms_signer_satochip::CardProfile::V0_12) => 5,
                Some(oms_signer_satochip::CardProfile::V0_16) => 1,
                None => 0,
            },
            Self::Keycard(_) => 1,
        }
    }

    fn completed_rounds(&self) -> Result<u8, CardResetError> {
        match self {
            Self::Satochip(card) => card.completed_rounds().map_err(CardResetError::from),
            Self::Keycard(_) => Ok(0),
        }
    }

    fn step(&self) -> Result<CardResetStep, CardResetError> {
        match self {
            Self::Satochip(card) => card
                .progress()
                .map(Into::into)
                .map_err(CardResetError::from),
            Self::Keycard(card) => card.progress().map(Into::into).map_err(map_keycard_error),
        }
    }

    fn outcome(&self) -> CardResetOutcome {
        match self {
            Self::Satochip(card) => card.outcome().into(),
            Self::Keycard(card) => card.outcome().into(),
        }
    }

    fn inspect(&self, channel: Arc<dyn CardChannel>) -> Result<(), CardResetError> {
        match self {
            Self::Satochip(card) => card.inspect(channel).map(|_| ()).map_err(Into::into),
            Self::Keycard(card) => card.inspect(channel).map(|_| ()).map_err(map_keycard_error),
        }
    }

    fn confirm(&self, accepted: bool) -> Result<(), CardResetError> {
        match self {
            Self::Satochip(card) => card.confirm(accepted).map_err(Into::into),
            Self::Keycard(card) => card.confirm(accepted).map_err(map_keycard_error),
        }
    }

    fn reset_tap(&self, channel: Arc<dyn CardChannel>) -> Result<(), CardResetError> {
        match self {
            Self::Satochip(card) => card.reset_tap(channel).map(|_| ()).map_err(Into::into),
            Self::Keycard(card) => card
                .reset_tap(channel)
                .map(|_| ())
                .map_err(map_keycard_error),
        }
    }

    fn verify(&self, channel: Arc<dyn CardChannel>) -> Result<(), CardResetError> {
        match self {
            Self::Satochip(card) => card.verify(channel).map(|_| ()).map_err(Into::into),
            Self::Keycard(card) => card.verify(channel).map(|_| ()).map_err(map_keycard_error),
        }
    }

    fn cancel(&self) {
        match self {
            Self::Satochip(card) => card.cancel(),
            Self::Keycard(card) => card.cancel(),
        }
    }

    fn prepare_interrupted_readback(&self) -> Result<(), CardResetError> {
        match self {
            Self::Satochip(card) => card.prepare_interrupted_readback().map_err(Into::into),
            Self::Keycard(card) => card
                .prepare_interrupted_readback()
                .map_err(map_keycard_error),
        }
    }
}

#[derive(uniffi::Object)]
pub struct CardResetSession {
    backend: ResetBackend,
    target: Mutex<Option<Vec<u8>>>,
    operation: Mutex<()>,
    interrupted: AtomicBool,
}

#[uniffi::export]
impl CardResetSession {
    #[uniffi::constructor]
    pub fn new_for_model(model: CardModel) -> Result<Arc<Self>, CardResetError> {
        let backend = match model {
            CardModel::Keycard4 => return Err(CardResetError::UnsupportedVersion),
            CardModel::SatochipV0_12 | CardModel::SatochipV0_16 => {
                let profile =
                    backend_profile(model).map_err(|_| CardResetError::UnsupportedVersion)?;
                ResetBackend::Satochip(FactoryResetSession::new_for_profile(profile))
            }
        };
        Ok(Self::from_backend(backend))
    }

    /// Satochip reset that resolves the protocol version during the first read-only inspect tap.
    #[uniffi::constructor]
    pub fn new_auto() -> Arc<Self> {
        Self::from_backend(ResetBackend::Satochip(FactoryResetSession::new_auto()))
    }

    #[uniffi::constructor]
    pub fn new_for_keycard(identity: Vec<u8>) -> Result<Arc<Self>, CardResetError> {
        let identity = identity
            .try_into()
            .map_err(|_| CardResetError::IdentityMismatch)?;
        Ok(Self::from_backend(ResetBackend::Keycard(
            ResetSession::new_for_identity(identity),
        )))
    }
}

impl CardResetSession {
    fn from_backend(backend: ResetBackend) -> Arc<Self> {
        Arc::new(Self {
            backend,
            target: Mutex::new(None),
            operation: Mutex::new(()),
            interrupted: AtomicBool::new(false),
        })
    }
}

#[uniffi::export]
impl CardResetSession {
    pub fn inspect(
        &self,
        channel: Arc<CardChannelAdapter>,
        tag_id: Vec<u8>,
    ) -> Result<CardResetProgress, CardResetError> {
        let result = (|| {
            let _operation = self.operation.try_lock().map_err(lock_error)?;
            if tag_id.is_empty() || tag_id.len() > 32 {
                return Err(CardResetError::TargetUnavailable);
            }
            self.backend.inspect(channel.clone())?;
            let mut target = self.target.lock().map_err(|_| CardResetError::Internal)?;
            if self.backend.step()? == CardResetStep::Ended {
                return Err(CardResetError::Ended);
            }
            *target = Some(tag_id);
            drop(target);
            self.progress()
        })();
        CardChannel::close(channel.as_ref());
        result
    }

    pub fn confirm(&self, backup_confirmed: bool) -> Result<CardResetProgress, CardResetError> {
        let _operation = self.operation.try_lock().map_err(lock_error)?;
        if self.interrupted.load(Ordering::SeqCst) {
            return Err(CardResetError::Ended);
        }
        self.backend.confirm(backup_confirmed)?;
        self.progress()
    }

    pub fn reset_tap(
        &self,
        channel: Arc<CardChannelAdapter>,
        tag_id: Vec<u8>,
    ) -> Result<CardResetProgress, CardResetError> {
        self.with_target(channel, tag_id, |channel| {
            if self.interrupted.load(Ordering::SeqCst) {
                return Err(CardResetError::Ended);
            }
            self.backend.reset_tap(channel)
        })
    }

    pub fn verify(
        &self,
        channel: Arc<CardChannelAdapter>,
        tag_id: Vec<u8>,
    ) -> Result<CardResetProgress, CardResetError> {
        self.with_target(channel, tag_id, |channel| {
            if self.interrupted.load(Ordering::SeqCst) {
                self.backend.prepare_interrupted_readback()?;
            }
            self.backend.verify(channel)
        })
    }

    pub fn progress(&self) -> Result<CardResetProgress, CardResetError> {
        Ok(CardResetProgress {
            step: self.backend.step()?,
            completed_rounds: self.backend.completed_rounds()?,
            outcome: self.backend.outcome(),
            model: self.backend.model(),
            total_steps: self.backend.total_steps(),
        })
    }

    pub fn outcome(&self) -> CardResetOutcome {
        self.backend.outcome()
    }

    /// Permanently disarm reset while retaining the original target for readback.
    pub fn interrupt(&self) {
        self.interrupted.store(true, Ordering::SeqCst);
    }

    pub fn cancel(&self) -> CardResetOutcome {
        self.backend.cancel();
        self.target.lock().unwrap_or_else(|e| e.into_inner()).take();
        self.outcome()
    }
}

impl CardResetSession {
    fn with_target(
        &self,
        channel: Arc<CardChannelAdapter>,
        tag_id: Vec<u8>,
        work: impl FnOnce(Arc<dyn CardChannel>) -> Result<(), CardResetError>,
    ) -> Result<CardResetProgress, CardResetError> {
        let result = (|| {
            let _operation = self.operation.try_lock().map_err(lock_error)?;
            if self.backend.step()? == CardResetStep::Ended {
                return Err(CardResetError::Ended);
            }
            let target = self.target.lock().map_err(|_| CardResetError::Internal)?;
            let expected = target.as_ref().ok_or(CardResetError::NotReady)?;
            if tag_id.is_empty() || tag_id.len() > 32 || tag_id != *expected {
                drop(target);
                self.cancel();
                return Err(CardResetError::TargetChanged);
            }
            drop(target);
            work(channel.clone())?;
            self.progress()
        })();
        CardChannel::close(channel.as_ref());
        result
    }
}
impl Drop for CardResetSession {
    fn drop(&mut self) {
        self.cancel();
    }
}

impl From<FactoryResetStep> for CardResetStep {
    fn from(step: FactoryResetStep) -> Self {
        match step {
            FactoryResetStep::AwaitingInspection => Self::AwaitingInspection,
            FactoryResetStep::AwaitingConfirmation => Self::AwaitingConfirmation,
            FactoryResetStep::AwaitingReset => Self::AwaitingReset,
            FactoryResetStep::AwaitingVerification => Self::AwaitingVerification,
            FactoryResetStep::AlreadyBlank => Self::AlreadyBlank,
            FactoryResetStep::NotBlank => Self::NotBlank,
            FactoryResetStep::Completed => Self::Completed,
            FactoryResetStep::Ended => Self::Ended,
        }
    }
}
impl From<FactoryResetOutcome> for CardResetOutcome {
    fn from(outcome: FactoryResetOutcome) -> Self {
        match outcome {
            FactoryResetOutcome::NotSent => Self::NotSent,
            FactoryResetOutcome::CountdownStarted => Self::CountdownStarted,
            FactoryResetOutcome::ResultUnknown => Self::ResultUnknown,
            FactoryResetOutcome::ResetReported => Self::ResetReported,
            FactoryResetOutcome::VerifiedBlank => Self::VerifiedBlank,
        }
    }
}
impl From<FactoryResetError> for CardResetError {
    fn from(error: FactoryResetError) -> Self {
        match error {
            FactoryResetError::NotReady => Self::NotReady,
            FactoryResetError::Busy => Self::Busy,
            FactoryResetError::Ended => Self::Ended,
            FactoryResetError::Declined => Self::Declined,
            FactoryResetError::AppletUnavailable => Self::AppletUnavailable,
            // The backend keeps its own profile names; the FFI reports the user-visible
            // condition, a card version or configuration that does not match.
            FactoryResetError::UnsupportedProfile => Self::UnsupportedVersion,
            FactoryResetError::ProfileMismatch => Self::VersionMismatch,
            FactoryResetError::NfcDisabled => Self::NfcDisabled,
            FactoryResetError::IdentityMismatch => Self::IdentityMismatch,
            FactoryResetError::TwoFactorEnabled => Self::TwoFactorEnabled,
            FactoryResetError::InvalidResponse => Self::InvalidResponse,
            FactoryResetError::Channel(_) => Self::ChannelFailed,
            FactoryResetError::Internal => Self::Internal,
        }
    }
}

impl From<KeycardResetStep> for CardResetStep {
    fn from(step: KeycardResetStep) -> Self {
        match step {
            KeycardResetStep::AwaitingInspection => Self::AwaitingInspection,
            KeycardResetStep::AwaitingConfirmation => Self::AwaitingConfirmation,
            KeycardResetStep::AwaitingReset => Self::AwaitingReset,
            KeycardResetStep::AwaitingVerification => Self::AwaitingVerification,
            KeycardResetStep::AlreadyBlank => Self::AlreadyBlank,
            KeycardResetStep::NotBlank => Self::NotBlank,
            KeycardResetStep::Completed => Self::Completed,
            KeycardResetStep::Ended => Self::Ended,
        }
    }
}

impl From<KeycardResetOutcome> for CardResetOutcome {
    fn from(outcome: KeycardResetOutcome) -> Self {
        match outcome {
            KeycardResetOutcome::NotSent => Self::NotSent,
            KeycardResetOutcome::ResultUnknown => Self::ResultUnknown,
            KeycardResetOutcome::ResetReported => Self::ResetReported,
            KeycardResetOutcome::VerifiedBlank => Self::VerifiedBlank,
        }
    }
}

pub(crate) fn map_keycard_error(error: KeycardResetError) -> CardResetError {
    match error {
        KeycardResetError::NotReady => CardResetError::NotReady,
        KeycardResetError::Busy => CardResetError::Busy,
        KeycardResetError::Ended => CardResetError::Ended,
        KeycardResetError::Declined => CardResetError::Declined,
        KeycardResetError::NoIdentity => CardResetError::NoIdentity,
        KeycardResetError::AppletUnavailable => CardResetError::AppletUnavailable,
        KeycardResetError::Unsupported => CardResetError::UnsupportedCapability,
        KeycardResetError::IdentityMismatch => CardResetError::IdentityMismatch,
        KeycardResetError::InvalidResponse => CardResetError::InvalidResponse,
        KeycardResetError::Channel(_) => CardResetError::ChannelFailed,
        KeycardResetError::Internal => CardResetError::Internal,
    }
}

fn lock_error<T>(error: TryLockError<T>) -> CardResetError {
    match error {
        TryLockError::WouldBlock => CardResetError::Busy,
        TryLockError::Poisoned(_) => CardResetError::Internal,
    }
}
