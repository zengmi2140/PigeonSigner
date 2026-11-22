//! Contract tests for the FFI QR bridge: budget mapping, result and error
//! mapping, stale generations, stop on completion or error, and encoder
//! release on drop. A recording fake codec stands in for the platform;
//! decoding itself is covered by the core and the Android QR checks.

use crate::qr::{Adapter, CodecResult, QrBudget, QrCodec, QrFormat, QrSession, QrUpdate};
use oms_core::{
    DecodedPayload, MultiPartFormat, PartProgress, QrCodec as CoreCodec, QrCodecError as CoreError,
    QrLimits,
};
use std::sync::{Arc, Mutex};

#[derive(Default)]
struct Calls {
    start_decode: Vec<(QrFormat, QrBudget)>,
    stop_decode: usize,
    receive_parts: Vec<String>,
    start_ur_encode: Vec<(String, Vec<u8>, u32)>,
    next_ur_part: usize,
    stop_ur_encode: usize,
}

struct FakeCodec {
    calls: Arc<Mutex<Calls>>,
    /// Scripted `receive_part` responses; exhausted scripts fall back to
    /// `Malformed`, which every scripted test consumes before that matters.
    parts: Mutex<Vec<CodecResult>>,
    encode_ok: bool,
    next_part: Option<String>,
}

impl QrCodec for FakeCodec {
    fn start_decode(&self, format: QrFormat, budget: QrBudget) {
        self.calls
            .lock()
            .unwrap()
            .start_decode
            .push((format, budget));
    }

    fn stop_decode(&self) {
        self.calls.lock().unwrap().stop_decode += 1;
    }

    fn receive_part(&self, part: String) -> CodecResult {
        self.calls.lock().unwrap().receive_parts.push(part);
        let mut parts = self.parts.lock().unwrap();
        if parts.is_empty() {
            CodecResult::Malformed
        } else {
            parts.remove(0)
        }
    }

    fn start_ur_encode(&self, ur_type: String, cbor: Vec<u8>, max_fragment_len: u32) -> bool {
        self.calls
            .lock()
            .unwrap()
            .start_ur_encode
            .push((ur_type, cbor, max_fragment_len));
        self.encode_ok
    }

    fn next_ur_part(&self) -> Option<String> {
        self.calls.lock().unwrap().next_ur_part += 1;
        self.next_part.clone()
    }

    fn stop_ur_encode(&self) {
        self.calls.lock().unwrap().stop_ur_encode += 1;
    }
}

fn recorder() -> Arc<Mutex<Calls>> {
    Arc::new(Mutex::new(Calls::default()))
}

fn fake(calls: Arc<Mutex<Calls>>, parts: Vec<CodecResult>) -> FakeCodec {
    FakeCodec {
        calls,
        parts: Mutex::new(parts),
        encode_ok: false,
        next_part: None,
    }
}

fn encoder_fake(calls: Arc<Mutex<Calls>>, next_part: &str) -> FakeCodec {
    FakeCodec {
        calls,
        parts: Mutex::new(vec![]),
        encode_ok: true,
        next_part: Some(next_part.into()),
    }
}

fn assert_budget(actual: QrBudget, expected: QrLimits) {
    assert_eq!(actual.max_frame_bytes, expected.max_frame_bytes);
    assert_eq!(actual.max_payload_bytes, expected.max_payload_bytes);
    assert_eq!(actual.max_encoded_bytes, expected.max_encoded_bytes);
    assert_eq!(actual.max_parts, expected.max_parts);
    assert_eq!(actual.max_ur_frames, expected.max_ur_frames);
}

fn psbt_payload() -> Vec<u8> {
    let mut bytes = b"psbt\xff".to_vec();
    bytes.extend_from_slice(&[0x02; 10]);
    bytes
}

/// Definite-length CBOR byte string; `unwrap_cbor` in the core accepts this.
fn cbor_byte_string(bytes: &[u8]) -> Vec<u8> {
    assert!(bytes.len() < 24);
    let mut cbor = vec![0x40 | bytes.len() as u8];
    cbor.extend_from_slice(bytes);
    cbor
}

#[test]
fn core_limits_map_to_budget_field_by_field() {
    let limits = QrLimits {
        max_frame_bytes: 1,
        max_payload_bytes: 2,
        max_encoded_bytes: 3,
        max_parts: 4,
        max_ur_frames: 5,
    };
    assert_budget(QrBudget::from(limits), limits);
}

#[test]
fn exposed_budget_uses_core_defaults() {
    assert_budget(crate::qr_budget(), QrLimits::default());
}

