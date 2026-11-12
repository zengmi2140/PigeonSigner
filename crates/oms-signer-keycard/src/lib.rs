//! Keycard Applet 4.0 / 4.0.1 signing backend.
//!
//! Protocol facts, file digests and the production / test CA anchors are fixed in
//! `test-vectors/keycard/sources.json`; the approved dependency set is listed in
//! `docs/03-架构设计.md` section 6.1. This crate currently carries that dependency
//! baseline, the single randomness entry point and the session-key type. Identity
//! certificate parsing and Secure Channel v2 are not implemented yet, so nothing
//! here claims a protocol or real-card result.
#![forbid(unsafe_code)]

mod random;
mod secret;

pub use random::{HKDF_SALT_LEN, RandomError, RandomSource, SystemRandom, handshake_salt};
pub use secret::{SESSION_KEY_LEN, SESSION_OKM_LEN, SessionKeys};

#[cfg(test)]
mod pinned_primitives;
