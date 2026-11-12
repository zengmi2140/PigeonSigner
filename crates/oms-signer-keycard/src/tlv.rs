//! BER-TLV cursor shared by the SELECT, status and export-key parsers.
//!
//! Only the encodings the applet writes are accepted: short form and the single-byte
//! long form (`0x81`). Indefinite length and multi-byte lengths are rejected, and
//! every read fails closed on a short buffer.

use crate::error::KeycardError;

pub(crate) struct Cursor<'a> {
    data: &'a [u8],
    offset: usize,
}

impl<'a> Cursor<'a> {
    pub(crate) fn new(data: &'a [u8]) -> Self {
        Self { data, offset: 0 }
    }

    pub(crate) fn remaining(&self) -> usize {
        self.data.len() - self.offset
    }

    pub(crate) fn is_empty(&self) -> bool {
        self.remaining() == 0
    }

    pub(crate) fn byte(&mut self) -> Result<u8, KeycardError> {
        let byte = *self
            .data
            .get(self.offset)
            .ok_or(KeycardError::InvalidResponse)?;
        self.offset += 1;
        Ok(byte)
    }

    pub(crate) fn take(&mut self, length: usize) -> Result<&'a [u8], KeycardError> {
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
    pub(crate) fn length(&mut self) -> Result<usize, KeycardError> {
        match self.byte()? {
            first @ 0x00..=0x7F => Ok(usize::from(first)),
            0x81 => Ok(usize::from(self.byte()?)),
            _ => Err(KeycardError::InvalidResponse),
        }
    }

    pub(crate) fn field(&mut self, expected: u8) -> Result<&'a [u8], KeycardError> {
        if self.byte()? != expected {
            return Err(KeycardError::InvalidResponse);
        }
        let length = self.length()?;
        self.take(length)
    }
}
