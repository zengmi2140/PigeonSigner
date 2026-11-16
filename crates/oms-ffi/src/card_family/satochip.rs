//! Satochip card family: authorization, identity trust, PIN rules and error mapping.

use super::CardIdentity;
use crate::backend::CardAuthorization;
use crate::secret::SessionPin;
use crate::{AccountType, CardChannelAdapter, CardModel, CardModelInfo, SessionError};
use oms_signer_api::{CardChannel as SignerCardChannel, ChannelError, Signer};
use oms_signer_satochip::{ConfirmedCardIdentity, SatochipError, SatochipSigner, SecretPin};
use std::sync::Arc;

/// The backend profile for a card model. Every conversion between the FFI card
/// model and the Satochip profile lives here.
pub(crate) fn backend_profile(
    model: CardModel,
) -> Result<oms_signer_satochip::CardProfile, SatochipError> {
    match model {
        CardModel::SatochipV0_12 => Ok(oms_signer_satochip::CardProfile::V0_12),
        CardModel::SatochipV0_16 => Ok(oms_signer_satochip::CardProfile::V0_16),
        CardModel::Keycard4 => Err(SatochipError::UnsupportedProtocol),
    }
}

/// The card model of a Satochip profile, for flows that read the profile back.
pub(crate) fn model_from_profile(profile: oms_signer_satochip::CardProfile) -> CardModel {
    match profile {
        oms_signer_satochip::CardProfile::V0_12 => CardModel::SatochipV0_12,
        oms_signer_satochip::CardProfile::V0_16 => CardModel::SatochipV0_16,
    }
}

/// The card model one read-only identification reports. Nothing here is
/// trusted: authorization still re-checks the profile before sending a PIN.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct SatochipCardInfo {
    pub model: CardModel,
}

/// Read-only identification: SELECT, plus GET_STATUS for 0.12. No PIN, no
/// secure channel and no write; the channel is closed before returning.
#[uniffi::export]
pub fn identify_satochip(
    channel: Arc<CardChannelAdapter>,
) -> Result<SatochipCardInfo, SessionError> {
    let result = oms_signer_satochip::identify(channel.as_ref()).map_err(map_card_error);
    SignerCardChannel::close(channel.as_ref());
    result.map(|profile| SatochipCardInfo {
        model: model_from_profile(profile),
    })
}

/// Session first use: the PIN is sent before the card identity is trusted
/// (session-scoped trust on first use, docs/02 section 5).
pub(crate) fn authorize_first_use(
    model: CardModel,
    channel: Arc<CardChannelAdapter>,
    pin: &SessionPin,
) -> Result<(Arc<CardAuthorization>, CardIdentity), SessionError> {
    let secret = match secret_pin(pin) {
        Ok(secret) => secret,
        Err(error) => {
            channel.close();
            return Err(error);
        }
    };
    let (authorization, authentikey) = authorize_card_first_use(channel, secret, model)?;
    Ok((authorization, CardIdentity::Satochip { model, authentikey }))
}

/// Later taps: the locked identity is rebuilt before a one-use PIN copy is
/// made, and the handshake is checked against it before that copy is sent.
pub(crate) fn authorize_locked(
    model: CardModel,
    authentikey: &[u8; 33],
    channel: Arc<CardChannelAdapter>,
    pin: &SessionPin,
) -> Result<Arc<CardAuthorization>, SessionError> {
    let identity = match backend_profile(model).and_then(|profile| {
        ConfirmedCardIdentity::from_trusted_authentikey_for_profile(authentikey, profile)
    }) {
        Ok(identity) => identity,
        Err(error) => {
            channel.close();
            return Err(map_card_error(error));
        }
    };
    let secret = match secret_pin(pin) {
        Ok(secret) => secret,
        Err(error) => {
            channel.close();
            return Err(error);
        }
    };
    authorize_card(channel, secret, identity)
}

/// Satochip PIN length, the same for 0.12 and 0.16.
const PIN_MIN_LENGTH: u8 = 4;
const PIN_MAX_LENGTH: u8 = 16;

/// Satochip PIN format, the same for 0.12 and 0.16: 4 to 16 ASCII digits.
pub(crate) fn check_pin(pin: &[u8]) -> Result<(), SessionError> {
    if (usize::from(PIN_MIN_LENGTH)..=usize::from(PIN_MAX_LENGTH)).contains(&pin.len())
        && pin.iter().all(u8::is_ascii_digit)
    {
        Ok(())
    } else {
        Err(SessionError::InvalidPin)
    }
}

