//! The application information template the applet returns from SELECT.
//!
//! Layout written by `KeycardApplet.selectApplet`: `A4 [81] length` followed by the
//! version, the application status, the key UID, the capabilities and the
//! certificate, in that order. Applet 4.0 writes one byte less than the content it
//! emitted; 4.0.1 writes the exact length. That single byte is the only tolerance
//! this parser grants, and it is accepted only when every field still consumes the
//! response exactly.

use crate::error::KeycardError;
use crate::identity::CERTIFICATE_LEN;

/// The only applet version this backend speaks: 4.0 and 4.0.1 both report it.
pub const APPLICATION_VERSION: u16 = 0x0400;

const TAG_APPLICATION_INFO: u8 = 0xA4;
const TAG_VERSION: u8 = 0x02;
const TAG_STATUS: u8 = 0x8C;
const TAG_KEY_UID: u8 = 0x8E;
const TAG_CAPABILITIES: u8 = 0x8D;
const TAG_CERTIFICATE: u8 = 0x8A;

const KEY_UID_LEN: usize = 32;
const STATUS_INITIALIZED: u8 = 0x10;
const STATUS_LEE_MODE: u8 = 0x20;
const STATUS_PIN_TRIES_MASK: u8 = 0x0F;

/// Capability bits reported by the applet.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Capabilities(u8);

impl Capabilities {
    pub const SECURE_CHANNEL: Capabilities = Capabilities(0x01);
    pub const KEY_MANAGEMENT: Capabilities = Capabilities(0x02);
    pub const CREDENTIALS_MANAGEMENT: Capabilities = Capabilities(0x04);
    pub const NDEF: Capabilities = Capabilities(0x08);
    pub const FACTORY_RESET: Capabilities = Capabilities(0x10);

    /// The raw byte, including any bit this backend does not know yet.
    pub fn raw(self) -> u8 {
        self.0
    }

    pub fn has(self, capability: Capabilities) -> bool {
        self.0 & capability.0 == capability.0
    }

    pub fn secure_channel(self) -> bool {
        self.has(Self::SECURE_CHANNEL)
    }

    pub fn key_management(self) -> bool {
        self.has(Self::KEY_MANAGEMENT)
    }

    pub fn credentials_management(self) -> bool {
        self.has(Self::CREDENTIALS_MANAGEMENT)
    }

    pub fn ndef(self) -> bool {
        self.has(Self::NDEF)
    }

    pub fn factory_reset(self) -> bool {
        self.has(Self::FACTORY_RESET)
    }
}

/// Everything SELECT reports except the certificate itself.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ApplicationInfo {
    version: u16,
    status: u8,
    key_uid: Option<[u8; KEY_UID_LEN]>,
    capabilities: Capabilities,
    certificate: [u8; CERTIFICATE_LEN],
}

impl ApplicationInfo {
    pub(crate) fn parse(data: &[u8]) -> Result<Self, KeycardError> {
        let mut cursor = Cursor::new(data);
        if cursor.byte()? != TAG_APPLICATION_INFO {
            return Err(KeycardError::InvalidResponse);
        }
        let declared = cursor.length()?;
        match cursor.remaining().checked_sub(declared) {
            // The exact length, as applet 4.0.1 writes it.
            Some(0) => {}
            // Applet 4.0 writes one byte less than the content it emitted.
            Some(1) => {}
            _ => return Err(KeycardError::InvalidResponse),
        }

        let version = cursor.field(TAG_VERSION)?;
        if version.len() != 2 {
            return Err(KeycardError::InvalidResponse);
        }
        let version = u16::from_be_bytes([version[0], version[1]]);
        if version != APPLICATION_VERSION {
            return Err(KeycardError::UnsupportedVersion(version));
        }

        let status = cursor.field(TAG_STATUS)?;
        if status.len() != 1 {
            return Err(KeycardError::InvalidResponse);
        }
        let status = status[0];

        let key_uid = cursor.field(TAG_KEY_UID)?;
        let key_uid = match key_uid.len() {
            0 => None,
            KEY_UID_LEN => {
                let mut uid = [0u8; KEY_UID_LEN];
                uid.copy_from_slice(key_uid);
                Some(uid)
            }
            _ => return Err(KeycardError::InvalidResponse),
        };

        let capabilities = cursor.field(TAG_CAPABILITIES)?;
        if capabilities.len() != 1 {
            return Err(KeycardError::InvalidResponse);
        }
        let capabilities = Capabilities(capabilities[0]);

        let certificate = cursor.field(TAG_CERTIFICATE)?;
        if certificate.len() != CERTIFICATE_LEN {
            return Err(KeycardError::InvalidResponse);
        }
        if !cursor.is_empty() {
            return Err(KeycardError::InvalidResponse);
        }

        let mut certificate_bytes = [0u8; CERTIFICATE_LEN];
        certificate_bytes.copy_from_slice(certificate);
        Ok(Self {
            version,
            status,
            key_uid,
            capabilities,
            certificate: certificate_bytes,
        })
    }

    pub fn version(&self) -> u16 {
        self.version
    }

    /// The applet has a PIN set (`APP_STATUS_INITIALIZED`).
    pub fn initialized(&self) -> bool {
        self.status & STATUS_INITIALIZED != 0
    }

    pub fn lee_mode(&self) -> bool {
        self.status & STATUS_LEE_MODE != 0
    }

    /// PIN tries left, from the low nibble of the status byte.
    pub fn pin_tries_remaining(&self) -> u8 {
        self.status & STATUS_PIN_TRIES_MASK
    }

    /// The master-key UID, empty while the card holds no key.
    pub fn key_uid(&self) -> Option<&[u8; KEY_UID_LEN]> {
        self.key_uid.as_ref()
    }

    pub fn capabilities(&self) -> Capabilities {
        self.capabilities
    }

    pub(crate) fn certificate(&self) -> &[u8; CERTIFICATE_LEN] {
        &self.certificate
    }
}

/// Cursor over the response body; every read fails closed on a short buffer.
struct Cursor<'a> {
    data: &'a [u8],
    offset: usize,
}

impl<'a> Cursor<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self { data, offset: 0 }
    }

    fn remaining(&self) -> usize {
        self.data.len() - self.offset
    }

    fn is_empty(&self) -> bool {
        self.remaining() == 0
    }

    fn byte(&mut self) -> Result<u8, KeycardError> {
        let byte = *self
            .data
            .get(self.offset)
            .ok_or(KeycardError::InvalidResponse)?;
        self.offset += 1;
        Ok(byte)
    }

    fn take(&mut self, length: usize) -> Result<&'a [u8], KeycardError> {
        let end = self
            .offset
            .checked_add(length)
            .ok_or(KeycardError::InvalidResponse)?;
        let value = self
            .data
            .get(self.offset..end)
            .ok_or(KeycardError::InvalidResponse)?;
        self.offset = end;
        Ok(value)
    }

    /// Short form, or the single-byte long form the applet writes after `0x81`.
    fn length(&mut self) -> Result<usize, KeycardError> {
        match self.byte()? {
            first @ 0x00..=0x7F => Ok(usize::from(first)),
            0x81 => Ok(usize::from(self.byte()?)),
            _ => Err(KeycardError::InvalidResponse),
        }
    }

    fn field(&mut self, expected: u8) -> Result<&'a [u8], KeycardError> {
        if self.byte()? != expected {
            return Err(KeycardError::InvalidResponse);
        }
        let length = self.length()?;
        self.take(length)
    }
}
