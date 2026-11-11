//! Card-family dispatch. Card-specific logic lives in its family module; the
//! generic layer holds a `CardIdentity` it never inspects and reaches the
//! family only through the dispatch functions below.

pub(crate) mod satochip;

use crate::backend::CardAuthorization;
use crate::secret::SessionPin;
use crate::{CardChannelAdapter, CardModel, SessionError};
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
        CardModel::SatochipV0_12 | CardModel::SatochipV0_16 => {
            satochip::authorize_first_use(model, channel, pin)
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
    }
}
