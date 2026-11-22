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
use bitcoin::NetworkKind;
use bitcoin::bip32::{ChildNumber as Bip32ChildNumber, Xpriv, Xpub};
use bitcoin::secp256k1::{Keypair, Message, Scalar, Secp256k1};
use ccm::aead::{AeadInOut, KeyInit};
use ccm::consts::{U8, U13};
use ccm::{Ccm, Tag};
use oms_signer_api::{CardChannel, ChannelError, ChildNumber, DerivationPath};
use serde_json::Value;
use sha2::{Digest, Sha256};

use crate::{
    CardPin, CardTrust, RandomError, RandomSource, TrustAnchors, authorize::authorize_with_random,
};

type Cipher = Ccm<Aes128, U8, U13>;
const TAG_LEN: usize = 8;
/// IdentApplet AID `A0 00 00 08 04 00 01 04 01`, instance 1.
const IDENT_APPLET_AID: [u8; 9] = [0xA0, 0x00, 0x00, 0x08, 0x04, 0x00, 0x01, 0x04, 0x01];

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
    /// Return a signature whose DER (or BIP340 R||S) is corrupted.
    CorruptSignature,
    /// Return a public key the plan did not ask for.
    WrongPublicKey,
    /// Corrupt the CCM tag on the first signing response.
    CorruptTag,
    /// Reject the command with a card status word.
    Reject(u16),
    /// Fail the transport.
    Disconnect,
    /// Fail the transport when the given SIGN command (1-based) arrives.
    DisconnectOnSign(usize),
}

/// How the double answers `GET CHALLENGE`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum ChallengeBehaviour {
    Honest,
    /// Answer one byte short of the requested length.
    Short,
    /// Reject the command with the applet's bad-parameter status word.
    Rejected,
}

/// The double's card randomness: a ramp, so a shifted or reordered copy cannot pass.
pub(crate) fn challenge_bytes() -> [u8; 32] {
    let mut bytes = [0u8; 32];
    for (index, byte) in bytes.iter_mut().enumerate() {
        *byte = index as u8;
    }
    bytes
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
    wallet: Option<Xpriv>,
    /// The fixed-vector mode represents a card that already holds a key.
    empty: bool,
    timeout_pin: bool,
    lose_init_response: bool,
    lose_load_response: bool,
    lose_change_pin_response: bool,
    lose_unblock_pin_response: bool,
    fail_init: bool,
    sign: SignBehaviour,
    signs_seen: usize,
    selects: usize,
    /// The main applet gate: when false, every command including SELECT is refused.
    main_identity: bool,
    /// Whether the IdentApplet answers SELECT with the certificate.
    ident_certificate: bool,
    /// Whether SELECT advertises the factory-reset capability bit.
    factory_reset: bool,
    /// Applies the reset but loses its response.
    lose_reset_response: bool,
    /// Answers the handshake with a corrupted signature.
    bad_handshake: bool,
    /// Every plaintext factory reset that reached the applet.
    resets: Vec<Vec<u8>>,
    /// How the applet answers `GET CHALLENGE`.
    challenge: ChallengeBehaviour,
}

pub(crate) struct SimulatedCard {
    state: Mutex<CardState>,
    log: Arc<Mutex<Vec<Vec<u8>>>>,
    nodes: Nodes,
    certificate: Vec<u8>,
    host_to_card: [u8; 16],
    card_to_host: [u8; 16],
}

