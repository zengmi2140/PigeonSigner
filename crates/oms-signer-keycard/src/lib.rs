//! Keycard Applet 4.0 / 4.0.1 signing backend.
//!
//! Read-only identification is implemented: one `SELECT`, a strict parse of the
//! application information template and the 98-byte certificate, and a CA-issuer
//! label recovered from that certificate. The secure channel, PIN flow and account
//! reading are not implemented yet, so nothing here claims a protocol or real-card
//! result.
//!
//! Protocol facts, file digests and the production / test CA anchors are fixed in
//! `test-vectors/keycard/sources.json`; the approved dependency set is listed in
//! `docs/03-架构设计.md` section 6.1.
#![forbid(unsafe_code)]

mod apdu;
mod error;
mod identify;
mod identity;
mod info;
mod random;
mod secret;
mod trust;

pub use error::KeycardError;
pub use identify::{Identification, identify};
pub use identity::{CERTIFICATE_LEN, COMPRESSED_PUBLIC_KEY_LEN, CardIssuer, DeclaredIdentity};
pub use info::{APPLICATION_VERSION, ApplicationInfo, Capabilities};
pub use random::{HKDF_SALT_LEN, RandomError, RandomSource, SystemRandom, handshake_salt};
pub use secret::{SESSION_KEY_LEN, SESSION_OKM_LEN, SessionKeys};
pub use trust::{TEST_CA_ANCHOR, TrustAnchors};

#[cfg(test)]
mod pinned_primitives;

#[cfg(test)]
mod select_tests;
