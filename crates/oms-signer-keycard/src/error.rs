//! Identification and secure channel failures.

use oms_signer_api::ChannelError;

/// Failures while identifying a card or using its secure channel.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum KeycardError {
    #[error("no Keycard applet answered the SELECT")]
    AppletUnavailable,
    #[error("unsupported Keycard applet version 0x{0:04X}")]
    UnsupportedVersion(u16),
    #[error("the card returned a malformed response")]
    InvalidResponse,
    #[error("the card certificate is not a valid secp256k1 certificate")]
    InvalidCertificate,
    #[error("card rejected a command with status 0x{0:04X}")]
    CardRejected(u16),
    #[error("the card did not advertise Secure Channel v2")]
    SecureChannelUnavailable,
    #[error("could not generate fresh handshake randomness")]
    RandomUnavailable,
    #[error("card response authentication failed")]
    AuthenticationFailed,
    #[error("unauthenticated outer status 0x{0:04X}")]
    OuterStatus(u16),
    #[error("the secure channel is closed")]
    SecureChannelClosed,
    #[error("a secure exchange is already in progress")]
    ExchangeInProgress,
    #[error("a secure response has no matching request")]
    UnexpectedResponse,
    #[error("the secure channel counter is exhausted")]
    CounterExhausted,
    #[error("the command does not fit a short secure APDU")]
    CommandTooLong,
    #[error("card channel failed: {0}")]
    Channel(ChannelError),
}
