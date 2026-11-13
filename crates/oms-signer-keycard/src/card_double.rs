//! A simulated Keycard for the crate's tests.
//!
//! The handshake is the fixed one from `v2-vectors.json`, so the session keys are known
//! and the double can answer encrypted commands with the same CCM library the backend
//! uses. Key material comes from the official BIP32 test vectors: the double returns the
//! vector's public keys and chain codes for account reads and signs with the vector's
//! private keys, so a test can check the returned signature against a published key.

use std::collections::{BTreeMap, VecDeque};
use std::str::FromStr;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use aes::Aes128;
use bitcoin::bip32::{Xpriv, Xpub};
use bitcoin::secp256k1::{Message, Secp256k1};
use ccm::aead::{AeadInOut, KeyInit};
use ccm::consts::{U8, U13};
use ccm::{Ccm, Tag};
use oms_signer_api::{CardChannel, ChannelError, ChildNumber, DerivationPath};
use serde_json::Value;

use crate::{
    CardPin, CardTrust, RandomError, RandomSource, TrustAnchors, authorize::authorize_with_random,
};

type Cipher = Ccm<Aes128, U8, U13>;
const TAG_LEN: usize = 8;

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
                "../../../test-vectors/keycard/v2-vectors.json"
            )),
            account: json(include_str!(
                "../../../test-vectors/keycard/account-vectors.json"
            )),
            bip32: json(include_str!("../../../test-vectors/bip/bip32.json")),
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

