mod identity_pki;
mod setup_import;
mod v012_random;

use crate::initialization::{
    ExpectedCardAccount, InitializationCardState, InitializationError, InitializationPinKind,
    InitializationProgress, InitializationSession, InitializationTermination, setup_payload,
};
use crate::{ProtocolError, RandomSource, SatochipError, SecretPin};
use aes::cipher::{BlockModeDecrypt, BlockModeEncrypt, KeyIvInit, block_padding::Pkcs7};
use bitcoin::bip32::Xpub;
use bitcoin::secp256k1::PublicKey;
use oms_signer_api::{CardChannel, ChannelError, DerivationPath};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Barrier, Mutex};
use std::time::Duration;
use zeroize::Zeroizing;

fn json(path: &str) -> serde_json::Value {
    serde_json::from_str(match path {
        "init" => include_str!("../../../../test-vectors/satochip/m7-init-vectors.json"),
        "crypto" => include_str!("../../../../test-vectors/satochip/crypto-vectors.json"),
        _ => include_str!("../../../../test-vectors/satochip/m7-readback.json"),
    })
    .unwrap()
}
fn two_stage_case(id: &str) -> serde_json::Value {
    let contract: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/m7-two-stage.json"
    ))
    .unwrap();
    contract["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|case| case["id"] == id)
        .unwrap()
        .clone()
}
fn hex(text: &str) -> Vec<u8> {
    (0..text.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&text[i..i + 2], 16).unwrap())
        .collect()
}
fn bytes(value: &serde_json::Value) -> Vec<u8> {
    hex(value.as_str().unwrap())
}
fn expected() -> ExpectedCardAccount {
    let vector = json("readback");
    ExpectedCardAccount {
        path: "m/84h/1h/0h".parse::<DerivationPath>().unwrap(),
        account_xpub: vector["account_tpub"]
            .as_str()
            .unwrap()
            .parse::<Xpub>()
            .unwrap()
            .encode(),
        child_0_0_public_key: bytes(&vector["child_0_0_public_key"]).try_into().unwrap(),
    }
}
fn session(kind: InitializationPinKind) -> Arc<InitializationSession> {
    Arc::new(
        InitializationSession::new(
            Box::new(Zeroizing::new(
                bytes(&json("readback")["seed_hex"]).try_into().unwrap(),
            )),
            SecretPin::new(b"1234".to_vec()).unwrap(),
            kind,
            expected(),
        )
        .unwrap(),
    )
}
struct FixtureRandom;
impl RandomSource for FixtureRandom {
    fn fill_bytes(&mut self, out: &mut [u8]) -> Result<(), ProtocolError> {
        out.fill(0);
        match out.len() {
            32 => out[31] = 1,
            48 => {
                for (i, b) in out.iter_mut().enumerate() {
                    *b = i as u8;
                }
            }
            _ => {}
        }
        Ok(())
    }
}
struct NoRandom;
impl RandomSource for NoRandom {
    fn fill_bytes(&mut self, _: &mut [u8]) -> Result<(), ProtocolError> {
        Err(ProtocolError::Random)
    }
}

