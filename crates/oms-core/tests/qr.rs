//! External SeedSigner byte expectations and approved scanner lifecycle rules.
use bitcoin::base64::{Engine, engine::general_purpose::STANDARD};
use oms_core::{
    DecodedPayload, MultiPartFormat, Network, PartProgress, PolicyScanEvent, PolicyScanner,
    PsbtScanner, QrCodec, QrCodecError, QrLimits, ScanError, ScanEvent, UniversalScanEvent,
    UniversalScanner,
};
use std::sync::{Arc, Mutex};

#[derive(Default)]
struct Codec {
    next: Mutex<Option<Result<PartProgress, QrCodecError>>>,
    starts: Mutex<Vec<QrLimits>>,
    stops: Mutex<usize>,
}
impl QrCodec for Codec {
    fn start_decode(&self, _: MultiPartFormat, limits: QrLimits) {
        self.starts
            .lock()
            .expect("test fixture or lock")
            .push(limits);
    }
    fn stop_decode(&self) {
        *self.stops.lock().expect("test fixture or lock") += 1;
    }
    fn receive_part(&self, _: String) -> Result<PartProgress, QrCodecError> {
        self.next
            .lock()
            .expect("test fixture or lock")
            .take()
            .unwrap_or(Ok(PartProgress::InProgress {
                percent: 1,
                received: 1,
            }))
    }
    fn start_ur_encode(&self, _: String, _: Vec<u8>, _: u32) -> Result<(), QrCodecError> {
        Ok(())
    }
    fn next_ur_part(&self) -> Result<String, QrCodecError> {
        Err(QrCodecError::Internal)
    }
}
fn cases() -> Vec<serde_json::Value> {
    [
        include_str!("../../../test-vectors/qr/psbt-cases.json"),
        include_str!("../../../test-vectors/qr/psbt-additional-cases.json"),
    ]
    .into_iter()
    .flat_map(|s| {
        serde_json::from_str::<serde_json::Value>(s).expect("test fixture or lock")["cases"]
            .as_array()
            .expect("test fixture or lock")
            .clone()
    })
    .collect()
}
fn scanner() -> (PsbtScanner, Arc<Codec>) {
    let c = Arc::new(Codec::default());
    (PsbtScanner::new(c.clone()), c)
}
#[test]
fn external_single_frames_and_specter_exact_bytes() {
    for c in cases().into_iter().filter(|c| {
        [
            "test_base64_single_frame_singlsig",
            "base43_single_frame",
            "specter_multisig_5_frames",
        ]
        .contains(&c["id"].as_str().expect("test fixture or lock"))
    }) {
        let expected = STANDARD
            .decode(
                c["expected_psbt_base64"]
                    .as_str()
                    .expect("test fixture or lock"),
            )
            .expect("test fixture or lock");
        let frames = c["frames"].as_array().expect("test fixture or lock");
        let (mut s, _) = scanner();
        let g = s.restart(0);
        for (i, f) in frames.iter().rev().enumerate() {
            let e = s
                .receive(g, f.as_str().expect("test fixture or lock"), i as u64)
                .expect("test fixture or lock");
            if i + 1 == frames.len() {
                assert_eq!(e, ScanEvent::Complete(expected.clone()), "{}", c["id"]);
            } else {
                assert!(matches!(e, ScanEvent::Progress(_)));
                assert_eq!(
                    s.receive(g, f.as_str().expect("test fixture or lock"), i as u64)
                        .expect("test fixture or lock"),
                    ScanEvent::Ignored
                );
            }
        }
        assert_eq!(
            s.receive(g, "not another payload", 999999)
                .expect("test fixture or lock"),
            ScanEvent::Ignored
        );
    }
}
#[test]
fn invalid_frames_stop_until_explicit_restart() {
    for frame in [
        "",
        "cHNidP8!",
        "p0of1 YQ==",
        "p2of1 YQ==",
        "p1of0 YQ==",
        "p1of4097 YQ==",
        "p1of2 ",
        "ur:crypto-account/abcd",
        "B$2P0000AA",
        "B$2J0100AA",
        "not a psbt",
        "cHNidP8=",
    ] {
        let (mut s, _) = scanner();
        let g = s.restart(0);
        assert!(s.receive(g, frame, 0).is_err(), "{frame}");
        assert_eq!(
            s.receive(g, "p1of2 cHNi", 1).expect("test fixture or lock"),
            ScanEvent::Ignored
        );
        let g = s.restart(2);
        assert!(matches!(
            s.receive(g, "p1of2 cHNi", 2),
            Ok(ScanEvent::Progress(_))
        ));
    }
}
#[test]
fn detectable_specter_conflicts_abort_but_disjoint_origin_is_not_identifiable() {
    for other in [
        "p1of2 AAAA",
        "p2of3 AAAA",
        "ur:crypto-psbt/abcd",
        "B$2P0200AA",
    ] {
        let (mut s, _) = scanner();
        let g = s.restart(0);
        s.receive(g, "p1of2 cHNi", 0).expect("test fixture or lock");
        assert!(s.receive(g, other, 1).is_err());
    }
    // These disjoint pieces have no source ID; transport alone cannot prove origin.
    let (mut s, _) = scanner();
    let g = s.restart(0);
    s.receive(g, "p1of2 cHNi", 0).expect("test fixture or lock");
    assert_eq!(
        s.receive(g, "p2of2 dP8A", 1).expect("test fixture or lock"),
        ScanEvent::Complete(b"psbt\xff\0".to_vec())
    );
}
#[test]
fn duplicates_do_not_extend_idle_timeout_and_old_generations_do_not_mutate() {
    let (mut s, _) = scanner();
    let g = s.restart(0);
    s.receive(g, "p1of3 cHNi", 0).expect("test fixture or lock");
    assert_eq!(
        s.receive(g, "p1of3 cHNi", 59999)
            .expect("test fixture or lock"),
        ScanEvent::Ignored
    );
    assert_eq!(s.tick(g, 60000), Err(ScanError::Timeout));
    let next = s.restart(60001);
    assert_ne!(g, next);
    assert_eq!(
        s.receive(g, "p2of3 dP8A", 60002),
        Err(ScanError::StaleGeneration)
    );
    assert_eq!(
        s.receive(next, "p1of2 cHNi", 60002)
            .expect("test fixture or lock"),
        ScanEvent::Progress(50)
    );
    s.stop();
    assert_eq!(
        s.receive(next, "p2of2 dP8A", 60003)
            .expect("test fixture or lock"),
        ScanEvent::Ignored
    );
}
#[test]
fn total_deadline_even_with_progress_and_clock_reversal() {
    let (mut s, _) = scanner();
    let g = s.restart(0);
    for i in 1..=6 {
        s.receive(g, &format!("p{i}of7 AAAA"), (i - 1) * 50000)
            .expect("test fixture or lock");
    }
    assert!(s.tick(g, 299999).is_ok());
    assert_eq!(s.tick(g, 300000), Err(ScanError::Timeout));
    let g = s.restart(100);
    assert_eq!(s.tick(g, 99), Err(ScanError::ClockReversed));
}
#[test]
fn frame_bytes_and_part_count_boundaries() {
    let (mut s, c) = scanner();
    let g = s.restart(0);
    let frame = format!("p1of4096 {}", "A".repeat(16384 - 9));
    assert_eq!(frame.len(), 16384);
    assert!(s.receive(g, &frame, 0).is_ok());
    assert_eq!(
        s.receive(g, &format!("{frame}A"), 1),
        Err(ScanError::TooLarge)
    );
    let g = s.restart(2);
    assert_eq!(s.receive(g, &"é".repeat(8193), 2), Err(ScanError::TooLarge));
    let g = s.restart(3);
    s.receive(g, "ur:crypto-psbt/abcd", 3)
        .expect("test fixture or lock");
    assert_eq!(
        c.starts.lock().expect("test fixture or lock").as_slice(),
        &[QrLimits::default()]
    );
    assert_eq!(QrLimits::default().max_payload_bytes, 4 * 1024 * 1024);
}
#[test]
fn codec_error_and_wrong_type_size_or_cbor_are_rejected() {
    for result in [
        Err(QrCodecError::MalformedPart),
        Err(QrCodecError::UnexpectedPart),
        Err(QrCodecError::TooLarge),
        Err(QrCodecError::Internal),
        Ok(PartProgress::Complete(DecodedPayload {
            kind: "crypto-account".into(),
            bytes: vec![],
        })),
        Ok(PartProgress::Complete(DecodedPayload {
            kind: "crypto-psbt".into(),
            bytes: vec![0x40],
        })),
        Ok(PartProgress::Complete(DecodedPayload {
            kind: "crypto-psbt".into(),
            bytes: vec![0x5a, 0xff, 0xff, 0xff, 0xff],
        })),
        Ok(PartProgress::Complete(DecodedPayload {
            kind: "crypto-psbt".into(),
            bytes: vec![0; 4 * 1024 * 1024 + 10],
        })),
        Ok(PartProgress::InProgress {
            percent: 100,
            received: 1,
        }),
    ] {
        let (mut s, c) = scanner();
        let g = s.restart(0);
        *c.next.lock().expect("test fixture or lock") = Some(result);
        assert!(s.receive(g, "ur:crypto-psbt/abcd", 0).is_err());
        assert_eq!(
            s.receive(g, "ur:crypto-psbt/abcd", 1)
                .expect("test fixture or lock"),
            ScanEvent::Ignored
        );
    }
}
#[test]
fn ur_cbor_and_bbqr_payload_checks_and_progress() {
    for (frame, kind, bytes) in [
        (
            "ur:crypto-psbt/abcd",
            "crypto-psbt",
            [b"\x46".as_slice(), b"psbt\xff\0"].concat(),
        ),
        ("B$2P0100AA", "P", b"psbt\xff\0".to_vec()),
    ] {
        let (mut s, c) = scanner();
        let g = s.restart(0);
        *c.next.lock().expect("test fixture or lock") =
            Some(Ok(PartProgress::Complete(DecodedPayload {
                kind: kind.into(),
                bytes,
            })));
        assert_eq!(
            s.receive(g, frame, 0).expect("test fixture or lock"),
            ScanEvent::Complete(b"psbt\xff\0".to_vec())
        );
    }
    let (mut s, c) = scanner();
    let g = s.restart(0);
    s.receive(g, "UR:CRYPTO-PSBT/ABCD", 0)
        .expect("test fixture or lock");
    assert_eq!(
        s.receive(g, "ur:crypto-psbt/abcd", 59999)
            .expect("test fixture or lock"),
        ScanEvent::Ignored
    );
    // A unique frame with no new decoder progress must not keep scanning alive.
    *c.next.lock().expect("test fixture or lock") = Some(Ok(PartProgress::InProgress {
        percent: 1,
        received: 1,
    }));
    s.receive(g, "ur:crypto-psbt/efgh", 59999)
        .expect("test fixture or lock");
    assert_eq!(s.tick(g, 60000), Err(ScanError::Timeout));
}

