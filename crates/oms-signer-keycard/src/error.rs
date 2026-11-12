//! Read-only identification failures. None of these variants carries card data.

use oms_signer_api::ChannelError;

/// Failures while selecting the applet, parsing its answer or classifying the
/// certificate. Every variant is a refusal: nothing here can accept a card.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum KeycardError {
    #[error("no Keycard applet answered the SELECT")]
    AppletUnavailable,
    #[error("unsupported Keycard applet version 0x{0:04X}")]
    UnsupportedVersion(u16),
    #[error("the card returned a malformed SELECT response")]
    InvalidResponse,
    #[error("the card certificate is not a valid secp256k1 certificate")]
    InvalidCertificate,
    #[error("card rejected a command with status 0x{0:04X}")]
    CardRejected(u16),
    #[error("card channel failed: {0}")]
    Channel(ChannelError),
}
