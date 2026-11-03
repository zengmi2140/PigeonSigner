//! The legacy reset countdown is plaintext and cannot share a signing connection.

use std::sync::atomic::{AtomicBool, AtomicU8, Ordering};
use std::sync::{Arc, Mutex, TryLockError};
use std::time::Duration;

use oms_signer_api::{CardChannel, ChannelError};

use crate::apdu::{self, CommandApdu};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FactoryResetStep {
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
pub enum FactoryResetOutcome {
    NotSent,
    CountdownStarted,
    ResultUnknown,
    ResetReported,
    VerifiedBlank,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum FactoryResetError {
    #[error("reset session is not ready for this operation")]
    NotReady,
    #[error("another reset operation is in progress")]
    Busy,
    #[error("reset session ended")]
    Ended,
    #[error("reset confirmation declined")]
    Declined,
    #[error("no compatible Satochip applet")]
    AppletUnavailable,
    #[error("unsupported reset profile")]
    UnsupportedProfile,
    #[error("card has 2FA enabled")]
    TwoFactorEnabled,
    #[error("invalid reset response or countdown")]
    InvalidResponse,
    #[error("reset channel failed")]
    Channel(#[from] ChannelError),
    #[error("internal reset error")]
    Internal,
}

struct State {
    step: FactoryResetStep,
    rounds: u8,
}

pub struct FactoryResetSession {
    state: Mutex<State>,
    active: Mutex<Option<Arc<Tap>>>,
    ended: AtomicBool,
    outcome: AtomicU8,
}

impl Default for FactoryResetSession {
    fn default() -> Self {
        Self::new()
    }
}

impl FactoryResetSession {
    pub fn new() -> Self {
        Self {
            state: Mutex::new(State {
                step: FactoryResetStep::AwaitingInspection,
                rounds: 0,
            }),
            active: Mutex::new(None),
            ended: AtomicBool::new(false),
            outcome: AtomicU8::new(FactoryResetOutcome::NotSent as u8),
        }
    }

    pub fn progress(&self) -> Result<FactoryResetStep, FactoryResetError> {
        if self.ended.load(Ordering::SeqCst) {
            return Ok(FactoryResetStep::Ended);
        }
        Ok(self.state.try_lock().map_err(lock_error)?.step)
    }

    pub fn completed_rounds(&self) -> Result<u8, FactoryResetError> {
        Ok(self.state.try_lock().map_err(lock_error)?.rounds)
    }

    pub fn outcome(&self) -> FactoryResetOutcome {
        match self.outcome.load(Ordering::SeqCst) {
            0 => FactoryResetOutcome::NotSent,
            1 => FactoryResetOutcome::CountdownStarted,
            3 => FactoryResetOutcome::ResetReported,
            4 => FactoryResetOutcome::VerifiedBlank,
            _ => FactoryResetOutcome::ResultUnknown,
        }
    }

    pub fn inspect(
        &self,
        channel: Arc<dyn CardChannel>,
    ) -> Result<FactoryResetStep, FactoryResetError> {
        self.with_channel(channel, |state, tap| {
            if state.step != FactoryResetStep::AwaitingInspection {
                return Err(FactoryResetError::NotReady);
            }
            let blank = self.read_blank(tap)?;
            state.step = if blank {
                FactoryResetStep::AlreadyBlank
            } else {
                FactoryResetStep::AwaitingConfirmation
            };
            Ok(state.step)
        })
    }

    pub fn confirm(&self, accepted: bool) -> Result<(), FactoryResetError> {
        let mut state = self.state.try_lock().map_err(lock_error)?;
        self.require_active()?;
        if state.step != FactoryResetStep::AwaitingConfirmation {
            return Err(FactoryResetError::NotReady);
        }
        if !accepted {
            self.cancel();
            return Err(FactoryResetError::Declined);
        }
        state.step = FactoryResetStep::AwaitingReset;
        Ok(())
    }

    pub fn reset_tap(
        &self,
        channel: Arc<dyn CardChannel>,
    ) -> Result<FactoryResetStep, FactoryResetError> {
        self.with_channel(channel, |state, tap| {
            if state.step != FactoryResetStep::AwaitingReset {
                return Err(FactoryResetError::NotReady);
            }
            let result = (|| {
                self.select(tap)?;
                self.require_active()?;
                // Mark before dispatch: cancellation cannot roll back a command on the card.
                self.record(FactoryResetOutcome::ResultUnknown);
                let response =
                    self.send(tap, &CommandApdu::new(apdu::CLA_SATOCHIP, 0xff, 0, 0, &[]))?;
                let expected = [0xff, 4 - state.rounds];
                if response != expected {
                    return Err(FactoryResetError::InvalidResponse);
                }
                self.require_active()?;
                state.rounds += 1;
                state.step = if state.rounds == 5 {
                    FactoryResetStep::AwaitingVerification
                } else {
                    FactoryResetStep::AwaitingReset
                };
                self.record(if state.rounds == 5 {
                    FactoryResetOutcome::ResetReported
                } else {
                    FactoryResetOutcome::CountdownStarted
                });
                Ok(state.step)
            })();
            if result.is_err() {
                state.step = FactoryResetStep::AwaitingVerification;
            }
            result
        })
    }

    /// Resolving an uncertain result is always read-only and never re-arms reset.
    pub fn verify(
        &self,
        channel: Arc<dyn CardChannel>,
    ) -> Result<FactoryResetStep, FactoryResetError> {
        self.with_channel(channel, |state, tap| {
            if !matches!(
                state.step,
                FactoryResetStep::AwaitingVerification | FactoryResetStep::NotBlank
            ) {
                return Err(FactoryResetError::NotReady);
            }
            let blank = self.read_blank(tap)?;
            state.step = if blank {
                FactoryResetStep::Completed
            } else {
                FactoryResetStep::NotBlank
            };
            if blank {
                self.record(FactoryResetOutcome::VerifiedBlank);
            }
            Ok(state.step)
        })
    }

    pub fn cancel(&self) {
        self.ended.store(true, Ordering::SeqCst);
        if let Some(tap) = self.active.lock().unwrap_or_else(|e| e.into_inner()).take() {
            tap.close();
        }
    }

    fn with_channel<T>(
        &self,
        channel: Arc<dyn CardChannel>,
        work: impl FnOnce(&mut State, &Tap) -> Result<T, FactoryResetError>,
    ) -> Result<T, FactoryResetError> {
        let tap = Arc::new(Tap {
            channel,
            closed: AtomicBool::new(false),
        });
        let result = (|| {
            let mut state = self.state.try_lock().map_err(lock_error)?;
            self.require_active()?;
            {
                let mut active = self
                    .active
                    .lock()
                    .map_err(|_| FactoryResetError::Internal)?;
                self.require_active()?;
                *active = Some(tap.clone());
            }
            let result = work(&mut state, &tap);
            self.active.lock().unwrap_or_else(|e| e.into_inner()).take();
            self.require_active()?;
            result
        })();
        tap.close();
        result
    }

    fn read_blank(&self, tap: &Tap) -> Result<bool, FactoryResetError> {
        self.select(tap)?;
        let raw = self.send(
            tap,
            &CommandApdu::new(apdu::CLA_SATOCHIP, apdu::INS_GET_STATUS, 0, 0, &[]),
        )?;
        let response =
            apdu::parse_response(&raw).map_err(|_| FactoryResetError::InvalidResponse)?;
        if response.status_word != 0x9000 {
            return Err(FactoryResetError::InvalidResponse);
        }
        let status = crate::profile::CardStatus::parse(crate::CardProfile::V0_12, response.data)
            .map_err(|error| match error {
                crate::SatochipError::UnsupportedProtocol
                | crate::SatochipError::UnsupportedApplet => FactoryResetError::UnsupportedProfile,
                _ => FactoryResetError::InvalidResponse,
            })?;
        if status.tries.iter().any(|v| *v > 16) {
            return Err(FactoryResetError::InvalidResponse);
        }
        if !status.secure_channel {
            return Err(FactoryResetError::UnsupportedProfile);
        }
        if status.two_factor {
            return Err(FactoryResetError::TwoFactorEnabled);
        }
        if status.seeded && !status.setup {
            return Err(FactoryResetError::InvalidResponse);
        }
        Ok(!status.seeded && !status.setup)
    }

    fn select(&self, tap: &Tap) -> Result<(), FactoryResetError> {
        let response = self.send(
            tap,
            &CommandApdu::new(
                apdu::CLA_ISO7816,
                apdu::INS_SELECT,
                4,
                0,
                apdu::SATOCHIP_AID,
            ),
        )?;
        if response != [0x90, 0] {
            return Err(FactoryResetError::AppletUnavailable);
        }
        Ok(())
    }

    fn send(&self, tap: &Tap, command: &CommandApdu<'_>) -> Result<Vec<u8>, FactoryResetError> {
        self.require_active()?;
        if tap.closed.load(Ordering::SeqCst) || !tap.channel.is_connected() {
            return Err(ChannelError::Disconnected.into());
        }
        tap.channel.set_timeout(Duration::from_secs(10))?;
        let encoded = apdu::encode_short(command).map_err(|_| FactoryResetError::Internal)?;
        self.require_active()?;
        let result = tap.channel.transmit(encoded.as_slice());
        self.require_active()?;
        Ok(result?)
    }

    fn require_active(&self) -> Result<(), FactoryResetError> {
        if self.ended.load(Ordering::SeqCst) {
            Err(FactoryResetError::Ended)
        } else {
            Ok(())
        }
    }

    fn record(&self, outcome: FactoryResetOutcome) {
        self.outcome.store(outcome as u8, Ordering::SeqCst);
    }
}

impl Drop for FactoryResetSession {
    fn drop(&mut self) {
        self.cancel();
    }
}

struct Tap {
    channel: Arc<dyn CardChannel>,
    closed: AtomicBool,
}
impl Tap {
    fn close(&self) {
        if !self.closed.swap(true, Ordering::SeqCst) {
            self.channel.close();
        }
    }
}
impl Drop for Tap {
    fn drop(&mut self) {
        self.close();
    }
}

fn lock_error<T>(error: TryLockError<T>) -> FactoryResetError {
    match error {
        TryLockError::WouldBlock => FactoryResetError::Busy,
        TryLockError::Poisoned(_) => FactoryResetError::Internal,
    }
}
