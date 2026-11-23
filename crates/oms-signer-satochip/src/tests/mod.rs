use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use bitcoin::secp256k1::{Message, PublicKey, Secp256k1};
use oms_signer_api::{
    CancellationToken, CardChannel, ChannelError, DerivationPath, InterruptReason, ItemFailure,
    ItemResult, SignOutcome, SignProgressListener, SignatureAlgorithm, SignerError, SigningItem,
    SigningPlan,
};
use serde_json::Value;

use crate::{
    ProtocolError, RandomSource,
    apdu::{self, CLA_SATOCHIP, CommandApdu},
    secret::UpstreamSecretKey,
    secure_channel::{SecureChannel, derive_keys},
};

const CRYPTO_VECTORS: &str = include_str!("../../../../test-vectors/satochip/crypto-vectors.json");
const SIGNER_VECTORS: &str = include_str!("../../../../test-vectors/satochip/signer-vectors.json");
const FIRST_USE_VECTORS: &str =
    include_str!("../../../../test-vectors/satochip/first-use-vectors.json");

pub(crate) struct FakeChannel {
    responses: Mutex<VecDeque<Result<Vec<u8>, ChannelError>>>,
    commands: Mutex<Vec<Vec<u8>>>,
    connected: AtomicBool,
    closes: Mutex<usize>,
}

impl FakeChannel {
    pub(crate) fn new(responses: Vec<Result<Vec<u8>, ChannelError>>) -> Self {
        Self {
            responses: Mutex::new(responses.into()),
            commands: Mutex::new(Vec::new()),
            connected: AtomicBool::new(true),
            closes: Mutex::new(0),
        }
    }

    pub(crate) fn commands(&self) -> Vec<Vec<u8>> {
        self.commands.lock().expect("commands lock").clone()
    }

    fn close_count(&self) -> usize {
        *self.closes.lock().expect("close lock")
    }

    fn remaining_responses(&self) -> usize {
        self.responses.lock().expect("response lock").len()
    }
}

impl CardChannel for FakeChannel {
    fn transmit(&self, apdu: &[u8]) -> Result<Vec<u8>, ChannelError> {
        self.commands
            .lock()
            .map_err(|_| ChannelError::Transport)?
            .push(apdu.to_vec());
        self.responses
            .lock()
            .map_err(|_| ChannelError::Transport)?
            .pop_front()
            .unwrap_or(Err(ChannelError::Transport))
    }

    fn is_connected(&self) -> bool {
        self.connected.load(Ordering::SeqCst)
    }

    fn set_timeout(&self, _timeout: std::time::Duration) -> Result<(), ChannelError> {
        Ok(())
    }

    fn close(&self) {
        self.connected.store(false, Ordering::SeqCst);
        if let Ok(mut closes) = self.closes.lock() {
            *closes += 1;
        }
    }
}

pub(crate) struct FixedRandom {
    chunks: VecDeque<Vec<u8>>,
    fail: bool,
}

impl FixedRandom {
    pub(crate) fn new(chunks: Vec<Vec<u8>>) -> Self {
        Self {
            chunks: chunks.into(),
            fail: false,
        }
    }

    fn failing() -> Self {
        Self {
            chunks: VecDeque::new(),
            fail: true,
        }
    }
}

impl RandomSource for FixedRandom {
    fn fill_bytes(&mut self, destination: &mut [u8]) -> Result<(), ProtocolError> {
        if self.fail {
            return Err(ProtocolError::Random);
        }
        let chunk = self.chunks.pop_front().ok_or(ProtocolError::Random)?;
        if chunk.len() != destination.len() {
            return Err(ProtocolError::Random);
        }
        destination.copy_from_slice(&chunk);
        Ok(())
    }
}

fn bootstrap_responses() -> Vec<Result<Vec<u8>, ChannelError>> {
    vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(
            signer_vector_bytes(&["status", "response_data_supported_profile"]),
            0x9000,
        )),
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(with_status(Vec::new(), 0x9000)),
        signer_vector_response(&["identity", "encrypted_authentikey_response_counter_4"]),
    ]
}

