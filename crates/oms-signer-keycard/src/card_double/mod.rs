//! A simulated Keycard for the crate's tests.
//!
//! The handshake is the fixed one from `v2-vectors.json`, so the session keys are known
//! and the double can answer encrypted commands with the same CCM library the backend
//! uses. Key material comes from the official BIP32 test vectors: the double returns the
//! vector's public keys and chain codes for account reads and signs with the vector's
//! private keys, so a test can check the returned signature against a published key.

mod simulated_card;
mod vectors;

pub(crate) use simulated_card::{SignBehaviour, SimulatedCard, authorized, path};
pub(crate) use vectors::{Vectors, challenge_bytes};
