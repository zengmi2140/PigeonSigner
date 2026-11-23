use std::sync::Arc;
use std::sync::atomic::AtomicBool;

use oms_signer_api::CardChannel;

use crate::apdu::{self, CommandApdu};
use crate::random::SystemRandom;
use crate::secure_channel::SecureChannel;
use crate::signer::parse_authentikey_response;
use crate::{CardProfile, ProtocolError, RandomSource, SatochipError};

use super::lifecycle::{Connection, IMPORT_SENT, PIN_SENT, SETUP_SENT, Tap, lock};
use super::protocol::{map_protocol, parse_pki, read_status_state, select_status, setup_payload};
use super::{
    InitializationCardState, InitializationError, InitializationPinKind, InitializationProgress,
    InitializationSession, State,
};

impl InitializationSession {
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

    pub(super) fn connect_locked(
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
}
