use std::sync::Arc;

use oms_signer_api::CardChannel;
use zeroize::Zeroizing;

use crate::apdu::{self, CommandApdu};
use crate::random::SystemRandom;
use crate::secret::{CardRandom, InitializationSecrets};
use crate::{CardProfile, ProtocolError, RandomSource, SecretPin};

use super::lifecycle::{ENDED, RANDOM_TAKEN, Tap, lock};
use super::protocol::{is_communication_error, map_protocol, parse_pki_challenge_response};
use super::{
    CardRandomAvailability, InitializationError, InitializationProgress, InitializationSession,
    State,
};

impl InitializationSession {
    /// Clear the idle setup PIN while retaining verified public card identity.
    pub fn clear_completed_setup_pin(&self) -> Result<(), InitializationError> {
        let state = self.lock_state()?;
        self.require_active()?;
        if self.expected.is_some()
            || state.identity.is_none()
            || state.progress != InitializationProgress::Completed
        {
            return Err(InitializationError::NotReady);
        }
        lock(&self.secrets).take();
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
            if lock(&self.secrets).is_none() {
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
        // Failed is also the retry marker before the first tap has produced a result.
        if state.random_availability == Some(CardRandomAvailability::Failed)
            && state.random_failure.is_none()
        {
            return Err(InitializationError::NotReady);
        }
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
}
