//! Resource probes for QR reassembly and PSBT review.
//!
//! These tests pin the documented limits and outcomes; the printed elapsed
//! times are the measurement record. Peak memory is captured outside the test
//! binary (see the report) so no allocator hook or platform API is needed here.

mod common;

use std::time::Instant;

use bitcoin::base64::{Engine, engine::general_purpose::STANDARD};
use bitcoin::psbt::raw::Key;
use oms_core::{
    Flow, FlowState, PsbtScanner, QrLimits, ScanError, ScanEvent, TransactionRejection,
};
use oms_signer_seed_testing::TestSeedSigner;

const PAYLOAD: usize = 4 * 1024 * 1024;
const CHUNK: usize = 16_000;

/// One Specter frame set for `payload`, header sized for its own part count.
fn specter_frames(payload: &[u8]) -> Vec<String> {
    let encoded = STANDARD.encode(payload);
    let total = encoded.len().div_ceil(CHUNK);
    (1..=total)
        .map(|index| {
            let start = (index - 1) * CHUNK;
            let end = (start + CHUNK).min(encoded.len());
            format!("p{index}of{total} {}", &encoded[start..end])
        })
        .collect()
}

fn psbt_payload(size: usize) -> Vec<u8> {
    let mut bytes = vec![0u8; size];
    bytes[..5].copy_from_slice(b"psbt\xff");
    bytes
}

#[test]
fn specter_reassembly_at_the_payload_limit_and_one_over() {
    for size in [PAYLOAD, PAYLOAD + 1] {
        let payload = psbt_payload(size);
        let frames = specter_frames(&payload);
        assert!(
            frames
                .iter()
                .all(|frame| frame.len() <= QrLimits::default().max_frame_bytes as usize),
            "every frame stays inside the frame byte budget"
        );
        let (mut scanner, _) = (PsbtScanner::new(std::sync::Arc::new(NoCodec)), ());
        let generation = scanner.restart(0);
        let started = Instant::now();
        let mut outcome = None;
        for (step, frame) in frames.iter().rev().enumerate() {
            match scanner.receive(generation, frame, step as u64) {
                Ok(ScanEvent::Complete(bytes)) => outcome = Some(bytes),
                Ok(_) => {}
                Err(error) => {
                    outcome = Some(Vec::new());
                    assert_eq!(error, ScanError::TooLarge, "size {size}");
                }
            }
        }
        let elapsed = started.elapsed();
        let outcome = outcome.expect("every frame yields a result");
        if size == PAYLOAD {
            assert_eq!(outcome.len(), PAYLOAD, "exact-limit payload completes");
        } else {
            assert!(
                outcome.is_empty(),
                "one byte over the payload limit is rejected"
            );
        }
        println!(
            "specter reassembly: {} frames, {} ms, outcome {}",
            frames.len(),
            elapsed.as_millis(),
            if size == PAYLOAD {
                "complete"
            } else {
                "too large"
            }
        );
    }
}

#[test]
fn duplicate_frames_do_not_grow_the_cache() {
    let payload = psbt_payload(PAYLOAD);
    let frames = specter_frames(&payload);
    let mut scanner = PsbtScanner::new(std::sync::Arc::new(NoCodec));
    let generation = scanner.restart(0);
    assert_eq!(
        scanner
            .receive(generation, &frames[0], 0)
            .expect("first frame"),
        ScanEvent::Progress(0)
    );
    let started = Instant::now();
    for step in 0..20_000u64 {
        assert_eq!(
            scanner
                .receive(generation, &frames[0], step + 1)
                .expect("duplicate frame"),
            ScanEvent::Ignored
        );
    }
    println!(
        "duplicate frames: 20000 repeats, {} ms, cache unchanged",
        started.elapsed().as_millis()
    );
}

#[test]
fn psbt_review_at_the_size_and_entry_limits() {
    let signer = TestSeedSigner::new();
    let wallet = common::current_wallet(&signer);
    let mut flow = Flow::new(wallet.clone());
    let mut psbt = common::wallet_psbt(&wallet, 1000);
    let base = psbt.serialize().len();
    // One map value is capped by the bitcoin crate's 4,000,000-byte vector
    // limit, so fill with two proprietary values that together approach the
    // 4 MiB PSBT byte limit.
    let half = (PAYLOAD - base - 512) / 2;
    for (index, byte) in [0x01u8, 0x02u8].into_iter().enumerate() {
        psbt.inputs[index].unknown.insert(
            Key {
                type_value: 0xfc,
                // Proprietary key data: identifier length, identifier, subtype.
                key: vec![0x01, byte, 0x01],
            },
            vec![0u8; half],
        );
    }
    let bytes = psbt.serialize();
    assert!(
        bytes.len() <= PAYLOAD,
        "the probe stays inside the size limit"
    );
    let started = Instant::now();
    flow.import(&bytes).expect("import");
    let elapsed = started.elapsed();
    assert_eq!(flow.state(), &FlowState::Review);
    assert_eq!(
        flow.transaction().expect("review").review().input_count(),
        1000
    );
    println!(
        "psbt review: 1000 inputs, {} bytes, {} ms",
        bytes.len(),
        elapsed.as_millis()
    );

    let mut flow = Flow::new(wallet.clone());
    let bytes = common::wallet_psbt_bytes(&wallet, 1001);
    let started = Instant::now();
    flow.import(&bytes).expect("import");
    let elapsed = started.elapsed();
    assert_eq!(
        flow.state(),
        &FlowState::Rejected(oms_core::Rejection::Transaction(
            TransactionRejection::TooLarge
        )),
        "one entry over the limit is rejected"
    );
    println!(
        "psbt review: 1001 inputs rejected, {} ms",
        elapsed.as_millis()
    );
}

/// The QR scenarios use real Specter/base64 frames only; no multi-part codec
/// is needed, so this satisfies the trait without ever being called.
struct NoCodec;

impl oms_core::QrCodec for NoCodec {
    fn start_decode(&self, _: oms_core::MultiPartFormat, _: QrLimits) {}
    fn stop_decode(&self) {}
    fn receive_part(&self, _: String) -> Result<oms_core::PartProgress, oms_core::QrCodecError> {
        Err(oms_core::QrCodecError::Internal)
    }
    fn start_ur_encode(&self, _: String, _: Vec<u8>, _: u32) -> Result<(), oms_core::QrCodecError> {
        Err(oms_core::QrCodecError::Internal)
    }
    fn next_ur_part(&self) -> Result<String, oms_core::QrCodecError> {
        Err(oms_core::QrCodecError::Internal)
    }
}
