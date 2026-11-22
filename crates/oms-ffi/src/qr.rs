//! Public QR callback adapter; all scan policy remains in oms-core.
use oms_core::{QrCodec as CoreCodec, QrCodecError as CoreError};
use std::sync::{Arc, Mutex};

#[derive(Debug, Clone, Copy, uniffi::Enum)]
pub enum QrFormat {
    Ur,
    Bbqr,
}
#[derive(Debug, Clone, Copy, uniffi::Record)]
pub struct QrBudget {
    pub max_frame_bytes: u32,
    pub max_payload_bytes: u32,
    pub max_encoded_bytes: u32,
    pub max_parts: u32,
    pub max_ur_frames: u32,
}
impl From<oms_core::QrLimits> for QrBudget {
    fn from(l: oms_core::QrLimits) -> Self {
        Self {
            max_frame_bytes: l.max_frame_bytes,
            max_payload_bytes: l.max_payload_bytes,
            max_encoded_bytes: l.max_encoded_bytes,
            max_parts: l.max_parts,
            max_ur_frames: l.max_ur_frames,
        }
    }
}
#[derive(Debug, Clone, uniffi::Enum)]
pub enum CodecResult {
    Progress { percent: u8, received: u32 },
    Complete { kind: String, bytes: Vec<u8> },
    Malformed,
    Conflict,
    TooLarge,
    Failed,
}
/// Synchronous transport callback. Implementations must not reenter QrSession.
#[uniffi::export(callback_interface)]
pub trait QrCodec: Send + Sync {
    fn start_decode(&self, format: QrFormat, budget: QrBudget);
    fn stop_decode(&self);
    fn receive_part(&self, part: String) -> CodecResult;
    fn start_ur_encode(&self, ur_type: String, cbor: Vec<u8>, max_fragment_len: u32) -> bool;
    fn next_ur_part(&self) -> Option<String>;
    fn stop_ur_encode(&self);
}
pub(crate) struct Adapter(pub(crate) Box<dyn QrCodec>);
impl CoreCodec for Adapter {
    fn start_decode(&self, f: oms_core::MultiPartFormat, l: oms_core::QrLimits) {
        self.0.start_decode(
            match f {
                oms_core::MultiPartFormat::Ur => QrFormat::Ur,
                oms_core::MultiPartFormat::Bbqr => QrFormat::Bbqr,
            },
            l.into(),
        );
    }
    fn stop_decode(&self) {
        self.0.stop_decode();
    }
    fn receive_part(&self, p: String) -> Result<oms_core::PartProgress, CoreError> {
        match self.0.receive_part(p) {
            CodecResult::Progress { percent, received } => {
                Ok(oms_core::PartProgress::InProgress { percent, received })
            }
            CodecResult::Complete { kind, bytes } => {
                Ok(oms_core::PartProgress::Complete(oms_core::DecodedPayload {
                    kind,
                    bytes,
                }))
            }
            CodecResult::Malformed => Err(CoreError::MalformedPart),
            CodecResult::Conflict => Err(CoreError::UnexpectedPart),
            CodecResult::TooLarge => Err(CoreError::TooLarge),
            CodecResult::Failed => Err(CoreError::Internal),
        }
    }
    fn start_ur_encode(&self, kind: String, cbor: Vec<u8>, max: u32) -> Result<(), CoreError> {
        if self.0.start_ur_encode(kind, cbor, max) {
            Ok(())
        } else {
            Err(CoreError::Internal)
        }
    }
    fn next_ur_part(&self) -> Result<String, CoreError> {
        self.0.next_ur_part().ok_or(CoreError::Internal)
    }
}
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum QrUpdate {
    Ignored,
    Progress {
        percent: u8,
    },
    Complete {
        bytes: Vec<u8>,
    },
    Address {
        text: String,
        network: crate::AppNetwork,
    },
    PolicyText {
        text: String,
    },
    PolicyUrOutput {
        bytes: Vec<u8>,
    },
    CardIdentityBackup {
        text: String,
        model: crate::CardModel,
        identity_public_key: Vec<u8>,
    },
    Rejected {
        reason: String,
    },
}
enum Scanner {
    Psbt(oms_core::PsbtScanner),
    Policy(oms_core::PolicyScanner),
    Universal(oms_core::UniversalScanner),
}
impl Scanner {
    fn restart(&mut self, now_ms: u64) -> u64 {
        match self {
            Self::Psbt(s) => s.restart(now_ms),
            Self::Policy(s) => s.restart(now_ms),
            Self::Universal(s) => s.restart(now_ms),
        }
    }
    fn stop(&mut self) {
        match self {
            Self::Psbt(s) => s.stop(),
            Self::Policy(s) => s.stop(),
            Self::Universal(s) => s.stop(),
        }
    }
    fn tick(&mut self, generation: u64, now_ms: u64) -> QrUpdate {
        let result = match self {
            Self::Psbt(s) => s.tick(generation, now_ms),
            Self::Policy(s) => s.tick(generation, now_ms),
            Self::Universal(s) => s.tick(generation, now_ms),
        };
        match result {
            Ok(()) => QrUpdate::Ignored,
            Err(e) => QrUpdate::Rejected {
                reason: e.to_string(),
            },
        }
    }
    fn receive(&mut self, generation: u64, text: &str, now_ms: u64) -> QrUpdate {
        match self {
            Self::Psbt(s) => match s.receive(generation, text, now_ms) {
                Ok(oms_core::ScanEvent::Ignored) => QrUpdate::Ignored,
                Ok(oms_core::ScanEvent::Progress(percent)) => QrUpdate::Progress { percent },
                Ok(oms_core::ScanEvent::Complete(bytes)) => QrUpdate::Complete { bytes },
                Err(e) => QrUpdate::Rejected {
                    reason: e.to_string(),
                },
            },
            Self::Policy(s) => match s.receive(generation, text, now_ms) {
                Ok(oms_core::PolicyScanEvent::Ignored) => QrUpdate::Ignored,
                Ok(oms_core::PolicyScanEvent::Progress(percent)) => QrUpdate::Progress { percent },
                Ok(oms_core::PolicyScanEvent::Text(text)) => QrUpdate::PolicyText { text },
                Ok(oms_core::PolicyScanEvent::CryptoOutput(bytes)) => {
                    QrUpdate::PolicyUrOutput { bytes }
                }
                Err(e) => QrUpdate::Rejected {
                    reason: e.to_string(),
                },
            },
            Self::Universal(s) => match s.receive(generation, text, now_ms) {
                Ok(oms_core::UniversalScanEvent::Ignored) => QrUpdate::Ignored,
                Ok(oms_core::UniversalScanEvent::Progress(percent)) => {
                    QrUpdate::Progress { percent }
                }
                Ok(oms_core::UniversalScanEvent::Psbt(bytes)) => QrUpdate::Complete { bytes },
                Ok(oms_core::UniversalScanEvent::Address { text, network }) => match network {
                    oms_core::Network::Bitcoin => QrUpdate::Address {
                        text,
                        network: crate::AppNetwork::Bitcoin,
                    },
                    oms_core::Network::Signet => QrUpdate::Address {
                        text,
                        network: crate::AppNetwork::Signet,
                    },
                    oms_core::Network::Regtest => QrUpdate::Rejected {
                        reason: "不支持的网络地址".into(),
                    },
                },
                Ok(oms_core::UniversalScanEvent::PolicyText(text)) => QrUpdate::PolicyText { text },
                Ok(oms_core::UniversalScanEvent::PolicyCryptoOutput(bytes)) => {
                    QrUpdate::PolicyUrOutput { bytes }
                }
                Ok(oms_core::UniversalScanEvent::OtherText(text)) => {
                    if let Ok(key) =
                        crate::card_family::keycard::parse_keycard_identity_backup(text.clone())
                    {
                        QrUpdate::CardIdentityBackup {
                            text,
                            model: crate::CardModel::Keycard4,
                            identity_public_key: key,
                        }
                    } else if let Ok(backup) =
                        crate::card_family::satochip::parse_satochip_identity_backup(text.clone())
                    {
                        QrUpdate::CardIdentityBackup {
                            text,
                            model: backup.model,
                            identity_public_key: backup.identity_public_key,
                        }
                    } else {
                        QrUpdate::Rejected {
                            reason: "无法识别此二维码，请扫描交易、地址、多签配置或卡片迁移码"
                                .into(),
                        }
                    }
                }
                Err(e) => QrUpdate::Rejected {
                    reason: e.to_string(),
                },
            },
        }
    }
}
#[derive(uniffi::Object)]
pub struct QrSession {
    scanner: Mutex<Scanner>,
    codec: Arc<Adapter>,
}
#[uniffi::export]
impl QrSession {
    #[uniffi::constructor]
    pub fn new(codec: Box<dyn QrCodec>) -> Self {
        let codec = Arc::new(Adapter(codec));
        Self {
            scanner: Mutex::new(Scanner::Psbt(oms_core::PsbtScanner::new(codec.clone()))),
            codec,
        }
    }
    #[uniffi::constructor]
    pub fn new_policy(codec: Box<dyn QrCodec>) -> Self {
        let codec = Arc::new(Adapter(codec));
        Self {
            scanner: Mutex::new(Scanner::Policy(oms_core::PolicyScanner::new(codec.clone()))),
            codec,
        }
    }
    #[uniffi::constructor]
    pub fn new_universal(codec: Box<dyn QrCodec>) -> Self {
        let codec = Arc::new(Adapter(codec));
        Self {
            scanner: Mutex::new(Scanner::Universal(oms_core::UniversalScanner::new(
                codec.clone(),
            ))),
            codec,
        }
    }
    pub fn start_encoding(&self, kind: String, cbor: Vec<u8>, max_fragment_len: u32) -> bool {
        self.codec
            .start_ur_encode(kind, cbor, max_fragment_len)
            .is_ok()
    }
    pub fn next_encoded_part(&self) -> Option<String> {
        self.codec.next_ur_part().ok()
    }
    pub fn stop_encoding(&self) {
        self.codec.0.stop_ur_encode();
    }
    pub fn restart(&self, now_ms: u64) -> u64 {
        self.scanner
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .restart(now_ms)
    }
    pub fn stop(&self) {
        self.scanner
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .stop();
    }
    pub fn tick(&self, generation: u64, now_ms: u64) -> QrUpdate {
        self.scanner
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .tick(generation, now_ms)
    }
    pub fn receive(&self, generation: u64, text: String, now_ms: u64) -> QrUpdate {
        self.scanner
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .receive(generation, &text, now_ms)
    }
}

#[uniffi::export]
pub fn qr_budget() -> QrBudget {
    oms_core::QrLimits::default().into()
}

impl Drop for QrSession {
    fn drop(&mut self) {
        self.codec.0.stop_ur_encode();
    }
}
