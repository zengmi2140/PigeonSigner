use std::collections::BTreeMap;
use std::collections::VecDeque;
use std::str::FromStr;
use std::sync::Arc;

use bitcoin::bip32::{Xpriv, Xpub};
use oms_signer_api::ChildNumber;
use serde_json::Value;

use super::simulated_card::SimulatedCard;
use crate::{CardPin, CardTrust, RandomError, RandomSource, TrustAnchors};

/// The fixed vectors this double plays against.
pub(crate) struct Vectors {
    pub(crate) v2: Value,
    pub(crate) account: Value,
    pub(crate) bip32: Value,
}

impl Vectors {
    pub(crate) fn load() -> Self {
        Self {
            v2: json(include_str!(
                "../../../../test-vectors/keycard/v2-vectors.json"
            )),
            account: json(include_str!(
                "../../../../test-vectors/keycard/account-vectors.json"
            )),
            bip32: json(include_str!("../../../../test-vectors/bip/bip32.json")),
        }
    }

    pub(crate) fn bytes(&self, value: &Value) -> Vec<u8> {
        bytes(value)
    }

    pub(crate) fn anchors(&self) -> TrustAnchors {
        TrustAnchors::new(
            vec![bytes(&self.v2["ca_public_key"]).try_into().expect("anchor")],
            vec![],
        )
    }

    pub(crate) fn random(&self) -> FixedRandom {
        FixedRandom(VecDeque::from([
            bytes(&self.v2["salt"]),
            bytes(&self.v2["host_private_key"]),
        ]))
    }

    pub(crate) fn trusted_card(&self) -> [u8; 33] {
        bytes(&self.v2["certificate"])[..33]
            .try_into()
            .expect("identity key")
    }

    pub(crate) fn trust(&self) -> CardTrust<'static> {
        // The trusted key list must outlive the borrow, so it is leaked in tests.
        let trusted: &'static [[u8; 33]] = Box::leak(vec![self.trusted_card()].into_boxed_slice());
        let anchors: &'static TrustAnchors = Box::leak(Box::new(self.anchors()));
        CardTrust::new(anchors, trusted)
    }

    pub(crate) fn pin(&self) -> CardPin {
        CardPin::new(
            self.account["synthetic_test_pin"]
                .as_str()
                .expect("test PIN")
                .as_bytes(),
        )
        .expect("six digits")
    }

    pub(crate) fn card(&self) -> Arc<SimulatedCard> {
        Arc::new(SimulatedCard::new(self))
    }
}

fn json(text: &str) -> Value {
    serde_json::from_str(text).expect("fixed vector parses")
}

pub(super) fn bytes(value: &Value) -> Vec<u8> {
    hex::decode(value.as_str().expect("hex vector")).expect("hex")
}

pub(crate) struct FixedRandom(VecDeque<Vec<u8>>);

impl RandomSource for FixedRandom {
    fn fill_bytes(&mut self, destination: &mut [u8]) -> Result<(), RandomError> {
        destination.copy_from_slice(&self.0.pop_front().ok_or(RandomError)?);
        Ok(())
    }
}

/// BIP32 test vector 1 nodes keyed by path.
pub(super) struct Nodes(BTreeMap<String, (Xpub, Xpriv)>);

impl Nodes {
    pub(super) fn from_vectors(bip32: &Value) -> Self {
        let vector = bip32["vectors"]
            .as_array()
            .expect("vectors")
            .iter()
            .find(|vector| vector["id"] == "bip32-vector1")
            .expect("BIP32 test vector 1");
        let mut nodes = BTreeMap::new();
        for chain in vector["chains"].as_array().expect("chains") {
            let path = chain["path"].as_str().expect("path").to_owned();
            let xpub = Xpub::from_str(chain["xpub"].as_str().expect("xpub")).expect("xpub");
            let xpriv = Xpriv::from_str(chain["xprv"].as_str().expect("xprv")).expect("xprv");
            nodes.insert(path, (xpub, xpriv));
        }
        Self(nodes)
    }

    pub(crate) fn xpub(&self, path: &str) -> &Xpub {
        &self
            .0
            .get(path)
            .unwrap_or_else(|| panic!("no vector node {path}"))
            .0
    }

    pub(super) fn xpriv(&self, path: &str) -> &Xpriv {
        &self
            .0
            .get(path)
            .unwrap_or_else(|| panic!("no vector node {path}"))
            .1
    }
}

pub(super) fn path_name(children: &[ChildNumber]) -> String {
    let mut name = String::from("m");
    for child in children {
        match child {
            ChildNumber::Normal(index) => name.push_str(&format!("/{index}")),
            ChildNumber::Hardened(index) => name.push_str(&format!("/{index}h")),
        }
    }
    name
}

pub(super) fn decode_path(data: &[u8]) -> Option<Vec<ChildNumber>> {
    if !data.len().is_multiple_of(4) {
        return None;
    }
    data.chunks(4)
        .map(|chunk| {
            let index = u32::from_be_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]);
            if index & 0x8000_0000 != 0 {
                ChildNumber::hardened(index & 0x7FFF_FFFF).ok()
            } else {
                ChildNumber::normal(index).ok()
            }
        })
        .collect()
}

/// The double's card randomness: a ramp, so a shifted or reordered copy cannot pass.
pub(crate) fn challenge_bytes() -> [u8; 32] {
    let mut bytes = [0u8; 32];
    for (index, byte) in bytes.iter_mut().enumerate() {
        *byte = index as u8;
    }
    bytes
}
