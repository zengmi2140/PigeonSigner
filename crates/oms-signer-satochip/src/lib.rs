#![forbid(unsafe_code)]

mod apdu;
mod error;
mod random;
mod secret;
mod secure_channel;
mod signer;

pub use error::SatochipError;
pub use secret::SecretPin;
pub use signer::{CardIdentity, ConfirmedCardIdentity, SatochipSigner};

pub(crate) use error::ProtocolError;
pub(crate) use random::RandomSource;
pub(crate) use secret::SecretBuffer;

#[cfg(test)]
mod tests;
