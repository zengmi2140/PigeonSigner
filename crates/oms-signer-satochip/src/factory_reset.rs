//! The legacy reset countdown is plaintext and cannot share a signing connection.

use std::sync::atomic::{AtomicBool, AtomicU8, Ordering};
use std::sync::{Arc, Mutex, TryLockError};
use std::time::Duration;

use oms_signer_api::{CardChannel, ChannelError};

use crate::apdu::{self, CommandApdu};
use crate::random::SystemRandom;
use crate::secure_channel::SecureChannel;
use crate::signer::parse_authentikey_response;
use crate::{CardProfile, ProtocolError, RandomSource, SatochipError};
use bitcoin::secp256k1::PublicKey;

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
    #[error("card profile differs from the selected profile")]
    ProfileMismatch,
    #[error("card NFC is unavailable; use an external reader")]
    NfcDisabled,
    #[error("card identity does not match the locked identity")]
    IdentityMismatch,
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
    identity: Option<PublicKey>,
}

pub struct FactoryResetSession {
    state: Mutex<State>,
    active: Mutex<Option<Arc<Tap>>>,
    ended: AtomicBool,
    outcome: AtomicU8,
    /// Zero until an auto session reads the card; a fixed session expects the given profile.
    profile: AtomicU8,
}

const PROFILE_UNRESOLVED: u8 = 0;
const PROFILE_V0_12: u8 = 1;
const PROFILE_V0_16: u8 = 2;

fn profile_value(profile: CardProfile) -> u8 {
    match profile {
        CardProfile::V0_12 => PROFILE_V0_12,
        CardProfile::V0_16 => PROFILE_V0_16,
    }
}

fn profile_from_value(value: u8) -> Option<CardProfile> {
    match value {
        PROFILE_V0_12 => Some(CardProfile::V0_12),
        PROFILE_V0_16 => Some(CardProfile::V0_16),
        _ => None,
    }
}

impl Default for FactoryResetSession {
    fn default() -> Self {
        Self::new()
    }
}

impl FactoryResetSession {
    pub fn new() -> Self {
        Self::new_for_profile(CardProfile::V0_12)
    }

    pub fn new_for_profile(profile: CardProfile) -> Self {
        Self::with_profile(profile_value(profile))
    }

    /// The profile is resolved by the read-only identification inside the first `inspect` tap.
    pub fn new_auto() -> Self {
        Self::with_profile(PROFILE_UNRESOLVED)
    }

    fn with_profile(profile: u8) -> Self {
        Self {
            state: Mutex::new(State {
                step: FactoryResetStep::AwaitingInspection,
                rounds: 0,
                identity: None,
            }),
            active: Mutex::new(None),
            ended: AtomicBool::new(false),
            outcome: AtomicU8::new(FactoryResetOutcome::NotSent as u8),
            profile: AtomicU8::new(profile),
        }
    }

    pub fn progress(&self) -> Result<FactoryResetStep, FactoryResetError> {
        if self.ended.load(Ordering::SeqCst) {
            return Ok(FactoryResetStep::Ended);
        }
        Ok(self.state.try_lock().map_err(lock_error)?.step)
    }

    /// None until an auto session completed its read-only identification.
    pub fn profile(&self) -> Option<CardProfile> {
        profile_from_value(self.profile.load(Ordering::SeqCst))
    }

    fn set_profile(&self, profile: CardProfile) {
        self.profile.store(profile_value(profile), Ordering::SeqCst);
    }

    fn require_profile(&self) -> Result<CardProfile, FactoryResetError> {
        self.profile().ok_or(FactoryResetError::NotReady)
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
        self.inspect_with_random(channel, &mut SystemRandom)
    }

