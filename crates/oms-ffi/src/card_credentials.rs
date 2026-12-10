//! Cross-family card PIN change & Keycard PUK unblock orchestration.
//!
//! Enforces zero-PIN first-tap probing across Satochip (`0.12` / `0.16`) and
//! Keycard (`4.0`), card-identity locking before credential bytes when the
//! protocol supports it, explicit first-use disclosure on unregistered Satochip
//! `0.12`, strict single-send semantics without retries on uncertain outcomes,
//! and Tier B pending-credential erasure without ending `:session`.

use std::fmt::Write as _;
use std::sync::{Arc, Mutex};

use oms_signer_api::CardChannel;
use oms_signer_keycard::{
    CardIssuer, CardPin, CardPresence, CardPuk, CardTrust, CredentialMutationError, KeycardError,
    SecureChannel, TrustAnchors, change_pin_once_if, identify, identify_presence,
    unblock_pin_once_if, verify_credential_setup_locked, verify_pin_locked_once,
};
use oms_signer_satochip::{
    CardProfile, ConfirmedCardIdentity, InitializationCardState, PinCardStatus,
    PinChangeAttemptError, PinChangeError, SatochipError, SatochipProbeOutcome, SecretPin,
    change_pin_first_use_v012, change_pin_locked, check_pin_status, probe_pin_status_open,
    verify_pin_once as verify_satochip_pin_once,
};
use zeroize::Zeroizing;

