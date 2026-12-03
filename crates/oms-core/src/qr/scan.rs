use super::{DecodedPayload, MultiPartFormat, PartProgress, QrCodec, QrCodecError, QrLimits};
use crate::wallet::multisig::{
    MAX_POLICY_BYTES, inspect_multisig_any_network, validate_ur_crypto_output_shape,
};
use crate::wallet::{Network, detect_address_network, normalize_scanned_address};
use bitcoin::base64::{Engine, engine::general_purpose::STANDARD};
use std::{
    collections::{BTreeMap, BTreeSet},
    sync::Arc,
};

#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum ScanError {
    #[error("二维码格式或分片无效")]
    Malformed,
    #[error("扫描中格式、消息身份或分片内容改变，请重新开始")]
    Conflict,
    #[error("二维码超过资源限制，请重新开始")]
    TooLarge,
    #[error("扫描超时，请重新开始")]
    Timeout,
    #[error("旧扫描结果已丢弃")]
    StaleGeneration,
    #[error("扫描时钟回退")]
    ClockReversed,
    #[error("重组结果不是 PSBT")]
    NotPsbt,
    #[error("二维码编解码器失败")]
    Codec,
}
impl From<QrCodecError> for ScanError {
    fn from(e: QrCodecError) -> Self {
        match e {
            QrCodecError::MalformedPart => Self::Malformed,
            QrCodecError::UnexpectedPart => Self::Conflict,
            QrCodecError::TooLarge => Self::TooLarge,
            QrCodecError::Internal => Self::Codec,
        }
    }
}
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ScanEvent {
    Ignored,
    Progress(u8),
    Complete(Vec<u8>),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PolicyScanEvent {
    Ignored,
    Progress(u8),
    Text(String),
    CryptoOutput(Vec<u8>),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum UniversalScanEvent {
    Ignored,
    Progress(u8),
    Psbt(Vec<u8>),
    Address { text: String, network: Network },
    PolicyText(String),
    PolicyCryptoOutput(Vec<u8>),
    OtherText(String),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Format {
    Base64,
    Base43,
    Specter,
    Ur,
    Bbqr,
}

enum PartOutcome {
    Ignored,
    Progress(u8),
    Complete(DecodedPayload),
}

struct ScannerState {
    codec: Arc<dyn QrCodec>,
    limits: QrLimits,
    generation: u64,
    active: bool,
    started: u64,
    progressed: u64,
    last_time: u64,
    encoded: usize,
    seen: BTreeSet<String>,
    recovered: u32,
    percent: u8,
}

impl ScannerState {
    fn new(codec: Arc<dyn QrCodec>, limits: QrLimits) -> Self {
        Self {
            codec,
            limits,
            generation: 0,
            active: false,
            started: 0,
            progressed: 0,
            last_time: 0,
            encoded: 0,
            seen: BTreeSet::new(),
            recovered: 0,
            percent: 0,
        }
    }

    fn activate(&mut self, now_ms: u64) -> u64 {
        self.generation = self.generation.wrapping_add(1);
        self.started = now_ms;
        self.progressed = now_ms;
        self.last_time = now_ms;
        self.active = true;
        self.generation
    }

    fn stop(&mut self) {
        self.active = false;
        self.seen.clear();
        self.encoded = 0;
        self.recovered = 0;
        self.percent = 0;
        self.codec.stop_decode();
    }

    fn tick(&mut self, generation: u64, now_ms: u64) -> Result<(), ScanError> {
        if generation != self.generation {
            return Err(ScanError::StaleGeneration);
        }
        if !self.active {
            return Ok(());
        }
        let error = if now_ms < self.last_time {
            Some(ScanError::ClockReversed)
        } else if now_ms - self.started >= 300_000 || now_ms - self.progressed >= 60_000 {
            Some(ScanError::Timeout)
        } else {
            None
        };
        if let Some(e) = error {
            self.stop();
            return Err(e);
        }
        self.last_time = now_ms;
        Ok(())
    }

    fn check_frame(&self, text: &str) -> Result<(), ScanError> {
        if text.len() > self.limits.max_frame_bytes as usize {
            return Err(ScanError::TooLarge);
        }
        if text.is_empty() || !text.is_ascii() {
            return Err(ScanError::Malformed);
        }
        Ok(())
    }

    fn charge(&mut self, size: usize) -> Result<(), ScanError> {
        self.encoded = self.encoded.checked_add(size).ok_or(ScanError::TooLarge)?;
        if self.encoded > self.limits.max_encoded_bytes as usize {
            return Err(ScanError::TooLarge);
        }
        Ok(())
    }

    fn receive_multipart(
        &mut self,
        normalized: String,
        now: u64,
    ) -> Result<PartOutcome, ScanError> {
        if self.seen.contains(&normalized) {
            return Ok(PartOutcome::Ignored);
        }
        if self.seen.len() >= self.limits.max_ur_frames as usize {
            return Err(ScanError::TooLarge);
        }
        self.charge(normalized.len())?;
        // The codec checks the UR fountain header and BBQr part identity
        // before invoking its library or allocating reconstruction buffers.
        let event = self.codec.receive_part(normalized.clone())?;
        self.seen.insert(normalized);
        match event {
            PartProgress::InProgress { percent, received } => {
                if percent > 99 || received > self.limits.max_parts {
                    return Err(ScanError::Codec);
                }
                if received > self.recovered {
                    self.progressed = now;
                    self.recovered = received;
                }
                self.percent = self.percent.max(percent);
                Ok(PartOutcome::Progress(self.percent))
            }
            PartProgress::Complete(payload) => Ok(PartOutcome::Complete(payload)),
        }
    }
}

#[derive(Default)]
struct SpecterCollector {
    total: Option<usize>,
    pieces: BTreeMap<usize, String>,
}

impl SpecterCollector {
    fn clear(&mut self) {
        self.total = None;
        self.pieces.clear();
    }

    fn receive(
        &mut self,
        state: &mut ScannerState,
        text: &str,
        now: u64,
    ) -> Result<Option<Vec<u8>>, ScanError> {
        let (header, data) = text.split_once(' ').ok_or(ScanError::Malformed)?;
        let (index, total) = header
            .strip_prefix('p')
            .and_then(|s| s.split_once("of"))
            .ok_or(ScanError::Malformed)?;
        if index.is_empty()
            || total.is_empty()
            || !index
                .bytes()
                .chain(total.bytes())
                .all(|c| c.is_ascii_digit())
        {
            return Err(ScanError::Malformed);
        }
        let index = index.parse::<usize>().map_err(|_| ScanError::Malformed)?;
        let total = total.parse::<usize>().map_err(|_| ScanError::Malformed)?;
        if total > state.limits.max_parts as usize {
            return Err(ScanError::TooLarge);
        }
        if total == 0
            || index == 0
            || index > total
            || data.is_empty()
            || !data
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || b"+/=".contains(&c))
        {
            return Err(ScanError::Malformed);
        }
        if self.total.is_some_and(|t| t != total) {
            return Err(ScanError::Conflict);
        }
        self.total = Some(total);
        if let Some(old) = self.pieces.get(&index) {
            return if old == data {
                Ok(None)
            } else {
                Err(ScanError::Conflict)
            };
        }
        state.charge(data.len())?;
        self.pieces.insert(index, data.into());
        state.progressed = now;
        if self.pieces.len() == total {
            let joined = self.pieces.values().map(String::as_str).collect::<String>();
            let bytes = STANDARD.decode(joined).map_err(|_| ScanError::Malformed)?;
            complete_psbt_bytes(&state.limits, bytes).map(Some)
        } else {
            Ok(Some(Vec::new()))
        }
    }

    fn percent(&self) -> u8 {
        self.total
            .map_or(0, |t| (self.pieces.len() * 100 / t) as u8)
    }
}

fn check_bbqr_psbt_header(text: &str) -> Result<(), ScanError> {
    let b = text.as_bytes();
    if b.len() <= 8
        || !b"2HZ".contains(&b[2])
        || b[3] != b'P'
        || !b[4..8]
            .iter()
            .all(|c| c.is_ascii_digit() || c.is_ascii_uppercase())
    {
        return Err(ScanError::Malformed);
    }
    let total = usize::from_str_radix(&text[4..6], 36).map_err(|_| ScanError::Malformed)?;
    let index = usize::from_str_radix(&text[6..8], 36).map_err(|_| ScanError::Malformed)?;
    if total == 0 || index >= total {
        return Err(ScanError::Malformed);
    }
    Ok(())
}

fn complete_psbt_bytes(limits: &QrLimits, bytes: Vec<u8>) -> Result<Vec<u8>, ScanError> {
    if bytes.len() > limits.max_payload_bytes as usize {
        return Err(ScanError::TooLarge);
    }
    if bytes.len() <= 5 || !bytes.starts_with(b"psbt\xff") {
        return Err(ScanError::NotPsbt);
    }
    Ok(bytes)
}

fn complete_ur_psbt_bytes(limits: &QrLimits, bytes: &[u8]) -> Result<Vec<u8>, ScanError> {
    if bytes.starts_with(b"psbt\xff") {
        return complete_psbt_bytes(limits, bytes.to_vec());
    }
    let trimmed = trim_ascii_bytes(bytes);
    if trimmed.starts_with(b"cHNidP") {
        let decoded = STANDARD.decode(trimmed).map_err(|_| ScanError::Malformed)?;
        return complete_psbt_bytes(limits, decoded);
    }
    Err(ScanError::NotPsbt)
}

fn is_specter_prefix(text: &str) -> bool {
    let Some((header, _)) = text.split_once(' ') else {
        return false;
    };
    let Some((index, total)) = header.strip_prefix('p').and_then(|s| s.split_once("of")) else {
        return false;
    };
    !index.is_empty()
        && !total.is_empty()
        && index
            .bytes()
            .chain(total.bytes())
            .all(|c| c.is_ascii_digit())
}

fn looks_like_policy_text(text: &str) -> bool {
    let trimmed = text.trim();
    inspect_multisig_any_network(trimmed, &[]).is_ok()
        || trimmed.starts_with("BSMS ")
        || ((trimmed.starts_with("wsh(") || trimmed.starts_with("sh("))
            && trimmed.contains("sortedmulti("))
}

/// Public PSBT transport only. Completion freezes reception; the returned bytes
/// still require Flow::import and user confirmation before signing.
pub struct PsbtScanner {
    state: ScannerState,
    format: Option<Format>,
    ur_kind: Option<&'static str>,
    specter: SpecterCollector,
}
impl PsbtScanner {
    pub fn new(codec: Arc<dyn QrCodec>) -> Self {
        Self {
            state: ScannerState::new(codec, QrLimits::default()),
            format: None,
            ur_kind: None,
            specter: SpecterCollector::default(),
        }
    }
    /// `now_ms` is supplied by the platform's monotonic clock.
    pub fn restart(&mut self, now_ms: u64) -> u64 {
        self.stop();
        self.state.activate(now_ms)
    }
    pub fn stop(&mut self) {
        self.format = None;
        self.ur_kind = None;
        self.specter.clear();
        self.state.stop();
    }
    pub fn tick(&mut self, generation: u64, now_ms: u64) -> Result<(), ScanError> {
        self.state.tick(generation, now_ms)
    }
    pub fn receive(
        &mut self,
        generation: u64,
        text: &str,
        now_ms: u64,
    ) -> Result<ScanEvent, ScanError> {
        self.tick(generation, now_ms)?;
        if !self.state.active {
            return Ok(ScanEvent::Ignored);
        }
        let result = self.receive_inner(text, now_ms);
        if result.is_err() || matches!(result, Ok(ScanEvent::Complete(_))) {
            self.stop();
        }
        result
    }
    fn receive_inner(&mut self, text: &str, now: u64) -> Result<ScanEvent, ScanError> {
        self.state.check_frame(text)?;
        let lower = text.to_ascii_lowercase();
        let mut ur_kind = None;
        let format = if lower.starts_with("ur:") {
            if lower.starts_with("ur:crypto-psbt/") {
                ur_kind = Some("crypto-psbt");
            } else if lower.starts_with("ur:bytes/") {
                ur_kind = Some("bytes");
            } else {
                return Err(ScanError::Malformed);
            }
            Format::Ur
        } else if text.starts_with("B$") {
            Format::Bbqr
        } else if text.starts_with('p') {
            Format::Specter
        } else if text.starts_with("cHNidP") {
            Format::Base64
        } else {
            Format::Base43
        };
        if self.format.is_some_and(|f| f != format) {
            return Err(ScanError::Conflict);
        }
        if let Some(kind) = ur_kind {
            if self.ur_kind.is_some_and(|existing| existing != kind) {
                return Err(ScanError::Conflict);
            }
            self.ur_kind = Some(kind);
        }
        if self.format.is_none() {
            self.format = Some(format);
            match format {
                Format::Ur => self
                    .state
                    .codec
                    .start_decode(MultiPartFormat::Ur, self.state.limits),
                Format::Bbqr => self
                    .state
                    .codec
                    .start_decode(MultiPartFormat::Bbqr, self.state.limits),
                _ => {}
            }
        }
        if format == Format::Bbqr {
            check_bbqr_psbt_header(text)?;
        }
        match format {
            Format::Base64 => {
                let bytes = STANDARD.decode(text).map_err(|_| ScanError::Malformed)?;
                complete_psbt_bytes(&self.state.limits, bytes).map(ScanEvent::Complete)
            }
            Format::Base43 => {
                complete_psbt_bytes(&self.state.limits, base43(text)?).map(ScanEvent::Complete)
            }
            Format::Specter => match self.specter.receive(&mut self.state, text, now)? {
                None => Ok(ScanEvent::Ignored),
                Some(bytes) if bytes.is_empty() => Ok(ScanEvent::Progress(self.specter.percent())),
                Some(bytes) => Ok(ScanEvent::Complete(bytes)),
            },
            Format::Ur | Format::Bbqr => {
                let normalized = if format == Format::Ur {
                    lower
                } else {
                    text.into()
                };
                match self.state.receive_multipart(normalized, now)? {
                    PartOutcome::Ignored => Ok(ScanEvent::Ignored),
                    PartOutcome::Progress(p) => Ok(ScanEvent::Progress(p)),
                    PartOutcome::Complete(payload) => self.codec_complete(format, payload),
                }
            }
        }
    }
    fn codec_complete(
        &self,
        format: Format,
        payload: DecodedPayload,
    ) -> Result<ScanEvent, ScanError> {
        if format == Format::Ur {
            if payload.kind != "crypto-psbt" && payload.kind != "bytes" {
                return Err(ScanError::Malformed);
            }
            if self
                .ur_kind
                .is_some_and(|expected| expected != payload.kind)
            {
                return Err(ScanError::Conflict);
            }
            let bytes = unwrap_cbor(&payload.bytes, self.state.limits.max_payload_bytes as usize)?;
            complete_ur_psbt_bytes(&self.state.limits, bytes).map(ScanEvent::Complete)
        } else {
            if payload.kind != "P" {
                return Err(ScanError::Malformed);
            }
            complete_psbt_bytes(&self.state.limits, payload.bytes).map(ScanEvent::Complete)
        }
    }
}
impl Drop for PsbtScanner {
    fn drop(&mut self) {
        self.state.codec.stop_decode();
    }
}

/// Unified public home scanner supporting PSBT, addresses/BIP21, multisig policies,
/// and bounded single-frame ASCII text forwarded to FFI for card backup inspection.
pub struct UniversalScanner {
    state: ScannerState,
    format: Option<Format>,
    ur_kind: Option<&'static str>,
    specter: SpecterCollector,
}

impl UniversalScanner {
    pub fn new(codec: Arc<dyn QrCodec>) -> Self {
        Self {
            state: ScannerState::new(codec, QrLimits::default()),
            format: None,
            ur_kind: None,
            specter: SpecterCollector::default(),
        }
    }

    pub fn restart(&mut self, now_ms: u64) -> u64 {
        self.stop();
        self.state.activate(now_ms)
    }

    pub fn stop(&mut self) {
        self.format = None;
        self.ur_kind = None;
        self.specter.clear();
        self.state.stop();
    }

    pub fn tick(&mut self, generation: u64, now_ms: u64) -> Result<(), ScanError> {
        self.state.tick(generation, now_ms)
    }

    pub fn receive(
        &mut self,
        generation: u64,
        text: &str,
        now_ms: u64,
    ) -> Result<UniversalScanEvent, ScanError> {
        self.tick(generation, now_ms)?;
        if !self.state.active {
            return Ok(UniversalScanEvent::Ignored);
        }
        let result = self.receive_inner(text, now_ms);
        if result.is_err()
            || !matches!(
                result,
                Ok(UniversalScanEvent::Ignored | UniversalScanEvent::Progress(_))
            )
        {
            self.stop();
        }
        result
    }

    fn receive_inner(&mut self, text: &str, now: u64) -> Result<UniversalScanEvent, ScanError> {
        self.state.check_frame(text)?;
        let lower = text.to_ascii_lowercase();
        if lower.starts_with("ur:") {
            let kind = if lower.starts_with("ur:crypto-psbt/") {
                "crypto-psbt"
            } else if lower.starts_with("ur:bytes/") {
                "bytes"
            } else if lower.starts_with("ur:crypto-output/") {
                "crypto-output"
            } else {
                return Err(ScanError::Malformed);
            };
            if self.format.is_some_and(|f| f != Format::Ur)
                || self.ur_kind.is_some_and(|existing| existing != kind)
            {
                return Err(ScanError::Conflict);
            }
            if self.format.is_none() {
                self.format = Some(Format::Ur);
                self.ur_kind = Some(kind);
                self.state
                    .codec
                    .start_decode(MultiPartFormat::Ur, self.state.limits);
            }
            return match self.state.receive_multipart(lower, now)? {
                PartOutcome::Ignored => Ok(UniversalScanEvent::Ignored),
                PartOutcome::Progress(p) => Ok(UniversalScanEvent::Progress(p)),
                PartOutcome::Complete(payload) => self.ur_complete(kind, payload),
            };
        }
        if text.starts_with("B$") {
            if self.format.is_some_and(|f| f != Format::Bbqr) {
                return Err(ScanError::Conflict);
            }
            check_bbqr_psbt_header(text)?;
            if self.format.is_none() {
                self.format = Some(Format::Bbqr);
                self.state
                    .codec
                    .start_decode(MultiPartFormat::Bbqr, self.state.limits);
            }
            return match self.state.receive_multipart(text.into(), now)? {
                PartOutcome::Ignored => Ok(UniversalScanEvent::Ignored),
                PartOutcome::Progress(p) => Ok(UniversalScanEvent::Progress(p)),
                PartOutcome::Complete(payload) => {
                    if payload.kind != "P" {
                        return Err(ScanError::Malformed);
                    }
                    complete_psbt_bytes(&self.state.limits, payload.bytes)
                        .map(UniversalScanEvent::Psbt)
                }
            };
        }
        if is_specter_prefix(text) {
            if self.format.is_some_and(|f| f != Format::Specter) {
                return Err(ScanError::Conflict);
            }
            self.format = Some(Format::Specter);
            return match self.specter.receive(&mut self.state, text, now)? {
                None => Ok(UniversalScanEvent::Ignored),
                Some(bytes) if bytes.is_empty() => {
                    Ok(UniversalScanEvent::Progress(self.specter.percent()))
                }
                Some(bytes) => Ok(UniversalScanEvent::Psbt(bytes)),
            };
        }
        if self.format.is_some() {
            return Err(ScanError::Conflict);
        }

        let trimmed = text.trim();
        if trimmed.starts_with("cHNidP") {
            let bytes = STANDARD.decode(trimmed).map_err(|_| ScanError::Malformed)?;
            return complete_psbt_bytes(&self.state.limits, bytes).map(UniversalScanEvent::Psbt);
        }
        if let Ok(network) = detect_address_network(trimmed)
            && let Ok(address) = normalize_scanned_address(trimmed)
        {
            return Ok(UniversalScanEvent::Address {
                text: address,
                network,
            });
        }
        if looks_like_policy_text(trimmed) {
            if trimmed.len() > MAX_POLICY_BYTES {
                return Err(ScanError::TooLarge);
            }
            return Ok(UniversalScanEvent::PolicyText(trimmed.into()));
        }
        if let Ok(bytes) = base43(trimmed)
            && let Ok(psbt) = complete_psbt_bytes(&self.state.limits, bytes)
        {
            return Ok(UniversalScanEvent::Psbt(psbt));
        }
        if trimmed.len() > MAX_POLICY_BYTES {
            return Err(ScanError::TooLarge);
        }
        Ok(UniversalScanEvent::OtherText(trimmed.into()))
    }

    fn ur_complete(
        &self,
        expected_kind: &'static str,
        payload: DecodedPayload,
    ) -> Result<UniversalScanEvent, ScanError> {
        if payload.kind != expected_kind {
            return Err(ScanError::Conflict);
        }
        match expected_kind {
            "crypto-psbt" => {
                let bytes =
                    unwrap_cbor(&payload.bytes, self.state.limits.max_payload_bytes as usize)?;
                complete_ur_psbt_bytes(&self.state.limits, bytes).map(UniversalScanEvent::Psbt)
            }
            "crypto-output" => {
                validate_ur_crypto_output_shape(&payload.bytes)
                    .map_err(|_| ScanError::Malformed)?;
                Ok(UniversalScanEvent::PolicyCryptoOutput(payload.bytes))
            }
            "bytes" => {
                let slice =
                    unwrap_cbor(&payload.bytes, self.state.limits.max_payload_bytes as usize)?;
                if let Ok(psbt) = complete_ur_psbt_bytes(&self.state.limits, slice) {
                    return Ok(UniversalScanEvent::Psbt(psbt));
                }
                if slice.len() > MAX_POLICY_BYTES {
                    return Err(ScanError::TooLarge);
                }
                if !slice.is_ascii() {
                    return Err(ScanError::Malformed);
                }
                let text = std::str::from_utf8(slice).map_err(|_| ScanError::Malformed)?;
                if looks_like_policy_text(text) {
                    Ok(UniversalScanEvent::PolicyText(text.trim().into()))
                } else {
                    Err(ScanError::Malformed)
                }
            }
            _ => Err(ScanError::Malformed),
        }
    }
}

impl Drop for UniversalScanner {
    fn drop(&mut self) {
        self.state.codec.stop_decode();
    }
}

/// Bounded multisig policy scanner supporting single-frame ASCII (raw/BSMS)
/// and multi-part UR (`bytes` / `crypto-output`).
pub struct PolicyScanner {
    state: ScannerState,
    ur_kind: Option<&'static str>,
}

impl PolicyScanner {
    pub fn new(codec: Arc<dyn QrCodec>) -> Self {
        let limits = QrLimits {
            max_frame_bytes: 16 * 1024,
            max_payload_bytes: 4096,
            max_encoded_bytes: 64 * 1024,
            max_parts: 512,
            max_ur_frames: 512,
        };
        Self {
            state: ScannerState::new(codec, limits),
            ur_kind: None,
        }
    }

    pub fn restart(&mut self, now_ms: u64) -> u64 {
        self.stop();
        self.state.activate(now_ms)
    }

    pub fn stop(&mut self) {
        self.ur_kind = None;
        self.state.stop();
    }

    pub fn tick(&mut self, generation: u64, now_ms: u64) -> Result<(), ScanError> {
        self.state.tick(generation, now_ms)
    }

    pub fn receive(
        &mut self,
        generation: u64,
        text: &str,
        now_ms: u64,
    ) -> Result<PolicyScanEvent, ScanError> {
        self.tick(generation, now_ms)?;
        if !self.state.active {
            return Ok(PolicyScanEvent::Ignored);
        }
        let result = self.receive_inner(text, now_ms);
        if result.is_err()
            || matches!(
                result,
                Ok(PolicyScanEvent::Text(_) | PolicyScanEvent::CryptoOutput(_))
            )
        {
            self.stop();
        }
        result
    }

    fn receive_inner(&mut self, text: &str, now: u64) -> Result<PolicyScanEvent, ScanError> {
        self.state.check_frame(text)?;
        let lower = text.to_ascii_lowercase();
        if !lower.starts_with("ur:") {
            if self.ur_kind.is_some() {
                return Err(ScanError::Conflict);
            }
            if text.starts_with("B$") {
                return Err(ScanError::Malformed);
            }
            if text.len() > MAX_POLICY_BYTES {
                return Err(ScanError::TooLarge);
            }
            return Ok(PolicyScanEvent::Text(text.into()));
        }
        let kind = if lower.starts_with("ur:bytes/") {
            "bytes"
        } else if lower.starts_with("ur:crypto-output/") {
            "crypto-output"
        } else {
            return Err(ScanError::Malformed);
        };
        if let Some(existing) = self.ur_kind {
            if existing != kind {
                return Err(ScanError::Conflict);
            }
        } else {
            self.ur_kind = Some(kind);
            self.state
                .codec
                .start_decode(MultiPartFormat::Ur, self.state.limits);
        }
        match self.state.receive_multipart(lower, now)? {
            PartOutcome::Ignored => Ok(PolicyScanEvent::Ignored),
            PartOutcome::Progress(p) => Ok(PolicyScanEvent::Progress(p)),
            PartOutcome::Complete(payload) => {
                if payload.kind != kind {
                    return Err(ScanError::Conflict);
                }
                if kind == "bytes" {
                    let slice = unwrap_cbor(&payload.bytes, MAX_POLICY_BYTES)?;
                    if !slice.is_ascii() {
                        return Err(ScanError::Malformed);
                    }
                    let text = std::str::from_utf8(slice).map_err(|_| ScanError::Malformed)?;
                    Ok(PolicyScanEvent::Text(text.into()))
                } else {
                    validate_ur_crypto_output_shape(&payload.bytes)
                        .map_err(|_| ScanError::Malformed)?;
                    Ok(PolicyScanEvent::CryptoOutput(payload.bytes))
                }
            }
        }
    }
}

impl Drop for PolicyScanner {
    fn drop(&mut self) {
        self.state.codec.stop_decode();
    }
}
fn trim_ascii_bytes(mut bytes: &[u8]) -> &[u8] {
    while let Some((first, rest)) = bytes.split_first() {
        if first.is_ascii_whitespace() {
            bytes = rest;
        } else {
            break;
        }
    }
    while let Some((last, rest)) = bytes.split_last() {
        if last.is_ascii_whitespace() {
            bytes = rest;
        } else {
            break;
        }
    }
    bytes
}

fn unwrap_cbor(bytes: &[u8], max: usize) -> Result<&[u8], ScanError> {
    let (&head, tail) = bytes.split_first().ok_or(ScanError::Malformed)?;
    if head >> 5 != 2 {
        return Err(ScanError::Malformed);
    }
    let (size, data) = match head & 31 {
        n @ 0..=23 => (u64::from(n), tail),
        n @ 24..=27 => {
            let count = 1usize << (n - 24);
            if tail.len() < count {
                return Err(ScanError::Malformed);
            }
            let size = tail[..count]
                .iter()
                .fold(0u64, |a, b| (a << 8) | u64::from(*b));
            if size < [24, 256, 65536, 4294967296][usize::from(n - 24)] {
                return Err(ScanError::Malformed);
            }
            (size, &tail[count..])
        }
        _ => return Err(ScanError::Malformed),
    };
    if size > max as u64 {
        return Err(ScanError::TooLarge);
    }
    if size != data.len() as u64 {
        return Err(ScanError::Malformed);
    }
    Ok(data)
}
fn base43(text: &str) -> Result<Vec<u8>, ScanError> {
    let mut little = Vec::<u8>::new();
    for c in text.bytes() {
        let mut carry = b"0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ$*+-./:"
            .iter()
            .position(|b| *b == c)
            .ok_or(ScanError::Malformed)? as u32;
        for byte in &mut little {
            carry += u32::from(*byte) * 43;
            *byte = carry as u8;
            carry >>= 8;
        }
        while carry > 0 {
            little.push(carry as u8);
            carry >>= 8;
        }
    }
    little.extend(std::iter::repeat_n(
        0,
        text.bytes().take_while(|c| *c == b'0').count(),
    ));
    little.reverse();
    Ok(little)
}
