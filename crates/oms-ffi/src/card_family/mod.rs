//! Card-family dispatch. Card-specific logic lives in its family module; the
//! generic layer holds a `CardIdentity` it never inspects and reaches the
//! family only through the dispatch functions below.

pub(crate) mod keycard;
pub(crate) mod probe;
pub(crate) mod satochip;

#[cfg(test)]
mod keycard_tests;

use crate::backend::CardAuthorization;
use crate::secret::SessionPin;
use crate::{CardChannelAdapter, CardModel, CardModelInfo, SessionError};
use oms_signer_api::CardChannel as _;
use std::sync::Arc;

#[cfg(test)]
pub(crate) use satochip::map_card_error;

/// The card identity locked by this session's first-use tap. Only its card
/// family interprets it.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub(crate) enum CardIdentity {
    Satochip {
        model: CardModel,
        authentikey: [u8; 33],
        unknown: bool,
    },
    Keycard4 {
        key: [u8; 33],
        unknown: bool,
    },
}

impl CardIdentity {
    pub(crate) fn model(self) -> CardModel {
        match self {
            Self::Satochip { model, .. } => model,
            Self::Keycard4 { .. } => CardModel::Keycard4,
        }
    }

    pub(crate) fn retains_pin(self) -> bool {
        match self {
            Self::Satochip { unknown, .. } | Self::Keycard4 { unknown, .. } => !unknown,
        }
    }
}

/// Validates a 33-byte compressed secp256k1 card identity public key.
#[uniffi::export]
pub fn validate_card_identity_key(key: Vec<u8>) -> Result<(), SessionError> {
    let key =
        <[u8; 33]>::try_from(key.as_slice()).map_err(|_| SessionError::InvalidCardIdentity)?;
    oms_signer_keycard::encode_identity_backup(&key)
        .map(|_| ())
        .map_err(|_| SessionError::InvalidCardIdentity)
}

/// PIN format for a named card model.
pub(crate) fn check_pin_for(model: CardModel, pin: &[u8]) -> Result<(), SessionError> {
    match model {
        CardModel::SatochipV0_12 | CardModel::SatochipV0_16 => satochip::check_pin(pin),
        CardModel::Keycard4 => keycard::check_pin(pin),
    }
}

/// Rules the shell reads before the first tap of a session.
pub(crate) fn model_info(model: CardModel) -> CardModelInfo {
    match model {
        CardModel::SatochipV0_12 | CardModel::SatochipV0_16 => satochip::model_info(model),
        CardModel::Keycard4 => keycard::model_info(),
    }
}

/// PIN-first entry only (`pin_before_identity == true`). Every other model
/// must verify or extract the card identity in a probe before accepting a PIN.
pub(crate) fn authorize_first_use(
    model: CardModel,
    channel: Arc<CardChannelAdapter>,
    pin: &SessionPin,
) -> Result<(Arc<CardAuthorization>, CardIdentity), SessionError> {
    match model {
        CardModel::SatochipV0_12 if model_info(model).pin_before_identity => {
            satochip::authorize_first_use(model, channel, pin)
        }
        CardModel::SatochipV0_12 | CardModel::SatochipV0_16 | CardModel::Keycard4 => {
            channel.close();
            Err(SessionError::InvalidState)
        }
    }
}

/// Reconstructs a locked registered identity from persisted public card metadata without tapping.
pub(crate) fn registered_identity(
    model: CardModel,
    expected: &[u8],
) -> Result<CardIdentity, SessionError> {
    let key = <[u8; 33]>::try_from(expected).map_err(|_| SessionError::InvalidCardIdentity)?;
    match model {
        CardModel::SatochipV0_12 | CardModel::SatochipV0_16 => {
            let profile =
                satochip::backend_profile(model).map_err(|_| SessionError::InvalidCardIdentity)?;
            oms_signer_satochip::encode_identity_backup(profile, &key)
                .map_err(|_| SessionError::InvalidCardIdentity)?;
            Ok(CardIdentity::Satochip {
                model,
                authentikey: key,
                unknown: false,
            })
        }
        CardModel::Keycard4 => {
            oms_signer_keycard::encode_identity_backup(&key)
                .map_err(|_| SessionError::InvalidCardIdentity)?;
            Ok(CardIdentity::Keycard4 {
                key,
                unknown: false,
            })
        }
    }
}

/// Later tap in the same session: the card must prove `identity` before
/// `pin` is sent.
pub(crate) fn authorize_locked(
    identity: &CardIdentity,
    channel: Arc<CardChannelAdapter>,
    pin: &SessionPin,
) -> Result<Arc<CardAuthorization>, SessionError> {
    match identity {
        CardIdentity::Satochip {
            model, authentikey, ..
        } => satochip::authorize_locked(*model, authentikey, channel, pin),
        CardIdentity::Keycard4 { key, unknown } => {
            keycard::authorize_locked(key, *unknown, channel, pin)
        }
    }
}