#[test]
fn core_formats_and_limits_reach_the_codec_verbatim() {
    let limits = QrLimits {
        max_frame_bytes: 9,
        max_payload_bytes: 99,
        max_encoded_bytes: 999,
        max_parts: 8,
        max_ur_frames: 88,
    };
    for (core, ffi) in [
        (MultiPartFormat::Ur, QrFormat::Ur),
        (MultiPartFormat::Bbqr, QrFormat::Bbqr),
    ] {
        let calls = recorder();
        let adapter = Adapter(Box::new(fake(calls.clone(), vec![])));
        adapter.start_decode(core, limits);
        let recorded = calls.lock().unwrap();
        assert_eq!(recorded.start_decode.len(), 1);
        let seen_format = &recorded.start_decode[0].0;
        assert_eq!(
            std::mem::discriminant(seen_format),
            std::mem::discriminant(&ffi)
        );
        assert_budget(recorded.start_decode[0].1, limits);
    }
}

#[test]
fn codec_results_map_to_core_progress_and_completion() {
    let calls = recorder();
    let adapter = Adapter(Box::new(fake(
        calls,
        vec![
            CodecResult::Progress {
                percent: 40,
                received: 2,
            },
            CodecResult::Complete {
                kind: "crypto-psbt".into(),
                bytes: vec![7; 16],
            },
        ],
    )));
    assert_eq!(
        adapter.receive_part("ur:crypto-psbt/1".into()),
        Ok(PartProgress::InProgress {
            percent: 40,
            received: 2
        })
    );
    assert_eq!(
        adapter.receive_part("ur:crypto-psbt/2".into()),
        Ok(PartProgress::Complete(DecodedPayload {
            kind: "crypto-psbt".into(),
            bytes: vec![7; 16]
        }))
    );
}

#[test]
fn codec_failures_map_to_core_errors() {
    for (result, expected) in [
        (CodecResult::Malformed, CoreError::MalformedPart),
        (CodecResult::Conflict, CoreError::UnexpectedPart),
        (CodecResult::TooLarge, CoreError::TooLarge),
        (CodecResult::Failed, CoreError::Internal),
    ] {
        let adapter = Adapter(Box::new(fake(recorder(), vec![result])));
        assert_eq!(adapter.receive_part("part".into()), Err(expected));
    }
}

#[test]
fn encode_failures_map_to_internal_errors() {
    // The default fake refuses the encoder and has no next part.
    let adapter = Adapter(Box::new(fake(recorder(), vec![])));
    assert_eq!(
        adapter.start_ur_encode("crypto-psbt".into(), vec![1, 2, 3], 64),
        Err(CoreError::Internal)
    );
    assert_eq!(adapter.next_ur_part(), Err(CoreError::Internal));

    let calls = recorder();
    let adapter = Adapter(Box::new(encoder_fake(calls, "ur:crypto-psbt/0")));
    assert_eq!(
        adapter.start_ur_encode("crypto-psbt".into(), vec![1, 2, 3], 64),
        Ok(())
    );
    assert_eq!(adapter.next_ur_part(), Ok("ur:crypto-psbt/0".into()));
}

#[test]
fn stale_generation_is_rejected_without_reaching_the_codec() {
    let calls = recorder();
    let session = QrSession::new(Box::new(fake(calls.clone(), vec![])));
    let generation = session.restart(1_000);
    assert_eq!(generation, 1);
    assert_eq!(
        session.tick(generation - 1, 1_001),
        QrUpdate::Rejected {
            reason: "旧扫描结果已丢弃".into()
        }
    );
    assert_eq!(
        session.receive(generation - 1, "ur:crypto-psbt/1".into(), 1_002),
        QrUpdate::Rejected {
            reason: "旧扫描结果已丢弃".into()
        }
    );
    let recorded = calls.lock().unwrap();
    assert!(recorded.receive_parts.is_empty());
    assert!(recorded.start_decode.is_empty());
    // restart releases the previous decoder even when nothing was started.
    assert_eq!(recorded.stop_decode, 1);
}

#[test]
fn completed_scan_stops_reception_and_frees_the_decoder() {
    let calls = recorder();
    let payload = psbt_payload();
    let session = QrSession::new(Box::new(fake(
        calls.clone(),
        vec![CodecResult::Complete {
            kind: "crypto-psbt".into(),
            bytes: cbor_byte_string(&payload),
        }],
    )));
    let generation = session.restart(1_000);
    assert_eq!(
        session.receive(generation, "ur:crypto-psbt/1".into(), 1_001),
        QrUpdate::Complete {
            bytes: payload.clone()
        }
    );
    // Completion freezes reception and releases the partial decoder.
    assert_eq!(
        session.receive(generation, "ur:crypto-psbt/1".into(), 1_002),
        QrUpdate::Ignored
    );
    let recorded = calls.lock().unwrap();
    assert_eq!(recorded.receive_parts, ["ur:crypto-psbt/1"]);
    // One release from restart, one from completing the scan.
    assert_eq!(recorded.stop_decode, 2);
    assert_eq!(recorded.start_decode.len(), 1);
    assert!(matches!(recorded.start_decode[0].0, QrFormat::Ur));
    assert_budget(recorded.start_decode[0].1, QrLimits::default());
}

