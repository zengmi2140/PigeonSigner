//! Satochip v0.12 and v0.16 PIN management (`CHANGE_PIN` 0x44, read-only status
//! inspection, and single-use PIN verification).

use oms_signer_api::CardChannel;

use crate::{
    CardProfile, ConfirmedCardIdentity, InitializationCardState, ProtocolError, RandomSource,
    SatochipError, SatochipProbeOutcome, SecretBuffer, SecretPin,
    apdu::{self, CommandApdu},
    profile::CardStatus,
    random::SystemRandom,
    secure_channel::SecureChannel,
};

/// Non-secret PIN state inspected from a Satochip card before or after `CHANGE_PIN`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PinCardStatus {
    pub profile: CardProfile,
    pub initialization_state: InitializationCardState,
    pub pin_tries_remaining: u8,
    pub pin_blocked: bool,
    pub identity: Option<SatochipProbeOutcome>,
}

/// Typed PIN-change failures across Satochip v0.12 and v0.16.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum PinChangeError {
    #[error("card PIN and new PIN must differ")]
    SamePin,
    #[error("card rejected the PIN")]
    WrongPin { remaining: Option<u8> },
    #[error("card PIN is blocked")]
    PinBlocked,
    #[error("card is not initialized with a PIN yet")]
    Uninitialized,
    #[error("first-use PIN-change risk must be confirmed before sending the old PIN")]
    FirstUseRiskNotConfirmed,
    #[error("Satochip v0.12 requires verified identity; confirm first-use risk to continue")]
    IdentityVerificationRequired,
    #[error("card error: {0}")]
    Satochip(#[from] SatochipError),
}

/// Result details when a `CHANGE_PIN` attempt fails, explicitly separating pre-send
/// or definite card rejections from post-send uncertain channel/response outcomes.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
#[error("{error}")]
pub struct PinChangeAttemptError {
    pub error: PinChangeError,
    pub uncertain_outcome: bool,
    pub verified_authentikey: Option<[u8; 33]>,
}

impl PinChangeAttemptError {
    fn definite(error: PinChangeError, verified_authentikey: Option<[u8; 33]>) -> Self {
        Self {
            error,
            uncertain_outcome: false,
            verified_authentikey,
        }
    }

    fn uncertain(error: PinChangeError, verified_authentikey: [u8; 33]) -> Self {
        Self {
            error,
            uncertain_outcome: true,
            verified_authentikey: Some(verified_authentikey),
        }
    }
}

/// Encodes Satochip `CHANGE_PIN` (INS 0x44) payload:
/// `[old_len(1) || old_pin || new_len(1) || new_pin]`.
pub fn encode_change_pin_data(
    old_pin: &SecretPin,
    new_pin: &SecretPin,
) -> Result<SecretBuffer, PinChangeError> {
    if old_pin.matches_bytes(new_pin.as_slice()) {
        return Err(PinChangeError::SamePin);
    }
    let old_slice = old_pin.as_slice();
    let new_slice = new_pin.as_slice();
    let old_len = u8::try_from(old_slice.len())
        .map_err(|_| PinChangeError::Satochip(SatochipError::InvalidPinLength))?;
    let new_len = u8::try_from(new_slice.len())
        .map_err(|_| PinChangeError::Satochip(SatochipError::InvalidPinLength))?;
    let mut payload = Vec::with_capacity(2 + old_slice.len() + new_slice.len());
    payload.push(old_len);
    payload.extend_from_slice(old_slice);
    payload.push(new_len);
    payload.extend_from_slice(new_slice);
    Ok(SecretBuffer::new(payload))
}

/// Zero-PIN Satochip PIN-status and identity probe on a still-open channel.
/// Returns `Err(PinChangeError::Satochip(SatochipError::AppletUnavailable))` without
/// closing `channel` so cross-family callers can fall through on the same tap.
pub fn probe_pin_status_open(
    channel: &dyn CardChannel,
    registered: &[(CardProfile, [u8; 33])],
) -> Result<PinCardStatus, PinChangeError> {
    let mut random = SystemRandom;
    probe_pin_status_open_with_random(channel, registered, &mut random)
}

