//! SELECT vectors from `test-vectors/keycard/select-vectors.json`.
//!
//! Every response in that file was produced by `generate-select-vectors.py` from the
//! pinned applet sources; the positives must identify exactly as the vector declares
//! and the negatives must be refused with the declared error.

use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use oms_signer_api::{CardChannel, ChannelError};
use serde_json::Value;

use crate::trust::TEST_CA_ANCHOR;
use crate::{CardIssuer, KeycardError, TrustAnchors, identify};

fn vectors() -> Value {
    serde_json::from_str(include_str!(
        "../../../test-vectors/keycard/select-vectors.json"
    ))
    .expect("the fixed Keycard SELECT vectors parse")
}

/// A channel that answers with one scripted response and records every command.
struct ScriptCard {
    response: Vec<u8>,
    commands: Mutex<Vec<Vec<u8>>>,
    connected: AtomicBool,
}

impl ScriptCard {
    fn answering(response: &[u8]) -> Self {
        Self {
            response: response.to_vec(),
            commands: Mutex::new(Vec::new()),
            connected: AtomicBool::new(true),
        }
    }

    fn disconnected() -> Self {
        let card = Self::answering(&[]);
        card.connected.store(false, Ordering::SeqCst);
        card
    }

    fn commands(&self) -> Vec<Vec<u8>> {
        self.commands.lock().expect("command log").clone()
    }
}

impl CardChannel for ScriptCard {
    fn transmit(&self, apdu: &[u8]) -> Result<Vec<u8>, ChannelError> {
        self.commands
            .lock()
            .expect("command log")
            .push(apdu.to_vec());
        Ok(self.response.clone())
    }

    fn is_connected(&self) -> bool {
        self.connected.load(Ordering::SeqCst)
    }

    fn set_timeout(&self, _timeout: Duration) -> Result<(), ChannelError> {
        Ok(())
    }

    fn close(&self) {}
}

fn anchors(vector: &Value) -> TrustAnchors {
    let production = hex::decode(
        vector["issuers"]["synthetic_production_public_key"]
            .as_str()
            .expect("a production stand-in key"),
    )
    .expect("hex");
    TrustAnchors::new(
        vec![production.as_slice().try_into().expect("a 33-byte key")],
        vec![TEST_CA_ANCHOR],
    )
}

fn issuer(label: &str) -> CardIssuer {
    match label {
        "production" => CardIssuer::Production,
        "test" => CardIssuer::Test,
        "other" => CardIssuer::Other,
        other => panic!("unknown issuer label {other}"),
    }
}

fn error_name(error: &KeycardError) -> &'static str {
    match error {
        KeycardError::AppletUnavailable => "applet_unavailable",
        KeycardError::UnsupportedVersion(_) => "unsupported_version",
        KeycardError::InvalidResponse => "invalid_response",
        KeycardError::InvalidCertificate => "invalid_certificate",
        KeycardError::CardRejected(_) => "card_rejected",
        KeycardError::Channel(_) => "channel",
        _ => "unexpected-secure-channel-error",
    }
}

fn response_bytes(case: &Value) -> Vec<u8> {
    hex::decode(case["response"].as_str().expect("a hex response")).expect("hex")
}

/// Recomputes the outer length shortfall straight from the wire form, so a vector
/// that claims to exercise the Applet 4.0 defect really does.
fn outer_length_shortfall(response: &[u8]) -> usize {
    let data = &response[..response.len() - 2];
    assert_eq!(data[0], 0xA4, "the application information template");
    let (declared, body_start) = match data[1] {
        0x81 => (usize::from(data[2]), 3),
        short @ 0x00..=0x7F => (usize::from(short), 2),
        other => panic!("unexpected outer length byte 0x{other:02X}"),
    };
    let actual = data.len() - body_start;
    actual
        .checked_sub(declared)
        .expect("a declared length no longer than the data")
}

#[test]
fn every_positive_vector_identifies_as_declared() {
    let vector = vectors();
    let anchors = anchors(&vector);
    let mut positives = 0;
    for (name, case) in vector["responses"].as_object().expect("responses") {
        let expect = &case["expect"];
        if expect.get("error").is_some() {
            continue;
        }
        positives += 1;
        let response = response_bytes(case);
        assert_eq!(
            outer_length_shortfall(&response),
            expect["outer_length_shortfall"]
                .as_u64()
                .expect("a shortfall") as usize,
            "{name} claims a different outer length shortfall"
        );

        let card = ScriptCard::answering(&response);
        let identification = identify(&card, &anchors).unwrap_or_else(|error| {
            panic!("{name} should identify, got {error}");
        });

        let application = identification.application();
        assert_eq!(
            format!("0x{:04x}", application.version()),
            expect["version"].as_str().expect("a version"),
            "{name} version"
        );
        assert_eq!(
            application.initialized(),
            expect["initialized"].as_bool().expect("initialized"),
            "{name} initialized"
        );
        assert_eq!(
            application.lee_mode(),
            expect["lee_mode"].as_bool().expect("lee mode"),
            "{name} lee mode"
        );
        assert_eq!(
            application.pin_tries_remaining(),
            expect["pin_tries_remaining"].as_u64().expect("pin tries") as u8,
            "{name} PIN tries"
        );
        let expected_uid = expect["key_uid"].as_str().expect("a key UID");
        assert_eq!(
            application.key_uid().map(hex::encode).unwrap_or_default(),
            expected_uid,
            "{name} key UID"
        );
        assert_eq!(
            format!("0x{:02x}", application.capabilities().raw()),
            expect["capabilities"].as_str().expect("capabilities"),
            "{name} capabilities"
        );
        assert!(
            application.capabilities().secure_channel(),
            "{name} must offer the secure channel"
        );

        let identity = identification.identity();
        assert_eq!(
            identity.issuer(),
            issuer(expect["issuer"].as_str().expect("an issuer")),
            "{name} issuer"
        );
        assert_eq!(
            hex::encode(identity.ca_public_key()),
            expect["ca_public_key"].as_str().expect("a CA key"),
            "{name} recovered CA key"
        );
        assert_eq!(
            hex::encode(identity.identity_public_key()),
            expect["identity_public_key"]
                .as_str()
                .expect("an identity key"),
            "{name} identity key"
        );
    }
    assert!(positives >= 6, "the vector file lost its positive cases");
}