fn first_use_responses(
    mut responses: Vec<Result<Vec<u8>, ChannelError>>,
) -> Vec<Result<Vec<u8>, ChannelError>> {
    let mut prefix = bootstrap_responses();
    prefix.append(&mut responses);
    prefix
}

fn first_use_vector_response(path: &[&str]) -> Result<Vec<u8>, ChannelError> {
    Ok(with_status(first_use_vector_bytes(path), 0x9000))
}

fn first_use_vector_bytes(path: &[&str]) -> Vec<u8> {
    let vectors: Value = serde_json::from_str(FIRST_USE_VECTORS).expect("valid first-use vectors");
    let mut value = &vectors;
    for segment in path {
        value = value
            .get(*segment)
            .expect("required first-use vector field");
    }
    hex_bytes(value.as_str().expect("first-use vector field is a string"))
}

fn authorized_signer(
    responses: Vec<Result<Vec<u8>, ChannelError>>,
) -> (crate::SatochipSigner, Arc<FakeChannel>) {
    let bootstrap_card = FakeChannel::new(bootstrap_responses());
    let mut bootstrap_random = test_handshake_random();
    let identity = crate::SatochipSigner::bootstrap_identity_with_random(
        &bootstrap_card,
        synthetic_pin(),
        &mut bootstrap_random,
    )
    .expect("identity bootstrap");
    let expected: [u8; 33] =
        signer_vector_bytes(&["identity", "authentikey_public_key_compressed"])
            .try_into()
            .expect("compressed Authentikey");
    let identity = identity
        .confirm(&expected)
        .expect("independent identity match");

    let card = Arc::new(FakeChannel::new(authorized_responses(responses)));
    let channel: Arc<dyn CardChannel> = card.clone();
    let mut random = test_handshake_random();
    let signer = crate::SatochipSigner::authorize_with_random(
        channel,
        synthetic_pin(),
        identity,
        &mut random,
    )
    .expect("authorized synthetic signer");
    (signer, card)
}

fn authorized_responses(
    mut responses: Vec<Result<Vec<u8>, ChannelError>>,
) -> Vec<Result<Vec<u8>, ChannelError>> {
    let mut prefix = vec![
        Ok(with_status(Vec::new(), 0x9000)),
        Ok(with_status(
            signer_vector_bytes(&["status", "response_data_supported_profile"]),
            0x9000,
        )),
        Ok(with_status(
            vector_bytes(&["handshake", "response_payload"]),
            0x9000,
        )),
        Ok(with_status(Vec::new(), 0x9000)),
    ];
    prefix.append(&mut responses);
    prefix
}

#[derive(Default)]
struct RecordingListener(Mutex<Vec<ItemResult>>);

impl RecordingListener {
    fn results(&self) -> Vec<ItemResult> {
        self.0.lock().expect("listener lock").clone()
    }
}

impl SignProgressListener for RecordingListener {
    fn on_item(&self, result: ItemResult) {
        self.0.lock().expect("listener lock").push(result);
    }
}

struct CancelAfterFirstItem {
    token: CancellationToken,
    results: Mutex<Vec<ItemResult>>,
}

impl CancelAfterFirstItem {
    fn new(token: CancellationToken) -> Self {
        Self {
            token,
            results: Mutex::new(Vec::new()),
        }
    }

    fn results(&self) -> Vec<ItemResult> {
        self.results.lock().expect("listener lock").clone()
    }
}

impl SignProgressListener for CancelAfterFirstItem {
    fn on_item(&self, result: ItemResult) {
        let mut results = self.results.lock().expect("listener lock");
        results.push(result);
        self.token.cancel();
    }
}

fn signer_vector_item(id: u32) -> SigningItem {
    SigningItem {
        id,
        path: signer_vector_string(&["signing", "path"])
            .parse()
            .expect("signing path"),
        sighash: signer_vector_bytes(&["signing", "sighash_sha256"])
            .try_into()
            .expect("sighash"),
        expected_public_key: signer_vector_bytes(&["signing", "expected_public_key_compressed"])
            .try_into()
            .expect("expected public key"),
        algorithm: SignatureAlgorithm::Ecdsa,
        bip86_output_key: None,
    }
}

