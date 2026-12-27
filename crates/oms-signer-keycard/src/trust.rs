//! Trust anchors used to label the issuer of a card certificate.
//!
//! A certificate recovers to exactly one CA public key; this type only answers which
//! label that key has earned. Whether a label may be used for signing is decided
//! elsewhere, so an anchor list cannot by itself approve anything.
//!
//! The test anchor is pinned in `test-vectors/keycard/sources.json` and confirmed by
//! the official CLI, the SDK and the 4.0 documentation. No production anchor is
//! compiled in: the manifest records a single candidate (the SDK default, which also
//! matches the official Keycard v2 announcement) and keeps the documented value as a
//! conflict, and the production path stays disabled until a production card proves
//! which one verifies real certificates. See `docs/zh-CN/development/testing/hardware-card-testing.md`
//! for production CA verification. Callers pass trusted production keys explicitly.

use crate::identity::CardIssuer;

/// Bytes in a compressed SEC1 public key.
const COMPRESSED_PUBLIC_KEY_LEN: usize = 33;

/// The Keycard test-card CA anchor, from the pinned official SDK and CLI.
pub const TEST_CA_ANCHOR: [u8; COMPRESSED_PUBLIC_KEY_LEN] = [
    0x02, 0x58, 0x77, 0x22, 0x0a, 0xaa, 0xe6, 0xe5, 0x4a, 0x6f, 0x97, 0x46, 0x02, 0xd5, 0x99, 0x5c,
    0x0f, 0xe2, 0x4a, 0x3e, 0xa7, 0xdd, 0xab, 0xd8, 0x64, 0x4b, 0xec, 0x79, 0x5b, 0x9d, 0xa0, 0x07,
    0x43,
];

/// CA public keys the caller trusts, split by the label the card earns.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct TrustAnchors {
    production: Vec<[u8; COMPRESSED_PUBLIC_KEY_LEN]>,
    test: Vec<[u8; COMPRESSED_PUBLIC_KEY_LEN]>,
}

impl TrustAnchors {
    /// Builds an anchor set. A key listed as both production and test is
    /// classified as production.
    pub fn new(
        production: Vec<[u8; COMPRESSED_PUBLIC_KEY_LEN]>,
        test: Vec<[u8; COMPRESSED_PUBLIC_KEY_LEN]>,
    ) -> Self {
        Self { production, test }
    }

    /// An anchor set that only recognises test cards.
    pub fn test_cards_only() -> Self {
        Self::new(Vec::new(), vec![TEST_CA_ANCHOR])
    }

    /// Labels the CA key a certificate recovered to.
    pub fn classify(&self, ca_public_key: &[u8; COMPRESSED_PUBLIC_KEY_LEN]) -> CardIssuer {
        if self.production.contains(ca_public_key) {
            CardIssuer::Production
        } else if self.test.contains(ca_public_key) {
            CardIssuer::Test
        } else {
            CardIssuer::Other
        }
    }
}

#[cfg(test)]
mod tests {
    use super::{TEST_CA_ANCHOR, TrustAnchors};
    use crate::identity::CardIssuer;

    const OTHER: [u8; 33] = [
        0x02, 0x9a, 0xb9, 0x9e, 0xe1, 0xe7, 0xa7, 0x1b, 0xdf, 0x45, 0xb3, 0xf9, 0xc5, 0x8c, 0x99,
        0x86, 0x6f, 0xf1, 0x29, 0x4d, 0x2c, 0x1e, 0x30, 0x4e, 0x22, 0x8a, 0x86, 0xe1, 0x0c, 0x33,
        0x43, 0x50, 0x1c,
    ];

    #[test]
    fn an_empty_anchor_set_labels_every_certificate_as_other() {
        assert_eq!(
            TrustAnchors::default().classify(&TEST_CA_ANCHOR),
            CardIssuer::Other
        );
    }

    #[test]
    fn test_cards_only_recognises_the_pinned_test_anchor() {
        let anchors = TrustAnchors::test_cards_only();
        assert_eq!(anchors.classify(&TEST_CA_ANCHOR), CardIssuer::Test);
        assert_eq!(anchors.classify(&OTHER), CardIssuer::Other);
    }

    #[test]
    fn a_production_label_wins_over_a_test_label() {
        let anchors = TrustAnchors::new(vec![OTHER], vec![OTHER]);
        assert_eq!(anchors.classify(&OTHER), CardIssuer::Production);
        assert_eq!(anchors.classify(&TEST_CA_ANCHOR), CardIssuer::Other);
    }
}
