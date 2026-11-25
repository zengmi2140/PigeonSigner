//! SeedQR image decoding and payload parsing (docs/04 section 4.1).
//!
//! The decoded payload never leaves this crate; callers only learn whether a
//! seed was imported.

use std::collections::HashSet;

use bip39::{Language, Mnemonic};
use rxing::common::HybridBinarizer;
use rxing::multi::{GenericMultipleBarcodeReader, MultipleBarcodeReader};
use rxing::{BarcodeFormat, BinaryBitmap, DecodeHints, Luma8Source, MultiUseMultiFormatReader};

use crate::SeedError;
use crate::secret::{SecretBytes, WordIndices};
use crate::worker::on_secret_thread;

/// Bounds decoder memory; 4096 × 4096 covers every camera analysis resolution in use.
const MAX_FRAME_BYTES: usize = 4096 * 4096;

/// Result of scanning one camera frame.
#[derive(Debug)]
pub enum SeedQrScan {
    /// No QR code in this frame; keep scanning.
    NoCode,
    /// One SeedQR decoded and its checksum verified.
    Imported(WordIndices),
}

/// Decodes one tightly packed 8-bit luma (Y plane) frame. `luma` is erased on return.
pub fn scan_seedqr_luma(luma: Vec<u8>, width: u32, height: u32) -> Result<SeedQrScan, SeedError> {
    let luma = SecretBytes::new(luma);
    on_secret_thread(|| match decode_image(luma.as_slice(), width, height) {
        Ok(words) => Ok(SeedQrScan::Imported(words)),
        Err(ImageError::NoCode) => Ok(SeedQrScan::NoCode),
        Err(ImageError::Invalid(error)) => Err(error),
    })?
}

#[derive(Debug)]
enum ImageError {
    NoCode,
    Invalid(SeedError),
}

fn decode_image(luma: &[u8], width: u32, height: u32) -> Result<WordIndices, ImageError> {
    let expected = usize::try_from(width)
        .ok()
        .zip(usize::try_from(height).ok())
        .and_then(|(w, h)| w.checked_mul(h));
    if width == 0 || height == 0 || luma.len() > MAX_FRAME_BYTES || expected != Some(luma.len()) {
        return Err(ImageError::Invalid(SeedError::InvalidFrame));
    }
    let hints = DecodeHints {
        PossibleFormats: Some(HashSet::from([BarcodeFormat::QR_CODE])),
        TryHarder: Some(true),
        AlsoInverted: Some(true),
        ..Default::default()
    };
    let source = Luma8Source::new_with_slice(luma, width, height)
        .map_err(|_| ImageError::Invalid(SeedError::InvalidFrame))?;
    let mut bitmap = BinaryBitmap::new(HybridBinarizer::new(source));
    let mut reader = GenericMultipleBarcodeReader::new(MultiUseMultiFormatReader::default());
    let codes = reader
        .decode_multiple_with_hints(&mut bitmap, &hints)
        .map_err(|error| match error {
            rxing::Exceptions::NotFoundException(_) => ImageError::NoCode,
            _ => ImageError::Invalid(SeedError::DecoderFailure),
        })?;
    if codes.len() != 1 {
        return Err(ImageError::Invalid(SeedError::MultipleCodes));
    }
    let code = &codes[0];
    if is_non_seed_qr(code.getText()) {
        return Err(ImageError::Invalid(SeedError::NotASeedQr));
    }
    let payload = SecretBytes::new(code.getRawBytes().to_vec());
    decode_payload(payload.as_slice()).map_err(ImageError::Invalid)
}

/// Detection order of `test-vectors/seedqr/seedqr-cases.json`.
pub(crate) fn decode_payload(payload: &[u8]) -> Result<WordIndices, SeedError> {
    let text_result = parse_text(payload);
    if text_result.is_ok() {
        return text_result;
    }
    if std::str::from_utf8(payload).is_ok_and(is_non_seed_qr) {
        return Err(SeedError::NotASeedQr);
    }
    match payload.len() {
        48..=51 | 96..=99 => parse_standard(payload),
        16 | 32 => parse_compact(payload),
        _ => text_result,
    }
}

