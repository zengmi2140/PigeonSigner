use oms_signer_api::{ChannelError, InterruptReason, SignerError};

/// Non-secret Satochip failures. The `Signer` trait maps these into its smaller
/// cross-backend error vocabulary at the API boundary.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum SatochipError {
    #[error("no compatible Satochip applet was selected")]
    AppletUnavailable,
    #[error("card profile does not match the selected or locked profile")]
    ProfileMismatch,
    #[error("card NFC is unavailable; use an external contact reader")]
    NfcDisabled,
    #[error("card derived key has expired")]
    DerivedKeyExpired,
    #[error("card command has been deprecated")]
    DeprecatedCommand,
    #[error("PIN must contain between 4 and 16 bytes")]
    InvalidPinLength,
    #[error("unsupported Satochip protocol version")]
    UnsupportedProtocol,
    #[error("unsupported Satochip applet version")]
    UnsupportedApplet,
    #[error("Satochip 2FA is enabled")]
    TwoFactorEnabled,
    #[error("Satochip wallet is not initialized")]
    Uninitialized,
    #[error("Satochip applet setup is incomplete")]
    SetupIncomplete,
    #[error("Satochip does not require a secure channel")]
    SecureChannelNotRequired,
    #[error("card rejected the PIN")]
    WrongPin { remaining: Option<u8> },
    #[error("card PIN is blocked")]
    PinBlocked,
    #[error("card authorization is required")]
    AuthorizationRequired,
    #[error("card identity does not match the trusted identity")]
    IdentityMismatch,
    #[error("invalid card Authentikey response")]
    InvalidAuthentikey,
    #[error("invalid card extended-key response")]
    InvalidExtendedKey,
    #[error("card signature is invalid")]
    InvalidSignature,
    #[error("derived public key does not match the signing plan")]
    PublicKeyMismatch,
    #[error("derivation path is deeper than the card supports")]
    PathTooDeep,
    #[error("card returned an unsupported response")]
    InvalidResponse,
    #[error("card rejected a command with status 0x{0:04X}")]
    CardRejected(u16),
    #[error("card channel failed: {0}")]
    Channel(ChannelError),
    #[error("secure-channel random source failed")]
    Random,
    #[error("card session has ended")]
    SessionEnded,
    #[error("signature algorithm is not supported")]
    UnsupportedAlgorithm,
    #[error("internal Satochip backend error")]
    Internal,
}

impl SatochipError {
    pub(crate) fn from_protocol(error: ProtocolError) -> Self {
        match error {
            ProtocolError::Channel(error) => Self::Channel(error),
            ProtocolError::StatusWord(0x9C13) => Self::DerivedKeyExpired,
            ProtocolError::StatusWord(0x9C26) => Self::DeprecatedCommand,
            ProtocolError::StatusWord(0x9C06) => Self::AuthorizationRequired,
            ProtocolError::StatusWord(0x9C04) => Self::SetupIncomplete,
            ProtocolError::StatusWord(0x9C0C) => Self::PinBlocked,
            ProtocolError::StatusWord(0x9C14) => Self::Uninitialized,
            ProtocolError::StatusWord(0x63C0) => Self::PinBlocked,
            ProtocolError::StatusWord(sw @ 0x63C1..=0x63CF) => Self::WrongPin {
                remaining: Some((sw & 0x0F) as u8),
            },
            ProtocolError::StatusWord(0x9C02) => Self::WrongPin { remaining: None },
            ProtocolError::StatusWord(status) => Self::CardRejected(status),
            ProtocolError::Signature => Self::InvalidSignature,
            ProtocolError::PublicKey | ProtocolError::UnverifiedIdentity => {
                Self::InvalidAuthentikey
            }
            ProtocolError::Random => Self::Random,
            ProtocolError::Closed => Self::SessionEnded,
            ProtocolError::InvalidCommand
            | ProtocolError::InvalidResponse
            | ProtocolError::InvalidEnvelope
            | ProtocolError::Counter
            | ProtocolError::Encryption
            | ProtocolError::Decryption => Self::InvalidResponse,
        }
    }

    pub(crate) fn signer_error(self) -> SignerError {
        match self {
            Self::Channel(
                ChannelError::NotConnected | ChannelError::Disconnected | ChannelError::Transport,
            ) => SignerError::Disconnected,
            Self::Channel(ChannelError::Timeout) => SignerError::Timeout,
            Self::AuthorizationRequired | Self::WrongPin { .. } | Self::PinBlocked => {
                SignerError::AuthorizationRequired
            }
            Self::PathTooDeep => SignerError::InvalidPath,
            Self::SessionEnded => SignerError::SessionEnded,
            Self::UnsupportedAlgorithm => SignerError::Unsupported,
            _ => SignerError::Internal,
        }
    }

    pub(crate) fn interrupt_reason(self) -> Option<InterruptReason> {
        match self {
            Self::Channel(
                ChannelError::NotConnected | ChannelError::Disconnected | ChannelError::Transport,
            ) => Some(InterruptReason::Disconnected),
            Self::Channel(ChannelError::Timeout) => Some(InterruptReason::Timeout),
            Self::AuthorizationRequired | Self::WrongPin { .. } | Self::PinBlocked => {
                Some(InterruptReason::AuthorizationRequired)
            }
            _ => None,
        }
    }
}

/// Protocol failures use fixed, non-secret descriptions.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub(crate) enum ProtocolError {
    #[error("card channel failed")]
    Channel(#[from] ChannelError),
    #[error("invalid command APDU")]
    InvalidCommand,
    #[error("invalid response APDU")]
    InvalidResponse,
    #[error("card returned a non-success status")]
    StatusWord(u16),
    #[error("invalid secure-channel envelope")]
    InvalidEnvelope,
    #[error("unverified card identity permits only PIN and Authentikey bootstrap")]
    UnverifiedIdentity,
    #[error("secure-channel counter is invalid")]
    Counter,
    #[error("secure-channel encryption failed")]
    Encryption,
    #[error("secure-channel decryption failed")]
    Decryption,
    #[error("invalid card signature")]
    Signature,
    #[error("invalid card public key")]
    PublicKey,
    #[error("secure-channel random source failed")]
    Random,
    #[error("secure channel is closed")]
    Closed,
}
