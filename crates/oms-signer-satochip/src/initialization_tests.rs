use super::initialization::{
    InitializationCardState, InitializationError, parse_initialization_status,
};

#[test]
fn initialization_status_replays_m7_vectors() {
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/satochip/m7-init-vectors.json"
    ))
    .unwrap();
    for case in vectors["get_status"]["cases"].as_array().unwrap() {
        let Some(hex) = case["response_hex"].as_str() else {
            continue;
        };
        let bytes: Vec<u8> = (0..hex.len())
            .step_by(2)
            .map(|offset| u8::from_str_radix(&hex[offset..offset + 2], 16).unwrap())
            .collect();
        let result = parse_initialization_status(&bytes);
        match case["expect"].as_str().unwrap() {
            "not_setup" => assert_eq!(result, Ok(InitializationCardState::NeedsSetup)),
            "setup_unseeded" => assert_eq!(result, Ok(InitializationCardState::NeedsSeed)),
            "reject_seeded" => assert_eq!(result, Ok(InitializationCardState::Seeded)),
            _ => assert!(result.is_err(), "{}", case["id"]),
        }
    }
    assert_eq!(
        parse_initialization_status(&[0; 13]),
        Err(InitializationError::InvalidResponse)
    );
}

use crate::initialization::{
    ExpectedCardAccount, InitializationPinKind, InitializationProgress, InitializationSession,
    InitializationTermination, setup_payload,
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
        "init" => include_str!("../../../test-vectors/satochip/m7-init-vectors.json"),
        "crypto" => include_str!("../../../test-vectors/satochip/crypto-vectors.json"),
        _ => include_str!("../../../test-vectors/satochip/m7-readback.json"),
    })
    .unwrap()
}
fn two_stage_case(id: &str) -> serde_json::Value {
    let contract: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/satochip/m7-two-stage.json"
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
            Zeroizing::new(bytes(&json("readback")["seed_hex"]).try_into().unwrap()),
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

#[test]
fn card_setup_completes_without_a_seed_and_cannot_import() {
    let session = InitializationSession::new_setup(
        SecretPin::new(b"1234".to_vec()).unwrap(),
        InitializationPinKind::New,
    );
    let card = Arc::new(ScriptCard::new(first_steps(true)));
    let error = session
        .connect_with_random(card.clone(), &mut FixtureRandom)
        .unwrap_err();
    assert_eq!(
        format!("{error:?}"),
        two_stage_case("setup_without_risk")["expected_error"]
    );
    assert_eq!(
        session.setup_sent(),
        two_stage_case("setup_without_risk")["setup_sent"]
    );
    assert!(card.commands().is_empty());
    session.confirm_setup_risk(true).unwrap();
    assert_eq!(
        session.connect_with_random(card.clone(), &mut FixtureRandom),
        Ok(InitializationProgress::AwaitingIdentity)
    );
    assert_eq!(
        session.confirm_risk(true),
        Err(InitializationError::NotReady)
    );
    assert_eq!(
        format!("{:?}", session.verify_identity().unwrap()),
        two_stage_case("verified_setup")["expected_progress"]
    );
    assert_eq!(
        session.has_session_pin(),
        two_stage_case("verified_setup")["retains_session_pin"]
            .as_bool()
            .unwrap()
    );
    assert_eq!(
        format!("{:?}", session.write_and_verify().unwrap_err()),
        two_stage_case("setup_cannot_import")["expected_error"]
    );
    assert_eq!(
        session.termination(),
        InitializationTermination::SeedNotSent
    );
    assert_eq!(
        session.termination() != InitializationTermination::SeedNotSent,
        two_stage_case("verified_setup")["seed_sent"]
    );
    card.assert_finished();
    assert_eq!(
        session.card_random_availability(),
        Err(InitializationError::NotReady)
    );
    assert!(
        !card
            .commands()
            .iter()
            .any(|command| command[1] == 0x30 || command[1] == 0x9A)
    );
}

#[test]
fn setup_only_rejects_seeded_cards_before_pin_or_setup() {
    let session = InitializationSession::new_setup(
        SecretPin::new(b"1234".to_vec()).unwrap(),
        InitializationPinKind::Existing,
    );
    session.confirm_setup_risk(true).unwrap();
    let card = Arc::new(ScriptCard::new(vec![
        Step::empty(0xA4),
        Step::ok(0x3C, status("setup_seeded")),
    ]));
    assert_eq!(
        format!(
            "{:?}",
            session
                .connect_with_random(card.clone(), &mut FixtureRandom)
                .unwrap_err()
        ),
        two_stage_case("seeded_card")["expected_error"]
    );
    assert_eq!(
        session.setup_sent(),
        two_stage_case("seeded_card")["setup_sent"]
    );
    card.assert_finished();
}

#[test]
fn setup_only_marks_lost_setup_response_as_possibly_written() {
    let session = InitializationSession::new_setup(
        SecretPin::new(b"1234".to_vec()).unwrap(),
        InitializationPinKind::New,
    );
    session.confirm_setup_risk(true).unwrap();
    let mut steps = prefix("not_setup");
    steps.push(Step::lost(0x2A));
    let card = Arc::new(ScriptCard::new(steps));
    assert!(
        session
            .connect_with_random(card.clone(), &mut FixtureRandom)
            .is_err()
    );
    assert_eq!(
        session.setup_sent(),
        two_stage_case("lost_setup_response")["setup_sent"]
    );
    assert_eq!(
        session.termination(),
        InitializationTermination::SeedNotSent
    );
    assert_eq!(
        session.termination() != InitializationTermination::SeedNotSent,
        two_stage_case("lost_setup_response")["seed_sent"]
    );
    card.assert_finished();
}

#[test]
fn initialization_setup_and_import_encode_exact_upstream_vectors() {
    let payload = setup_payload(b"1234", &mut FixtureRandom).unwrap();
    let command = crate::apdu::encode_short(&crate::apdu::CommandApdu::new(
        0xB0,
        0x2A,
        0,
        0,
        payload.as_slice(),
    ))
    .unwrap();
    assert_eq!(
        command.as_slice(),
        bytes(&json("init")["setup"]["synthetic_plain_apdu_from_pysatochip"])
    );
    assert!(setup_payload(b"123", &mut FixtureRandom).is_err());
    assert!(setup_payload(&[1; 17], &mut FixtureRandom).is_err());
    assert!(matches!(
        setup_payload(b"1234", &mut NoRandom),
        Err(InitializationError::Backend(SatochipError::Random))
    ));
    let seed: Vec<u8> = (0..64).collect();
    let command =
        crate::apdu::encode_short(&crate::apdu::CommandApdu::new(0xB0, 0x6C, 64, 0, &seed))
            .unwrap();
    assert_eq!(
        command.as_slice(),
        bytes(&json("init")["import_seed"]["synthetic_plain_apdu_from_pysatochip"])
    );
}

#[test]
fn initialization_new_and_existing_cards_match_external_account_readback() {
    for new in [false, true] {
        let session = session(if new {
            InitializationPinKind::New
        } else {
            InitializationPinKind::Existing
        });
        let mut steps = first_steps(new);
        steps.push(Step::ok(0x6C, bytes(&json("readback")["import_response"])));
        steps.extend(readback_steps());
        let card = Arc::new(ScriptCard::new(steps));
        ready(&session, card.clone());
        assert_eq!(
            session.write_and_verify(),
            Ok(InitializationProgress::Completed)
        );
        assert_eq!(
            session.termination(),
            InitializationTermination::ReadbackMatched
        );
        assert_eq!(
            session.write_and_verify(),
            Err(InitializationError::NotReady)
        );
        card.assert_finished();
        let commands = card.commands();
        assert_eq!(commands.iter().filter(|c| c[1] == 0x6C).count(), 1);
        let import = commands.iter().find(|c| c[1] == 0x6C).unwrap();
        assert_eq!(&import[..5], &[0xB0, 0x6C, 64, 0, 64]);
        assert_eq!(&import[5..], bytes(&json("readback")["seed_hex"]));
        let paths: Vec<Vec<u8>> = commands
            .iter()
            .filter(|c| c[1] == 0x6D)
            .map(|c| c[5..].to_vec())
            .collect();
        assert_eq!(paths[0], hex("800000548000000180000000"));
        assert_eq!(paths[1], hex("8000005480000001"));
        assert_eq!(paths[2], hex("8000005480000001800000000000000000000000"));
    }
}

#[test]
fn initialization_rejects_entry_profiles_and_changed_pin_branch_before_authorization() {
    for id in [
        "setup_seeded",
        "wrong_version",
        "two_factor_enabled",
        "no_secure_channel",
        "truncated",
    ] {
        let session = session(InitializationPinKind::Existing);
        let card = Arc::new(ScriptCard::new(vec![
            Step::empty(0xA4),
            Step::ok(0x3C, status(id)),
        ]));
        assert!(
            session
                .connect_with_random(card.clone(), &mut FixtureRandom)
                .is_err()
        );
        assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
        card.assert_finished();
    }
    for (kind, id) in [
        (InitializationPinKind::New, "setup_unseeded"),
        (InitializationPinKind::Existing, "not_setup"),
    ] {
        let session = session(kind);
        let card = Arc::new(ScriptCard::new(vec![
            Step::empty(0xA4),
            Step::ok(0x3C, status(id)),
        ]));
        assert_eq!(
            session.connect_with_random(card.clone(), &mut FixtureRandom),
            Err(InitializationError::CardStateChanged)
        );
        card.assert_finished();
    }
}

#[test]
fn initialization_partial_setup_stops_without_retrying_setup_or_either_pin() {
    let session = session(InitializationPinKind::New);
    let mut steps = prefix("not_setup");
    steps.push(Step::lost(0x2A));
    let mut raw = ScriptCard::new(steps);
    raw.partial_setup = true;
    let card = Arc::new(raw);
    assert!(
        session
            .connect_with_random(card.clone(), &mut FixtureRandom)
            .is_err()
    );
    let storage = card.storage.lock().unwrap();
    assert!(storage.pin_written && !storage.setup);
    drop(storage);
    assert_eq!(session.progress(), Ok(InitializationProgress::AwaitingCard));
    let reconnected = Arc::new(ScriptCard::new(vec![
        Step::empty(0xA4),
        Step::ok(0x3C, status("not_setup")),
    ]));
    assert_eq!(
        session.connect_with_random(reconnected.clone(), &mut FixtureRandom),
        Err(InitializationError::PartialSetup)
    );
    assert_eq!(
        session.termination(),
        InitializationTermination::SeedNotSent
    );
    reconnected.assert_finished();
}

#[test]
fn initialization_lost_setup_response_continues_only_when_setup_flag_is_set() {
    let session = session(InitializationPinKind::New);
    let mut steps = prefix("not_setup");
    steps.push(Step::lost(0x2A));
    let card = Arc::new(ScriptCard::new(steps));
    assert!(
        session
            .connect_with_random(card.clone(), &mut FixtureRandom)
            .is_err()
    );
    assert!(card.storage.lock().unwrap().setup);
    let reconnect = Arc::new(ScriptCard::new(first_steps(false)));
    ready(&session, reconnect.clone());
    assert!(!reconnect.commands().iter().any(|c| c[1] == 0x2A));
    reconnect.assert_finished();
}

#[test]
fn initialization_disconnect_before_setup_can_restart() {
    let session = session(InitializationPinKind::New);
    let card = Arc::new(ScriptCard::new(vec![Step::lost(0xA4)]));
    assert!(
        session
            .connect_with_random(card, &mut FixtureRandom)
            .is_err()
    );
    let next = Arc::new(ScriptCard::new(first_steps(true)));
    ready(&session, next.clone());
    assert!(next.storage.lock().unwrap().setup);
}

#[test]
fn initialization_lost_import_response_reads_back_or_resends_only_if_unseeded() {
    for written in [false, true] {
        let session = session(InitializationPinKind::Existing);
        let mut steps = first_steps(false);
        steps.push(Step::lost(0x6C));
        let card = Arc::new(ScriptCard::new(steps));
        ready(&session, card.clone());
        assert!(session.write_and_verify().is_err());
        assert!(card.storage.lock().unwrap().seeded);
        assert_eq!(
            session.termination(),
            InitializationTermination::ResultUnknownKeepBackup
        );
        let mut steps = prefix(if written {
            "setup_seeded"
        } else {
            "setup_unseeded"
        });
        steps.push(Step::empty(0x42));
        if !written {
            steps.push(Step::ok(0x6C, bytes(&json("readback")["import_response"])));
        }
        steps.extend(readback_steps());
        let next = Arc::new(ScriptCard::new(steps));
        assert_eq!(
            session.connect_with_random(next.clone(), &mut FixtureRandom),
            Ok(InitializationProgress::ReadyToWrite)
        );
        assert_eq!(
            session.write_and_verify(),
            Ok(InitializationProgress::Completed)
        );
        assert_eq!(
            next.commands().iter().filter(|c| c[1] == 0x6C).count(),
            usize::from(!written)
        );
        next.assert_finished();
    }
}

#[test]
fn initialization_pin_rejection_reports_remaining_and_never_retries() {
    for ins in [0x2A, 0x42] {
        for sw in [0x63C0, 0x63C4, 0x9C0C, 0x9C06, 0x9C07, 0x6700, 0x9C0F] {
            let session = session(if ins == 0x2A {
                InitializationPinKind::New
            } else {
                InitializationPinKind::Existing
            });
            let mut steps = prefix(if ins == 0x2A {
                "not_setup"
            } else {
                "setup_unseeded"
            });
            steps.push(Step::sw(ins, sw));
            let card = Arc::new(ScriptCard::new(steps));
            let result = session.connect_with_random(card.clone(), &mut FixtureRandom);
            if sw & 0xFFF0 == 0x63C0 {
                assert_eq!(
                    result,
                    Err(InitializationError::WrongPin {
                        remaining: (sw & 15) as u8
                    })
                );
            } else {
                assert!(result.is_err());
            }
            assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
            card.assert_finished();
        }
    }
}

#[test]
fn initialization_refuses_import_before_identity_and_risk_and_decline_ends_session() {
    let session = session(InitializationPinKind::Existing);
    let card = Arc::new(ScriptCard::new(first_steps(false)));
    assert_eq!(
        session.connect_with_random(card.clone(), &mut FixtureRandom),
        Ok(InitializationProgress::AwaitingIdentity)
    );
    assert_eq!(
        session.write_and_verify(),
        Err(InitializationError::NotReady)
    );
    assert_eq!(
        session.confirm_risk(true),
        Err(InitializationError::NotReady)
    );
    bind_fixture(&session);
    assert_eq!(
        session.confirm_risk(false),
        Err(InitializationError::RiskDeclined)
    );
    assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
    card.assert_finished();
}

#[test]
fn initialization_wrong_reconnect_identity_is_rejected_before_pin() {
    let session = session(InitializationPinKind::Existing);
    let mut steps = first_steps(false);
    steps.push(Step::lost(0x6C));
    ready(&session, Arc::new(ScriptCard::new(steps)));
    assert!(session.write_and_verify().is_err());
    let mut steps = prefix("setup_seeded");
    let response = steps.last_mut().unwrap().response.as_mut().unwrap();
    let last = response.len() - 1;
    response[last] ^= 1;
    let next = Arc::new(ScriptCard::new(steps));
    assert!(
        session
            .connect_with_random(next.clone(), &mut FixtureRandom)
            .is_err()
    );
    assert!(!next.commands().iter().any(|c| c[1] == 0x42));
    next.assert_finished();
}

#[test]
fn initialization_mainnet_readback_matches_external_vector_and_rejects_mismatches() {
    let vector: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/satochip/m7-readback-mainnet.json"
    ))
    .unwrap();
    for mismatch in 0..3 {
        let expected = ExpectedCardAccount {
            path: vector["account_path"].as_str().unwrap().parse().unwrap(),
            account_xpub: vector["account_xpub"]
                .as_str()
                .unwrap()
                .parse::<Xpub>()
                .unwrap()
                .encode(),
            child_0_0_public_key: bytes(&vector["child_0_0_public_key"]).try_into().unwrap(),
        };
        let session = InitializationSession::new(
            Zeroizing::new(bytes(&vector["seed_hex"]).try_into().unwrap()),
            SecretPin::new(b"1234".to_vec()).unwrap(),
            InitializationPinKind::Existing,
            expected,
        )
        .unwrap();
        let mut steps = first_steps(false);
        steps.push(Step::ok(0x6C, bytes(&vector["import_response"])));
        let wrong = json("readback");
        let account_vector = if mismatch == 1 { &wrong } else { &vector };
        steps.push(Step::ok(0x6D, bytes(&account_vector["account_response"])));
        if mismatch != 1 {
            steps.push(Step::ok(0x6D, bytes(&account_vector["parent_response"])));
            let child_vector = if mismatch == 2 { &wrong } else { &vector };
            steps.push(Step::ok(0x6D, bytes(&child_vector["child_response"])));
        }
        let card = Arc::new(ScriptCard::new(steps));
        ready(&session, card.clone());
        if mismatch == 0 {
            assert_eq!(
                session.write_and_verify(),
                Ok(InitializationProgress::Completed)
            );
            assert_eq!(
                session.termination(),
                InitializationTermination::ReadbackMatched
            );
            let paths: Vec<Vec<u8>> = card
                .commands()
                .iter()
                .filter(|c| c[1] == 0x6D)
                .map(|c| c[5..].to_vec())
                .collect();
            assert_eq!(paths[0], hex("800000548000000080000000"));
            assert_eq!(paths[1], hex("8000005480000000"));
            assert_eq!(paths[2], hex("8000005480000000800000000000000000000000"));
        } else {
            assert_eq!(
                session.write_and_verify(),
                Err(InitializationError::ReadbackMismatch)
            );
            assert_eq!(
                session.termination(),
                InitializationTermination::ResultUnknownKeepBackup
            );
        }
        card.assert_finished();
    }
}

