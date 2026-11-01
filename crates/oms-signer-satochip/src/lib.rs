//! Satochip card signing backend (docs/04 section 5): APDU framing, secure channel,
//! PIN verification, BIP32 derivation and digest signing over an injected `CardChannel`.
//! The card never sees the transaction; `oms-core` verifies every returned signature.
#![forbid(unsafe_code)]

mod apdu;
mod error;
mod initialization;
mod random;
mod secret;
mod secure_channel;
mod signer;

pub use error::SatochipError;
pub use initialization::{
    ExpectedCardAccount, InitializationCardState, InitializationError, InitializationPinKind,
    InitializationProgress, InitializationSession, InitializationTermination,
};
pub use secret::SecretPin;
pub use signer::{CardIdentity, ConfirmedCardIdentity, SatochipSigner};

pub(crate) use error::ProtocolError;
pub(crate) use random::RandomSource;
pub(crate) use secret::SecretBuffer;

#[cfg(test)]
mod tests;

#[cfg(test)]
mod initialization_tests;
