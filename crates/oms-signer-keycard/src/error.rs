//! Identification, secure channel, authorization and account-reading failures.

use oms_signer_api::{ChannelError, InterruptReason, SignerError};

/// Failures while identifying a card, using its secure channel or reading its
/// public account data. Every variant is a refusal; nothing here can approve a card.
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
    #[error("the card is neither a production-CA card nor an explicitly trusted one")]
    UntrustedCard,
    #[error("the card identity does not match the one this session locked")]
    IdentityMismatch,
    #[error("the PIN must be exactly six ASCII digits")]
    InvalidPin,
    #[error("the PUK must be exactly twelve ASCII digits")]
    InvalidPuk,
    #[error("the card already holds a PIN")]
    AlreadyInitialized,
    #[error("the card holds no PIN to verify")]
    NotInitialized,
    #[error("the card already holds a wallet")]
    AlreadySeeded,
    #[error("the card readback differs from the expected account")]
    ReadbackMismatch,
    #[error("the expected account is invalid")]
    InvalidExpectedAccount,
    #[error("the card rejected the PIN and {remaining} tries remain")]
    WrongPin { remaining: u8 },
    #[error("the card PIN is blocked")]
    PinBlocked,
    #[error("the card rejected the PUK and {remaining} tries remain")]
    WrongPuk { remaining: u8 },
    #[error("the card PUK is blocked")]
    PukBlocked,
    #[error("the card PIN is not blocked")]
    PinNotBlocked,
    #[error("the new PIN must differ from the card PUK's default duress prefix")]
    PinMatchesDuressDefault,
    #[error("the new PIN must differ from the current PIN")]
    SamePin,
    #[error("applet 4.0 does not export the master chain code")]
    ChainCodeUnavailable,
    #[error("the derivation path is deeper than the applet supports")]
    PathTooDeep,
    #[error("the card session has ended")]
    SessionEnded,
    #[error("the backend does not support this signature algorithm")]
    UnsupportedAlgorithm,
    #[error("the card derived a public key the plan did not ask for")]
    PublicKeyMismatch,
    #[error("the plan's BIP86 output key does not match its internal key")]
    TweakMismatch,
    #[error("the card returned an invalid signature")]
    InvalidSignature,
    #[error("card channel failed: {0}")]
    Channel(ChannelError),
}

impl KeycardError {
    /// Whether this failure ends the session but can be resumed after re-authorization.
    pub(crate) fn interrupt_reason(self) -> Option<InterruptReason> {
        match self {
            Self::Channel(
                ChannelError::NotConnected | ChannelError::Disconnected | ChannelError::Transport,
            ) => Some(InterruptReason::Disconnected),
            Self::Channel(ChannelError::Timeout) => Some(InterruptReason::Timeout),
            Self::UntrustedCard
            | Self::IdentityMismatch
            | Self::InvalidPin
            | Self::WrongPin { .. }
            | Self::PinBlocked => Some(InterruptReason::AuthorizationRequired),
            _ => None,
        }
    }

    /// Maps a failure into the cross-backend vocabulary at the `Signer` boundary.
    pub(crate) fn signer_error(self) -> SignerError {
        match self {
            Self::Channel(
                ChannelError::NotConnected | ChannelError::Disconnected | ChannelError::Transport,
            ) => SignerError::Disconnected,
            Self::Channel(ChannelError::Timeout) => SignerError::Timeout,
            Self::UntrustedCard
            | Self::IdentityMismatch
            | Self::InvalidPin
            | Self::WrongPin { .. }
            | Self::PinBlocked => SignerError::AuthorizationRequired,
            Self::PathTooDeep => SignerError::InvalidPath,
            Self::UnsupportedAlgorithm => SignerError::Unsupported,
            Self::SessionEnded | Self::SecureChannelClosed => SignerError::SessionEnded,
            Self::SecureChannelUnavailable | Self::ChainCodeUnavailable => SignerError::Unsupported,
            _ => SignerError::Internal,
        }
    }
}