pub(crate) fn probe_pin_status_open_with_random(
    channel: &dyn CardChannel,
    registered: &[(CardProfile, [u8; 33])],
    random: &mut dyn RandomSource,
) -> Result<PinCardStatus, PinChangeError> {
    for (_, bytes) in registered {
        crate::backup::parse_compressed_public_key(bytes)?;
    }
    let status = crate::profile::read_status(channel)?;
    let init_state = classify_pin_card_state(&status)?;
    if init_state == InitializationCardState::NeedsSetup {
        return Ok(PinCardStatus {
            profile: status.profile,
            initialization_state: init_state,
            pin_tries_remaining: 0,
            pin_blocked: false,
            identity: None,
        });
    }
    let outcome =
        crate::signer::probe_identity_for_status_open(channel, random, &status, registered)?;
    Ok(PinCardStatus {
        profile: status.profile,
        initialization_state: init_state,
        pin_tries_remaining: status.tries[0],
        pin_blocked: status.tries[0] == 0,
        identity: Some(outcome),
    })
}

/// Read-only status and identity check after an attempt (especially after an unknown
/// `CHANGE_PIN` outcome). Always closes `channel`.
pub fn check_pin_status(
    channel: &dyn CardChannel,
    expected_profile: CardProfile,
    expected_authentikey: Option<&[u8; 33]>,
) -> Result<PinCardStatus, PinChangeError> {
    let mut random = SystemRandom;
    let result =
        check_pin_status_with_random(channel, expected_profile, expected_authentikey, &mut random);
    channel.close();
    result
}

pub(crate) fn check_pin_status_with_random(
    channel: &dyn CardChannel,
    expected_profile: CardProfile,
    expected_authentikey: Option<&[u8; 33]>,
    random: &mut dyn RandomSource,
) -> Result<PinCardStatus, PinChangeError> {
    if let Some(key) = expected_authentikey {
        crate::backup::parse_compressed_public_key(key)?;
    }
    let status = crate::profile::select(channel, expected_profile)?;
    let init_state = classify_pin_card_state(&status)?;
    if init_state == InitializationCardState::NeedsSetup {
        return Err(PinChangeError::Uninitialized);
    }
    let registered: Vec<(CardProfile, [u8; 33])> = expected_authentikey
        .map(|key| vec![(expected_profile, *key)])
        .unwrap_or_default();
    let outcome =
        crate::signer::probe_identity_for_status_open(channel, random, &status, &registered)?;
    if let Some(expected_key) = expected_authentikey {
        match outcome {
            SatochipProbeOutcome::Matched {
                profile,
                authentikey,
            } if profile == expected_profile && authentikey == *expected_key => {}
            _ => return Err(PinChangeError::Satochip(SatochipError::IdentityMismatch)),
        }
    }
    Ok(PinCardStatus {
        profile: status.profile,
        initialization_state: init_state,
        pin_tries_remaining: status.tries[0],
        pin_blocked: status.tries[0] == 0,
        identity: Some(outcome),
    })
}

/// Changes PIN once inside a pre-verified secure channel for an identity-bound card
/// (registered v0.12/v0.16, or unregistered v0.16 anchored to the tap-1 handshake key).
/// Always closes `channel` and never retries on uncertainty or rejection.
pub fn change_pin_locked(
    channel: &dyn CardChannel,
    identity: &ConfirmedCardIdentity,
    old_pin: SecretPin,
    new_pin: SecretPin,
) -> Result<(), PinChangeAttemptError> {
    let mut random = SystemRandom;
    change_pin_locked_with_random(channel, identity, old_pin, new_pin, &mut random)
}

