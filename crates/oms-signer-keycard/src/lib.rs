//! Keycard Applet 4.0 / 4.0.1 signing backend.
//!
//! Implemented so far: one `SELECT` with a strict parse of the application information
//! template and the 98-byte certificate, a CA-issuer label recovered from that
//! certificate, Secure Channel v2, authorization that sends the PIN only after the
//! identity checks, and reading the public account fields the `Signer` contract
//! requires, along with ECDSA signing and same-card reauthorization.
//!
//! Protocol facts, file digests and the production / test CA anchors are fixed in
//! `test-vectors/keycard/sources.json`; the approved dependency set is listed in
//! `docs/03-架构设计.md` section 6.1.
#![forbid(unsafe_code)]

mod account;
mod apdu;
mod authorize;
mod backup;
mod credentials;
mod error;
mod identify;
mod identity;
mod info;
mod random;
mod reset;
mod secret;
mod secure_channel;
mod setup;
mod signer;
mod tlv;
mod trust;
mod wallet;

pub use authorize::{
    AuthorizedSession, CARD_CHALLENGE_LEN, CardTrust, authorize, authorize_locked,
};
pub use backup::{encode_identity_backup, parse_identity_backup};
pub use credentials::{
    CredentialMutationError, CredentialSetupStatus, PendingCredentials, change_pin_once_if,
    unblock_pin_once_if, verify_credential_setup, verify_credential_setup_locked,
    verify_pin_locked_once, verify_pin_once,
};
pub use error::KeycardError;
pub use identify::{CardPresence, Identification, identify, identify_presence};
pub use identity::{CERTIFICATE_LEN, COMPRESSED_PUBLIC_KEY_LEN, CardIssuer, DeclaredIdentity};
pub use info::{APPLICATION_VERSION, ApplicationInfo, ApplicationStatus, Capabilities};
pub use random::{HKDF_SALT_LEN, RandomError, RandomSource, SystemRandom, handshake_salt};
pub use reset::{
    INS_FACTORY_RESET, ResetError, ResetOutcome, ResetReadback, ResetSession, ResetStep,
    factory_reset_command, verify_reset_readback,
};
pub use secret::{
    BIP39_SEED_LEN, CARD_PIN_LEN, CARD_PUK_LEN, CardPin, CardPuk, PendingWallet, SESSION_KEY_LEN,
    SESSION_OKM_LEN, SessionKeys,
};
pub use secure_channel::SecureChannel;
pub use setup::{IdentitySetupStatus, PendingIdentity, verify_identity_write};
pub use signer::KeycardSigner;
pub use trust::{TEST_CA_ANCHOR, TrustAnchors};
pub use wallet::{ExpectedWalletAccount, WalletSetupStatus, verify_wallet};

#[cfg(test)]
mod account_tests;

#[cfg(test)]
mod backup_tests;

#[cfg(test)]
mod card_double;

#[cfg(test)]
mod credentials_tests;

#[cfg(test)]
mod entropy_tests;

#[cfg(test)]
mod schnorr_tests;

#[cfg(test)]
mod signer_tests;

#[cfg(test)]
mod select_tests;

#[cfg(test)]
mod reset_tests;

#[cfg(test)]
mod setup_tests;

#[cfg(test)]
mod wallet_tests;