#[test]
fn payload_exact_limit_and_one_over_are_independently_checked() {
    let max = 4 * 1024 * 1024;
    for size in [max, max + 1] {
        let (mut s, c) = scanner();
        let g = s.restart(0);
        let mut bytes = vec![0; size];
        bytes[..5].copy_from_slice(b"psbt\xff");
        *c.next.lock().expect("test fixture or lock") =
            Some(Ok(PartProgress::Complete(DecodedPayload {
                kind: "P".into(),
                bytes,
            })));
        let result = s.receive(g, "B$2P0100AA", 0);
        if size == max {
            assert!(matches!(result,Ok(ScanEvent::Complete(b)) if b.len()==max));
        } else {
            assert_eq!(result, Err(ScanError::TooLarge));
        }
    }
}
#[test]
fn cumulative_encoded_bytes_exact_limit_then_one_over() {
    let (mut s, _) = scanner();
    let g = s.restart(0);
    let mut used = 0;
    for i in 1..=520 {
        let head = format!("p{i}of4096 ");
        let data_len = (16384 - head.len()).min(8 * 1024 * 1024 - used);
        if data_len == 0 {
            break;
        }
        let f = format!("{head}{}", "A".repeat(data_len));
        assert!(s.receive(g, &f, i).is_ok());
        used += data_len;
    }
    assert_eq!(used, 8 * 1024 * 1024);
    assert_eq!(
        s.receive(g, "p1000of4096 A", 1000),
        Err(ScanError::TooLarge)
    );
}
#[test]
fn specter_part_count_is_checked_by_the_core_at_the_budget_boundary() {
    let max = QrLimits::default().max_parts as usize;
    let (mut s, _) = scanner();
    let g = s.restart(0);
    // At the budget the header is accepted and counted; one part of 4096 is 0%.
    assert_eq!(
        s.receive(g, &format!("p1of{max} YQ=="), 0)
            .expect("at the part budget"),
        ScanEvent::Progress(0)
    );
    let g = s.restart(1);
    assert_eq!(
        s.receive(g, &format!("p1of{} YQ==", max + 1), 1),
        Err(ScanError::TooLarge),
        "one part over the budget is rejected before anything is cached"
    );
    // Header shapes that are malformed rather than over budget.
    for frame in [
        "p0of1 YQ==",
        "p1of0 YQ==",
        "p2of1 YQ==",
        "pof1 YQ==",
        "p1of YQ==",
        "p1of2 ",
        "p1of2 YQ==!",
        "p1of2 YQ== YQ==",
    ] {
        let g = s.restart(2);
        assert_eq!(s.receive(g, frame, 2), Err(ScanError::Malformed), "{frame}");
    }
}