#[test]
fn initialization_readback_mismatch_and_bad_import_responses_end_without_success() {
    for mode in 0..5 {
        let session = session(InitializationPinKind::Existing);
        let mut steps = first_steps(false);
        if mode == 0 {
            steps.push(Step::ok(0x6C, vec![0; 10]));
        } else if mode == 1 {
            steps.push(Step::sw(0x6C, 0x9C17));
        } else {
            steps.push(Step::ok(0x6C, bytes(&json("readback")["import_response"])));
            let v: serde_json::Value = serde_json::from_str(include_str!(
                "../../../test-vectors/satochip/signer-vectors.json"
            ))
            .unwrap();
            if mode == 2 {
                steps.push(Step::ok(
                    0x6D,
                    bytes(&v["accounts"]["account"]["response_plaintext_test_only"]),
                ));
            } else if mode == 3 {
                steps.push(Step::ok(0x6D, bytes(&json("readback")["account_response"])));
                steps.push(Step::ok(
                    0x6D,
                    bytes(&v["accounts"]["parent"]["response_plaintext_test_only"]),
                ));
            } else {
                steps.extend(readback_steps().into_iter().take(2));
                steps.push(Step::ok(
                    0x6D,
                    bytes(&v["accounts"]["root"]["response_plaintext_test_only"]),
                ));
            }
        }
        let card = Arc::new(ScriptCard::new(steps));
        ready(&session, card.clone());
        assert!(session.write_and_verify().is_err());
        assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
        assert_eq!(
            session.termination(),
            InitializationTermination::ResultUnknownKeepBackup
        );
        card.assert_finished();
    }
}