#[test]
fn codec_error_stops_reception_and_frees_the_decoder() {
    let calls = recorder();
    let session = QrSession::new(Box::new(fake(calls.clone(), vec![CodecResult::Malformed])));
    let generation = session.restart(1_000);
    assert_eq!(
        session.receive(generation, "ur:crypto-psbt/1".into(), 1_001),
        QrUpdate::Rejected {
            reason: "二维码格式或分片无效".into()
        }
    );
    // The error also freezes reception and releases the partial decoder.
    assert_eq!(
        session.receive(generation, "ur:crypto-psbt/2".into(), 1_002),
        QrUpdate::Ignored
    );
    let recorded = calls.lock().unwrap();
    assert_eq!(recorded.receive_parts, ["ur:crypto-psbt/1"]);
    // One release from restart, one from the failed scan.
    assert_eq!(recorded.stop_decode, 2);
}

#[test]
fn explicit_stop_and_drop_release_the_encoder() {
    let calls = recorder();
    let session = QrSession::new(Box::new(encoder_fake(calls.clone(), "ur:crypto-psbt/0")));
    assert!(session.start_encoding("crypto-psbt".into(), b"cbor".to_vec(), 120));
    assert_eq!(session.next_encoded_part(), Some("ur:crypto-psbt/0".into()));
    session.stop_encoding();
    drop(session);
    let recorded = calls.lock().unwrap();
    assert_eq!(
        recorded.start_ur_encode,
        vec![("crypto-psbt".to_string(), b"cbor".to_vec(), 120)]
    );
    assert_eq!(recorded.next_ur_part, 1);
    // One release for the explicit stop, one for dropping the session.
    assert_eq!(recorded.stop_ur_encode, 2);
}

#[test]
fn policy_session_delivers_single_frame_text_and_ur_bytes() {
    let calls = recorder();
    let session = QrSession::new_policy(Box::new(fake(
        calls.clone(),
        vec![CodecResult::Complete {
            kind: "bytes".into(),
            bytes: cbor_byte_string(b"BSMS 1.0\nx\ny\nz"),
        }],
    )));
    let generation = session.restart(1_000);
    assert_eq!(
        session.receive(generation, "BSMS 1.0\nx\ny\nz".into(), 1_001),
        QrUpdate::PolicyText {
            text: "BSMS 1.0\nx\ny\nz".into()
        }
    );
    let generation = session.restart(1_002);
    assert_eq!(
        session.receive(generation, "ur:bytes/1".into(), 1_003),
        QrUpdate::PolicyText {
            text: "BSMS 1.0\nx\ny\nz".into()
        }
    );
}

#[test]
fn universal_session_recognizes_address_and_card_backups_and_rejects_noise() {
    let calls = recorder();
    let session = QrSession::new_universal(Box::new(fake(calls, vec![])));
    let g = session.restart(1_000);
    assert_eq!(
        session.receive(
            g,
            "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx".into(),
            1_001
        ),
        QrUpdate::Address {
            text: "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx".into(),
            network: crate::AppNetwork::Signet,
        }
    );

    let key = vec![
        0x02, 0x79, 0xbe, 0x66, 0x7e, 0xf9, 0xdc, 0xbb, 0xac, 0x55, 0xa0, 0x62, 0x95, 0xce, 0x87,
        0x0b, 0x07, 0x02, 0x9b, 0xfc, 0xdb, 0x2d, 0xce, 0x28, 0xd9, 0x59, 0xf2, 0x81, 0x5b, 0x16,
        0xf8, 0x17, 0x98,
    ];
    let kc_backup = crate::keycard_identity_backup(key.clone()).unwrap();
    let g = session.restart(1_002);
    assert_eq!(
        session.receive(g, kc_backup.clone(), 1_003),
        QrUpdate::CardIdentityBackup {
            text: kc_backup,
            model: crate::CardModel::Keycard4,
            identity_public_key: key.clone(),
        }
    );

    let sc_backup =
        crate::satochip_identity_backup(crate::CardModel::SatochipV0_16, key.clone()).unwrap();
    let g = session.restart(1_004);
    assert_eq!(
        session.receive(g, sc_backup.clone(), 1_005),
        QrUpdate::CardIdentityBackup {
            text: sc_backup,
            model: crate::CardModel::SatochipV0_16,
            identity_public_key: key,
        }
    );

    let g = session.restart(1_006);
    assert!(matches!(
        session.receive(g, "hello random text".into(), 1_007),
        QrUpdate::Rejected { .. }
    ));

    let multisig_json: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/psbt/multisig-sparrow.json"
    ))
    .unwrap();
    let policy_str = multisig_json["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|value| value["type"] == "p2wsh")
        .unwrap()["policy"]
        .as_str()
        .unwrap()
        .to_string();
    let auto_policy = crate::inspect_multisig_auto(policy_str, Vec::new()).unwrap();
    assert_eq!(auto_policy.network, crate::AppNetwork::Signet);
    assert!(crate::validate_psbt_bytes(b"not a psbt".to_vec()).is_err());
}
