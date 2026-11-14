//! Read-only card-management identification and reset readback.
//!
//! Identification never sends a PIN, opens a secure channel or writes the card. The
//! readback re-proves the expected identity with a fresh handshake and never sends the
//! reset command, so a card whose last reset result was lost can only be inspected.

use std::sync::Arc;

use oms_signer_api::CardChannel;
use oms_signer_keycard::{CardPresence, TrustAnchors, identify_presence, verify_reset_readback};

use crate::card_family::keycard::map_error;
use crate::{CardChannelAdapter, CardResetError, SessionError, factory_reset::map_keycard_error};

/// What one read-only SELECT reports about a Keycard.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct KeycardCardState {
    /// False when the applet refuses because it holds no identity; the other fields
    /// are then unknown and reported empty.
    pub has_identity: bool,
    pub certificate: Vec<u8>,
    pub identity_public_key: Vec<u8>,
    pub pin_set: bool,
    pub has_wallet: bool,
    pub factory_reset: bool,
}

#[uniffi::export]
pub fn identify_keycard(
    channel: Arc<CardChannelAdapter>,
) -> Result<KeycardCardState, SessionError> {
    let result = (|| match identify_presence(channel.as_ref(), &TrustAnchors::default())
        .map_err(map_error)?
    {
        CardPresence::NoIdentity => Ok(KeycardCardState {
            has_identity: false,
            certificate: Vec::new(),
            identity_public_key: Vec::new(),
            pin_set: false,
            has_wallet: false,
            factory_reset: false,
        }),
        CardPresence::Identified(identification) => Ok(KeycardCardState {
            has_identity: true,
            certificate: identification.identity().certificate().to_vec(),
            identity_public_key: identification.identity().identity_public_key().to_vec(),
            pin_set: identification.application().initialized(),
            has_wallet: identification.application().key_uid().is_some(),
            factory_reset: identification.application().capabilities().factory_reset(),
        }),
    })();
    CardChannel::close(channel.as_ref());
    result
}

/// What the card reports after a reset; no write command is sent.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct KeycardResetReadback {
    pub blank: bool,
    pub pin_set: bool,
    pub has_wallet: bool,
}

#[uniffi::export]
pub fn verify_keycard_reset(
    channel: Arc<CardChannelAdapter>,
    expected_identity: Vec<u8>,
) -> Result<KeycardResetReadback, CardResetError> {
    let result = (|| {
        let expected = <[u8; 33]>::try_from(expected_identity.as_slice())
            .map_err(|_| CardResetError::TargetUnavailable)?;
        let readback =
            verify_reset_readback(channel.clone(), &expected).map_err(map_keycard_error)?;
        Ok(KeycardResetReadback {
            blank: readback.blank,
            pin_set: readback.pin_set,
            has_wallet: readback.has_wallet,
        })
    })();
    CardChannel::close(channel.as_ref());
    result
}