#[test]
fn bbqr_total_is_bounded_by_its_two_char_header_and_checked_by_the_codec() {
    // The BBQr header carries total and index in exactly two base36 characters,
    // so the format's own maximum total is 1295 — below the core's 4096 part
    // budget. The core therefore only sanity-checks the header, and a custom
    // smaller part budget is enforced by the platform codec, which receives the
    // limits in start_decode.
    assert!(1295 < QrLimits::default().max_parts as usize);
    let (mut s, _) = scanner();
    let g = s.restart(0);
    assert_eq!(
        s.receive(g, "B$2PZZZYAA", 0)
            .expect("format maximum total passes the core header check"),
        ScanEvent::Progress(1)
    );
    // Header shapes the core rejects itself.
    for frame in [
        "B$2P0000AA",
        "B$2P0101AA",
        "B$2J0100AA",
        "B$3P0100AA",
        "B$2P",
    ] {
        let g = s.restart(1);
        assert_eq!(s.receive(g, frame, 1), Err(ScanError::Malformed), "{frame}");
    }
    // A codec that reports more received parts than the core budget is a
    // contract violation, not a slow scan.
    let (mut s, c) = scanner();
    let g = s.restart(0);
    *c.next.lock().expect("test fixture or lock") = Some(Ok(PartProgress::InProgress {
        percent: 50,
        received: QrLimits::default().max_parts + 1,
    }));
    assert_eq!(
        s.receive(g, "B$2P0200AA", 0),
        Err(ScanError::Codec),
        "the codec cannot exceed the core part budget"
    );
}

