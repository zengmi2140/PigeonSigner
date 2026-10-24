use oms_signer_api::ChannelError;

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