#[test]
fn every_negative_vector_is_refused_as_declared() {
    let vector = vectors();
    let anchors = anchors(&vector);
    let mut negatives = 0;
    for (name, case) in vector["responses"].as_object().expect("responses") {
        let expect = &case["expect"];
        let Some(expected) = expect.get("error").and_then(Value::as_str) else {
            continue;
        };
        negatives += 1;
        let card = ScriptCard::answering(&response_bytes(case));
        let error = identify(&card, &anchors)
            .err()
            .unwrap_or_else(|| panic!("{name} must be refused"));
        assert_eq!(error_name(&error), expected, "{name}: {error}");
        if let Some(version) = expect.get("version").and_then(Value::as_str) {
            let expected_version =
                u16::from_str_radix(version.trim_start_matches("0x"), 16).expect("a hex version");
            assert_eq!(
                error,
                KeycardError::UnsupportedVersion(expected_version),
                "{name} must report the version it refused"
            );
        }
    }
    assert!(negatives >= 10, "the vector file lost its negative cases");
}

#[test]
fn every_truncation_and_extension_of_a_valid_response_is_refused() {
    let vector = vectors();
    let anchors = anchors(&vector);
    let base = response_bytes(&vector["responses"]["initialized_applet_4_0_1"]);
    let data = &base[..base.len() - 2];

    for cut in 0..data.len() {
        let mut response = data[..cut].to_vec();
        response.extend_from_slice(&[0x90, 0x00]);
        let card = ScriptCard::answering(&response);
        assert!(
            identify(&card, &anchors).is_err(),
            "a response truncated at {cut} bytes must be refused"
        );
    }

    for extra in 1..=8 {
        let mut response = data.to_vec();
        response.extend(std::iter::repeat_n(0x00, extra));
        response.extend_from_slice(&[0x90, 0x00]);
        let card = ScriptCard::answering(&response);
        assert!(
            identify(&card, &anchors).is_err(),
            "{extra} trailing bytes must be refused"
        );
    }
}

#[test]
fn the_probe_sends_exactly_one_select_and_nothing_else() {
    let vector = vectors();
    let anchors = anchors(&vector);
    let case = &vector["responses"]["initialized_applet_4_0_1"];
    let card = ScriptCard::answering(&response_bytes(case));

    identify(&card, &anchors).expect("the fixed 4.0.1 sample identifies");

    let expected =
        hex::decode(vector["command"]["apdu"].as_str().expect("the SELECT APDU")).expect("hex");
    let commands = card.commands();
    assert_eq!(commands.len(), 1, "the probe must not send anything else");
    assert_eq!(commands[0], expected);
    assert_eq!(
        commands[0][1], 0xA4,
        "the only command is SELECT; no PIN and no write"
    );
}

#[test]
fn a_rejected_select_is_reported_with_its_status_word() {
    let vector = vectors();
    let anchors = anchors(&vector);
    for (status, expected) in [
        (0x6A82u16, KeycardError::AppletUnavailable),
        (0x6D00, KeycardError::AppletUnavailable),
        (0x6985, KeycardError::CardRejected(0x6985)),
    ] {
        let card = ScriptCard::answering(&status.to_be_bytes());
        assert_eq!(
            identify(&card, &anchors),
            Err(expected),
            "status {status:04X}"
        );
    }
}

#[test]
fn a_disconnected_channel_is_never_asked_for_a_command() {
    let vector = vectors();
    let anchors = anchors(&vector);
    let card = ScriptCard::disconnected();
    assert_eq!(
        identify(&card, &anchors),
        Err(KeycardError::Channel(ChannelError::Disconnected))
    );
    assert!(card.commands().is_empty());
}

#[test]
fn the_compiled_test_anchor_matches_the_pinned_vector() {
    let vector = vectors();
    assert_eq!(
        hex::encode(TEST_CA_ANCHOR),
        vector["issuers"]["test_ca_public_key"]
            .as_str()
            .expect("the pinned test anchor")
    );
}

#[test]
fn the_vector_command_is_the_one_the_crate_encodes() {
    let vector = vectors();
    assert_eq!(
        vector["command"]["apdu"].as_str().expect("the SELECT APDU"),
        "00a4040009a0000008040001010100"
    );
}
