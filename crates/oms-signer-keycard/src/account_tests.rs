//! Authorization and account reading against a simulated v2 card.
//!
//! The handshake is the fixed one from `v2-vectors.json`, so the session keys are known
//! and the card double can answer encrypted commands with the same CCM library. Key
//! material for the account comes from the official BIP32 test vectors, and the command
//! shapes from `account-vectors.json`; the card double only plays the applet.

use std::collections::{BTreeMap, VecDeque};
use std::str::FromStr;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use aes::Aes128;
use bitcoin::bip32::Xpub;
use ccm::aead::{AeadInOut, KeyInit};
use ccm::consts::{U8, U13};
use ccm::{Ccm, Tag};
use oms_signer_api::{CardChannel, ChannelError, ChildNumber, DerivationPath};
use serde_json::Value;

use crate::authorize::authorize_with_random;
use crate::{CardPin, CardTrust, KeycardError, RandomError, RandomSource, TrustAnchors};

type Cipher = Ccm<Aes128, U8, U13>;
const TAG_LEN: usize = 8;

fn json(text: &str) -> Value {
    serde_json::from_str(text).expect("fixed vector parses")
}

fn vectors() -> (Value, Value, Value) {
    (
        json(include_str!(
            "../../../test-vectors/keycard/v2-vectors.json"
        )),
        json(include_str!(
            "../../../test-vectors/keycard/account-vectors.json"
        )),
        json(include_str!("../../../test-vectors/bip/bip32.json")),
    )
}

fn bytes(value: &Value) -> Vec<u8> {
    hex::decode(value.as_str().expect("hex vector")).expect("hex")
}

struct FixedRandom(VecDeque<Vec<u8>>);

impl RandomSource for FixedRandom {
    fn fill_bytes(&mut self, destination: &mut [u8]) -> Result<(), RandomError> {
        destination.copy_from_slice(&self.0.pop_front().ok_or(RandomError)?);
        Ok(())
    }
}

/// BIP32 vector 1 nodes keyed by path, taken straight from the official vectors.
struct Nodes(BTreeMap<String, Xpub>);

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
            nodes.insert(path, xpub);
        }
        Self(nodes)
    }

    fn get(&self, path: &str) -> &Xpub {
        self.0
            .get(path)
            .unwrap_or_else(|| panic!("no vector node {path}"))
    }
}

