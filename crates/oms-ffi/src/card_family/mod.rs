//! Card-family dispatch. Card-specific logic lives in its family module; the
//! generic layer holds a `CardIdentity` it never inspects and reaches the
//! family only through the dispatch functions below.

pub(crate) mod satochip;

use crate::backend::CardAuthorization;
use crate::secret::SessionPin;
use crate::{CardChannelAdapter, CardProfile, SessionError};
use std::sync::Arc;

#[cfg(test)]
pub(crate) use satochip::map_card_error;

/// The card model selected before the first tap of a session.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub(crate) enum CardModel {
    SatochipV0_12,
    SatochipV0_16,
}

impl From<CardProfile> for CardModel {
    fn from(profile: CardProfile) -> Self {
        match profile {
            CardProfile::V0_12 => Self::SatochipV0_12,
            CardProfile::V0_16 => Self::SatochipV0_16,
        }
    }
}

/// The card identity locked by this session's first-use tap. Only its card
/// family interprets it.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub(crate) enum CardIdentity {
    Satochip {
        profile: CardProfile,
        authentikey: [u8; 33],
    },
}

/// PIN format checked when the user submits a PIN. The card model is not
/// known yet at that point, so every PIN uses the Satochip rule, which is the
/// same for 0.12 and 0.16.
pub(crate) fn check_pending_pin(pin: &[u8]) -> Result<(), SessionError> {
    satochip::check_pin(pin)
}

/// First tap of a session: authorizes with `pin` and returns the identity to
/// lock for later taps.
pub(crate) fn authorize_first_use(
    model: CardModel,
    channel: Arc<CardChannelAdapter>,
    pin: &SessionPin,
) -> Result<(Arc<CardAuthorization>, CardIdentity), SessionError> {
    match model {
        CardModel::SatochipV0_12 => satochip::authorize_first_use(CardProfile::V0_12, channel, pin),
        CardModel::SatochipV0_16 => satochip::authorize_first_use(CardProfile::V0_16, channel, pin),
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
            profile,
            authentikey,
        } => satochip::authorize_locked(*profile, authentikey, channel, pin),
    }
}
