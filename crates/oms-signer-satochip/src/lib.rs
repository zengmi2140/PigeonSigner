//! Satochip card signing backend (docs/04 section 5): APDU framing, secure channel,
//! PIN verification, BIP32 derivation and digest signing over an injected `CardChannel`.
//! The card never sees the transaction; `oms-core` verifies every returned signature.
#![forbid(unsafe_code)]

mod apdu;
mod backup;
mod error;
mod factory_reset;
mod initialization;
mod pin_change;
mod profile;
mod random;
mod secret;
mod secure_channel;
mod signer;

pub use backup::{encode_identity_backup, parse_identity_backup};
pub use error::SatochipError;
pub use factory_reset::{
    FactoryResetError, FactoryResetOutcome, FactoryResetSession, FactoryResetStep,
};
pub use initialization::{
    CardRandomAvailability, ExpectedCardAccount, InitializationCardState, InitializationError,
    InitializationIdentityProbe, InitializationPinKind, InitializationProgress,
    InitializationSession, InitializationTermination, inspect_initialization_card_with_identity,
};
pub use pin_change::{
    PinCardStatus, PinChangeAttemptError, PinChangeError, change_pin_first_use_v012,
    change_pin_locked, check_pin_status, probe_pin_status_open, verify_pin_once,
};
pub use profile::{CardProfile, identify};
pub use secret::{CardRandom, SecretPin};
pub use signer::{
    CardIdentity, ConfirmedCardIdentity, SatochipAutoProbe, SatochipProbeOutcome, SatochipSigner,
    VerifiedSatochipChannel, probe_card_identity, probe_open_channel, probe_signing_identity,
    read_status_open, verify_backup_identity,
};

pub(crate) use error::ProtocolError;
pub(crate) use random::RandomSource;
pub(crate) use secret::SecretBuffer;

#[cfg(test)]
mod tests;

#[cfg(test)]
mod initialization_tests;

#[cfg(test)]
mod factory_reset_tests;

#[cfg(test)]
mod pin_change_tests;