#[test]
fn ur_dedup_count_exact_limit_then_one_over() {
    let (mut s, _) = scanner();
    let g = s.restart(0);
    for i in 0..4096 {
        assert!(s.receive(g, &format!("ur:crypto-psbt/{i}"), i).is_ok());
    }
    assert_eq!(
        s.receive(g, "ur:crypto-psbt/0", 4096)
            .expect("test fixture or lock"),
        ScanEvent::Ignored
    );
    assert_eq!(
        s.receive(g, "ur:crypto-psbt/4096", 4097),
        Err(ScanError::TooLarge)
    );
}

#[test]
fn ur_bytes_accepts_raw_and_base64_psbt_and_rejects_mixed_or_malformed() {
    let raw_psbt = b"psbt\xff\0".to_vec();
    let b64_psbt = STANDARD.encode(&raw_psbt);
    let mut cbor_raw = vec![0x40 + raw_psbt.len() as u8];
    cbor_raw.extend_from_slice(&raw_psbt);
    let mut cbor_b64 = vec![0x40 + b64_psbt.len() as u8];
    cbor_b64.extend_from_slice(b64_psbt.as_bytes());

    for (frame, kind, cbor) in [
        ("UR:BYTES/ABCD", "bytes", cbor_raw.clone()),
        ("ur:bytes/abcd", "bytes", cbor_b64.clone()),
        ("ur:crypto-psbt/abcd", "crypto-psbt", cbor_b64),
    ] {
        let (mut s, c) = scanner();
        let g = s.restart(0);
        *c.next.lock().expect("test fixture or lock") =
            Some(Ok(PartProgress::Complete(DecodedPayload {
                kind: kind.into(),
                bytes: cbor,
            })));
        assert_eq!(
            s.receive(g, frame, 0).expect("accepted ur psbt"),
            ScanEvent::Complete(raw_psbt.clone()),
            "{frame}"
        );
    }

    // Switching UR type between crypto-psbt and bytes mid-scan must conflict.
    let (mut s, _) = scanner();
    let g = s.restart(0);
    s.receive(g, "ur:crypto-psbt/1-2/abcd", 0)
        .expect("first frame ok");
    assert_eq!(
        s.receive(g, "ur:bytes/2-2/efgh", 1),
        Err(ScanError::Conflict)
    );

    // Corrupted base64 inside ur:bytes must be rejected as Malformed; non-psbt as NotPsbt.
    for (payload, expected) in [
        (b"\x48cHNidP!!".to_vec(), ScanError::Malformed),
        (b"\x46hello!".to_vec(), ScanError::NotPsbt),
    ] {
        let (mut s, c) = scanner();
        let g = s.restart(0);
        *c.next.lock().expect("test fixture or lock") =
            Some(Ok(PartProgress::Complete(DecodedPayload {
                kind: "bytes".into(),
                bytes: payload,
            })));
        assert_eq!(s.receive(g, "ur:bytes/abcd", 0), Err(expected));
    }
}

