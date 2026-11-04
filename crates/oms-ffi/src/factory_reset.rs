//! Reset assembly retains only an ephemeral platform identifier, never a PIN or seed.

use crate::CardChannelAdapter;
use oms_signer_api::CardChannel;
use oms_signer_satochip::{
    CardProfile, FactoryResetError, FactoryResetOutcome, FactoryResetSession, FactoryResetStep,
};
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

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum CardResetProfile {
    V0_12,
    V0_16,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct CardResetProgress {
    pub step: CardResetStep,
    pub completed_rounds: u8,
    pub outcome: CardResetOutcome,
    pub profile: CardResetProfile,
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
    UnsupportedProfile,
    ProfileMismatch,
    NfcDisabled,
    IdentityMismatch,
    TwoFactorEnabled,
    InvalidResponse,
    ChannelFailed,
    Internal,
}
impl std::fmt::Display for CardResetError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}
impl std::error::Error for CardResetError {}

#[derive(uniffi::Object)]
pub struct CardResetSession {
    card: FactoryResetSession,
    target: Mutex<Option<Vec<u8>>>,
    operation: Mutex<()>,
}

#[uniffi::export]
impl CardResetSession {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Self::new_for_profile(CardResetProfile::V0_12)
    }

    #[uniffi::constructor]
    pub fn new_for_profile(profile: CardResetProfile) -> Arc<Self> {
        Arc::new(Self {
            card: FactoryResetSession::new_for_profile(match profile {
                CardResetProfile::V0_12 => CardProfile::V0_12,
                CardResetProfile::V0_16 => CardProfile::V0_16,
            }),
            target: Mutex::new(None),
            operation: Mutex::new(()),
        })
    }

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
            self.card
                .inspect(channel.clone())
                .map_err(CardResetError::from)?;
            let mut target = self.target.lock().map_err(|_| CardResetError::Internal)?;
            if self.card.progress()? == FactoryResetStep::Ended {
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
        self.card.confirm(backup_confirmed)?;
        self.progress()
    }

    pub fn reset_tap(
        &self,
        channel: Arc<CardChannelAdapter>,
        tag_id: Vec<u8>,
    ) -> Result<CardResetProgress, CardResetError> {
        self.with_target(channel, tag_id, |channel| self.card.reset_tap(channel))
    }

    pub fn verify(
        &self,
        channel: Arc<CardChannelAdapter>,
        tag_id: Vec<u8>,
    ) -> Result<CardResetProgress, CardResetError> {
        self.with_target(channel, tag_id, |channel| self.card.verify(channel))
    }

    pub fn progress(&self) -> Result<CardResetProgress, CardResetError> {
        Ok(CardResetProgress {
            step: self.card.progress()?.into(),
            completed_rounds: self.card.completed_rounds()?,
            outcome: self.outcome(),
            profile: match self.card.profile() {
                CardProfile::V0_12 => CardResetProfile::V0_12,
                CardProfile::V0_16 => CardResetProfile::V0_16,
            },
            total_steps: match self.card.profile() {
                CardProfile::V0_12 => 5,
                CardProfile::V0_16 => 1,
            },
        })
    }

    pub fn outcome(&self) -> CardResetOutcome {
        self.card.outcome().into()
    }

    pub fn cancel(&self) -> CardResetOutcome {
        self.card.cancel();
        self.target.lock().unwrap_or_else(|e| e.into_inner()).take();
        self.outcome()
    }
}

impl CardResetSession {
    fn with_target(
        &self,
        channel: Arc<CardChannelAdapter>,
        tag_id: Vec<u8>,
        work: impl FnOnce(Arc<dyn CardChannel>) -> Result<FactoryResetStep, FactoryResetError>,
    ) -> Result<CardResetProgress, CardResetError> {
        let result = (|| {
            let _operation = self.operation.try_lock().map_err(lock_error)?;
            if self.card.progress()? == FactoryResetStep::Ended {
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
            FactoryResetError::UnsupportedProfile => Self::UnsupportedProfile,
            FactoryResetError::ProfileMismatch => Self::ProfileMismatch,
            FactoryResetError::NfcDisabled => Self::NfcDisabled,
            FactoryResetError::IdentityMismatch => Self::IdentityMismatch,
            FactoryResetError::TwoFactorEnabled => Self::TwoFactorEnabled,
            FactoryResetError::InvalidResponse => Self::InvalidResponse,
            FactoryResetError::Channel(_) => Self::ChannelFailed,
            FactoryResetError::Internal => Self::Internal,
        }
    }
}
fn lock_error<T>(error: TryLockError<T>) -> CardResetError {
    match error {
        TryLockError::WouldBlock => CardResetError::Busy,
        TryLockError::Poisoned(_) => CardResetError::Internal,
    }
}