use crate::card_family::{keycard, satochip};
use crate::secret::CardCredentialSecrets;
use crate::{CardChannelAdapter, CardModel, SatochipRegistration, SessionError};

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum CardCredentialAction {
    ChangePin,
    UnblockPin,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum CardCredentialStep {
    WaitingForCard,
    CardReady,
    ConfirmFirstUseRisk,
    ReadyToSubmit,
    UnknownOutcome,
    Completed,
    Ended,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum KeycardIssuer {
    Production,
    Test,
    Other,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct CardPinRules {
    pub min_len: u8,
    pub max_len: u8,
    pub digits_only: bool,
    pub puk_len: Option<u8>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct CardCredentialProbe {
    pub model: CardModel,
    pub initialized: bool,
    pub seeded: bool,
    pub pin_blocked: bool,
    pub pin_tries_remaining: Option<u8>,
    pub puk_tries_remaining: Option<u8>,
    pub registered: bool,
    pub identity_public_key: Option<Vec<u8>>,
    pub identity_fingerprint: Option<String>,
    pub issuer: Option<KeycardIssuer>,
    pub supports_puk_unblock: bool,
    pub requires_first_use_risk_confirmation: bool,
    pub pin_rules: CardPinRules,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct CardCredentialOutcomeCheck {
    pub pin_blocked: bool,
    pub pin_tries_remaining: Option<u8>,
    pub puk_tries_remaining: Option<u8>,
    pub pin_verified: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct CardCredentialResult {
    pub model: CardModel,
    pub action: CardCredentialAction,
    pub identity_public_key: Option<Vec<u8>>,
    pub identity_fingerprint: Option<String>,
    pub pin_tries_remaining: Option<u8>,
    pub puk_tries_remaining: Option<u8>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct CardCredentialProgress {
    pub step: CardCredentialStep,
    pub probe: Option<CardCredentialProbe>,
    pub result: Option<CardCredentialResult>,
    pub mutation_rejected: bool,
    pub verify_attempted: bool,
}

struct SessionInner {
    step: CardCredentialStep,
    probe: Option<CardCredentialProbe>,
    locked_identity: Option<[u8; 33]>,
    first_use_risk_confirmed: bool,
    action: Option<CardCredentialAction>,
    secrets: CardCredentialSecrets,
    in_flight: Option<Arc<CardChannelAdapter>>,
    operation_seq: u64,
    mutation_action: Option<CardCredentialAction>,
    result: Option<CardCredentialResult>,
    mutation_rejected: bool,
    unknown_check_passed: bool,
    unknown_verify_used: bool,
}

#[derive(uniffi::Object)]
pub struct CardCredentialSession {
    registered_satochip: Vec<(CardProfile, [u8; 33])>,
    registered_keycard: Vec<[u8; 33]>,
    use_test_ca: bool,
    inner: Mutex<SessionInner>,
}

#[uniffi::export]
impl CardCredentialSession {
    /// Creates a cross-family PIN/PUK management session bound to a snapshot of the
    /// host's verified card registry. Fails closed on malformed public keys.
    #[uniffi::constructor]
    pub fn new(
        registered_satochip: Vec<SatochipRegistration>,
        registered_keycard: Vec<Vec<u8>>,
        use_test_ca: bool,
    ) -> Result<Arc<Self>, SessionError> {
        let registered_satochip = satochip::parse_registered_entries(registered_satochip)?;
        let registered_keycard =
            keycard::KeycardIdentityProbe::parse_registered_keys(&registered_keycard)?;
        Ok(Arc::new(Self {
            registered_satochip,
            registered_keycard,
            use_test_ca,
            inner: Mutex::new(SessionInner {
                step: CardCredentialStep::WaitingForCard,
                probe: None,
                locked_identity: None,
                first_use_risk_confirmed: false,
                action: None,
                secrets: CardCredentialSecrets::default(),
                in_flight: None,
                operation_seq: 0,
                mutation_action: None,
                result: None,
                mutation_rejected: false,
                unknown_check_passed: false,
                unknown_verify_used: false,
            }),
        }))
    }

    pub fn step(&self) -> CardCredentialStep {
        self.lock_inner().step
    }

    pub fn progress(&self) -> CardCredentialProgress {
        self.lock_inner().progress()
    }

    /// Zero-PIN first-tap cross-family probe identifying Satochip (`0.12` / `0.16`)
    /// or Keycard (`4.0`), reading remaining credential tries when initialized.
    pub fn probe_card(
        &self,
        channel: Arc<CardChannelAdapter>,
    ) -> Result<CardCredentialProbe, SessionError> {
        self.probe_card_impl(channel, None)
    }

    /// First-tap probe restricted to the applet family of the selected model.
    pub fn probe_card_for_model(
        &self,
        channel: Arc<CardChannelAdapter>,
        model: CardModel,
    ) -> Result<CardCredentialProbe, SessionError> {
        self.probe_card_impl(channel, Some(model))
    }

    fn probe_card_impl(
        &self,
        channel: Arc<CardChannelAdapter>,
        model: Option<CardModel>,
    ) -> Result<CardCredentialProbe, SessionError> {
        let op_seq = {
            let mut inner = self.lock_inner();
            if inner.step != CardCredentialStep::WaitingForCard || inner.in_flight.is_some() {
                return Err(reject_with_channel(
                    inner,
                    channel.as_ref(),
                    SessionError::InvalidState,
                ));
            }
            inner.operation_seq += 1;
            inner.in_flight = Some(channel.clone());
            inner.operation_seq
        };

        let result = self.probe_on_channel(&channel, model);
        let mut inner = self.finish_channel_op(op_seq, &channel)?;

        let (probe, locked_identity) = result?;
        let next_step = if probe.initialized
            && !probe.pin_blocked
            && probe.requires_first_use_risk_confirmation
        {
            CardCredentialStep::ConfirmFirstUseRisk
        } else {
            CardCredentialStep::CardReady
        };
        inner.probe = Some(probe.clone());
        inner.locked_identity = locked_identity;
        inner.first_use_risk_confirmed = false;
        inner.action = None;
        inner.mutation_action = None;
        inner.unknown_verify_used = false;
        inner.step = next_step;
        Ok(probe)
    }

    /// Confirms or rejects first-use PIN exposure risk on unregistered Satochip v0.12.
    pub fn confirm_first_use_risk(
        &self,
        accepted: bool,
    ) -> Result<CardCredentialStep, SessionError> {
        let mut inner = self.lock_inner();
        if inner.step != CardCredentialStep::ConfirmFirstUseRisk {
            return Err(SessionError::InvalidState);
        }
        if accepted {
            inner.first_use_risk_confirmed = true;
            inner.step = CardCredentialStep::CardReady;
        } else {
            inner.secrets.clear();
            inner.action = None;
            inner.step = CardCredentialStep::Ended;
        }
        Ok(inner.step)
    }

    pub fn has_staged_credentials(&self) -> bool {
        let inner = self.lock_inner();
        inner.secrets.has_staged() || inner.step == CardCredentialStep::ReadyToSubmit
    }

    /// Validates and stages `old_pin` in Rust `Zeroizing` memory immediately after keyboard entry.
    pub fn stage_old_pin(&self, old_pin: Vec<u8>) -> Result<(), SessionError> {
        let old_pin = Zeroizing::new(old_pin);
        let mut inner = self.lock_inner();
        if inner.in_flight.is_some() {
            return Err(SessionError::InvalidState);
        }
        let Some(probe) = inner.probe.as_ref() else {
            return Err(SessionError::InvalidState);
        };
        match inner.step {
            CardCredentialStep::ConfirmFirstUseRisk => {
                return Err(SessionError::CardFirstUseRiskNotConfirmed);
            }
            CardCredentialStep::CardReady => {}
            CardCredentialStep::Ended => return Err(SessionError::SessionEnded),
            _ => return Err(SessionError::InvalidState),
        }
        if !probe.initialized {
            return Err(SessionError::CardUninitialized);
        }
        if probe.pin_blocked {
            return Err(SessionError::CardPinBlocked);
        }
        if probe.requires_first_use_risk_confirmation && !inner.first_use_risk_confirmed {
            return Err(SessionError::CardFirstUseRiskNotConfirmed);
        }
        validate_pin_format(probe.model, old_pin.as_slice())?;
        inner.secrets.clear();
        inner.secrets.old_pin = Some(old_pin);
        inner.action = Some(CardCredentialAction::ChangePin);
        Ok(())
    }

    /// Validates and stages 12-digit Keycard `puk` in Rust `Zeroizing` memory immediately after entry.
    pub fn stage_puk(&self, puk: Vec<u8>) -> Result<(), SessionError> {
        let puk = Zeroizing::new(puk);
        let mut inner = self.lock_inner();
        if inner.in_flight.is_some() {
            return Err(SessionError::InvalidState);
        }
        let Some(probe) = inner.probe.as_ref() else {
            return Err(SessionError::InvalidState);
        };
        match inner.step {
            CardCredentialStep::CardReady => {}
            CardCredentialStep::Ended => return Err(SessionError::SessionEnded),
            _ => return Err(SessionError::InvalidState),
        }
        if probe.model != CardModel::Keycard4 {
            return Err(SessionError::CardUnsupportedVersion);
        }
        if !probe.initialized {
            return Err(SessionError::CardUninitialized);
        }
        if !probe.pin_blocked {
            return Err(SessionError::CardPinNotBlocked);
        }
        if probe.puk_tries_remaining == Some(0) {
            return Err(SessionError::CardPukBlocked);
        }
        let _ = CardPuk::new(puk.as_slice()).map_err(|_| SessionError::CardInvalidPuk)?;
        inner.secrets.clear();
        inner.secrets.puk = Some(puk);
        inner.action = Some(CardCredentialAction::UnblockPin);
        Ok(())
    }

    /// Validates and stages `new_pin` against the already-staged `old_pin` or `puk` in constant time.
    pub fn stage_new_pin(&self, new_pin: Vec<u8>) -> Result<(), SessionError> {
        let new_pin = Zeroizing::new(new_pin);
        let mut inner = self.lock_inner();
        if inner.in_flight.is_some() {
            return Err(SessionError::InvalidState);
        }
        let Some(model) = inner.probe.as_ref().map(|p| p.model) else {
            return Err(SessionError::InvalidState);
        };
        match inner.step {
            CardCredentialStep::CardReady => {}
            CardCredentialStep::Ended => return Err(SessionError::SessionEnded),
            _ => return Err(SessionError::InvalidState),
        }
        validate_pin_format(model, new_pin.as_slice())?;
        match inner.action {
            Some(CardCredentialAction::ChangePin) => {
                let Some(old_pin) = inner.secrets.old_pin.as_ref() else {
                    return Err(SessionError::InvalidState);
                };
                if ct_eq(old_pin.as_slice(), new_pin.as_slice()) {
                    return Err(SessionError::CardSamePin);
                }
            }
            Some(CardCredentialAction::UnblockPin) => {
                let Some(puk) = inner.secrets.puk.as_ref() else {
                    return Err(SessionError::InvalidState);
                };
                let parsed_puk =
                    CardPuk::new(puk.as_slice()).map_err(|_| SessionError::CardInvalidPuk)?;
                let parsed_new =
                    CardPin::new(new_pin.as_slice()).map_err(|_| SessionError::InvalidPin)?;
                if parsed_puk.matches_duress_prefix(&parsed_new) {
                    return Err(SessionError::CardPinMatchesDuressDefault);
                }
            }
            None => return Err(SessionError::InvalidState),
        }
        inner.secrets.clear_new_pin();
        inner.secrets.new_pin = Some(new_pin);
        Ok(())
    }

    /// Compares `confirm_new_pin` against the staged `new_pin` in constant time and transitions to
    /// `ReadyToSubmit`. On mismatch, wipes only the staged `new_pin` while preserving `old_pin`/`puk`.
    pub fn confirm_new_pin(
        &self,
        confirm_new_pin: Vec<u8>,
    ) -> Result<CardCredentialStep, SessionError> {
        let confirm_new_pin = Zeroizing::new(confirm_new_pin);
        let mut inner = self.lock_inner();
        if inner.in_flight.is_some() {
            return Err(SessionError::InvalidState);
        }
        let Some(model) = inner.probe.as_ref().map(|p| p.model) else {
            return Err(SessionError::InvalidState);
        };
        match inner.step {
            CardCredentialStep::CardReady => {}
            CardCredentialStep::Ended => return Err(SessionError::SessionEnded),
            _ => return Err(SessionError::InvalidState),
        }
        let has_first_factor = match inner.action {
            Some(CardCredentialAction::ChangePin) => inner.secrets.old_pin.is_some(),
            Some(CardCredentialAction::UnblockPin) => inner.secrets.puk.is_some(),
            None => false,
        };
        if !has_first_factor {
            return Err(SessionError::InvalidState);
        }
        let Some(staged_new) = inner.secrets.new_pin.as_ref() else {
            return Err(SessionError::InvalidState);
        };
        validate_pin_format(model, confirm_new_pin.as_slice())?;
        if !ct_eq(staged_new.as_slice(), confirm_new_pin.as_slice()) {
            inner.secrets.clear_new_pin();
            return Err(SessionError::CardPinRejected);
        }
        inner.mutation_rejected = false;
        inner.step = CardCredentialStep::ReadyToSubmit;
        Ok(inner.step)
    }

    /// Dispatches the prepared credential change/unblock APDU once on Tap 2.
    /// Pending secrets are always wiped immediately regardless of outcome, and an
    /// uncertain outcome transitions into `UnknownOutcome` (forbidding retries).
    pub fn submit_on_card(
        &self,
        channel: Arc<CardChannelAdapter>,
    ) -> Result<CardCredentialResult, SessionError> {
        let (
            op_seq,
            model,
            action,
            locked_identity,
            first_use_risk_confirmed,
            mut old_pin,
            mut puk,
            mut new_pin,
        ) = {
            let mut inner = self.lock_inner();
            if inner.step != CardCredentialStep::ReadyToSubmit || inner.in_flight.is_some() {
                return Err(reject_with_channel(
                    inner,
                    channel.as_ref(),
                    SessionError::InvalidState,
                ));
            }
            let Some(model) = inner.probe.as_ref().map(|p| p.model) else {
                return Err(reject_with_channel(
                    inner,
                    channel.as_ref(),
                    SessionError::InvalidState,
                ));
            };
            let Some(action) = inner.action.take() else {
                return Err(reject_with_channel(
                    inner,
                    channel.as_ref(),
                    SessionError::InvalidState,
                ));
            };
            let old_pin = inner.secrets.old_pin.take();
            let puk = inner.secrets.puk.take();
            let new_pin = inner.secrets.new_pin.take();
            inner.secrets.clear();
            inner.operation_seq += 1;
            inner.in_flight = Some(channel.clone());
            (
                inner.operation_seq,
                model,
                action,
                inner.locked_identity,
                inner.first_use_risk_confirmed,
                old_pin,
                puk,
                new_pin,
            )
        };

        let outcome = self.execute_submit(
            &channel,
            op_seq,
            model,
            action,
            locked_identity,
            first_use_risk_confirmed,
            old_pin.take(),
            puk.take(),
            new_pin.take(),
        );
        let mut inner = self.finish_channel_op(op_seq, &channel)?;

        match outcome {
            Ok(()) => Ok(inner.complete(action)),
            Err(SubmitFailure::Uncertain) => {
                inner.step = CardCredentialStep::UnknownOutcome;
                Err(SessionError::CardPinChangeOutcomeUnknown)
            }
            Err(SubmitFailure::Definite(error)) => {
                inner.mutation_rejected =
                    inner.mutation_action.take().is_some() || is_card_credential_rejection(&error);
                apply_definite_error_to_probe(inner.probe.as_mut(), &error);
                inner.step = CardCredentialStep::CardReady;
                Err(error)
            }
        }
    }

    /// Read-only status and identity check after `UnknownOutcome`. Sends zero credentials.
    pub fn check_unknown_outcome_status(
        &self,
        channel: Arc<CardChannelAdapter>,
    ) -> Result<CardCredentialOutcomeCheck, SessionError> {
        let (op_seq, model, locked_identity) = {
            let mut inner = self.lock_inner();
            if inner.step != CardCredentialStep::UnknownOutcome || inner.in_flight.is_some() {
                return Err(reject_with_channel(
                    inner,
                    channel.as_ref(),
                    SessionError::InvalidState,
                ));
            }
            let (Some(model), Some(locked_identity)) =
                (inner.probe.as_ref().map(|p| p.model), inner.locked_identity)
            else {
                return Err(reject_with_channel(
                    inner,
                    channel.as_ref(),
                    SessionError::InvalidState,
                ));
            };
            inner.unknown_check_passed = false;
            inner.operation_seq += 1;
            inner.in_flight = Some(channel.clone());
            (inner.operation_seq, model, locked_identity)
        };

        let result = self.read_status_on_channel(&channel, model, locked_identity);
        let mut inner = self.finish_channel_op(op_seq, &channel)?;

        let check = result?;
        inner.unknown_check_passed =
            !check.pin_blocked && check.pin_tries_remaining.is_some_and(|tries| tries > 0);
        if let Some(probe) = inner.probe.as_mut() {
            probe.pin_blocked = check.pin_blocked;
            probe.pin_tries_remaining = check.pin_tries_remaining;
            if check.puk_tries_remaining.is_some() {
                probe.puk_tries_remaining = check.puk_tries_remaining;
            }
            probe.supports_puk_unblock = model == CardModel::Keycard4 && check.pin_blocked;
        }
        Ok(check)
    }

    /// Stages the candidate new PIN in Rust `Zeroizing` memory prior to the single verify tap.
    pub fn stage_verify_new_pin(&self, candidate_pin: Vec<u8>) -> Result<(), SessionError> {
        let candidate_pin = Zeroizing::new(candidate_pin);
        let mut inner = self.lock_inner();
        if inner.step != CardCredentialStep::UnknownOutcome
            || inner.in_flight.is_some()
            || !inner.unknown_check_passed
            || inner.unknown_verify_used
        {
            return Err(SessionError::InvalidState);
        }
        let Some(model) = inner.probe.as_ref().map(|p| p.model) else {
            return Err(SessionError::InvalidState);
        };
        if inner.locked_identity.is_none() || inner.mutation_action.is_none() {
            return Err(SessionError::InvalidState);
        }
        validate_pin_format(model, candidate_pin.as_slice())?;
        inner.secrets.verify_pin = Some(candidate_pin);
        Ok(())
    }

    /// Single-use verification of the staged new PIN after `UnknownOutcome`. Only one attempt
    /// is permitted in `UnknownOutcome` to prevent using this entry as a PIN oracle.
    pub fn verify_staged_new_pin_once(
        &self,
        channel: Arc<CardChannelAdapter>,
    ) -> Result<CardCredentialOutcomeCheck, SessionError> {
        let (op_seq, model, locked_identity, action, candidate_pin) = {
            let mut inner = self.lock_inner();
            if inner.step != CardCredentialStep::UnknownOutcome
                || inner.in_flight.is_some()
                || !inner.unknown_check_passed
                || inner.unknown_verify_used
            {
                return Err(reject_with_channel(
                    inner,
                    channel.as_ref(),
                    SessionError::InvalidState,
                ));
            }
            let (Some(model), Some(action), Some(candidate_pin)) = (
                inner.probe.as_ref().map(|p| p.model),
                inner.mutation_action,
                inner.secrets.verify_pin.take(),
            ) else {
                return Err(reject_with_channel(
                    inner,
                    channel.as_ref(),
                    SessionError::InvalidState,
                ));
            };
            inner.unknown_verify_used = true;
            inner.operation_seq += 1;
            inner.in_flight = Some(channel.clone());
            (
                inner.operation_seq,
                model,
                inner.locked_identity,
                action,
                candidate_pin,
            )
        };

        let result =
            self.verify_candidate_on_channel(&channel, model, locked_identity, candidate_pin);
        let mut inner = self.finish_channel_op(op_seq, &channel)?;

        match result {
            Ok(()) => {
                let result = inner.complete(action);
                Ok(CardCredentialOutcomeCheck {
                    pin_blocked: false,
                    pin_tries_remaining: result.pin_tries_remaining,
                    puk_tries_remaining: result.puk_tries_remaining,
                    pin_verified: true,
                })
            }
            Err(error) => {
                apply_definite_error_to_probe(inner.probe.as_mut(), &error);
                Err(error)
            }
        }
    }

    /// Clears credentials without discarding the result of a possible card write.
    pub fn clear_pending_credentials(&self) -> CardCredentialProgress {
        let (active, progress) = {
            let mut inner = self.lock_inner();
            inner.secrets.clear();
            inner.action = None;
            if inner.step == CardCredentialStep::ReadyToSubmit {
                inner.step = if inner.mutation_action.is_some() {
                    CardCredentialStep::UnknownOutcome
                } else {
                    CardCredentialStep::CardReady
                };
            }
            inner.operation_seq += 1;
            (inner.in_flight.take(), inner.progress())
        };
        if let Some(channel) = active {
            CardChannel::close(channel.as_ref());
        }
        progress
    }

    /// Ends the session permanently, wiping secrets and closing any open channel.
    pub fn cancel(&self) {
        let active = {
            let mut inner = self.lock_inner();
            inner.secrets.clear();
            inner.action = None;
            inner.mutation_action = None;
            inner.result = None;
            inner.step = CardCredentialStep::Ended;
            inner.operation_seq += 1;
            inner.in_flight.take()
        };
        if let Some(channel) = active {
            CardChannel::close(channel.as_ref());
        }
    }
}

impl Drop for CardCredentialSession {
    fn drop(&mut self) {
        if let Ok(mut inner) = self.inner.lock() {
            inner.secrets.clear();
            if let Some(channel) = inner.in_flight.take() {
                CardChannel::close(channel.as_ref());
            }
        }
    }
}

enum SubmitFailure {
    Uncertain,
    Definite(SessionError),
}

impl SessionInner {
    fn progress(&self) -> CardCredentialProgress {
        CardCredentialProgress {
            step: self.step,
            probe: self.probe.clone(),
            result: self.result.clone(),
            mutation_rejected: self.mutation_rejected,
            verify_attempted: self.unknown_verify_used,
        }
    }

    fn complete(&mut self, action: CardCredentialAction) -> CardCredentialResult {
        let probe = self.probe.as_mut().expect("probe present");
        apply_completed_probe_state(
            probe,
            probe.model,
            action == CardCredentialAction::UnblockPin,
        );
        let result = CardCredentialResult {
            model: probe.model,
            action,
            identity_public_key: probe.identity_public_key.clone(),
            identity_fingerprint: probe.identity_fingerprint.clone(),
            pin_tries_remaining: probe.pin_tries_remaining,
            puk_tries_remaining: probe.puk_tries_remaining,
        };
        self.step = CardCredentialStep::Completed;
        self.mutation_action = None;
        self.result = Some(result.clone());
        result
    }
}

impl CardCredentialSession {
    fn lock_inner(&self) -> std::sync::MutexGuard<'_, SessionInner> {
        self.inner.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn finish_channel_op(
        &self,
        op_seq: u64,
        channel: &Arc<CardChannelAdapter>,
    ) -> Result<std::sync::MutexGuard<'_, SessionInner>, SessionError> {
        CardChannel::close(channel.as_ref());
        let mut inner = self.lock_inner();
        let still_active = inner.operation_seq == op_seq
            && inner
                .in_flight
                .as_ref()
                .is_some_and(|active| Arc::ptr_eq(active, channel));
        if still_active {
            inner.in_flight = None;
        }
        if !still_active || inner.step == CardCredentialStep::Ended {
            return Err(SessionError::SessionEnded);
        }
        Ok(inner)
    }

    fn keycard_anchors(&self) -> TrustAnchors {
        if self.use_test_ca {
            TrustAnchors::test_cards_only()
        } else {
            TrustAnchors::default()
        }
    }

    fn mark_mutation(
        &self,
        op_seq: u64,
        channel: &Arc<CardChannelAdapter>,
        action: CardCredentialAction,
        verified_key: [u8; 33],
    ) -> bool {
        let mut inner = self.lock_inner();
        if inner.step != CardCredentialStep::ReadyToSubmit
            || inner.mutation_action.is_some()
            || inner.operation_seq != op_seq
            || !inner
                .in_flight
                .as_ref()
                .is_some_and(|active| Arc::ptr_eq(active, channel))
        {
            return false;
        }
        bind_identity_to_inner(&mut inner, verified_key);
        inner.mutation_action = Some(action);
        true
    }

    fn probe_on_channel(
        &self,
        channel: &Arc<CardChannelAdapter>,
        model: Option<CardModel>,
    ) -> Result<(CardCredentialProbe, Option<[u8; 33]>), SessionError> {
        if model == Some(CardModel::Keycard4) {
            return self.probe_keycard_on_open_channel(channel);
        }
        match probe_pin_status_open(channel.as_ref(), &self.registered_satochip) {
            Ok(status) => Ok(probe_from_satochip(status)),
            Err(PinChangeError::Satochip(SatochipError::AppletUnavailable)) if model.is_none() => {
                self.probe_keycard_on_open_channel(channel)
            }
            Err(error) => Err(map_satochip_pin_error(error)),
        }
    }

    fn probe_keycard_on_open_channel(
        &self,
        channel: &Arc<CardChannelAdapter>,
    ) -> Result<(CardCredentialProbe, Option<[u8; 33]>), SessionError> {
        let anchors = self.keycard_anchors();
        match identify_presence(channel.as_ref(), &anchors).map_err(keycard::map_error)? {
            CardPresence::NoIdentity => Ok((
                CardCredentialProbe {
                    model: CardModel::Keycard4,
                    initialized: false,
                    seeded: false,
                    pin_blocked: false,
                    pin_tries_remaining: None,
                    puk_tries_remaining: None,
                    registered: false,
                    identity_public_key: None,
                    identity_fingerprint: None,
                    issuer: None,
                    supports_puk_unblock: false,
                    requires_first_use_risk_confirmation: false,
                    pin_rules: keycard_pin_rules(),
                },
                None,
            )),
            CardPresence::Identified(identification) => {
                let identity_pk = *identification.identity().identity_public_key();
                let trust = CardTrust::new(&anchors, &self.registered_keycard);
                if !trust.allows(identification.identity()) {
                    return Err(keycard::map_error(KeycardError::UntrustedCard));
                }
                let registered = self.registered_keycard.contains(&identity_pk);
                let issuer = Some(map_issuer(identification.identity().issuer()));
                let initialized = identification.application().initialized();
                let mut seeded = identification.application().key_uid().is_some();

                let (pin_tries, puk_tries, pin_blocked) = if initialized {
                    // The certificate check leaves IdentApplet selected on this channel.
                    let selected =
                        identify(channel.as_ref(), &anchors).map_err(keycard::map_error)?;
                    if selected.identity() != identification.identity() {
                        return Err(keycard::map_error(KeycardError::IdentityMismatch));
                    }
                    let mut sc = SecureChannel::open(channel.clone(), &selected)
                        .map_err(keycard::map_error)?;
                    let status = sc.read_status().map_err(keycard::map_error)?;
                    seeded = seeded || status.keys_initialized();
                    (
                        Some(status.pin_tries()),
                        Some(status.puk_tries()),
                        status.pin_tries() == 0,
                    )
                } else {
                    (None, None, false)
                };

                Ok((
                    CardCredentialProbe {
                        model: CardModel::Keycard4,
                        initialized,
                        seeded,
                        pin_blocked,
                        pin_tries_remaining: pin_tries,
                        puk_tries_remaining: puk_tries,
                        registered,
                        identity_public_key: Some(identity_pk.to_vec()),
                        identity_fingerprint: Some(format_identity_fingerprint(&identity_pk)),
                        issuer,
                        supports_puk_unblock: initialized && pin_blocked,
                        requires_first_use_risk_confirmation: false,
                        pin_rules: keycard_pin_rules(),
                    },
                    Some(identity_pk),
                ))
            }
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn execute_submit(
        &self,
        channel: &Arc<CardChannelAdapter>,
        op_seq: u64,
        model: CardModel,
        action: CardCredentialAction,
        locked_identity: Option<[u8; 33]>,
        first_use_risk_confirmed: bool,
        old_pin: Option<Zeroizing<Vec<u8>>>,
        puk: Option<Zeroizing<Vec<u8>>>,
        new_pin: Option<Zeroizing<Vec<u8>>>,
    ) -> Result<(), SubmitFailure> {
        let Some(new_pin) = new_pin else {
            return Err(SubmitFailure::Definite(SessionError::InvalidState));
        };
        match (model, action) {
            (
                CardModel::SatochipV0_12 | CardModel::SatochipV0_16,
                CardCredentialAction::ChangePin,
            ) => {
                let Some(old_pin) = old_pin else {
                    return Err(SubmitFailure::Definite(SessionError::InvalidState));
                };
                let old_secret = SecretPin::new(old_pin.to_vec())
                    .map_err(|_| SubmitFailure::Definite(SessionError::InvalidPin))?;
                let new_secret = SecretPin::new(new_pin.to_vec())
                    .map_err(|_| SubmitFailure::Definite(SessionError::InvalidPin))?;
                if let Some(key) = locked_identity {
                    let profile = satochip::backend_profile(model)
                        .map_err(|e| SubmitFailure::Definite(satochip::map_card_error(e)))?;
                    let identity =
                        ConfirmedCardIdentity::from_trusted_authentikey_for_profile(&key, profile)
                            .map_err(|e| SubmitFailure::Definite(satochip::map_card_error(e)))?;
                    change_pin_locked(channel.as_ref(), &identity, old_secret, new_secret, |key| {
                        self.mark_mutation(op_seq, channel, action, key)
                    })
                    .map_err(map_satochip_attempt_error)
                } else if model == CardModel::SatochipV0_12 {
                    change_pin_first_use_v012(
                        channel.as_ref(),
                        old_secret,
                        new_secret,
                        first_use_risk_confirmed,
                        |key| self.mark_mutation(op_seq, channel, action, key),
                    )
                    .map(|_| ())
                    .map_err(map_satochip_attempt_error)
                } else {
                    Err(SubmitFailure::Definite(SessionError::InvalidCardIdentity))
                }
            }
            (CardModel::Keycard4, CardCredentialAction::ChangePin) => {
                let Some(old_pin) = old_pin else {
                    return Err(SubmitFailure::Definite(SessionError::InvalidState));
                };
                let Some(expected_key) = locked_identity else {
                    return Err(SubmitFailure::Definite(SessionError::InvalidCardIdentity));
                };
                let old_card_pin = CardPin::new(old_pin.as_slice())
                    .map_err(|_| SubmitFailure::Definite(SessionError::InvalidPin))?;
                let new_card_pin = CardPin::new(new_pin.as_slice())
                    .map_err(|_| SubmitFailure::Definite(SessionError::InvalidPin))?;
                let anchors = self.keycard_anchors();
                let trust = CardTrust::new(&anchors, &self.registered_keycard);
                change_pin_once_if(
                    channel.clone(),
                    &trust,
                    Some(&expected_key),
                    &old_card_pin,
                    &new_card_pin,
                    || self.mark_mutation(op_seq, channel, action, expected_key),
                )
                .map_err(map_keycard_mutation_error)
            }
            (CardModel::Keycard4, CardCredentialAction::UnblockPin) => {
                let Some(puk) = puk else {
                    return Err(SubmitFailure::Definite(SessionError::InvalidState));
                };
                let Some(expected_key) = locked_identity else {
                    return Err(SubmitFailure::Definite(SessionError::InvalidCardIdentity));
                };
                let parsed_puk = CardPuk::new(puk.as_slice())
                    .map_err(|_| SubmitFailure::Definite(SessionError::CardInvalidPuk))?;
                let new_card_pin = CardPin::new(new_pin.as_slice())
                    .map_err(|_| SubmitFailure::Definite(SessionError::InvalidPin))?;
                let anchors = self.keycard_anchors();
                let trust = CardTrust::new(&anchors, &self.registered_keycard);
                unblock_pin_once_if(
                    channel.clone(),
                    &trust,
                    Some(&expected_key),
                    &parsed_puk,
                    &new_card_pin,
                    || self.mark_mutation(op_seq, channel, action, expected_key),
                )
                .map_err(map_keycard_mutation_error)
            }
            _ => Err(SubmitFailure::Definite(
                SessionError::CardUnsupportedVersion,
            )),
        }
    }

    fn read_status_on_channel(
        &self,
        channel: &Arc<CardChannelAdapter>,
        model: CardModel,
        locked_identity: [u8; 33],
    ) -> Result<CardCredentialOutcomeCheck, SessionError> {
        match model {
            CardModel::SatochipV0_12 | CardModel::SatochipV0_16 => {
                let profile = satochip::backend_profile(model).map_err(satochip::map_card_error)?;
                let status = check_pin_status(channel.as_ref(), profile, Some(&locked_identity))
                    .map_err(map_satochip_pin_error)?;
                Ok(CardCredentialOutcomeCheck {
                    pin_blocked: status.pin_blocked,
                    pin_tries_remaining: Some(status.pin_tries_remaining),
                    puk_tries_remaining: None,
                    pin_verified: false,
                })
            }
            CardModel::Keycard4 => {
                let anchors = self.keycard_anchors();
                let trust = CardTrust::new(&anchors, &self.registered_keycard);
                let status =
                    verify_credential_setup_locked(channel.clone(), &trust, Some(&locked_identity))
                        .map_err(map_keycard_error)?;
                Ok(CardCredentialOutcomeCheck {
                    pin_blocked: status.initialized && status.pin_tries == 0,
                    pin_tries_remaining: status.initialized.then_some(status.pin_tries),
                    puk_tries_remaining: status.initialized.then_some(status.puk_tries),
                    pin_verified: false,
                })
            }
        }
    }

    fn verify_candidate_on_channel(
        &self,
        channel: &Arc<CardChannelAdapter>,
        model: CardModel,
        locked_identity: Option<[u8; 33]>,
        candidate_pin: Zeroizing<Vec<u8>>,
    ) -> Result<(), SessionError> {
        let Some(expected_key) = locked_identity else {
            return Err(SessionError::InvalidCardIdentity);
        };
        match model {
            CardModel::SatochipV0_12 | CardModel::SatochipV0_16 => {
                let profile = satochip::backend_profile(model).map_err(satochip::map_card_error)?;
                let identity = ConfirmedCardIdentity::from_trusted_authentikey_for_profile(
                    &expected_key,
                    profile,
                )
                .map_err(satochip::map_card_error)?;
                let pin =
                    SecretPin::new(candidate_pin.to_vec()).map_err(|_| SessionError::InvalidPin)?;
                verify_satochip_pin_once(channel.as_ref(), &identity, pin)
                    .map_err(map_satochip_pin_error)
            }
            CardModel::Keycard4 => {
                let pin =
                    CardPin::new(candidate_pin.as_slice()).map_err(|_| SessionError::InvalidPin)?;
                let anchors = self.keycard_anchors();
                let trust = CardTrust::new(&anchors, &self.registered_keycard);
                verify_pin_locked_once(channel.clone(), &trust, Some(&expected_key), &pin)
                    .map_err(map_keycard_error)
            }
        }
    }
}

fn reject_with_channel(
    inner: std::sync::MutexGuard<'_, SessionInner>,
    channel: &CardChannelAdapter,
    error: SessionError,
) -> SessionError {
    drop(inner);
    CardChannel::close(channel);
    error
}

fn bind_identity_to_inner(inner: &mut SessionInner, key: [u8; 33]) {
    inner.locked_identity = Some(key);
    if let Some(probe) = inner.probe.as_mut() {
        probe.identity_public_key = Some(key.to_vec());
        probe.identity_fingerprint = Some(format_identity_fingerprint(&key));
    }
}

fn apply_completed_probe_state(
    probe: &mut CardCredentialProbe,
    model: CardModel,
    was_unblock: bool,
) {
    if model == CardModel::Keycard4 {
        probe.pin_tries_remaining = Some(3);
        probe.pin_blocked = false;
        probe.supports_puk_unblock = false;
        if was_unblock {
            probe.puk_tries_remaining = Some(5);
        }
    } else {
        probe.pin_blocked = false;
    }
}

fn satochip_pin_rules() -> CardPinRules {
    CardPinRules {
        min_len: 4,
        max_len: 16,
        digits_only: false,
        puk_len: None,
    }
}

fn keycard_pin_rules() -> CardPinRules {
    CardPinRules {
        min_len: 6,
        max_len: 6,
        digits_only: true,
        puk_len: Some(12),
    }
}

fn probe_from_satochip(status: PinCardStatus) -> (CardCredentialProbe, Option<[u8; 33]>) {
    let model = satochip::model_from_profile(status.profile);
    let initialized = status.initialization_state != InitializationCardState::NeedsSetup;
    let seeded = status.initialization_state == InitializationCardState::Seeded;
    let (registered, key, requires_risk) = match status.identity {
        Some(SatochipProbeOutcome::Matched { authentikey, .. }) => (true, Some(authentikey), false),
        Some(SatochipProbeOutcome::UnregisteredV0_16 { authentikey }) => {
            (false, Some(authentikey), false)
        }
        Some(SatochipProbeOutcome::UnregisteredV0_12) => (false, None, true),
        None => (false, None, false),
    };
    (
        CardCredentialProbe {
            model,
            initialized,
            seeded,
            pin_blocked: status.pin_blocked,
            pin_tries_remaining: initialized.then_some(status.pin_tries_remaining),
            puk_tries_remaining: None,
            registered,
            identity_public_key: key.map(|k| k.to_vec()),
            identity_fingerprint: key.map(|k| format_identity_fingerprint(&k)),
            issuer: None,
            supports_puk_unblock: false,
            requires_first_use_risk_confirmation: requires_risk,
            pin_rules: satochip_pin_rules(),
        },
        key,
    )
}

fn validate_pin_format(model: CardModel, pin: &[u8]) -> Result<(), SessionError> {
    match model {
        CardModel::SatochipV0_12 | CardModel::SatochipV0_16 => {
            let _ = SecretPin::new(pin.to_vec()).map_err(|_| SessionError::InvalidPin)?;
        }
        CardModel::Keycard4 => {
            let _ = CardPin::new(pin).map_err(|_| SessionError::InvalidPin)?;
        }
    }
    Ok(())
}

fn ct_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

fn map_issuer(issuer: CardIssuer) -> KeycardIssuer {
    match issuer {
        CardIssuer::Production => KeycardIssuer::Production,
        CardIssuer::Test => KeycardIssuer::Test,
        CardIssuer::Other => KeycardIssuer::Other,
    }
}

fn format_identity_fingerprint(key: &[u8; 33]) -> String {
    let mut out = String::with_capacity(17);
    for byte in &key[..4] {
        let _ = write!(out, "{byte:02X}");
    }
    out.push('…');
    for byte in &key[29..] {
        let _ = write!(out, "{byte:02X}");
    }
    out
}

fn is_card_credential_rejection(error: &SessionError) -> bool {
    matches!(
        error,
        SessionError::CardWrongPin { .. }
            | SessionError::CardPinBlocked
            | SessionError::CardPinRejected
            | SessionError::CardWrongPuk { .. }
            | SessionError::CardPukBlocked
    )
}

fn apply_definite_error_to_probe(probe: Option<&mut CardCredentialProbe>, error: &SessionError) {
    let Some(probe) = probe else {
        return;
    };
    match error {
        SessionError::CardWrongPin { remaining } => {
            probe.pin_tries_remaining = Some(*remaining);
            if *remaining == 0 {
                probe.pin_blocked = true;
                probe.supports_puk_unblock = probe.model == CardModel::Keycard4;
            }
        }
        SessionError::CardPinBlocked => {
            probe.pin_tries_remaining = Some(0);
            probe.pin_blocked = true;
            probe.supports_puk_unblock = probe.model == CardModel::Keycard4;
        }
        SessionError::CardWrongPuk { remaining } => {
            probe.puk_tries_remaining = Some(*remaining);
        }
        SessionError::CardPukBlocked => {
            probe.puk_tries_remaining = Some(0);
        }
        SessionError::CardPinNotBlocked => {
            probe.pin_blocked = false;
            probe.supports_puk_unblock = false;
        }
        _ => {}
    }
}

fn map_satochip_pin_error(error: PinChangeError) -> SessionError {
    match error {
        PinChangeError::SamePin => SessionError::CardSamePin,
        PinChangeError::WrongPin {
            remaining: Some(rem),
        } => SessionError::CardWrongPin { remaining: rem },
        PinChangeError::WrongPin { remaining: None } => SessionError::CardPinRejected,
        PinChangeError::PinBlocked => SessionError::CardPinBlocked,
        PinChangeError::Uninitialized => SessionError::CardUninitialized,
        PinChangeError::FirstUseRiskNotConfirmed | PinChangeError::IdentityVerificationRequired => {
            SessionError::CardFirstUseRiskNotConfirmed
        }
        PinChangeError::Satochip(SatochipError::InvalidPinLength) => SessionError::InvalidPin,
        PinChangeError::Satochip(inner) => satochip::map_card_error(inner),
    }
}

fn map_satochip_attempt_error(error: PinChangeAttemptError) -> SubmitFailure {
    if error.uncertain_outcome {
        SubmitFailure::Uncertain
    } else {
        SubmitFailure::Definite(map_satochip_pin_error(error.error))
    }
}

fn map_keycard_error(error: KeycardError) -> SessionError {
    match error {
        KeycardError::WrongPin { remaining } => SessionError::CardWrongPin { remaining },
        KeycardError::WrongPuk { remaining } => SessionError::CardWrongPuk { remaining },
        KeycardError::PukBlocked => SessionError::CardPukBlocked,
        KeycardError::PinNotBlocked => SessionError::CardPinNotBlocked,
        KeycardError::PinMatchesDuressDefault => SessionError::CardPinMatchesDuressDefault,
        KeycardError::SamePin => SessionError::CardSamePin,
        KeycardError::InvalidPuk => SessionError::CardInvalidPuk,
        KeycardError::NotInitialized => SessionError::CardUninitialized,
        other => keycard::map_error(other),
    }
}

fn map_keycard_mutation_error(error: CredentialMutationError) -> SubmitFailure {
    if error.uncertain_outcome {
        SubmitFailure::Uncertain
    } else {
        SubmitFailure::Definite(map_keycard_error(error.error))
    }
}