#[test]
fn initialization_busy_cancel_and_late_response_do_not_advance_or_affect_new_session() {
    let session = session(InitializationPinKind::Existing);
    let entered = Arc::new(Barrier::new(2));
    let release = Arc::new(Barrier::new(2));
    let mut steps = first_steps(false);
    steps.push(Step::ok(0x6C, bytes(&json("readback")["import_response"])));
    let mut raw = ScriptCard::new(steps);
    raw.block = Some((0x6C, entered.clone(), release.clone()));
    let card = Arc::new(raw);
    ready(&session, card.clone());
    let worker = {
        let session = session.clone();
        std::thread::spawn(move || session.write_and_verify())
    };
    entered.wait();
    assert_eq!(session.write_and_verify(), Err(InitializationError::Busy));
    assert_eq!(
        session.connect(Arc::new(ScriptCard::new(vec![]))),
        Err(InitializationError::Busy)
    );
    assert_eq!(
        session.cancel(),
        InitializationTermination::ResultUnknownKeepBackup
    );
    assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
    assert!(!card.is_connected());
    let fresh = super::initialization_tests::session(InitializationPinKind::Existing);
    let fresh_card = Arc::new(ScriptCard::new(first_steps(false)));
    ready(&fresh, fresh_card.clone());
    release.wait();
    assert_eq!(worker.join().unwrap(), Err(InitializationError::Ended));
    assert_eq!(fresh.progress(), Ok(InitializationProgress::ReadyToWrite));
    assert!(fresh_card.is_connected());
    assert_eq!(card.closes.load(Ordering::SeqCst), 1);
    assert_eq!(session.write_and_verify(), Err(InitializationError::Ended));
    assert_eq!(card.commands().iter().filter(|c| c[1] == 0x6C).count(), 1);
}