    pub(crate) fn inspect_with_random(
        &self,
        channel: Arc<dyn CardChannel>,
        random: &mut dyn RandomSource,
    ) -> Result<FactoryResetStep, FactoryResetError> {
        self.with_channel(channel, |state, tap| {
            if state.step != FactoryResetStep::AwaitingInspection {
                return Err(FactoryResetError::NotReady);
            }
            let profile = match self.profile() {
                Some(profile) => profile,
                None => {
                    // Read-only identification: no PIN, no secure channel, no write.
                    let profile = crate::profile::identify(tap).map_err(reset_satochip_error)?;
                    self.set_profile(profile);
                    profile
                }
            };
            let blank = if profile == CardProfile::V0_16 {
                let status = self.select_v016(tap)?;
                if !status.setup && !status.seeded {
                    true
                } else {
                    let mut secure = SecureChannel::open_reset(tap, random, None)
                        .map_err(reset_protocol_error)?;
                    let result: Result<bool, FactoryResetError> = (|| {
                        let response = secure
                            .transact_with_random(
                                tap,
                                random,
                                &CommandApdu::new(
                                    apdu::CLA_SATOCHIP,
                                    apdu::INS_GET_AUTHENTIKEY,
                                    0,
                                    0,
                                    &[],
                                ),
                            )
                            .map_err(reset_protocol_error)?;
                        let key = parse_authentikey_response(response.as_slice())
                            .map_err(reset_satochip_error)?;
                        secure
                            .bind_identity(tap, &key)
                            .map_err(reset_protocol_error)?;
                        self.require_active()?;
                        state.identity = Some(key);
                        Ok(false)
                    })();
                    secure.close(tap);
                    result?
                }
            } else {
                self.read_blank(tap)?
            };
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
        self.reset_tap_with_random(channel, &mut SystemRandom)
    }

    pub(crate) fn reset_tap_with_random(
        &self,
        channel: Arc<dyn CardChannel>,
        random: &mut dyn RandomSource,
    ) -> Result<FactoryResetStep, FactoryResetError> {
        self.with_channel(channel, |state, tap| {
            if state.step != FactoryResetStep::AwaitingReset {
                return Err(FactoryResetError::NotReady);
            }
            if self.require_profile()? == CardProfile::V0_16 {
                return self.reset_v016(state, tap, random);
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
    pub fn prepare_interrupted_readback(&self) -> Result<(), FactoryResetError> {
        let mut state = self.state.try_lock().map_err(lock_error)?;
        self.require_active()?;
        if self.outcome() == FactoryResetOutcome::NotSent {
            return Err(FactoryResetError::NotReady);
        }
        state.step = FactoryResetStep::AwaitingVerification;
        Ok(())
    }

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
            let blank = if self.require_profile()? == CardProfile::V0_16 {
                let status = self.select_v016(tap)?;
                !status.setup && !status.seeded
            } else {
                self.read_blank(tap)?
            };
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

    fn select_v016(&self, tap: &Tap) -> Result<crate::profile::CardStatus, FactoryResetError> {
        self.require_active()?;
        let status =
            crate::profile::select(tap, CardProfile::V0_16).map_err(reset_satochip_error)?;
        self.require_active()?;
        validate_v016_status(&status)?;
        Ok(status)
    }

    fn reset_v016(
        &self,
        state: &mut State,
        tap: &Tap,
        random: &mut dyn RandomSource,
    ) -> Result<FactoryResetStep, FactoryResetError> {
        let result = (|| {
            self.select_v016(tap)?;
            let identity = state.identity.as_ref().ok_or(FactoryResetError::NotReady)?;
            let mut secure = SecureChannel::open_reset(tap, random, Some(identity))
                .map_err(reset_protocol_error)?;
            self.require_active()?;
            self.record(FactoryResetOutcome::ResultUnknown);
            let sent = secure.transact_with_random(
                tap,
                random,
                &CommandApdu::new(apdu::CLA_SATOCHIP, 0xFD, 0xAA, 0x55, &[]),
            );
            self.require_active()?;
            sent.map_err(reset_protocol_error)?;
            state.rounds = 1;
            self.record(FactoryResetOutcome::ResetReported);
            let raw = self.send(
                tap,
                &CommandApdu::new(apdu::CLA_SATOCHIP, apdu::INS_GET_STATUS, 0, 0, &[]),
            )?;
            let response =
                apdu::parse_response(&raw).map_err(|_| FactoryResetError::InvalidResponse)?;
            if response.status_word != 0x9000 {
                return Err(FactoryResetError::InvalidResponse);
            }
            let status = crate::profile::CardStatus::parse(CardProfile::V0_16, response.data)
                .map_err(reset_satochip_error)?;
            validate_v016_status(&status)?;
            state.step = if !status.seeded && !status.setup {
                FactoryResetStep::Completed
            } else {
                FactoryResetStep::NotBlank
            };
            if state.step == FactoryResetStep::Completed {
                self.record(FactoryResetOutcome::VerifiedBlank);
            }
            Ok(state.step)
        })();
        if result.is_err() {
            state.step = if self.outcome() == FactoryResetOutcome::NotSent {
                FactoryResetStep::Ended
            } else {
                FactoryResetStep::AwaitingVerification
            };
        }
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
            if let Ok(parsed) = apdu::parse_response(&response) {
                if parsed.status_word == 0x9C48 {
                    return Err(FactoryResetError::NfcDisabled);
                }
                if parsed.status_word == 0x9000
                    && crate::profile::CardStatus::parse(CardProfile::V0_16, parsed.data).is_ok()
                {
                    return Err(FactoryResetError::ProfileMismatch);
                }
            }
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

impl CardChannel for Tap {
    fn transmit(&self, command: &[u8]) -> Result<Vec<u8>, ChannelError> {
        if !self.is_connected() {
            return Err(ChannelError::Disconnected);
        }
        self.channel.set_timeout(Duration::from_secs(10))?;
        self.channel.transmit(command)
    }
    fn is_connected(&self) -> bool {
        !self.closed.load(Ordering::SeqCst) && self.channel.is_connected()
    }
    fn set_timeout(&self, timeout: Duration) -> Result<(), ChannelError> {
        self.channel.set_timeout(timeout)
    }
    fn close(&self) {
        Tap::close(self);
    }
}

fn validate_v016_status(status: &crate::profile::CardStatus) -> Result<(), FactoryResetError> {
    if status.two_factor {
        return Err(FactoryResetError::TwoFactorEnabled);
    }
    if status.nfc_policy != 0 {
        return Err(FactoryResetError::NfcDisabled);
    }
    Ok(())
}
fn reset_protocol_error(error: ProtocolError) -> FactoryResetError {
    match error {
        ProtocolError::Channel(e) => FactoryResetError::Channel(e),
        ProtocolError::Signature => FactoryResetError::IdentityMismatch,
        _ => FactoryResetError::InvalidResponse,
    }
}
fn reset_satochip_error(error: SatochipError) -> FactoryResetError {
    match error {
        SatochipError::Channel(e) => FactoryResetError::Channel(e),
        SatochipError::AppletUnavailable => FactoryResetError::AppletUnavailable,
        SatochipError::UnsupportedProtocol | SatochipError::UnsupportedApplet => {
            FactoryResetError::UnsupportedProfile
        }
        SatochipError::ProfileMismatch => FactoryResetError::ProfileMismatch,
        SatochipError::NfcDisabled => FactoryResetError::NfcDisabled,
        SatochipError::InvalidSignature => FactoryResetError::IdentityMismatch,
        SatochipError::TwoFactorEnabled => FactoryResetError::TwoFactorEnabled,
        _ => FactoryResetError::InvalidResponse,
    }
}
