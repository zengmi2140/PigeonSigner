//! Card-family dispatch. Card-specific logic lives in its family module; the
//! generic layer holds a `CardIdentity` it never inspects and reaches the
//! family only through the dispatch functions below.

pub(crate) mod keycard;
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
            Self::Satochip { .. } => true,
            Self::Keycard4 { unknown, .. } => !unknown,
        }
    }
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

/// PIN-first entry only. An identity-first family must verify the card in a
/// separate entry before accepting credentials.
pub(crate) fn authorize_first_use(
    model: CardModel,
    channel: Arc<CardChannelAdapter>,
    pin: &SessionPin,
) -> Result<(Arc<CardAuthorization>, CardIdentity), SessionError> {
    match model {
        CardModel::SatochipV0_12 | CardModel::SatochipV0_16 => {
            satochip::authorize_first_use(model, channel, pin)
        }
        CardModel::Keycard4 => {
            channel.close();
            Err(SessionError::InvalidState)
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
        CardIdentity::Satochip { model, authentikey } => {
            satochip::authorize_locked(*model, authentikey, channel, pin)
        }
        CardIdentity::Keycard4 { key, unknown } => {
            keycard::authorize_locked(key, *unknown, channel, pin)
        }
    }
}