#[test]
fn initialization_inspection_and_expected_input_validation() {
    let card = ScriptCard::new(vec![Step::empty(0xA4), Step::ok(0x3C, status("not_setup"))]);
    assert_eq!(
        InitializationSession::inspect(&card),
        Ok(InitializationCardState::NeedsSetup)
    );
    assert!(!card.is_connected());
    let mut account = expected();
    account.child_0_0_public_key[1] ^= 1;
    assert!(matches!(
        InitializationSession::new(
            Zeroizing::new([0; 64]),
            SecretPin::new(vec![1; 4]).unwrap(),
            InitializationPinKind::New,
            account
        ),
        Err(InitializationError::InvalidExpectedAccount)
    ));
    let session = session(InitializationPinKind::New);
    assert_eq!(format!("{session:?}"), "<redacted>");
    assert_eq!(session.cancel(), InitializationTermination::SeedNotSent);
    assert_eq!(
        session.connect(Arc::new(ScriptCard::new(vec![]))),
        Err(InitializationError::Ended)
    );
}

struct RejectRandomSize(usize);
impl RandomSource for RejectRandomSize {
    fn fill_bytes(&mut self, out: &mut [u8]) -> Result<(), ProtocolError> {
        if out.len() == self.0 {
            Err(ProtocolError::Random)
        } else {
            FixtureRandom.fill_bytes(out)
        }
    }
}

