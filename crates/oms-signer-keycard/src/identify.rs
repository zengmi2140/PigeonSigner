//! Read-only identification: one SELECT, then parse and classify.
//!
//! This step sends exactly one APDU, never a PIN, never a write
//! command and never opens a secure channel, so what it reports is what the card
//! declares. Possession of the identity private key is only proven by the handshake.
//!
//! A card that holds no identity refuses every command, SELECT included, with
//! `6985`. The card-management entry additionally selects the IdentApplet, which
//! shares the certificate, and requires the two answers to agree.

use oms_signer_api::{CardChannel, ChannelError};

use crate::apdu;
use crate::error::KeycardError;
use crate::identity::DeclaredIdentity;
use crate::info::ApplicationInfo;
use crate::trust::TrustAnchors;

/// What one SELECT revealed.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Identification {
    application: ApplicationInfo,
    identity: DeclaredIdentity,
}

impl Identification {
    /// Version, status, key UID and capabilities as reported.
    pub fn application(&self) -> &ApplicationInfo {
        &self.application
    }

    /// The identity the certificate declares, with its issuer label.
    pub fn identity(&self) -> &DeclaredIdentity {
        &self.identity
    }
}

/// One SELECT, including the case where the card holds no identity at all.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CardPresence {
    /// The applet refused with the identity gate and the IdentApplet returned no
    /// certificate. PIN and wallet state are unknown on such a card.
    NoIdentity,
    Identified(Box<Identification>),
}

/// Selects the Keycard applet and reads its declared identity.
pub fn identify(
    channel: &dyn CardChannel,
    anchors: &TrustAnchors,
) -> Result<Identification, KeycardError> {
    let response = select(channel)?;
    let application = ApplicationInfo::parse(apdu::response_data(&response)?)?;
    let identity = DeclaredIdentity::from_certificate(application.certificate(), anchors)?;
    Ok(Identification {
        application,
        identity,
    })
}

/// Card-management identification: both applets must agree on the certificate.
pub fn identify_presence(
    channel: &dyn CardChannel,
    anchors: &TrustAnchors,
) -> Result<CardPresence, KeycardError> {
    let response = select(channel)?;
    if response == apdu::IDENTITY_MISSING_STATUS {
        let ident = channel
            .transmit(&apdu::select_ident_command())
            .map_err(KeycardError::Channel)?;
        let ident = apdu::response_data(&ident)?;
        return if ident.is_empty() {
            Ok(CardPresence::NoIdentity)
        } else {
            Err(KeycardError::InvalidResponse)
        };
    }
    let application = ApplicationInfo::parse(apdu::response_data(&response)?)?;
    let ident = channel
        .transmit(&apdu::select_ident_command())
        .map_err(KeycardError::Channel)?;
    let ident = apdu::response_data(&ident)?;
    if ident != application.certificate() {
        return Err(KeycardError::InvalidResponse);
    }
    let identity = DeclaredIdentity::from_certificate(application.certificate(), anchors)?;
    Ok(CardPresence::Identified(Box::new(Identification {
        application,
        identity,
    })))
}

fn select(channel: &dyn CardChannel) -> Result<Vec<u8>, KeycardError> {
    if !channel.is_connected() {
        return Err(KeycardError::Channel(ChannelError::Disconnected));
    }
    channel
        .transmit(&apdu::select_command())
        .map_err(KeycardError::Channel)
}