struct Step {
    ins: u8,
    response: Result<Vec<u8>, ChannelError>,
    sw: u16,
}
impl Step {
    fn ok(ins: u8, response: Vec<u8>) -> Self {
        Self {
            ins,
            response: Ok(response),
            sw: 0x9000,
        }
    }
    fn empty(ins: u8) -> Self {
        Self::ok(ins, vec![])
    }
    fn lost(ins: u8) -> Self {
        Self {
            ins,
            response: Err(ChannelError::Disconnected),
            sw: 0x9000,
        }
    }
    fn sw(ins: u8, sw: u16) -> Self {
        Self {
            ins,
            response: Ok(vec![]),
            sw,
        }
    }
}
#[derive(Default)]
struct CardStorage {
    pin_written: bool,
    setup: bool,
    seeded: bool,
}
struct ScriptCard {
    steps: Mutex<VecDeque<Step>>,
    commands: Mutex<Vec<Vec<u8>>>,
    connected: AtomicBool,
    closes: AtomicUsize,
    counter: AtomicUsize,
    storage: Arc<Mutex<CardStorage>>,
    partial_setup: bool,
    block: Option<(u8, Arc<Barrier>, Arc<Barrier>)>,
}
impl ScriptCard {
    fn new(steps: Vec<Step>) -> Self {
        Self {
            steps: Mutex::new(steps.into()),
            commands: Mutex::new(vec![]),
            connected: AtomicBool::new(true),
            closes: AtomicUsize::new(0),
            counter: AtomicUsize::new(1),
            storage: Arc::new(Mutex::new(CardStorage::default())),
            partial_setup: false,
            block: None,
        }
    }
    fn commands(&self) -> Vec<Vec<u8>> {
        self.commands.lock().unwrap().clone()
    }
    fn assert_finished(&self) {
        assert!(self.steps.lock().unwrap().is_empty());
    }
}
impl CardChannel for ScriptCard {
    fn transmit(&self, encoded: &[u8]) -> Result<Vec<u8>, ChannelError> {
        let encrypted = encoded[1] == 0x82;
        let (plain, response_counter) = if encrypted {
            let outer = &encoded[5..];
            let count = u32::from_be_bytes(outer[12..16].try_into().unwrap());
            assert_eq!(count as usize, self.counter.fetch_add(2, Ordering::SeqCst));
            let len = u16::from_be_bytes(outer[16..18].try_into().unwrap()) as usize;
            let key = bytes(&json("crypto")["key_agreement_and_kdf"]["session_key"]);
            let mut ciphertext = outer[18..18 + len].to_vec();
            let decrypted = cbc::Decryptor::<aes::Aes128>::new_from_slices(&key, &outer[..16])
                .unwrap()
                .decrypt_padded::<Pkcs7>(&mut ciphertext)
                .unwrap()
                .to_vec();
            (decrypted, count + 1)
        } else {
            (encoded.to_vec(), 0)
        };
        self.commands.lock().unwrap().push(plain.clone());
        let step = self
            .steps
            .lock()
            .unwrap()
            .pop_front()
            .expect("unexpected command");
        assert_eq!(plain[1], step.ins, "command order");
        assert!(!matches!(plain[1], 0x92 | 0x93 | 0x94 | 0x99));
        if encrypted {
            assert_eq!(plain[0], 0xB0);
        }
        {
            let mut storage = self.storage.lock().unwrap();
            if step.ins == 0x2A {
                // A command may change persistent PIN fields before losing its response.
                storage.pin_written = true;
                storage.setup = !self.partial_setup;
            }
            if step.ins == 0x6C {
                storage.seeded = true;
            }
        }
        if let Some((ins, entered, release)) = &self.block
            && *ins == step.ins
        {
            entered.wait();
            release.wait();
        }
        let payload = step.response?;
        let mut response = if encrypted && step.sw == 0x9000 && !payload.is_empty() {
            let key = bytes(&json("crypto")["key_agreement_and_kdf"]["session_key"]);
            let mut iv = [0xA0; 16];
            iv[12..].copy_from_slice(&response_counter.to_be_bytes());
            let mut buffer = vec![0; payload.len() + 16];
            buffer[..payload.len()].copy_from_slice(&payload);
            let cipher = cbc::Encryptor::<aes::Aes128>::new_from_slices(&key, &iv)
                .unwrap()
                .encrypt_padded::<Pkcs7>(&mut buffer, payload.len())
                .unwrap();
            let mut body = iv.to_vec();
            body.extend_from_slice(&(cipher.len() as u16).to_be_bytes());
            body.extend_from_slice(cipher);
            body
        } else {
            payload
        };
        response.extend_from_slice(&step.sw.to_be_bytes());
        Ok(response)
    }
    fn is_connected(&self) -> bool {
        self.connected.load(Ordering::SeqCst)
    }
    fn set_timeout(&self, _: Duration) -> Result<(), ChannelError> {
        Ok(())
    }
    fn close(&self) {
        self.connected.store(false, Ordering::SeqCst);
        self.closes.fetch_add(1, Ordering::SeqCst);
    }
}
fn status(id: &str) -> Vec<u8> {
    let v = json("init");
    bytes(
        &v["get_status"]["cases"]
            .as_array()
            .unwrap()
            .iter()
            .find(|x| x["id"] == id)
            .unwrap()["response_hex"],
    )
}
fn prefix(id: &str) -> Vec<Step> {
    vec![
        Step::empty(0xA4),
        Step::ok(0x3C, status(id)),
        Step::ok(
            0x81,
            bytes(&json("crypto")["handshake"]["response_payload"]),
        ),
    ]
}
fn identity_steps() -> Vec<Step> {
    let v = json("init");
    vec![
        Step::ok(0x98, bytes(&v["identity"]["cases"][0]["pki_response_hex"])),
        Step::ok(
            0xAD,
            bytes(&v["identity"]["cases"][0]["authentikey_response_hex"]),
        ),
    ]
}
fn readback_steps() -> Vec<Step> {
    let v = json("readback");
    vec![
        Step::ok(0x6D, bytes(&v["account_response"])),
        Step::ok(0x6D, bytes(&v["parent_response"])),
        Step::ok(0x6D, bytes(&v["child_response"])),
    ]
}
fn first_steps(new: bool) -> Vec<Step> {
    let mut steps = prefix(if new { "not_setup" } else { "setup_unseeded" });
    if new {
        steps.push(Step::empty(0x2A));
    }
    steps.push(Step::empty(0x42));
    steps.extend(identity_steps());
    steps
}
fn bind_fixture(session: &InitializationSession) {
    assert_eq!(
        session.verify_identity(),
        Ok(InitializationProgress::AwaitingRiskConfirmation)
    );
}
fn ready(session: &InitializationSession, card: Arc<ScriptCard>) {
    assert_eq!(
        session
            .connect_with_random(card, &mut FixtureRandom)
            .unwrap(),
        InitializationProgress::AwaitingIdentity
    );
    assert_eq!(
        session.write_and_verify(),
        Err(InitializationError::NotReady)
    );
    assert_eq!(
        session.confirm_risk(true),
        Err(InitializationError::NotReady)
    );
    bind_fixture(session);
    session.confirm_risk(true).unwrap();
}