#[test]
fn initialization_puk_random_failure_stops_before_setup_is_dispatched() {
    let session = session(InitializationPinKind::New);
    let card = Arc::new(ScriptCard::new(prefix("not_setup")));
    assert_eq!(
        session.connect_with_random(card.clone(), &mut RejectRandomSize(48)),
        Err(InitializationError::Backend(SatochipError::Random))
    );
    assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
    assert_eq!(
        session.termination(),
        InitializationTermination::SeedNotSent
    );
    assert!(!card.storage.lock().unwrap().pin_written);
    card.assert_finished();
}

#[test]
fn initialization_import_non_success_statuses_end_without_automatic_retry() {
    let v = json("init");
    for case in v["import_seed"]["cases"].as_array().unwrap() {
        let Some(sw) = case["expect_sw"].as_str() else {
            continue;
        };
        let sw = u16::from_str_radix(sw, 16).unwrap();
        if sw == 0x9000 {
            continue;
        }
        let session = session(InitializationPinKind::Existing);
        let mut steps = first_steps(false);
        steps.push(Step::sw(0x6C, sw));
        let card = Arc::new(ScriptCard::new(steps));
        ready(&session, card.clone());
        assert!(session.write_and_verify().is_err(), "{}", case["id"]);
        assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
        assert_eq!(
            session.termination(),
            InitializationTermination::ResultUnknownKeepBackup
        );
        card.assert_finished();
    }
}

#[test]
fn initialization_cancel_discards_a_late_setup_response_and_keeps_seed_not_sent() {
    let session = session(InitializationPinKind::New);
    let entered = Arc::new(Barrier::new(2));
    let release = Arc::new(Barrier::new(2));
    let mut steps = prefix("not_setup");
    steps.push(Step::empty(0x2A));
    let mut raw = ScriptCard::new(steps);
    raw.block = Some((0x2A, entered.clone(), release.clone()));
    let card = Arc::new(raw);
    let worker = {
        let session = session.clone();
        let card = card.clone();
        std::thread::spawn(move || session.connect_with_random(card, &mut FixtureRandom))
    };
    entered.wait();
    assert_eq!(session.cancel(), InitializationTermination::SeedNotSent);
    release.wait();
    assert_eq!(worker.join().unwrap(), Err(InitializationError::Ended));
    assert!(card.storage.lock().unwrap().setup);
    assert!(!card.commands().iter().any(|c| c[1] == 0x42));
    assert_eq!(card.closes.load(Ordering::SeqCst), 1);
}

#[test]
fn initialization_disconnect_after_first_pin_before_identity_lock_ends_session() {
    for lost in [0x42, 0x98, 0xAD] {
        let session = session(InitializationPinKind::Existing);
        let mut steps = prefix("setup_unseeded");
        if lost == 0x42 {
            steps.push(Step::lost(0x42));
        } else {
            steps.push(Step::empty(0x42));
            if lost == 0xAD {
                steps.push(identity_steps().remove(0));
            }
            steps.push(Step::lost(lost));
        }
        let card = Arc::new(ScriptCard::new(steps));
        if lost == 0x42 {
            assert!(
                session
                    .connect_with_random(card.clone(), &mut FixtureRandom)
                    .is_err()
            );
        } else {
            session
                .connect_with_random(card.clone(), &mut FixtureRandom)
                .unwrap();
            assert!(session.verify_identity().is_err());
        }
        assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
        let next = Arc::new(ScriptCard::new(vec![]));
        assert_eq!(
            session.connect_with_random(next.clone(), &mut FixtureRandom),
            Err(InitializationError::Ended)
        );
        assert!(next.commands().is_empty());
        card.assert_finished();
    }
}

#[test]
fn initialization_identity_verification_consumes_both_card_responses_before_risk() {
    let session = session(InitializationPinKind::Existing);
    let card = Arc::new(ScriptCard::new(first_steps(false)));
    assert_eq!(
        session.connect_with_random(card.clone(), &mut FixtureRandom),
        Ok(InitializationProgress::AwaitingIdentity)
    );
    assert_eq!(
        session.confirm_risk(true),
        Err(InitializationError::NotReady)
    );
    assert_eq!(
        session.verify_identity(),
        Ok(InitializationProgress::AwaitingRiskConfirmation)
    );
    assert_eq!(
        session.write_and_verify(),
        Err(InitializationError::NotReady)
    );
    assert_eq!(
        session.verify_identity(),
        Err(InitializationError::NotReady)
    );
    assert!(!card.commands().iter().any(|c| c[1] == 0x6C));
    card.assert_finished();
}

#[test]
fn initialization_identity_replays_all_external_positive_and_negative_vectors() {
    let vectors = json("init");
    let cases = vectors["identity"]["cases"].as_array().unwrap();
    let wrong_length_response = bytes(
        &cases
            .iter()
            .find(|case| case["id"] == "wrong_authentikey_x_length")
            .unwrap()["authentikey_response_hex"],
    );
    assert!(
        wrong_length_response.len() >= 2 + 32 + 2 + 8,
        "wrong-length vector must pass the parser minimum-size guard"
    );
    assert_eq!(&wrong_length_response[..2], &[0, 31]);
    let alternate = cases
        .iter()
        .find(|case| case["id"] == "different_authentikey")
        .unwrap();
    for case in cases {
        let Some(id) = case["id"].as_str() else {
            continue;
        };
        if case["pki_response_hex"].is_null() || id == "risk_confirmation_declined" {
            continue;
        }
        let session = session(InitializationPinKind::Existing);
        let mut steps = prefix("setup_unseeded");
        steps.push(Step::empty(0x42));
        let mut pki = bytes(&case["pki_response_hex"]);
        let mut auth = bytes(&case["authentikey_response_hex"]);
        if id == "different_handshake_key" {
            // Both responses agree with the independently signed alternate
            // identity; the pinned handshake remains signed by the original.
            let key = PublicKey::from_slice(&bytes(&case["handshake_key_hex"])).unwrap();
            pki = key.serialize_uncompressed().to_vec();
            auth = bytes(&alternate["authentikey_response_hex"]);
        }
        let valid_pki =
            pki.len() == 65 && pki.first() == Some(&4) && PublicKey::from_slice(&pki).is_ok();
        steps.push(Step::ok(0x98, pki));
        if valid_pki {
            steps.push(Step::ok(0xAD, auth));
        }
        let card = Arc::new(ScriptCard::new(steps));
        assert_eq!(
            session.connect_with_random(card.clone(), &mut FixtureRandom),
            Ok(InitializationProgress::AwaitingIdentity)
        );
        let result = session.verify_identity();
        if case["expect"] == "accept" {
            assert_eq!(
                result,
                Ok(InitializationProgress::AwaitingRiskConfirmation),
                "{id}"
            );
            assert_eq!(
                session.confirm_risk(false),
                Err(InitializationError::RiskDeclined)
            );
        } else {
            assert!(result.is_err(), "{id}");
        }
        assert_eq!(
            session.progress(),
            Ok(InitializationProgress::Ended),
            "{id}"
        );
        assert_eq!(
            session.termination(),
            InitializationTermination::SeedNotSent,
            "{id}"
        );
        assert!(session.write_and_verify().is_err(), "{id}");
        let commands = card.commands();
        assert!(
            !commands.iter().any(|c| matches!(c[1], 0x6C | 0x93 | 0x9A)),
            "{id}"
        );
        card.assert_finished();
    }
}