fn signer_vector_response(path: &[&str]) -> Result<Vec<u8>, ChannelError> {
    Ok(with_status(signer_vector_bytes(path), 0x9000))
}

fn synthetic_pin() -> crate::SecretPin {
    crate::SecretPin::new(vec![9, 8, 7, 6]).expect("synthetic PIN length")
}

fn test_handshake_random() -> FixedRandom {
    FixedRandom::new(vec![vector_bytes(&[
        "handshake",
        "client_ephemeral_private_scalar_test_only",
    ])])
}

fn authentikey() -> PublicKey {
    let uncompressed = vector_bytes(&["handshake", "authentikey_public_key_uncompressed"]);
    let mut compressed = vec![0x02 | (uncompressed[64] & 1)];
    compressed.extend_from_slice(&uncompressed[1..33]);
    PublicKey::from_slice(&compressed).expect("synthetic Authentikey")
}

fn command<'a>(ins: u8, data: &'a [u8]) -> CommandApdu<'a> {
    CommandApdu::new(CLA_SATOCHIP, ins, 0, 0, data)
}

fn response_envelope(iv: &[u8], ciphertext: &[u8]) -> Vec<u8> {
    let mut response = iv.to_vec();
    response.extend_from_slice(&(ciphertext.len() as u16).to_be_bytes());
    response.extend_from_slice(ciphertext);
    response
}

fn vector_bytes(path: &[&str]) -> Vec<u8> {
    hex_bytes(&vector_string(path))
}

fn signer_vector_bytes(path: &[&str]) -> Vec<u8> {
    hex_bytes(&signer_vector_string(path))
}

fn signer_vector_string(path: &[&str]) -> String {
    let vectors: Value = serde_json::from_str(SIGNER_VECTORS).expect("valid signer vectors");
    let mut value = &vectors;
    for segment in path {
        value = value.get(*segment).expect("required signer vector field");
    }
    value
        .as_str()
        .expect("signer vector field is a string")
        .to_owned()
}

fn vector_array<const N: usize>(path: &[&str]) -> [u8; N] {
    vector_bytes(path)
        .try_into()
        .unwrap_or_else(|_| panic!("vector has the wrong byte length: {path:?}"))
}

fn vector_string(path: &[&str]) -> String {
    let vectors: Value =
        serde_json::from_str(CRYPTO_VECTORS).expect("valid Satochip crypto vectors");
    let mut value = &vectors;
    for segment in path {
        value = value.get(*segment).expect("required vector field");
    }
    value
        .as_str()
        .expect("vector field is a hexadecimal string")
        .to_owned()
}

pub(crate) fn with_status(mut data: Vec<u8>, status_word: u16) -> Vec<u8> {
    data.extend_from_slice(&status_word.to_be_bytes());
    data
}

pub(crate) fn hex_bytes(value: &str) -> Vec<u8> {
    assert_eq!(
        value.len() % 2,
        0,
        "hex value must have an even number of digits"
    );
    value
        .as_bytes()
        .chunks(2)
        .map(|pair| {
            let high = (pair[0] as char).to_digit(16).expect("hex digit") as u8;
            let low = (pair[1] as char).to_digit(16).expect("hex digit") as u8;
            (high << 4) | low
        })
        .collect()
}

fn v016_status_bytes() -> Vec<u8> {
    let vectors: Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/v0.16/signer-vectors.json"
    ))
    .expect("vectors");
    hex_bytes(vectors["status_supported"].as_str().expect("status"))
}

fn flip_response_iv_byte(response: &[u8], iv_offset: usize, mask: u8) -> Vec<u8> {
    assert!(
        iv_offset < 12,
        "only flip random IV prefix bits, keep counter intact"
    );
    assert!(
        response.len() > 20,
        "response must hold 16-byte IV, 2-byte length, ciphertext and SW"
    );
    let mut tampered = response.to_vec();
    tampered[iv_offset] ^= mask;
    tampered
}

mod identity_probe;
mod secure_channel;
mod signer;
#[path = "../tests_v016.rs"]
mod v016;
