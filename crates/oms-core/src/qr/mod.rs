//! Platform QR traits (docs/04 section 2). Implementations move bytes and text
//! only; they never interpret PSBTs or accounts.

mod scan;
pub use scan::{
    PolicyScanEvent, PolicyScanner, PsbtScanner, ScanError, ScanEvent, UniversalScanEvent,
    UniversalScanner,
};

/// Limits supplied by core before any codec allocation or decoding.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct QrLimits {
    pub max_frame_bytes: u32,
    pub max_payload_bytes: u32,
    pub max_encoded_bytes: u32,
    pub max_parts: u32,
    pub max_ur_frames: u32,
}
impl Default for QrLimits {
    fn default() -> Self {
        Self {
            max_frame_bytes: 16 * 1024,
            max_payload_bytes: 4 * 1024 * 1024,
            max_encoded_bytes: 8 * 1024 * 1024,
            max_parts: 4096,
            max_ur_frames: 4096,
        }
    }
}

/// Multi-part QR formats whose algorithms the platform implements.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum MultiPartFormat {
    /// Uniform Resources (BCR-2020-005): bytewords plus fountain codes.
    Ur,
    /// BBQr: reassembly and decompression.
    Bbqr,
}

/// A fully reassembled multi-part payload.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DecodedPayload {
    /// UR type (such as `crypto-psbt`) or the BBQr file type letter.
    pub kind: String,
    /// CBOR for UR, file bytes for BBQr.
    pub bytes: Vec<u8>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PartProgress {
    /// More parts are needed; `percent` is 0 to 99.
    InProgress {
        percent: u8,
        /// Number of independent source fragments recovered, not raw frame count.
        received: u32,
    },
    Complete(DecodedPayload),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum QrCodecError {
    #[error("QR part is malformed")]
    MalformedPart,
    #[error("QR part belongs to a different message or format")]
    UnexpectedPart,
    #[error("QR payload exceeds the size limit")]
    TooLarge,
    #[error("QR codec failure")]
    Internal,
}

/// Multi-part frame codec. The core owns the flow state and size limits.
pub trait QrCodec: Send + Sync {
    /// Discards any partial message and starts decoding `format`.
    fn start_decode(&self, format: MultiPartFormat, limits: QrLimits);

    /// Releases the partial decoder on cancellation, failure or completion.
    fn stop_decode(&self);

    /// Feeds one scanned part of the message started by `start_decode`.
    fn receive_part(&self, part: String) -> Result<PartProgress, QrCodecError>;

    /// Starts an endless UR fountain encoder for `ur_type` over `cbor`.
    fn start_ur_encode(
        &self,
        ur_type: String,
        cbor: Vec<u8>,
        max_fragment_len: u32,
    ) -> Result<(), QrCodecError>;

    /// Next frame text of the encoder started by `start_ur_encode`.
    fn next_ur_part(&self) -> Result<String, QrCodecError>;
}

/// Receives recognized frames from a [`QrScanner`]; implemented by the core.
pub trait QrFrameSink: Send + Sync {
    fn on_frame(&self, text: String);
}

/// Camera QR recognition for public data only. Seed QR codes never pass through
/// this trait; their camera frames go straight to the seed backend.
pub trait QrScanner: Send + Sync {
    fn start(&self, sink: std::sync::Arc<dyn QrFrameSink>);
    fn stop(&self);
}