/// Rules the shell needs before the first tap: the PIN bounds, the account
/// types to offer, and whether the first PIN must precede a locked identity.
/// Both Satochip versions send the PIN before `0xAD` can be compared, so
/// `pin_before_identity` stays true even though 0.16 recovers an unauthenticated
/// Authentikey from the handshake (docs/02 section 5, docs/04 section 3.5).
pub(crate) fn model_info(model: CardModel) -> CardModelInfo {
    let mut account_types = vec![
        AccountType::P2pkh,
        AccountType::P2shP2wpkh,
        AccountType::P2wpkh,
    ];
    if model == CardModel::SatochipV0_16 {
        account_types.push(AccountType::P2tr);
    }
    account_types.push(AccountType::P2wsh);
    CardModelInfo {
        pin_min_length: PIN_MIN_LENGTH,
        pin_max_length: PIN_MAX_LENGTH,
        account_types,
        pin_before_identity: true,
    }
}

/// One-use Satochip PIN built from a fresh copy of the session PIN; the
/// bytes move into `SecretPin` and the emptied copy is dropped.
pub(crate) fn secret_pin(pin: &SessionPin) -> Result<SecretPin, SessionError> {
    let mut copy = pin.one_use_copy();
    SecretPin::new(std::mem::take(&mut *copy)).map_err(|_| SessionError::InvalidPin)
}

fn authorize_card(
    channel: Arc<CardChannelAdapter>,
    pin: SecretPin,
    identity: ConfirmedCardIdentity,
) -> Result<Arc<CardAuthorization>, SessionError> {
    let signer_channel: Arc<dyn SignerCardChannel> = channel.clone();
    let signer = match SatochipSigner::authorize(signer_channel, pin, identity) {
        Ok(signer) => Arc::new(signer),
        Err(error) => {
            channel.close();
            return Err(map_locked_authorization_error(error));
        }
    };
    let signer_for_close = Arc::clone(&signer);
    let signer: Arc<dyn Signer> = signer;
    Ok(CardAuthorization::new(signer, channel, move || {
        signer_for_close.end_session();
    }))
}

fn authorize_card_first_use(
    channel: Arc<CardChannelAdapter>,
    pin: SecretPin,
    model: CardModel,
) -> Result<(Arc<CardAuthorization>, [u8; 33]), SessionError> {
    let signer_channel: Arc<dyn SignerCardChannel> = channel.clone();
    let (signer, identity) = match backend_profile(model).and_then(|profile| {
        SatochipSigner::authorize_first_use_for_profile(signer_channel, pin, profile)
    }) {
        Ok((signer, identity)) => (Arc::new(signer), identity),
        Err(error) => {
            channel.close();
            return Err(map_card_error(error));
        }
    };
    let signer_for_close = Arc::clone(&signer);
    let signer: Arc<dyn Signer> = signer;
    Ok((
        CardAuthorization::new(signer, channel, move || {
            signer_for_close.end_session();
        }),
        identity.authentikey(),
    ))
}

/// Before the PIN, a locked authorization checks only the handshake signature
/// against the locked Authentikey, so a signature failure there means the
/// presented card is not the locked one.
pub(crate) fn map_locked_authorization_error(error: SatochipError) -> SessionError {
    match error {
        SatochipError::InvalidSignature => SessionError::InvalidCardIdentity,
        other => map_card_error(other),
    }
}

pub(crate) fn map_card_error(error: SatochipError) -> SessionError {
    match error {
        SatochipError::InvalidPinLength => SessionError::InvalidPin,
        SatochipError::AppletUnavailable => SessionError::CardAppletUnavailable,
        SatochipError::InvalidAuthentikey | SatochipError::IdentityMismatch => {
            SessionError::InvalidCardIdentity
        }
        SatochipError::Uninitialized | SatochipError::SetupIncomplete => {
            SessionError::CardUninitialized
        }
        // The backend keeps its own `ProfileMismatch` name; the FFI reports the user-visible
        // condition, a card version that differs from the one selected.
        SatochipError::ProfileMismatch => SessionError::CardVersionMismatch,
        SatochipError::NfcDisabled => SessionError::CardNfcDisabled,
        SatochipError::UnsupportedApplet
        | SatochipError::UnsupportedProtocol
        | SatochipError::SecureChannelNotRequired => SessionError::CardUnsupportedVersion,
        SatochipError::TwoFactorEnabled => SessionError::CardTwoFactorEnabled,
        SatochipError::WrongPin => SessionError::CardPinRejected,
        SatochipError::PinBlocked => SessionError::CardPinBlocked,
        SatochipError::AuthorizationRequired => SessionError::CardAuthorizationRequired,
        SatochipError::Channel(
            ChannelError::NotConnected
            | ChannelError::Disconnected
            | ChannelError::Timeout
            | ChannelError::Transport,
        ) => SessionError::CardChannelFailed,
        SatochipError::DerivedKeyExpired
        | SatochipError::DeprecatedCommand
        | SatochipError::InvalidExtendedKey
        | SatochipError::InvalidSignature
        | SatochipError::PublicKeyMismatch
        | SatochipError::InvalidResponse
        | SatochipError::CardRejected(_)
        | SatochipError::Random
        | SatochipError::UnsupportedAlgorithm => SessionError::CardSecurityFailure,
        SatochipError::SessionEnded => SessionError::SessionEnded,
        _ => SessionError::CardAuthorizationFailed,
    }
}