#[test]
fn initialization_identity_rejects_bad_pki_lengths_prefix_and_curve_point() {
    let valid = bytes(&json("init")["identity"]["cases"][0]["pki_response_hex"]);
    let mut extended = valid.clone();
    extended.push(0);
    let mut compressed = valid.clone();
    compressed[0] = 0x02;
    let mut off_curve = vec![0; 65];
    off_curve[0] = 0x04;
    for bad in [
        vec![],
        valid[..64].to_vec(),
        extended,
        compressed,
        off_curve,
    ] {
        let session = session(InitializationPinKind::Existing);
        let mut steps = prefix("setup_unseeded");
        steps.push(Step::empty(0x42));
        steps.push(Step::ok(0x98, bad));
        let card = Arc::new(ScriptCard::new(steps));
        session
            .connect_with_random(card.clone(), &mut FixtureRandom)
            .unwrap();
        assert!(session.verify_identity().is_err());
        assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
        assert!(!card.commands().iter().any(|c| matches!(c[1], 0xAD | 0x6C)));
        card.assert_finished();
    }
}

#[test]
fn initialization_identity_unexpected_status_ends_without_seed_write() {
    for ins in [0x98, 0xAD] {
        for sw in [0x9C06, 0x9C04, 0x6700, 0x6F00] {
            let session = session(InitializationPinKind::Existing);
            let mut steps = prefix("setup_unseeded");
            steps.push(Step::empty(0x42));
            if ins == 0xAD {
                steps.push(identity_steps().remove(0));
            }
            steps.push(Step::sw(ins, sw));
            let card = Arc::new(ScriptCard::new(steps));
            session
                .connect_with_random(card.clone(), &mut FixtureRandom)
                .unwrap();
            assert!(session.verify_identity().is_err());
            assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
            assert_eq!(
                session.termination(),
                InitializationTermination::SeedNotSent
            );
            assert!(!card.commands().iter().any(|c| c[1] == 0x6C));
            card.assert_finished();
        }
    }
}

#[test]
fn initialization_identity_cancel_discards_late_response_and_rejects_concurrent_actions() {
    for ins in [0x98, 0xAD] {
        let session = session(InitializationPinKind::Existing);
        let entered = Arc::new(Barrier::new(2));
        let release = Arc::new(Barrier::new(2));
        let mut raw = ScriptCard::new(first_steps(false));
        raw.block = Some((ins, entered.clone(), release.clone()));
        let card = Arc::new(raw);
        session
            .connect_with_random(card.clone(), &mut FixtureRandom)
            .unwrap();
        let worker = {
            let session = session.clone();
            std::thread::spawn(move || session.verify_identity())
        };
        entered.wait();
        assert_eq!(session.verify_identity(), Err(InitializationError::Busy));
        assert_eq!(session.confirm_risk(true), Err(InitializationError::Busy));
        assert_eq!(session.write_and_verify(), Err(InitializationError::Busy));
        assert_eq!(session.cancel(), InitializationTermination::SeedNotSent);
        release.wait();
        assert_eq!(worker.join().unwrap(), Err(InitializationError::Ended));
        assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
        assert!(!card.commands().iter().any(|c| c[1] == 0x6C));
        assert_eq!(card.closes.load(Ordering::SeqCst), 1);
    }
}

#[test]
fn initialization_identity_rejects_opposite_y_for_same_x() {
    let session = session(InitializationPinKind::Existing);
    let mut steps = prefix("setup_unseeded");
    steps.push(Step::empty(0x42));
    let mut identity = identity_steps();
    let original = identity[0].response.as_ref().unwrap();
    let key = PublicKey::from_slice(original).unwrap();
    let opposite = key.negate(&bitcoin::secp256k1::Secp256k1::verification_only());
    let opposite = opposite.serialize_uncompressed();
    assert_eq!(&opposite[1..33], &original[1..33]);
    assert_ne!(&opposite[33..], &original[33..]);
    identity[0].response = Ok(opposite.to_vec());
    steps.extend(identity);
    let card = Arc::new(ScriptCard::new(steps));
    session
        .connect_with_random(card.clone(), &mut FixtureRandom)
        .unwrap();
    assert_eq!(
        session.verify_identity(),
        Err(InitializationError::Backend(
            SatochipError::IdentityMismatch
        ))
    );
    assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
    assert!(!card.commands().iter().any(|c| c[1] == 0x6C));
    card.assert_finished();
}

