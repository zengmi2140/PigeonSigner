//! Raw APDU transport implemented by the platform (docs/04 section 2).
//!
//! The channel carries bytes only; it knows nothing about Satochip or secure
//! channels. One connection corresponds to one card tap.

use std::time::Duration;

/// Transport errors. Platform exceptions are converted in the shell.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum ChannelError {
    #[error("no card connected")]
    NotConnected,
    #[error("card connection lost")]
    Disconnected,
    #[error("card did not answer in time")]
    Timeout,
    #[error("card transport failed")]
    Transport,
}

/// Methods take `&self` so foreign (UniFFI) implementations can be used directly.
pub trait CardChannel: Send + Sync {
    /// Sends one command APDU and returns the full response including SW1 SW2.
    fn transmit(&self, apdu: &[u8]) -> Result<Vec<u8>, ChannelError>;

    fn is_connected(&self) -> bool;

    fn set_timeout(&self, timeout: Duration) -> Result<(), ChannelError>;

    /// Ends this connection; later calls report `NotConnected`.
    fn close(&self);
}