#[test]
fn policy_scanner_handles_text_ur_bytes_and_crypto_output() {
    let codec = Arc::new(Codec::default());
    let mut s = PolicyScanner::new(codec.clone());

    // Single-frame ASCII policy text (BSMS / raw descriptor)
    let g = s.restart(0);
    let bsms =
        "BSMS 1.0\nwsh(sortedmulti(2,[fp/48h/1h/0h/2h]tpub/**))\nNo path restrictions\ntb1q...";
    assert_eq!(
        s.receive(g, bsms, 0).expect("single-frame policy"),
        PolicyScanEvent::Text(bsms.into())
    );

    // ur:bytes wrapping BSMS text
    let g = s.restart(1);
    let mut cbor_bytes = vec![0x58, bsms.len() as u8];
    cbor_bytes.extend_from_slice(bsms.as_bytes());
    *codec.next.lock().expect("test fixture or lock") =
        Some(Ok(PartProgress::Complete(DecodedPayload {
            kind: "bytes".into(),
            bytes: cbor_bytes,
        })));
    assert_eq!(
        s.receive(g, "UR:BYTES/1-2/ABCD", 1)
            .expect("ur:bytes policy"),
        PolicyScanEvent::Text(bsms.into())
    );

    // Reject unsupported UR type, BBQr, over-size text, mixed ur:bytes + text, and malformed crypto-output CBOR
    for bad in ["ur:crypto-psbt/abcd", "B$2P0100AA"] {
        let g = s.restart(2);
        assert_eq!(s.receive(g, bad, 2), Err(ScanError::Malformed));
    }
    let g = s.restart(3);
    assert_eq!(s.receive(g, &"a".repeat(2049), 3), Err(ScanError::TooLarge));
    let g = s.restart(4);
    s.receive(g, "ur:bytes/1-2/abcd", 4).expect("in progress");
    assert_eq!(
        s.receive(g, "BSMS 1.0\nx\ny\nz", 5),
        Err(ScanError::Conflict)
    );

    let g = s.restart(6);
    *codec.next.lock().expect("test fixture or lock") =
        Some(Ok(PartProgress::Complete(DecodedPayload {
            kind: "crypto-output".into(),
            bytes: vec![0x00],
        })));
    assert_eq!(
        s.receive(g, "ur:crypto-output/abcd", 6),
        Err(ScanError::Malformed)
    );
}