fn is_non_seed_qr(text: &str) -> bool {
    let text = text.trim();
    if let Some((scheme, body)) = text.split_once(':') {
        if scheme.eq_ignore_ascii_case("http") || scheme.eq_ignore_ascii_case("https") {
            return body.strip_prefix("//").is_some_and(|host| !host.is_empty());
        }
        return ["bitcoin", "lightning", "lnurl", "wifi", "ur"]
            .iter()
            .any(|name| scheme.eq_ignore_ascii_case(name));
    }

    // Only legacy Bitcoin addresses can also have the length of a CompactSeedQR.
    text.len() == 32
        && matches!(
            text.as_bytes().first(),
            Some(b'1' | b'2' | b'3' | b'm' | b'n')
        )
        && text
            .parse::<bitcoin::Address<bitcoin::address::NetworkUnchecked>>()
            .is_ok()
}

fn parse_standard(payload: &[u8]) -> Result<WordIndices, SeedError> {
    let mut words = WordIndices::new();
    // Owner-approved SeedSigner compatibility: any final 1 to 3 bytes are ignored.
    for chunk in payload.as_chunks::<4>().0 {
        let mut index = 0u16;
        for &digit in chunk {
            if !digit.is_ascii_digit() {
                return Err(SeedError::NotASeedQr);
            }
            index = index * 10 + u16::from(digit - b'0');
        }
        words.push(index)?;
    }
    words.to_mnemonic()?;
    Ok(words)
}

fn parse_compact(payload: &[u8]) -> Result<WordIndices, SeedError> {
    let mnemonic = Mnemonic::from_entropy(payload).map_err(|_| SeedError::NotASeedQr)?;
    let mut words = WordIndices::new();
    for index in mnemonic.word_indices() {
        words.push(u16::try_from(index).map_err(|_| SeedError::Internal)?)?;
    }
    Ok(words)
}

fn parse_text(payload: &[u8]) -> Result<WordIndices, SeedError> {
    let text = std::str::from_utf8(payload)
        .map_err(|_| SeedError::NotASeedQr)?
        .trim();
    let count = text.split(' ').count();
    if count != 12 && count != 24 {
        return Err(SeedError::InvalidWordCount);
    }
    let list = Language::English.word_list();
    for prefix_mode in [false, true] {
        let mut words = WordIndices::new();
        for token in text.split(' ') {
            let found = list.iter().position(|word| {
                if prefix_mode {
                    word.as_bytes().get(..word.len().min(4)) == Some(token.as_bytes())
                } else {
                    *word == token
                }
            });
            let Some(index) = found else { break };
            words.push(u16::try_from(index).map_err(|_| SeedError::Internal)?)?;
        }
        if words.len() == count {
            words.to_mnemonic()?;
            return Ok(words);
        }
    }
    Err(SeedError::NotASeedQr)
}

#[cfg(test)]
mod tests {
    use serde_json::Value;

    use super::*;

    const CASES: &str = include_str!("../../../test-vectors/seedqr/seedqr-cases.json");
    const VECTOR4_STANDARD: &[u8] =
        include_bytes!("../../../test-vectors/seedqr-images/vector4_standard.luma");
    const VECTOR4_COMPACT: &[u8] =
        include_bytes!("../../../test-vectors/seedqr-images/vector4_compact.luma");
    const VECTOR1_STANDARD: &[u8] =
        include_bytes!("../../../test-vectors/seedqr-images/vector1_standard.luma");
    const VECTOR1_COMPACT: &[u8] =
        include_bytes!("../../../test-vectors/seedqr-images/vector1_compact.luma");
    const SIDE: u32 = 240;

    fn cases(kind: &str) -> Vec<Value> {
        let all: Value = serde_json::from_str(CASES).expect("valid JSON");
        all[kind].as_array().expect("case array").clone()
    }

    fn expected_indices(case: &Value) -> Vec<u16> {
        case["expected_word_indices"]
            .as_array()
            .expect("indices")
            .iter()
            .map(|v| u16::try_from(v.as_u64().expect("number")).expect("u16"))
            .collect()
    }

    fn case(id: &str) -> Value {
        cases("positive")
            .into_iter()
            .find(|c| c["id"] == id)
            .expect("case id")
    }