pub(crate) fn change_pin_locked_with_random(
    channel: &dyn CardChannel,
    identity: &ConfirmedCardIdentity,
    old_pin: SecretPin,
    new_pin: SecretPin,
    random: &mut dyn RandomSource,
) -> Result<(), PinChangeAttemptError> {
    let authentikey_bytes = identity.authentikey();
    if old_pin.matches_bytes(new_pin.as_slice()) {
        drop(old_pin);
        drop(new_pin);
        channel.close();
        return Err(PinChangeAttemptError::definite(
            PinChangeError::SamePin,
            Some(authentikey_bytes),
        ));
    }
    let status = match select_for_pin_manage(channel, identity.profile()) {
        Ok(status) => status,
        Err(error) => {
            drop(old_pin);
            drop(new_pin);
            channel.close();
            return Err(PinChangeAttemptError::definite(error, None));
        }
    };
    let (mut secure_channel, handshake) = match SecureChannel::open_for_profile(
        channel,
        random,
        Some(identity.public_key()),
        identity.profile(),
    ) {
        Ok(pair) => pair,
        Err(ProtocolError::Signature) => {
            drop(old_pin);
            drop(new_pin);
            return Err(PinChangeAttemptError::definite(
                PinChangeError::Satochip(SatochipError::IdentityMismatch),
                None,
            ));
        }
        Err(error) => {
            drop(old_pin);
            drop(new_pin);
            return Err(PinChangeAttemptError::definite(
                map_pin_protocol_error(error),
                None,
            ));
        }
    };
    if !handshake.authentikey_signature_verified() {
        secure_channel.close(channel);
        drop(old_pin);
        drop(new_pin);
        return Err(PinChangeAttemptError::definite(
            PinChangeError::Satochip(SatochipError::IdentityMismatch),
            None,
        ));
    }
    if status.tries[0] == 0 {
        secure_channel.close(channel);
        drop(old_pin);
        drop(new_pin);
        return Err(PinChangeAttemptError::definite(
            PinChangeError::PinBlocked,
            Some(authentikey_bytes),
        ));
    }

    let payload = match encode_change_pin_data(&old_pin, &new_pin) {
        Ok(payload) => payload,
        Err(error) => {
            secure_channel.close(channel);
            drop(old_pin);
            drop(new_pin);
            return Err(PinChangeAttemptError::definite(
                error,
                Some(authentikey_bytes),
            ));
        }
    };
    drop(old_pin);
    drop(new_pin);

    let result = send_change_pin_once(
        channel,
        &mut secure_channel,
        random,
        payload,
        authentikey_bytes,
    );
    secure_channel.close(channel);
    result
}

/// First-use v0.12 PIN change for an unregistered card after explicit user risk
/// confirmation: sends `VERIFY_PIN(old_pin)` first, exports Authentikey via 0xAD and
/// binds the channel handshake, then sends `CHANGE_PIN` exactly once.
pub fn change_pin_first_use_v012(
    channel: &dyn CardChannel,
    old_pin: SecretPin,
    new_pin: SecretPin,
    confirmed_first_use_risk: bool,
) -> Result<[u8; 33], PinChangeAttemptError> {
    let mut random = SystemRandom;
    change_pin_first_use_v012_with_random(
        channel,
        old_pin,
        new_pin,
        confirmed_first_use_risk,
        &mut random,
    )
}