#[test]
fn universal_scanner_routes_psbt_address_policy_and_other_text() {
    let codec = Arc::new(Codec::default());
    let mut s = UniversalScanner::new(codec.clone());

    // 1. Base64 & Base43 & Specter PSBT
    for case_id in ["test_base64_single_frame_singlsig", "base43_single_frame"] {
        let c = cases()
            .into_iter()
            .find(|c| c["id"] == case_id)
            .expect("fixture");
        let expected = STANDARD
            .decode(c["expected_psbt_base64"].as_str().expect("b64"))
            .expect("decode");
        let frame = c["frames"][0].as_str().expect("frame");
        let g = s.restart(0);
        assert_eq!(
            s.receive(g, frame, 1).expect("psbt"),
            UniversalScanEvent::Psbt(expected)
        );
    }

    // 2. Mainnet & Signet addresses + BIP21 URI (reject regtest)
    let g = s.restart(10);
    assert_eq!(
        s.receive(g, "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4", 11)
            .expect("mainnet"),
        UniversalScanEvent::Address {
            text: "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4".into(),
            network: Network::Bitcoin,
        }
    );
    let g = s.restart(12);
    assert_eq!(
        s.receive(
            g,
            "bitcoin:tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx?amount=0.01",
            13
        )
        .expect("signet bip21"),
        UniversalScanEvent::Address {
            text: "bitcoin:tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx?amount=0.01".into(),
            network: Network::Signet,
        }
    );
    let g = s.restart(14);
    assert_eq!(
        s.receive(g, "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080", 15)
            .expect("regtest falls back to OtherText"),
        UniversalScanEvent::OtherText("bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080".into())
    );

    // 3. Policy text (single-frame and ur:bytes) & ur:crypto-output
    let bsms =
        "BSMS 1.0\nwsh(sortedmulti(2,[fp/48h/1h/0h/2h]tpub/**))\nNo path restrictions\ntb1q...";
    let g = s.restart(20);
    assert_eq!(
        s.receive(g, bsms, 21).expect("single bsms"),
        UniversalScanEvent::PolicyText(bsms.into())
    );
    let g = s.restart(22);
    let mut cbor_bytes = vec![0x58, bsms.len() as u8];
    cbor_bytes.extend_from_slice(bsms.as_bytes());
    *codec.next.lock().expect("lock") = Some(Ok(PartProgress::Complete(DecodedPayload {
        kind: "bytes".into(),
        bytes: cbor_bytes,
    })));
    assert_eq!(
        s.receive(g, "ur:bytes/1-2/abcd", 23)
            .expect("ur:bytes bsms"),
        UniversalScanEvent::PolicyText(bsms.into())
    );

    // 4. Card backup or arbitrary ASCII routes to OtherText; mid-UR switching conflicts
    let g = s.restart(30);
    assert_eq!(
        s.receive(g, "PIGEON-SC1:016:02aa:1234", 31)
            .expect("other text"),
        UniversalScanEvent::OtherText("PIGEON-SC1:016:02aa:1234".into())
    );
    let g = s.restart(40);
    s.receive(g, "ur:crypto-psbt/1-2/abcd", 41)
        .expect("ur start");
    assert_eq!(
        s.receive(g, "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4", 42),
        Err(ScanError::Conflict)
    );
}