fn path_name(children: &[ChildNumber]) -> String {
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

struct CardState {
    counter: [u8; 13],
    pin: String,
    pin_tries: u8,
    pin_verified: bool,
    connected: bool,
    handshake: Vec<u8>,
    select: Vec<u8>,
    timeout_pin: bool,
}

struct SimulatedCard {
    state: Mutex<CardState>,
    log: Arc<Mutex<Vec<Vec<u8>>>>,
    nodes: Nodes,
    host_to_card: [u8; 16],
    card_to_host: [u8; 16],
}

impl SimulatedCard {
    fn new(v2: &Value, bip32: &Value) -> Self {
        let mut select = vec![
            0xA4, 111, 2, 2, 4, 0, 0x8C, 1, 0x13, 0x8E, 0, 0x8D, 1, 1, 0x8A, 98,
        ];
        select.extend_from_slice(&bytes(&v2["certificate"]));
        select.extend_from_slice(&[0x90, 0]);
        Self {
            state: Mutex::new(CardState {
                counter: [0; 13],
                pin: String::new(),
                pin_tries: 3,
                pin_verified: false,
                connected: true,
                handshake: bytes(&v2["handshake_response"]),
                select,
                timeout_pin: false,
            }),
            log: Arc::new(Mutex::new(Vec::new())),
            nodes: Nodes::from_vectors(bip32),
            host_to_card: bytes(&v2["host_to_card"]).try_into().expect("key"),
            card_to_host: bytes(&v2["card_to_host"]).try_into().expect("key"),
        }
    }

    fn with_pin(self, pin: &str) -> Self {
        self.state.lock().expect("state").pin = pin.to_owned();
        self
    }

    fn timing_out_on_pin(self) -> Self {
        self.state.lock().expect("state").timeout_pin = true;
        self
    }

    fn commands(&self) -> Vec<Vec<u8>> {
        self.log.lock().expect("log").clone()
    }

    /// Decrypts one secured APDU and returns the inner APDU.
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

    /// Seals one response. A card response is `ciphertext || tag || 9000`, without an
    /// APDU header.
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

    /// Plays the applet for one decrypted command.
    fn handle(&self, state: &mut CardState, inner: &[u8]) -> (Vec<u8>, u16) {
        let header = [inner[0], inner[1], inner[2], inner[3]];
        let length = usize::from(inner[4]);
        let data = &inner[5..5 + length];
        match header[1] {
            0x20 => {
                if data == state.pin.as_bytes() {
                    state.pin_verified = true;
                    (Vec::new(), 0x9000)
                } else {
                    state.pin_tries = state.pin_tries.saturating_sub(1);
                    (Vec::new(), 0x63C0 | u16::from(state.pin_tries))
                }
            }
            0xF2 => (
                vec![0xA3, 9, 0x02, 1, state.pin_tries, 0x02, 1, 5, 0x01, 1, 0xFF],
                0x9000,
            ),
            0xC2 => self.export(state, header, data),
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
            // Applet 4.0 refuses an extended master key.
            return (Vec::new(), 0x6985);
        }
        let node = self.nodes.get(&name);
        // The applet exports the point uncompressed.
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
}

impl CardChannel for SimulatedCard {
    fn transmit(&self, apdu: &[u8]) -> Result<Vec<u8>, ChannelError> {
        let mut state = self.state.lock().expect("state");
        if !state.connected {
            return Err(ChannelError::Disconnected);
        }
        match (apdu[0], apdu[1]) {
            (0x00, 0xA4) => Ok(state.select.clone()),
            (0x80, 0x10) => Ok(state.handshake.clone()),
            (0x80, 0x18) => {
                let inner = self.open_request(&mut state, apdu);
                self.log.lock().expect("log").push(inner.clone());
                if state.timeout_pin && inner[1] == 0x20 {
                    return Err(ChannelError::Timeout);
                }
                let (data, status) = self.handle(&mut state, &inner);
                Ok(self.sealed_response(&mut state, &data, status))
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

fn anchors(v2: &Value) -> TrustAnchors {
    TrustAnchors::new(
        vec![bytes(&v2["ca_public_key"]).try_into().expect("anchor")],
        vec![],
    )
}

fn random(v2: &Value) -> FixedRandom {
    FixedRandom(VecDeque::from([
        bytes(&v2["salt"]),
        bytes(&v2["host_private_key"]),
    ]))
}

fn trusted_card(v2: &Value) -> [u8; 33] {
    bytes(&v2["certificate"])[..33]
        .try_into()
        .expect("identity key")
}

fn pin(value: &Value) -> CardPin {
    CardPin::new(
        value["synthetic_test_pin"]
            .as_str()
            .expect("test PIN")
            .as_bytes(),
    )
    .expect("six digits")
}

fn path(children: &[u32]) -> DerivationPath {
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

#[test]
fn a_card_that_is_neither_production_nor_trusted_gets_no_pin_and_no_handshake() {
    let (v2, _, bip32) = vectors();
    // No production anchor and no trusted card: the test-CA card is not enough.
    let untrusted = TrustAnchors::test_cards_only();
    let mut card = SimulatedCard::new(&v2, &bip32);
    let trust = CardTrust::new(&untrusted, &[]);
    assert_eq!(
        authorize_with_random(&mut card, &trust, &mut random(&v2)).map(|_| ()),
        Err(KeycardError::UntrustedCard)
    );
    assert!(
        card.commands().is_empty(),
        "no secure exchange may follow an untrusted card"
    );
    assert!(!card.is_connected(), "the session must end");
}

#[test]
fn a_broken_handshake_never_reaches_the_pin() {
    let (mut v2, _, bip32) = vectors();
    let mut response = bytes(&v2["handshake_response"]);
    response[70] ^= 0x01;
    v2["handshake_response"] = Value::String(hex::encode(response));
    let anchors = anchors(&v2);
    let trusted = [trusted_card(&v2)];
    let mut card = SimulatedCard::new(&v2, &bip32).with_pin("246810");
    let trust = CardTrust::new(&anchors, &trusted);
    assert_eq!(
        authorize_with_random(&mut card, &trust, &mut random(&v2)).map(|_| ()),
        Err(KeycardError::AuthenticationFailed)
    );
    assert!(
        card.commands().is_empty(),
        "a failed handshake must not send a PIN"
    );
}

#[test]
fn an_explicitly_trusted_card_authorizes_and_sends_one_pin() {
    let (v2, account, bip32) = vectors();
    let anchors = anchors(&v2);
    let trusted = [trusted_card(&v2)];
    let mut card = SimulatedCard::new(&v2, &bip32).with_pin("246810");
    let trust = CardTrust::new(&anchors, &trusted);
    {
        let mut session =
            authorize_with_random(&mut card, &trust, &mut random(&v2)).expect("authorized");
        session
            .verify_pin(&pin(&account))
            .expect("the card accepts the PIN");
    }
    let commands = card.commands();
    assert_eq!(commands.len(), 1);
    assert_eq!(
        commands[0][1], 0x20,
        "the first secure command is VERIFY PIN"
    );
    assert_eq!(commands[0][2..4], [0, 0]);
    assert_eq!(
        hex::encode(&commands[0][5..]),
        account["commands"]["verify_pin"]["data"]
            .as_str()
            .expect("PIN bytes")
    );
}

#[test]
fn a_wrong_pin_reports_the_authenticated_tries_and_ends_the_channel() {
    let (v2, account, bip32) = vectors();
    let anchors = anchors(&v2);
    let trusted = [trusted_card(&v2)];
    let mut card = SimulatedCard::new(&v2, &bip32).with_pin("999999");
    let trust = CardTrust::new(&anchors, &trusted);
    {
        let mut session =
            authorize_with_random(&mut card, &trust, &mut random(&v2)).expect("authorized");
        assert_eq!(
            session.verify_pin(&pin(&account)),
            Err(KeycardError::WrongPin { remaining: 2 })
        );
        // The rejection came inside the authenticated envelope, so the host counter and
        // the card counter no longer agree: the channel must not be reused.
        assert_eq!(
            session.read_status().map(|_| ()),
            Err(KeycardError::SecureChannelClosed)
        );
    }
    let commands = card.commands();
    assert_eq!(commands.len(), 1, "the PIN was sent exactly once");
    assert_eq!(commands[0][1], 0x20);
}

#[test]
fn the_authenticated_status_reports_the_remaining_tries() {
    let (v2, _, bip32) = vectors();
    let anchors = anchors(&v2);
    let trusted = [trusted_card(&v2)];
    let mut card = SimulatedCard::new(&v2, &bip32);
    let trust = CardTrust::new(&anchors, &trusted);
    {
        let mut session =
            authorize_with_random(&mut card, &trust, &mut random(&v2)).expect("authorized");
        let status = session.read_status().expect("authenticated status");
        assert_eq!(status.pin_tries(), 3);
        assert_eq!(status.puk_tries(), 5);
        assert!(status.keys_initialized());
    }
    let commands = card.commands();
    assert_eq!(
        commands.len(),
        1,
        "the status read is the only secure command"
    );
    assert_eq!(commands[0][1], 0xF2);
}

#[test]
fn a_pin_timeout_is_not_resent_and_ends_the_session() {
    let (v2, account, bip32) = vectors();
    let anchors = anchors(&v2);
    let trusted = [trusted_card(&v2)];
    let mut card = SimulatedCard::new(&v2, &bip32)
        .with_pin("246810")
        .timing_out_on_pin();
    let trust = CardTrust::new(&anchors, &trusted);
    {
        let mut session =
            authorize_with_random(&mut card, &trust, &mut random(&v2)).expect("authorized");
        assert_eq!(
            session.verify_pin(&pin(&account)),
            Err(KeycardError::Channel(ChannelError::Timeout))
        );
        // The counter state is unknown after a timeout: nothing may follow.
        assert!(session.read_status().is_err());
    }
    let commands = card.commands();
    assert_eq!(commands.len(), 1, "the PIN was sent exactly once");
    assert_eq!(commands[0][1], 0x20);
}

#[test]
fn the_account_matches_the_official_bip32_vector() {
    let (v2, account, bip32) = vectors();
    let nodes = Nodes::from_vectors(&bip32);
    let anchors = anchors(&v2);
    let trusted = [trusted_card(&v2)];
    let mut card = SimulatedCard::new(&v2, &bip32).with_pin("246810");
    let trust = CardTrust::new(&anchors, &trusted);
    let mut session =
        authorize_with_random(&mut card, &trust, &mut random(&v2)).expect("authorized");
    session.verify_pin(&pin(&account)).expect("PIN");

    let requested = path(&[0x8000_0000, 1]);
    let account_info = session.read_account(&requested).expect("account");
    drop(session);

    let account_node = nodes.get("m/0h/1");
    let parent_node = nodes.get("m/0h");
    assert_eq!(account_info.path, requested);
    assert_eq!(account_info.chain_code, account_node.chain_code.to_bytes());
    assert_eq!(account_info.public_key, account_node.public_key.serialize());
    assert_eq!(
        account_info.parent_fingerprint,
        parent_node.fingerprint().to_bytes()
    );
    assert_eq!(
        account_info.parent_fingerprint,
        account_node.parent_fingerprint.to_bytes()
    );
    // BIP32 test vector 1 master fingerprint, published with the vector.
    assert_eq!(account_info.master_fingerprint, [0x34, 0x42, 0x19, 0x3e]);
}

#[test]
fn reading_the_master_path_never_asks_for_the_master_chain_code() {
    let (v2, account, bip32) = vectors();
    let anchors = anchors(&v2);
    let trusted = [trusted_card(&v2)];
    let mut card = SimulatedCard::new(&v2, &bip32).with_pin("246810");
    let trust = CardTrust::new(&anchors, &trusted);
    {
        let mut session =
            authorize_with_random(&mut card, &trust, &mut random(&v2)).expect("authorized");
        session.verify_pin(&pin(&account)).expect("PIN");
        assert_eq!(
            session.read_account(&path(&[])),
            Err(KeycardError::ChainCodeUnavailable)
        );
    }
    let commands = card.commands();
    assert_eq!(commands.len(), 1, "only the PIN was sent");
}

#[test]
fn account_reads_use_the_pinned_command_shapes_and_never_ask_for_private_keys() {
    let (v2, account, bip32) = vectors();
    let anchors = anchors(&v2);
    let trusted = [trusted_card(&v2)];
    let mut card = SimulatedCard::new(&v2, &bip32).with_pin("246810");
    let trust = CardTrust::new(&anchors, &trusted);
    {
        let mut session =
            authorize_with_random(&mut card, &trust, &mut random(&v2)).expect("authorized");
        session.verify_pin(&pin(&account)).expect("PIN");
        session
            .read_account(&path(&[0x8000_0000, 1]))
            .expect("account");
    }

    let commands = card.commands();
    assert_eq!(
        commands.len(),
        4,
        "PIN, master public, parent public, account extended"
    );
    for (index, name) in [
        "verify_pin",
        "export_master_public",
        "export_parent_public",
        "export_account_extended",
    ]
    .iter()
    .enumerate()
    {
        let expected = &account["commands"][name];
        assert_eq!(
            hex::encode(&commands[index][..4]),
            expected["header"].as_str().expect("header"),
            "{name} header"
        );
        assert_eq!(
            hex::encode(&commands[index][5..]),
            expected["data"].as_str().expect("data"),
            "{name} data"
        );
    }
    for command in &commands {
        if command[1] == 0xC2 {
            assert_ne!(
                command[3], 0x00,
                "a private-key export would use P2 = 0x00 and must never be sent"
            );
        }
    }
}