pub(crate) fn change_pin_first_use_v012_with_random(
    channel: &dyn CardChannel,
    old_pin: SecretPin,
    new_pin: SecretPin,
    confirmed_first_use_risk: bool,
    random: &mut dyn RandomSource,
) -> Result<[u8; 33], PinChangeAttemptError> {
    if !confirmed_first_use_risk {
        drop(old_pin);
        drop(new_pin);
        channel.close();
        return Err(PinChangeAttemptError::definite(
            PinChangeError::FirstUseRiskNotConfirmed,
            None,
        ));
    }
    if old_pin.matches_bytes(new_pin.as_slice()) {
        drop(old_pin);
        drop(new_pin);
        channel.close();
        return Err(PinChangeAttemptError::definite(
            PinChangeError::SamePin,
            None,
        ));
    }

    let status = match select_for_pin_manage(channel, CardProfile::V0_12) {
        Ok(status) => status,
        Err(error) => {
            drop(old_pin);
            drop(new_pin);
            channel.close();
            return Err(PinChangeAttemptError::definite(error, None));
        }
    };
    if status.tries[0] == 0 {
        drop(old_pin);
        drop(new_pin);
        channel.close();
        return Err(PinChangeAttemptError::definite(
            PinChangeError::PinBlocked,
            None,
        ));
    }

    let (mut secure_channel, handshake) =
        match SecureChannel::open_pin_change_first_use(channel, random, CardProfile::V0_12) {
            Ok(pair) => pair,
            Err(error) => {
                drop(old_pin);
                drop(new_pin);
                return Err(PinChangeAttemptError::definite(
                    map_pin_protocol_error(error),
                    None,
                ));
            }
        };
    if handshake.authentikey_signature_verified() {
        secure_channel.close(channel);
        drop(old_pin);
        drop(new_pin);
        return Err(PinChangeAttemptError::definite(
            PinChangeError::Satochip(SatochipError::InvalidAuthentikey),
            None,
        ));
    }

    // Step 1: verify old PIN before exporting or trusting the card's Authentikey, and
    // before constructing the `CHANGE_PIN` APDU that carries the new PIN.
    let verify_cmd = CommandApdu::new(
        apdu::CLA_SATOCHIP,
        apdu::INS_VERIFY_PIN,
        0,
        0,
        old_pin.as_slice(),
    );
    match secure_channel.transact_with_random(channel, random, &verify_cmd) {
        Ok(response) if response.as_slice().is_empty() => {}
        Ok(_) => {
            secure_channel.close(channel);
            drop(old_pin);
            drop(new_pin);
            return Err(PinChangeAttemptError::definite(
                PinChangeError::Satochip(SatochipError::InvalidResponse),
                None,
            ));
        }
        Err(error) => {
            drop(old_pin);
            drop(new_pin);
            return Err(PinChangeAttemptError::definite(
                map_pin_protocol_error(error),
                None,
            ));
        }
    }

    // Step 2: export Authentikey via INS 0xAD (works on both seeded and unseeded v0.12)
    // and bind the channel handshake to it.
    let export_cmd = CommandApdu::new(apdu::CLA_SATOCHIP, apdu::INS_GET_AUTHENTIKEY, 0, 0, &[]);
    let response = match secure_channel.transact_with_random(channel, random, &export_cmd) {
        Ok(response) => response,
        Err(error) => {
            drop(old_pin);
            drop(new_pin);
            return Err(PinChangeAttemptError::definite(
                map_pin_protocol_error(error),
                None,
            ));
        }
    };
    let authentikey = match crate::signer::parse_authentikey_response(response.as_slice()) {
        Ok(key) => key,
        Err(error) => {
            secure_channel.close(channel);
            drop(old_pin);
            drop(new_pin);
            return Err(PinChangeAttemptError::definite(error.into(), None));
        }
    };
    if let Err(error) = secure_channel.bind_identity(channel, &authentikey) {
        drop(old_pin);
        drop(new_pin);
        return Err(PinChangeAttemptError::definite(
            map_pin_protocol_error(error),
            None,
        ));
    }
    let authentikey_bytes = authentikey.serialize();

    // Step 3: identity is now bound; transmit `CHANGE_PIN` once.
    let payload = match encode_change_pin_data(&old_pin, &new_pin) {
        Ok(payload) => payload,
        Err(error) => {
            secure_channel.close(channel);
            drop(old_pin);
            drop(new_pin);
            return Err(PinChangeAttemptError::definite(
                error,
                Some(authentikey_bytes),
            ));
        }
    };
    drop(old_pin);
    drop(new_pin);

    let result = send_change_pin_once(
        channel,
        &mut secure_channel,
        random,
        payload,
        authentikey_bytes,
    );
    secure_channel.close(channel);
    result.map(|()| authentikey_bytes)
}

/// Verifies `pin` once on an identity-bound channel and immediately closes `channel`.
pub fn verify_pin_once(
    channel: &dyn CardChannel,
    identity: &ConfirmedCardIdentity,
    pin: SecretPin,
) -> Result<(), PinChangeError> {
    let mut random = SystemRandom;
    verify_pin_once_with_random(channel, identity, pin, &mut random)
}

pub(crate) fn verify_pin_once_with_random(
    channel: &dyn CardChannel,
    identity: &ConfirmedCardIdentity,
    pin: SecretPin,
    random: &mut dyn RandomSource,
) -> Result<(), PinChangeError> {
    let status = match select_for_pin_manage(channel, identity.profile()) {
        Ok(status) => status,
        Err(error) => {
            drop(pin);
            channel.close();
            return Err(error);
        }
    };
    let (mut secure_channel, handshake) = match SecureChannel::open_for_profile(
        channel,
        random,
        Some(identity.public_key()),
        identity.profile(),
    ) {
        Ok(pair) => pair,
        Err(ProtocolError::Signature) => {
            drop(pin);
            return Err(PinChangeError::Satochip(SatochipError::IdentityMismatch));
        }
        Err(error) => {
            drop(pin);
            return Err(map_pin_protocol_error(error));
        }
    };
    if !handshake.authentikey_signature_verified() {
        secure_channel.close(channel);
        drop(pin);
        return Err(PinChangeError::Satochip(SatochipError::IdentityMismatch));
    }
    if status.tries[0] == 0 {
        secure_channel.close(channel);
        drop(pin);
        return Err(PinChangeError::PinBlocked);
    }

    let verify_cmd = CommandApdu::new(
        apdu::CLA_SATOCHIP,
        apdu::INS_VERIFY_PIN,
        0,
        0,
        pin.as_slice(),
    );
    let result = secure_channel.transact_with_random(channel, random, &verify_cmd);
    drop(pin);
    secure_channel.close(channel);
    match result {
        Ok(response) if response.as_slice().is_empty() => Ok(()),
        Ok(_) => Err(PinChangeError::Satochip(SatochipError::InvalidResponse)),
        Err(error) => Err(map_pin_protocol_error(error)),
    }
}