#[test]
fn v016_initialization_external_status_is_recognized() {
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/satochip/v0.16/init-vectors.json"
    ))
    .unwrap();
    let card = ScriptCard::new(vec![Step::ok(0xA4, bytes(&vectors["status"]["blank"]))]);
    assert_eq!(
        InitializationSession::inspect_for_profile(&card, crate::CardProfile::V0_16),
        Ok(InitializationCardState::NeedsSetup)
    );
}

#[test]
fn initialization_inspect_auto_reads_the_profile_from_the_response_shape() {
    let v012 = ScriptCard::new(vec![Step::empty(0xA4), Step::ok(0x3C, status("not_setup"))]);
    assert_eq!(
        InitializationSession::inspect_auto(&v012),
        Ok((
            crate::CardProfile::V0_12,
            InitializationCardState::NeedsSetup
        ))
    );
    assert_eq!(v012.commands().len(), 2);
    assert!(!v012.is_connected());

    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/satochip/v0.16/init-vectors.json"
    ))
    .unwrap();
    let v016 = ScriptCard::new(vec![Step::ok(0xA4, bytes(&vectors["status"]["blank"]))]);
    assert_eq!(
        InitializationSession::inspect_auto(&v016),
        Ok((
            crate::CardProfile::V0_16,
            InitializationCardState::NeedsSetup
        ))
    );
    assert_eq!(v016.commands().len(), 1);
    assert!(!v016.is_connected());
}

#[test]
fn initialization_inspect_auto_rejects_an_unknown_shape() {
    let card = ScriptCard::new(vec![
        Step::empty(0xA4),
        Step::ok(0x3C, vec![0, 12, 0, 9, 5, 1, 1, 1, 0, 1, 1, 1]),
    ]);
    assert_eq!(
        InitializationSession::inspect_auto(&card),
        Err(InitializationError::Backend(
            SatochipError::UnsupportedApplet
        ))
    );
    assert!(!card.is_connected());
}

#[test]
fn seed_import_to_substituted_satochip_is_rejected_before_pin_or_seed() {
    let wrong_expected: [u8; 33] = bytes(&serde_json::json!(
        "02c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5"
    ))
    .try_into()
    .expect("valid key");

    // 0.12 NeedsSeed card whose handshake Authentikey differs from the locked expected_authentikey.
    let v012_handshake = {
        let v: serde_json::Value = serde_json::from_str(include_str!(
            "../../../test-vectors/satochip/crypto-vectors.json"
        ))
        .unwrap();
        bytes(&v["handshake"]["response_payload"])
    };
    let substituted_012 = Arc::new(ScriptCard::new(vec![
        Step::empty(0xA4),
        Step::ok(0x3C, status("setup_unseeded")),
        Step::ok(0x81, v012_handshake.clone()),
    ]));
    let session = InitializationSession::new_for_profile_with_expected_identity(
        Zeroizing::new([0x42u8; 64]),
        SecretPin::new(b"123456".to_vec()).unwrap(),
        InitializationPinKind::Existing,
        expected(),
        crate::CardProfile::V0_12,
        Some(wrong_expected),
    )
    .expect("valid expected key");
    let err = session
        .connect(substituted_012.clone())
        .expect_err("substituted 0.12 card must be rejected before PIN/seed");
    assert_eq!(
        err,
        InitializationError::Backend(SatochipError::IdentityMismatch)
    );
    assert!(
        substituted_012.commands().iter().all(|cmd| cmd[1] != 0x82),
        "must not send encrypted PIN, SETUP or IMPORT_SEED to substituted card"
    );
    assert!(!substituted_012.is_connected());

    // 0.16 setup inspect + probe without PIN works even before setup.
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/satochip/v0.16/init-vectors.json"
    ))
    .unwrap();
    let signer_vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/satochip/v0.16/signer-vectors.json"
    ))
    .unwrap();
    let v016_key: [u8; 33] =
        bytes(&signer_vectors["identity"]["authentikey_public_key_compressed"])
            .try_into()
            .unwrap();
    let blank_v016 = ScriptCard::new(vec![
        Step::ok(0xA4, bytes(&vectors["status"]["blank"])),
        Step::ok(
            0x81,
            bytes(&signer_vectors["channels"]["first_tap"]["response_hex"]),
        ),
    ]);
    let (profile, state, probe) = crate::inspect_initialization_card_with_identity(
        &blank_v016,
        None,
        &[(crate::CardProfile::V0_16, v016_key)],
    )
    .expect("0.16 inspect with identity probe succeeds without PIN");
    assert_eq!(profile, crate::CardProfile::V0_16);
    assert_eq!(state, InitializationCardState::NeedsSetup);
    assert_eq!(
        probe,
        crate::InitializationIdentityProbe::Matched {
            authentikey: v016_key
        }
    );
    assert!(blank_v016.commands().iter().all(|cmd| cmd[1] != 0x82));
}

fn v012_setup_session() -> InitializationSession {
    let session = InitializationSession::new_setup(
        SecretPin::new(b"1234".to_vec()).unwrap(),
        InitializationPinKind::New,
    );
    session.confirm_setup_risk(true).unwrap();
    let card = Arc::new(ScriptCard::new(first_steps(true)));
    assert_eq!(
        session.connect_with_random(card.clone(), &mut FixtureRandom),
        Ok(InitializationProgress::AwaitingIdentity)
    );
    assert_eq!(
        session.verify_identity(),
        Ok(InitializationProgress::Completed)
    );
    card.assert_finished();
    assert!(session.has_session_pin());
    session
}

fn v012_random_tap_steps(pki_step: Step) -> Vec<Step> {
    let mut steps = prefix("setup_unseeded");
    steps.push(Step::empty(0x42));
    steps.push(pki_step);
    steps
}

