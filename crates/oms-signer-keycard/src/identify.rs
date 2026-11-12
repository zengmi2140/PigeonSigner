//! Read-only identification: one SELECT, then parse and classify.
//!
//! This is the whole probe. It sends exactly one APDU, never a PIN, never a write
//! command and never opens a secure channel, so what it reports is what the card
//! declares. Possession of the identity private key is only proven by the handshake.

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

/// Selects the Keycard applet and reads its declared identity.
pub fn identify(
    channel: &dyn CardChannel,
    anchors: &TrustAnchors,
) -> Result<Identification, KeycardError> {
    if !channel.is_connected() {
        return Err(KeycardError::Channel(ChannelError::Disconnected));
    }
    let response = channel
        .transmit(&apdu::select_command())
        .map_err(KeycardError::Channel)?;
    let data = apdu::response_data(&response)?;
    let application = ApplicationInfo::parse(data)?;
    let identity = DeclaredIdentity::from_certificate(application.certificate(), anchors)?;
    Ok(Identification {
        application,
        identity,
    })
}