fn send_change_pin_once(
    channel: &dyn CardChannel,
    secure_channel: &mut SecureChannel,
    random: &mut dyn RandomSource,
    payload: SecretBuffer,
    authentikey_bytes: [u8; 33],
) -> Result<(), PinChangeAttemptError> {
    let command = CommandApdu::new(
        apdu::CLA_SATOCHIP,
        apdu::INS_CHANGE_PIN,
        0,
        0,
        payload.as_slice(),
    );
    let response = secure_channel.transact_with_random(channel, random, &command);
    drop(payload);
    match response {
        Ok(data) if data.as_slice().is_empty() => Ok(()),
        Ok(_) => Err(PinChangeAttemptError::uncertain(
            PinChangeError::Satochip(SatochipError::InvalidResponse),
            authentikey_bytes,
        )),
        Err(error) if is_uncertain_change_pin_error(error) => Err(
            PinChangeAttemptError::uncertain(map_pin_protocol_error(error), authentikey_bytes),
        ),
        Err(error) => Err(PinChangeAttemptError::definite(
            map_pin_protocol_error(error),
            Some(authentikey_bytes),
        )),
    }
}

fn select_for_pin_manage(
    channel: &dyn CardChannel,
    expected: CardProfile,
) -> Result<CardStatus, PinChangeError> {
    let status = crate::profile::select(channel, expected)?;
    let init_state = classify_pin_card_state(&status)?;
    if init_state == InitializationCardState::NeedsSetup {
        return Err(PinChangeError::Uninitialized);
    }
    Ok(status)
}

fn classify_pin_card_state(status: &CardStatus) -> Result<InitializationCardState, PinChangeError> {
    if status.two_factor {
        return Err(PinChangeError::Satochip(SatochipError::TwoFactorEnabled));
    }
    if !status.secure_channel {
        return Err(PinChangeError::Satochip(
            SatochipError::SecureChannelNotRequired,
        ));
    }
    if status.nfc_policy != 0 {
        return Err(PinChangeError::Satochip(SatochipError::NfcDisabled));
    }
    match (status.setup, status.seeded) {
        (false, false) => Ok(InitializationCardState::NeedsSetup),
        (true, false) => Ok(InitializationCardState::NeedsSeed),
        (true, true) => Ok(InitializationCardState::Seeded),
        (false, true) => Err(PinChangeError::Satochip(SatochipError::InvalidResponse)),
    }
}

fn is_uncertain_change_pin_error(error: ProtocolError) -> bool {
    matches!(
        error,
        ProtocolError::Channel(_)
            | ProtocolError::InvalidResponse
            | ProtocolError::InvalidEnvelope
            | ProtocolError::Counter
            | ProtocolError::Decryption
            | ProtocolError::Closed
    )
}

fn map_pin_protocol_error(error: ProtocolError) -> PinChangeError {
    match error {
        ProtocolError::StatusWord(0x63C0) => PinChangeError::PinBlocked,
        ProtocolError::StatusWord(sw @ 0x63C1..=0x63CF) => PinChangeError::WrongPin {
            remaining: Some((sw & 0x0F) as u8),
        },
        ProtocolError::StatusWord(0x9C02) => PinChangeError::WrongPin { remaining: None },
        ProtocolError::StatusWord(0x9C0C) => PinChangeError::PinBlocked,
        ProtocolError::StatusWord(0x9C04) => PinChangeError::Uninitialized,
        other => PinChangeError::Satochip(SatochipError::from_protocol(other)),
    }
}