#[test]
fn v012_fetches_and_verifies_card_random_via_challenge_response_pki() {
    let init = json("init");
    let pki = &init["challenge_response_pki"];
    let session = v012_setup_session();
    let card = Arc::new(ScriptCard::new(v012_random_tap_steps(Step::ok(
        0x9A,
        bytes(&pki["valid_response_plaintext_hex"]),
    ))));
    assert_eq!(
        session.fetch_card_random_with_random(card.clone(), &mut FixtureRandom),
        Ok(InitializationProgress::Completed)
    );
    card.assert_finished();
    assert_eq!(
        session.card_random_availability(),
        Ok(crate::CardRandomAvailability::Collected)
    );
    let random = session.take_card_random().expect("collected card random");
    assert_eq!(
        random.into_bytes().as_slice(),
        bytes(&pki["card_random_hex_test_only"]).as_slice()
    );
    assert_eq!(
        session.take_card_random().unwrap_err(),
        InitializationError::NotReady
    );
    assert!(card.commands().iter().all(|cmd| cmd[1] != 0x30));
    let pki_apdus: Vec<Vec<u8>> = card
        .commands()
        .into_iter()
        .filter(|cmd| cmd[1] == 0x9A)
        .collect();
    assert_eq!(pki_apdus.len(), 1);
    assert_eq!(
        pki_apdus[0].as_slice(),
        bytes(&pki["synthetic_plain_apdu_from_pysatochip"]).as_slice()
    );
}

#[test]
fn v012_challenge_response_pki_vector_cases_and_retry_pin_lifecycle() {
    let init = json("init");
    let pki = &init["challenge_response_pki"];
    let valid = bytes(&pki["valid_response_plaintext_hex"]);
    for case in pki["cases"].as_array().unwrap() {
        let id = case["id"].as_str().unwrap();
        if id == "collected" {
            continue;
        }
        let session = v012_setup_session();
        let step = match id {
            "sw_9c06" => Step::sw(0x9A, 0x9C06),
            "sw_9c21" => Step::sw(0x9A, 0x9C21),
            "sw_6d00" => Step::sw(0x9A, 0x6D00),
            "short_33" => Step::ok(0x9A, valid[..33].to_vec()),
            "trailing_byte" => {
                let mut mutated = valid.clone();
                mutated.push(0x00);
                Step::ok(0x9A, mutated)
            }
            "wrong_key_signature" => {
                Step::ok(0x9A, bytes(&pki["wrong_key_response_plaintext_hex"]))
            }
            "wrong_challenge_signature" => {
                Step::ok(0x9A, bytes(&pki["wrong_challenge_response_plaintext_hex"]))
            }
            other => panic!("unexpected vector case {other}"),
        };
        let card = Arc::new(ScriptCard::new(v012_random_tap_steps(step)));
        assert_eq!(
            session.fetch_card_random_with_random(card.clone(), &mut FixtureRandom),
            Ok(InitializationProgress::AwaitingRiskConfirmation),
            "case {id}"
        );
        card.assert_finished();
        let expected_avail = match case["expect"].as_str().unwrap() {
            "Unavailable" => crate::CardRandomAvailability::Unavailable,
            "Failed" => crate::CardRandomAvailability::Failed,
            other => panic!("unexpected availability {other}"),
        };
        assert_eq!(
            session.card_random_availability(),
            Ok(expected_avail),
            "case {id}"
        );
        assert_eq!(
            session.take_card_random().unwrap_err(),
            InitializationError::NotReady
        );
        if case["pin"].as_str() == Some("erase") {
            assert!(!session.has_session_pin(), "case {id} must erase PIN");
        }
        if expected_avail == crate::CardRandomAvailability::Unavailable {
            assert_eq!(
                session.confirm_phone_only(true),
                Ok(InitializationProgress::Completed)
            );
            assert_eq!(session.phone_only_confirmed(), Ok(true));
        }
    }

    // Communication failure retains the session PIN and allows retry on the locked card.
    let session = v012_setup_session();
    let lost_card = Arc::new(ScriptCard::new(v012_random_tap_steps(Step::lost(0x9A))));
    assert_eq!(
        session.fetch_card_random_with_random(lost_card.clone(), &mut FixtureRandom),
        Ok(InitializationProgress::AwaitingRiskConfirmation)
    );
    lost_card.assert_finished();
    assert!(session.has_session_pin());
    let retry_card = Arc::new(ScriptCard::new(v012_random_tap_steps(Step::ok(
        0x9A, valid,
    ))));
    assert_eq!(
        session.retry_card_random_with_random(retry_card.clone(), &mut FixtureRandom),
        Ok(InitializationProgress::Completed)
    );
    retry_card.assert_finished();
}

#[test]
fn v012_begin_write_reuses_locked_identity_and_session_pin() {
    let session = v012_setup_session();
    let vector = json("readback");
    let seed = Zeroizing::new(bytes(&vector["seed_hex"]).try_into().unwrap());
    let write = session.begin_write(seed, expected()).unwrap();
    assert!(!session.has_session_pin());
    let mut steps = prefix("setup_unseeded");
    steps.extend([
        Step::empty(0x42),
        Step::ok(0x6C, bytes(&vector["import_response"])),
        Step::ok(0x6D, bytes(&vector["account_response"])),
        Step::ok(0x6D, bytes(&vector["parent_response"])),
        Step::ok(0x6D, bytes(&vector["child_response"])),
    ]);
    let write_card = Arc::new(ScriptCard::new(steps));
    assert_eq!(
        write.connect_with_random(write_card.clone(), &mut FixtureRandom),
        Ok(InitializationProgress::AwaitingRiskConfirmation)
    );
    write.confirm_risk(true).unwrap();
    assert_eq!(
        write.write_and_verify(),
        Ok(InitializationProgress::Completed)
    );
    write_card.assert_finished();
}