    #[test]
    fn approved_positive_payloads_decode_to_expected_indices() {
        let positives = cases("positive");
        assert_eq!(positives.len(), 33);
        for case in positives {
            let payload = hex::decode(case["payload_hex"].as_str().expect("hex")).expect("hex");
            let words = decode_payload(&payload)
                .unwrap_or_else(|e| panic!("{} rejected: {e:?}", case["id"]));
            assert_eq!(words.as_slice(), expected_indices(&case), "{}", case["id"]);
        }
    }

    #[test]
    fn approved_negative_payloads_are_rejected() {
        let negatives = cases("negative");
        assert_eq!(negatives.len(), 27);
        for case in negatives {
            let payload = hex::decode(case["payload_hex"].as_str().expect("hex")).expect("hex");
            assert!(decode_payload(&payload).is_err(), "{} accepted", case["id"]);
        }
    }

    #[test]
    fn spec_images_import_expected_words() {
        for (luma, id) in [
            (VECTOR4_STANDARD, "vector4-standard"),
            (VECTOR4_COMPACT, "vector4-compact"),
            (VECTOR1_STANDARD, "vector1-standard"),
            (VECTOR1_COMPACT, "vector1-compact"),
        ] {
            match scan_seedqr_luma(luma.to_vec(), SIDE, SIDE) {
                Ok(SeedQrScan::Imported(words)) => {
                    assert_eq!(words.as_slice(), expected_indices(&case(id)), "{id}");
                }
                other => panic!("{id}: unexpected {other:?}"),
            }
        }
    }

    #[test]
    fn seed_images_with_text_bytes_import_expected_words() {
        for (luma, id) in [
            (
                include_bytes!("../../../test-vectors/seedqr-images/mnemonic-text-51-bytes.luma"),
                "mnemonic-text-51-bytes",
            ),
            (
                include_bytes!("../../../test-vectors/seedqr-images/compact-ascii-text-16.luma"),
                "compact-ascii-text-16",
            ),
        ] {
            match scan_seedqr_luma(luma.to_vec(), 160, 160) {
                Ok(SeedQrScan::Imported(words)) => {
                    assert_eq!(words.as_slice(), expected_indices(&case(id)), "{id}");
                }
                other => panic!("{id}: unexpected {other:?}"),
            }
        }
    }

    #[test]
    fn recognizable_non_seed_images_are_rejected() {
        for luma in [
            include_bytes!("../../../test-vectors/seedqr-images/not-seed-short-https-url.luma"),
            include_bytes!("../../../test-vectors/seedqr-images/not-seed-short-bitcoin-uri.luma"),
        ] {
            assert!(matches!(
                scan_seedqr_luma(luma.to_vec(), 160, 160),
                Err(SeedError::NotASeedQr)
            ));
        }
    }

    #[test]
    fn blank_and_malformed_frames_do_not_import() {
        assert!(matches!(
            scan_seedqr_luma(vec![255; 240 * 240], SIDE, SIDE),
            Ok(SeedQrScan::NoCode)
        ));
        for (luma, width, height) in [
            (Vec::new(), 0, 0),
            (vec![0; 4], 2, 3),
            (vec![0; 6], 0, 6),
            (vec![0; 16], u32::MAX, u32::MAX),
        ] {
            assert!(
                matches!(
                    scan_seedqr_luma(luma, width, height),
                    Err(SeedError::InvalidFrame)
                ),
                "{width}x{height}"
            );
        }
    }

    #[test]
    fn two_codes_in_one_frame_are_rejected() {
        let width = 500usize;
        let mut luma = vec![255; width * 240];
        for row in 0..240 {
            luma[row * width..row * width + 240]
                .copy_from_slice(&VECTOR4_STANDARD[row * 240..(row + 1) * 240]);
            luma[row * width + 260..(row + 1) * width]
                .copy_from_slice(&VECTOR1_STANDARD[row * 240..(row + 1) * 240]);
        }
        assert!(matches!(
            scan_seedqr_luma(luma, 500, SIDE),
            Err(SeedError::MultipleCodes)
        ));
    }
}