pub(crate) fn bytes(value: &Value) -> Vec<u8> {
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
pub(crate) struct Nodes(BTreeMap<String, (Xpub, Xpriv)>);

impl Nodes {
    fn from_vectors(bip32: &Value) -> Self {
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

    fn xpriv(&self, path: &str) -> &Xpriv {
        &self
            .0
            .get(path)
            .unwrap_or_else(|| panic!("no vector node {path}"))
            .1
    }
}

pub(crate) fn path_name(children: &[ChildNumber]) -> String {
    let mut name = String::from("m");
    for child in children {
        match child {
            ChildNumber::Normal(index) => name.push_str(&format!("/{index}")),
            ChildNumber::Hardened(index) => name.push_str(&format!("/{index}h")),
        }
    }
    name
}

fn decode_path(data: &[u8]) -> Option<Vec<ChildNumber>> {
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

/// How the double should answer the next SIGN command.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum SignBehaviour {
    Honest,
    /// Return a signature whose DER is corrupted.
    CorruptSignature,
    /// Corrupt the CCM tag on the first signing response.
    CorruptTag,
    /// Reject the command with a card status word.
    Reject(u16),
    /// Fail the transport.
    Disconnect,
    /// Fail the transport when the given SIGN command (1-based) arrives.
    DisconnectOnSign(usize),
}

struct CardState {
    counter: [u8; 13],
    pin: Option<String>,
    puk: Option<String>,
    pin_tries: u8,
    puk_tries: u8,
    pin_verified: bool,
    connected: bool,
    handshake: Vec<u8>,
    select: Vec<u8>,
    timeout_pin: bool,
    lose_init_response: bool,
    fail_init: bool,
    sign: SignBehaviour,
    signs_seen: usize,
    selects: usize,
}

pub(crate) struct SimulatedCard {
    state: Mutex<CardState>,
    log: Arc<Mutex<Vec<Vec<u8>>>>,
    nodes: Nodes,
    host_to_card: [u8; 16],
    card_to_host: [u8; 16],
}

impl SimulatedCard {
    fn new(vectors: &Vectors) -> Self {
        let mut select = vec![
            0xA4, 111, 2, 2, 4, 0, 0x8C, 1, 0x13, 0x8E, 0, 0x8D, 1, 1, 0x8A, 98,
        ];
        select.extend_from_slice(&bytes(&vectors.v2["certificate"]));
        select.extend_from_slice(&[0x90, 0]);
        Self {
            state: Mutex::new(CardState {
                counter: [0; 13],
                pin: Some(
                    vectors.account["synthetic_test_pin"]
                        .as_str()
                        .expect("test PIN")
                        .to_owned(),
                ),
                puk: None,
                pin_tries: 3,
                puk_tries: 5,
                pin_verified: false,
                connected: true,
                handshake: bytes(&vectors.v2["handshake_response"]),
                select,
                timeout_pin: false,
                lose_init_response: false,
                fail_init: false,
                sign: SignBehaviour::Honest,
                signs_seen: 0,
                selects: 0,
            }),
            log: Arc::new(Mutex::new(Vec::new())),
            nodes: Nodes::from_vectors(&vectors.bip32),
            host_to_card: bytes(&vectors.v2["host_to_card"]).try_into().expect("key"),
            card_to_host: bytes(&vectors.v2["card_to_host"]).try_into().expect("key"),
        }
    }

    pub(crate) fn with_pin(self: &Arc<Self>, pin: &str) -> Arc<Self> {
        let mut state = self.state.lock().expect("state");
        state.pin = Some(pin.to_owned());
        state.pin_tries = 3;
        Arc::clone(self)
    }

    /// A card that has an identity but no PIN yet, as after the identity write.
    pub(crate) fn without_pin(self: &Arc<Self>) -> Arc<Self> {
        let mut state = self.state.lock().expect("state");
        state.pin = None;
        state.puk = None;
        state.pin_tries = 3;
        state.puk_tries = 5;
        Arc::clone(self)
    }

    pub(crate) fn with_pin_tries(self: &Arc<Self>, tries: u8) -> Arc<Self> {
        self.state.lock().expect("state").pin_tries = tries;
        Arc::clone(self)
    }

    /// Applies the INIT but loses its response, the result-unknown case.
    pub(crate) fn losing_init_response(self: &Arc<Self>) -> Arc<Self> {
        self.state.lock().expect("state").lose_init_response = true;
        Arc::clone(self)
    }

    /// Fails the INIT transport without applying it, the other result-unknown case.
    pub(crate) fn failing_init_transport(self: &Arc<Self>) -> Arc<Self> {
        self.state.lock().expect("state").fail_init = true;
        Arc::clone(self)
    }

    /// Commands that carried credentials inside the secure channel.
    pub(crate) fn init_commands(&self) -> Vec<Vec<u8>> {
        self.commands()
            .into_iter()
            .filter(|command| command.get(1) == Some(&0xFE))
            .collect()
    }

    pub(crate) fn verify_pin_commands(&self) -> Vec<Vec<u8>> {
        self.commands()
            .into_iter()
            .filter(|command| command.get(1) == Some(&0x20))
            .collect()
    }

    pub(crate) fn timing_out_on_pin(self: &Arc<Self>) -> Arc<Self> {
        self.state.lock().expect("state").timeout_pin = true;
        Arc::clone(self)
    }

    pub(crate) fn signing(self: &Arc<Self>, behaviour: SignBehaviour) -> Arc<Self> {
        self.state.lock().expect("state").sign = behaviour;
        Arc::clone(self)
    }

    /// Simulates the card being re-presented on a fresh connection.
    pub(crate) fn reconnect(self: &Arc<Self>) -> Arc<Self> {
        let mut state = self.state.lock().expect("state");
        state.connected = true;
        state.counter = [0; 13];
        state.pin_verified = false;
        Arc::clone(self)
    }

    pub(crate) fn commands(&self) -> Vec<Vec<u8>> {
        self.log.lock().expect("log").clone()
    }

    pub(crate) fn selects(&self) -> usize {
        self.state.lock().expect("state").selects
    }

    pub(crate) fn node(&self, path: &str) -> &Xpub {
        self.nodes.xpub(path)
    }

    fn open_request(&self, state: &mut CardState, apdu: &[u8]) -> Vec<u8> {
        let payload = &apdu[5..];
        let (ciphertext, tag) = payload.split_at(payload.len() - TAG_LEN);
        let mut plaintext = ciphertext.to_vec();
        Cipher::new((&self.host_to_card).into())
            .decrypt_inout_detached(
                (&state.counter).into(),
                b"",
                plaintext.as_mut_slice().into(),
                &Tag::<U8>::try_from(tag).expect("tag"),
            )
            .expect("the card authenticates the request");
        plaintext
    }

    /// Seals one response: `ciphertext || tag || 9000`, without an APDU header.
    fn sealed_response(&self, state: &mut CardState, data: &[u8], status: u16) -> Vec<u8> {
        let mut plaintext = data.to_vec();
        plaintext.extend_from_slice(&status.to_be_bytes());
        let tag = Cipher::new((&self.card_to_host).into())
            .encrypt_inout_detached(
                (&state.counter).into(),
                b"",
                plaintext.as_mut_slice().into(),
            )
            .expect("card encrypts");
        for byte in state.counter.iter_mut().rev() {
            *byte = byte.wrapping_add(1);
            if *byte != 0 {
                break;
            }
        }
        let mut response = plaintext;
        response.extend_from_slice(&tag);
        response.extend_from_slice(&[0x90, 0]);
        response
    }

    fn handle(&self, state: &mut CardState, inner: &[u8]) -> (Vec<u8>, u16) {
        let header = [inner[0], inner[1], inner[2], inner[3]];
        let length = usize::from(inner[4]);
        let data = &inner[5..5 + length];
        match header[1] {
            0x20 => {
                let Some(pin) = state.pin.clone() else {
                    return (Vec::new(), 0x6D00);
                };
                if state.pin_tries == 0 {
                    return (Vec::new(), 0x6983);
                }
                let duress = state
                    .puk
                    .as_ref()
                    .is_some_and(|puk| data == &puk.as_bytes()[..6]);
                if data == pin.as_bytes() || duress {
                    state.pin_verified = true;
                    (Vec::new(), 0x9000)
                } else {
                    state.pin_tries = state.pin_tries.saturating_sub(1);
                    (Vec::new(), 0x63C0 | u16::from(state.pin_tries))
                }
            }
            0xFE => {
                if state.pin.is_some() {
                    return (Vec::new(), 0x6D00);
                }
                let Some((pin, puk, pin_tries, puk_tries)) = parse_init(data) else {
                    return (Vec::new(), 0x6A80);
                };
                state.pin = Some(pin);
                state.puk = Some(puk);
                state.pin_tries = pin_tries;
                state.puk_tries = puk_tries;
                (Vec::new(), 0x9000)
            }
            0xF2 => {
                if state.pin.is_none() {
                    return (Vec::new(), 0x6D00);
                }
                (
                    vec![
                        0xA3,
                        9,
                        0x02,
                        1,
                        state.pin_tries,
                        0x02,
                        1,
                        state.puk_tries,
                        0x01,
                        1,
                        0xFF,
                    ],
                    0x9000,
                )
            }
            0xC2 => self.export(state, header, data),
            0xC0 => self.sign(state, header, data),
            _ => (Vec::new(), 0x6A81),
        }
    }

    fn export(&self, state: &CardState, header: [u8; 4], data: &[u8]) -> (Vec<u8>, u16) {
        if !state.pin_verified {
            return (Vec::new(), 0x6985);
        }
        let Some(children) = decode_path(data) else {
            return (Vec::new(), 0x6A80);
        };
        let name = path_name(&children);
        let extended = match header[3] {
            0x01 => false,
            0x02 => true,
            _ => return (Vec::new(), 0x6A86),
        };
        if extended && name == "m" {
            return (Vec::new(), 0x6985);
        }
        let node = self.nodes.xpub(&name);
        let mut body = vec![0x80, 65];
        body.extend_from_slice(&node.public_key.serialize_uncompressed());
        if extended {
            body.push(0x82);
            body.push(32);
            body.extend_from_slice(&node.chain_code.to_bytes());
        }
        let mut template = vec![0xA1, body.len() as u8];
        template.extend_from_slice(&body);
        (template, 0x9000)
    }

    fn sign(&self, state: &CardState, header: [u8; 4], data: &[u8]) -> (Vec<u8>, u16) {
        if header[2] != 0x01 {
            return (Vec::new(), 0x6A86);
        }
        if header[3] != 0x00 {
            // Schnorr would need a 64-byte hash; this backend only sends ECDSA.
            return (Vec::new(), 0x6A86);
        }
        if !state.pin_verified {
            return (Vec::new(), 0x6985);
        }
        if data.len() < 32 {
            return (Vec::new(), 0x6A80);
        }
        let Some(children) = decode_path(&data[32..]) else {
            return (Vec::new(), 0x6A80);
        };
        let name = path_name(&children);
        let xpriv = self.nodes.xpriv(&name);
        let key = bitcoin::secp256k1::SecretKey::from_slice(&xpriv.private_key.secret_bytes())
            .expect("vector key");
        let message = Message::from_digest(
            data[..32]
                .try_into()
                .expect("the digest is exactly 32 bytes"),
        );
        let signature = Secp256k1::new().sign_ecdsa(&message, &key);
        let mut der = signature.serialize_der().to_vec();
        if state.sign == SignBehaviour::CorruptSignature {
            let last = der.len() - 1;
            der[last] ^= 0x01;
        }
        let point = key.public_key(&Secp256k1::new()).serialize_uncompressed();
        let mut body = vec![0x80, 65];
        body.extend_from_slice(&point);
        body.extend_from_slice(&der);
        let mut template = vec![0xA0, 0x81, body.len() as u8];
        template.extend_from_slice(&body);
        (template, 0x9000)
    }
}

impl CardChannel for SimulatedCard {
    fn transmit(&self, apdu: &[u8]) -> Result<Vec<u8>, ChannelError> {
        let mut state = self.state.lock().expect("state");
        if !state.connected {
            return Err(ChannelError::Disconnected);
        }
        match (apdu[0], apdu[1]) {
            (0x00, 0xA4) => {
                // The applet resets its secure channel and verification state on SELECT.
                state.selects += 1;
                state.counter = [0; 13];
                state.pin_verified = false;
                let mut select = state.select.clone();
                select[8] = match state.pin {
                    Some(_) => 0x10 | state.pin_tries,
                    None => 0,
                };
                Ok(select)
            }
            (0x80, 0x10) => Ok(state.handshake.clone()),
            (0x80, 0x18) => {
                let inner = self.open_request(&mut state, apdu);
                self.log.lock().expect("log").push(inner.clone());
                if state.timeout_pin && inner[1] == 0x20 {
                    return Err(ChannelError::Timeout);
                }
                if state.lose_init_response && inner[1] == 0xFE {
                    state.lose_init_response = false;
                    let _ = self.handle(&mut state, &inner);
                    return Err(ChannelError::Timeout);
                }
                if state.fail_init && inner[1] == 0xFE {
                    state.fail_init = false;
                    return Err(ChannelError::Timeout);
                }
                if inner[1] == 0xC0 {
                    state.signs_seen += 1;
                    match state.sign {
                        SignBehaviour::Reject(status) => {
                            return Ok(self.sealed_response(&mut state, &[], status));
                        }
                        SignBehaviour::Disconnect => return Err(ChannelError::Disconnected),
                        SignBehaviour::DisconnectOnSign(n) if state.signs_seen == n => {
                            state.connected = false;
                            return Err(ChannelError::Disconnected);
                        }
                        _ => {}
                    }
                }
                let (data, status) = self.handle(&mut state, &inner);
                let mut response = self.sealed_response(&mut state, &data, status);
                if inner[1] == 0xC0 && state.sign == SignBehaviour::CorruptTag {
                    let last_tag_byte = response.len() - 3;
                    response[last_tag_byte] ^= 1;
                }
                Ok(response)
            }
            _ => Err(ChannelError::Transport),
        }
    }

    fn is_connected(&self) -> bool {
        self.state.lock().expect("state").connected
    }

    fn set_timeout(&self, _timeout: Duration) -> Result<(), ChannelError> {
        Ok(())
    }

    fn close(&self) {
        self.state.lock().expect("state").connected = false;
    }
}

/// Parses an INIT payload with the applet's accepted lengths.
fn parse_init(data: &[u8]) -> Option<(String, String, u8, u8)> {
    let (data, pin_tries, puk_tries) = match data.len() {
        18 => (data, 3, 5),
        20 => (data, data[18], data[19]),
        _ => return None,
    };
    if !data[..18].iter().all(u8::is_ascii_digit) {
        return None;
    }
    let pin = std::str::from_utf8(&data[..6]).ok()?.to_owned();
    let puk = std::str::from_utf8(&data[6..18]).ok()?.to_owned();
    Some((pin, puk, pin_tries, puk_tries))
}

/// Authorizes the double with the fixed handshake.
pub(crate) fn authorized(
    vectors: &Vectors,
    card: &Arc<SimulatedCard>,
) -> Result<crate::AuthorizedSession, crate::KeycardError> {
    let channel: Arc<dyn CardChannel> = card.clone();
    authorize_with_random(channel, &vectors.trust(), &mut vectors.random(), None)
}

/// Builds a derivation path from raw indices (hardened bit set means hardened).
pub(crate) fn path(children: &[u32]) -> DerivationPath {
    let children = children
        .iter()
        .map(|index| {
            if index & 0x8000_0000 != 0 {
                ChildNumber::hardened(index & 0x7FFF_FFFF)
            } else {
                ChildNumber::normal(*index)
            }
            .expect("child")
        })
        .collect();
    DerivationPath::new(children).expect("path")
}