impl SimulatedCard {
    fn new(vectors: &Vectors) -> Self {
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
                wallet: None,
                empty: false,
                timeout_pin: false,
                lose_init_response: false,
                lose_load_response: false,
                lose_change_pin_response: false,
                lose_unblock_pin_response: false,
                fail_init: false,
                sign: SignBehaviour::Honest,
                signs_seen: 0,
                selects: 0,
                main_identity: true,
                ident_certificate: true,
                factory_reset: true,
                lose_reset_response: false,
                bad_handshake: false,
                resets: Vec::new(),
                challenge: ChallengeBehaviour::Honest,
            }),
            log: Arc::new(Mutex::new(Vec::new())),
            nodes: Nodes::from_vectors(&vectors.bip32),
            certificate: bytes(&vectors.v2["certificate"]),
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

    /// A card whose `GET CHALLENGE` answer is one byte short.
    pub(crate) fn with_short_challenge(self: &Arc<Self>) -> Arc<Self> {
        self.state.lock().expect("state").challenge = ChallengeBehaviour::Short;
        Arc::clone(self)
    }

    /// A card that refuses `GET CHALLENGE` with the applet's bad-parameter status.
    pub(crate) fn with_rejected_challenge(self: &Arc<Self>) -> Arc<Self> {
        self.state.lock().expect("state").challenge = ChallengeBehaviour::Rejected;
        Arc::clone(self)
    }

    /// A card whose applet gate refuses every command because it holds no identity.
    pub(crate) fn without_identity(self: &Arc<Self>) -> Arc<Self> {
        let mut state = self.state.lock().expect("state");
        state.main_identity = false;
        state.ident_certificate = false;
        Arc::clone(self)
    }

    /// A card whose main applet refuses while the IdentApplet still returns a
    /// certificate, the inconsistent state identification must reject.
    pub(crate) fn refusing_with_ident_certificate(self: &Arc<Self>) -> Arc<Self> {
        let mut state = self.state.lock().expect("state");
        state.main_identity = false;
        state.ident_certificate = true;
        Arc::clone(self)
    }

    /// A card whose IdentApplet returns no certificate while the main applet answers.
    pub(crate) fn with_empty_ident_applet(self: &Arc<Self>) -> Arc<Self> {
        self.state.lock().expect("state").ident_certificate = false;
        Arc::clone(self)
    }

    /// A card whose SELECT does not advertise the factory-reset capability.
    pub(crate) fn without_factory_reset(self: &Arc<Self>) -> Arc<Self> {
        self.state.lock().expect("state").factory_reset = false;
        Arc::clone(self)
    }

    /// Answers the handshake with a corrupted signature.
    pub(crate) fn with_bad_handshake(self: &Arc<Self>) -> Arc<Self> {
        self.state.lock().expect("state").bad_handshake = true;
        Arc::clone(self)
    }

    /// Applies FACTORY RESET but loses its response.
    pub(crate) fn losing_reset_response(self: &Arc<Self>) -> Arc<Self> {
        self.state.lock().expect("state").lose_reset_response = true;
        Arc::clone(self)
    }

    /// Commands that carried the plaintext factory reset.
    pub(crate) fn reset_commands(&self) -> Vec<Vec<u8>> {
        self.state.lock().expect("state").resets.clone()
    }

    pub(crate) fn with_pin_tries(self: &Arc<Self>, tries: u8) -> Arc<Self> {
        self.state.lock().expect("state").pin_tries = tries;
        Arc::clone(self)
    }

    pub(crate) fn with_puk(self: &Arc<Self>, puk: &str) -> Arc<Self> {
        let mut state = self.state.lock().expect("state");
        state.puk = Some(puk.to_owned());
        state.puk_tries = 5;
        Arc::clone(self)
    }

    pub(crate) fn with_puk_tries(self: &Arc<Self>, tries: u8) -> Arc<Self> {
        self.state.lock().expect("state").puk_tries = tries;
        Arc::clone(self)
    }

    pub(crate) fn losing_change_pin_response(self: &Arc<Self>) -> Arc<Self> {
        self.state.lock().expect("state").lose_change_pin_response = true;
        Arc::clone(self)
    }

    pub(crate) fn losing_unblock_pin_response(self: &Arc<Self>) -> Arc<Self> {
        self.state.lock().expect("state").lose_unblock_pin_response = true;
        Arc::clone(self)
    }

    pub(crate) fn change_pin_commands(&self) -> Vec<Vec<u8>> {
        self.commands()
            .into_iter()
            .filter(|command| command.get(1) == Some(&0x21))
            .collect()
    }

    pub(crate) fn unblock_pin_commands(&self) -> Vec<Vec<u8>> {
        self.commands()
            .into_iter()
            .filter(|command| command.get(1) == Some(&0x22))
            .collect()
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

    /// Commands that carried a BIP39 seed inside the secure channel.
    pub(crate) fn load_key_commands(&self) -> Vec<Vec<u8>> {
        self.commands()
            .into_iter()
            .filter(|command| command.get(1) == Some(&0xD0))
            .collect()
    }

    /// The key UID the card would report for the wallet it currently holds.
    pub(crate) fn wallet_key_uid(&self) -> Option<[u8; 32]> {
        let state = self.state.lock().expect("state");
        let master = state.wallet.as_ref()?;
        Some(
            Sha256::digest(
                master
                    .private_key
                    .public_key(&Secp256k1::new())
                    .serialize_uncompressed(),
            )
            .as_slice()
            .try_into()
            .expect("sha256"),
        )
    }

    pub(crate) fn has_wallet(&self) -> bool {
        self.state.lock().expect("state").wallet.is_some()
    }

    /// A card with no master key, as before its wallet is installed.
    pub(crate) fn without_wallet(self: &Arc<Self>) -> Arc<Self> {
        self.state.lock().expect("state").empty = true;
        Arc::clone(self)
    }

    /// A card that already holds this seed, as after a completed wallet setup.
    pub(crate) fn with_wallet(self: &Arc<Self>, seed: &[u8]) -> Arc<Self> {
        let mut state = self.state.lock().expect("state");
        state.wallet = Some(Xpriv::new_master(NetworkKind::Main, seed).expect("seed"));
        state.empty = false;
        Arc::clone(self)
    }

    /// Applies the LOAD KEY but loses its response, the result-unknown case.
    pub(crate) fn losing_load_response(self: &Arc<Self>) -> Arc<Self> {
        self.state.lock().expect("state").lose_load_response = true;
        Arc::clone(self)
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
                    if data == pin.as_bytes() {
                        state.pin_tries = 3;
                    }
                    (Vec::new(), 0x9000)
                } else {
                    state.pin_tries = state.pin_tries.saturating_sub(1);
                    (Vec::new(), 0x63C0 | u16::from(state.pin_tries))
                }
            }
            0x21 => {
                if !state.pin_verified || state.pin.is_none() {
                    return (Vec::new(), 0x6985);
                }
                if header[2] != 0x00 || header[3] != 0x00 {
                    return (Vec::new(), 0x6A86);
                }
                if data.len() != 6 || !data.iter().all(u8::is_ascii_digit) {
                    return (Vec::new(), 0x6A80);
                }
                state.pin = std::str::from_utf8(data).ok().map(str::to_owned);
                state.pin_tries = 3;
                state.pin_verified = true;
                (Vec::new(), 0x9000)
            }
            0x22 => {
                if state.pin.is_none() {
                    return (Vec::new(), 0x6D00);
                }
                if state.pin_tries != 0 {
                    return (Vec::new(), 0x6985);
                }
                if data.len() != 18 || !data.iter().all(u8::is_ascii_digit) {
                    return (Vec::new(), 0x6A80);
                }
                let provided_puk = std::str::from_utf8(&data[..12]).ok();
                if state.puk.as_deref() != provided_puk || state.puk_tries == 0 {
                    state.puk_tries = state.puk_tries.saturating_sub(1);
                    return (Vec::new(), 0x63C0 | u16::from(state.puk_tries));
                }
                state.pin = std::str::from_utf8(&data[12..18]).ok().map(str::to_owned);
                state.pin_tries = 3;
                state.pin_verified = true;
                state.puk_tries = 5;
                (Vec::new(), 0x9000)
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
                        if state.wallet.is_some() || !state.empty {
                            0xFF
                        } else {
                            0x00
                        },
                    ],
                    0x9000,
                )
            }
            0x84 => self.challenge(state, header),
            0xD0 => self.load_key(state, header, data),
            0xC2 => self.export(state, header, data),
            0xC0 if header[3] == 0x03 => self.sign_schnorr(state, header, data),
            0xC0 => self.sign(state, header, data),
            _ => (Vec::new(), 0x6A81),
        }
    }

    /// Applies `GET CHALLENGE`: P1 is the byte count, and no PIN is involved.
    fn challenge(&self, state: &mut CardState, header: [u8; 4]) -> (Vec<u8>, u16) {
        let length = usize::from(header[2]);
        if length == 0 || length > 245 || header[3] != 0 {
            return (Vec::new(), 0x6A86);
        }
        match state.challenge {
            ChallengeBehaviour::Honest => (challenge_bytes()[..length].to_vec(), 0x9000),
            ChallengeBehaviour::Short => (challenge_bytes()[..length - 1].to_vec(), 0x9000),
            ChallengeBehaviour::Rejected => (Vec::new(), 0x6A86),
        }
    }

    /// Applies LOAD KEY P1 = 0x03 and answers with SHA-256 of the new master public key.
    fn load_key(&self, state: &mut CardState, header: [u8; 4], data: &[u8]) -> (Vec<u8>, u16) {
        if !state.pin_verified {
            return (Vec::new(), 0x6985);
        }
        if header[2] != 0x03 || header[3] != 0 {
            return (Vec::new(), 0x6A86);
        }
        if !(16..=64).contains(&data.len()) {
            return (Vec::new(), 0x6A80);
        }
        let master = Xpriv::new_master(NetworkKind::Main, data).expect("applet seed bounds");
        let key_uid = Sha256::digest(
            master
                .private_key
                .public_key(&Secp256k1::new())
                .serialize_uncompressed(),
        )
        .to_vec();
        state.wallet = Some(master);
        (key_uid, 0x9000)
    }

    /// Derives the node a command names: from the loaded wallet when it has one, from the
    /// fixed BIP32 vector otherwise.
    fn node_for(&self, state: &CardState, name: &str) -> Option<(Xpub, Xpriv)> {
        match &state.wallet {
            Some(master) => derive_node(master, name),
            None => Some((*self.nodes.xpub(name), *self.nodes.xpriv(name))),
        }
    }

    fn select_response(&self, state: &CardState) -> Vec<u8> {
        let status = match state.pin {
            Some(_) => 0x10 | state.pin_tries,
            None => 0,
        };
        let uid = state.wallet.as_ref().map(|master| {
            Sha256::digest(
                master
                    .private_key
                    .public_key(&Secp256k1::new())
                    .serialize_uncompressed(),
            )
        });
        let mut body = vec![0x02, 2, 4, 0, 0x8C, 1, status, 0x8E];
        match &uid {
            Some(uid) => {
                body.push(32);
                body.extend_from_slice(uid);
            }
            None => body.push(0),
        }
        body.extend_from_slice(&[0x8D, 1, if state.factory_reset { 0x11 } else { 0x01 }]);
        body.extend_from_slice(&[0x8A, 98]);
        body.extend_from_slice(&self.certificate);
        // Applet 4.0 reports one byte less than the content it emitted; the parser accepts
        // it. The applet writes lengths above 127 in the single-byte long form.
        let mut response = vec![0xA4];
        let declared = body.len() - 1;
        if declared > 0x7F {
            response.extend_from_slice(&[0x81, declared as u8]);
        } else {
            response.push(declared as u8);
        }
        response.extend_from_slice(&body);
        response.extend_from_slice(&[0x90, 0]);
        response
    }

    /// BIP340 signing with the caller's TapTweak, as the pinned applet does: normalize
    /// the derived key, add the tweak, normalize again, then sign `R || S`.
    fn sign_schnorr(&self, state: &CardState, header: [u8; 4], data: &[u8]) -> (Vec<u8>, u16) {
        if header[2] != 0x01 {
            return (Vec::new(), 0x6A86);
        }
        if !state.pin_verified {
            return (Vec::new(), 0x6985);
        }
        if data.len() < 64 {
            return (Vec::new(), 0x6A80);
        }
        let Some(children) = decode_path(&data[64..]) else {
            return (Vec::new(), 0x6A80);
        };
        let name = path_name(&children);
        let Some((_, xpriv)) = self.node_for(state, &name) else {
            return (Vec::new(), 0x6A80);
        };
        let secp = Secp256k1::new();
        let Ok(scalar) = Scalar::from_be_bytes(data[32..64].try_into().expect("32-byte tweak"))
        else {
            return (Vec::new(), 0x6A80);
        };
        let keypair = Keypair::from_secret_key(&secp, &xpriv.private_key);
        let Ok(tweaked) = keypair.add_xonly_tweak(&secp, &scalar) else {
            return (Vec::new(), 0x6A80);
        };
        let digest = Message::from_digest(data[..32].try_into().expect("32-byte digest"));
        let mut signature = secp
            .sign_schnorr_no_aux_rand(&digest, &tweaked)
            .as_ref()
            .to_vec();
        if state.sign == SignBehaviour::CorruptSignature {
            let last = signature.len() - 1;
            signature[last] ^= 0x01;
        }
        let mut point = xpriv
            .private_key
            .public_key(&secp)
            .serialize_uncompressed()
            .to_vec();
        if state.sign == SignBehaviour::WrongPublicKey {
            // A different valid key: the backend must compare it, not fail to parse it.
            let other = bitcoin::secp256k1::SecretKey::from_slice(&[1u8; 32]).expect("key");
            point = other.public_key(&secp).serialize_uncompressed().to_vec();
        }
        let mut body = vec![0x80, 65];
        body.extend_from_slice(&point);
        body.extend_from_slice(&[0x88, 64]);
        body.extend_from_slice(&signature);
        let mut template = vec![0xA0, 0x81, body.len() as u8];
        template.extend_from_slice(&body);
        (template, 0x9000)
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
        let Some((node, _)) = self.node_for(state, &name) else {
            return (Vec::new(), 0x6A80);
        };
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
        let Some((_, xpriv)) = self.node_for(state, &name) else {
            return (Vec::new(), 0x6A80);
        };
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
                let aid = apdu.get(5..14);
                if aid == Some(&crate::apdu::KEYCARD_INSTANCE_AID[..]) {
                    // The applet resets its secure channel and verification state on SELECT.
                    state.selects += 1;
                    state.counter = [0; 13];
                    state.pin_verified = false;
                    if !state.main_identity {
                        return Ok(vec![0x69, 0x85]);
                    }
                    Ok(self.select_response(&state))
                } else if aid == Some(&IDENT_APPLET_AID[..]) {
                    // The IdentApplet answers with its certificate, or with nothing at all.
                    if !state.ident_certificate {
                        return Ok(vec![0x90, 0]);
                    }
                    let mut response = self.certificate.clone();
                    response.extend_from_slice(&[0x90, 0]);
                    Ok(response)
                } else {
                    Ok(vec![0x6A, 0x82])
                }
            }
            (0x80, 0xFD) => {
                // Plaintext reset: magic P1/P2, then the wallet, credentials and channel keys.
                if !state.main_identity {
                    return Ok(vec![0x69, 0x85]);
                }
                state.resets.push(apdu.to_vec());
                if apdu.get(2) != Some(&0xAA) || apdu.get(3) != Some(&0x55) {
                    return Ok(vec![0x6A, 0x86]);
                }
                state.pin = None;
                state.puk = None;
                state.pin_tries = 3;
                state.puk_tries = 5;
                state.pin_verified = false;
                state.wallet = None;
                state.empty = true;
                state.counter = [0; 13];
                if state.lose_reset_response {
                    state.lose_reset_response = false;
                    return Err(ChannelError::Timeout);
                }
                Ok(vec![0x90, 0])
            }
            (0x80, 0x10) => {
                let mut handshake = state.handshake.clone();
                if state.bad_handshake {
                    let last = handshake.len() - 1;
                    handshake[last] ^= 1;
                }
                Ok(handshake)
            }
            (0x80, 0x18) => {
                let inner = self.open_request(&mut state, apdu);
                self.log.lock().expect("log").push(inner.clone());
                if state.timeout_pin && inner[1] == 0x20 {
                    return Err(ChannelError::Timeout);
                }
                if state.lose_load_response && inner[1] == 0xD0 {
                    state.lose_load_response = false;
                    let _ = self.handle(&mut state, &inner);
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
                if state.lose_change_pin_response && inner[1] == 0x21 {
                    state.lose_change_pin_response = false;
                    let _ = self.handle(&mut state, &inner);
                    return Err(ChannelError::Timeout);
                }
                if state.lose_unblock_pin_response && inner[1] == 0x22 {
                    state.lose_unblock_pin_response = false;
                    let _ = self.handle(&mut state, &inner);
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

/// Derives one BIP32 node from a master key for a path such as `m/84h/0h/0h/0/0`.
fn derive_node(master: &Xpriv, name: &str) -> Option<(Xpub, Xpriv)> {
    let children: Vec<Bip32ChildNumber> = name
        .strip_prefix('m')?
        .split('/')
        .filter(|segment| !segment.is_empty())
        .map(|segment| match segment.strip_suffix('h') {
            Some(digits) => Bip32ChildNumber::from_hardened_idx(digits.parse().ok()?).ok(),
            None => Bip32ChildNumber::from_normal_idx(segment.parse().ok()?).ok(),
        })
        .collect::<Option<_>>()?;
    let secp = Secp256k1::new();
    let derived = master.derive_priv(&secp, &children).ok()?;
    let xpub = Xpub::from_priv(&secp, &derived);
    Some((xpub, derived))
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
