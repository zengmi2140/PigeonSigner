//! SELECT framing and status parsing.
//!
//! The applet answers with the application information template followed by a
//! status word. Only `0x9000` carries data; the status words that mean "this is
//! not a Keycard" are separated from other rejections so callers can tell an
//! unsupported card from a broken one.

use crate::error::KeycardError;

pub(crate) const CLA_ISO7816: u8 = 0x00;
pub(crate) const INS_SELECT: u8 = 0xA4;
pub(crate) const P1_SELECT_BY_NAME: u8 = 0x04;
pub(crate) const P2_SELECT_FIRST_OR_ONLY: u8 = 0x00;
pub(crate) const SW_OK: u16 = 0x9000;

/// Keycard AID `A0 00 00 08 04 00 01 01` plus instance index 1.
pub(crate) const KEYCARD_INSTANCE_AID: [u8; 9] =
    [0xA0, 0x00, 0x00, 0x08, 0x04, 0x00, 0x01, 0x01, 0x01];

/// The applet refuses every command with this status while the card holds no identity.
pub(crate) const IDENTITY_MISSING_STATUS: [u8; 2] = [0x69, 0x85];

/// `SELECT` by DF name of the IdentApplet, `Le = 0`.
pub(crate) fn select_ident_command() -> [u8; 15] {
    [
        0x00, 0xA4, 0x04, 0x00, 0x09, 0xA0, 0x00, 0x00, 0x08, 0x04, 0x00, 0x01, 0x04, 0x01, 0x00,
    ]
}

/// `SELECT` by DF name of the first Keycard instance, `Le = 0`.
pub(crate) fn select_command() -> [u8; 15] {
    let mut command = [0u8; 15];
    command[0] = CLA_ISO7816;
    command[1] = INS_SELECT;
    command[2] = P1_SELECT_BY_NAME;
    command[3] = P2_SELECT_FIRST_OR_ONLY;
    command[4] = KEYCARD_INSTANCE_AID.len() as u8;
    command[5..14].copy_from_slice(&KEYCARD_INSTANCE_AID);
    command[14] = 0x00;
    command
}

/// Splits a response APDU and requires the success status word.
pub(crate) fn response_data(response: &[u8]) -> Result<&[u8], KeycardError> {
    if response.len() < 2 {
        return Err(KeycardError::InvalidResponse);
    }
    let split = response.len() - 2;
    let status_word = u16::from_be_bytes([response[split], response[split + 1]]);
    if status_word != SW_OK {
        return Err(match status_word {
            // No such file, INS not supported, CLA not supported, function not
            // supported: another applet or none answered.
            0x6A82 | 0x6A81 | 0x6D00 | 0x6E00 => KeycardError::AppletUnavailable,
            status => KeycardError::CardRejected(status),
        });
    }
    Ok(&response[..split])
}

#[cfg(test)]
mod tests {
    use super::{KEYCARD_INSTANCE_AID, response_data, select_command};
    use crate::error::KeycardError;

    #[test]
    fn select_targets_the_first_keycard_instance() {
        assert_eq!(
            select_command().to_vec(),
            vec![
                0x00, 0xA4, 0x04, 0x00, 0x09, 0xA0, 0x00, 0x00, 0x08, 0x04, 0x00, 0x01, 0x01, 0x01,
                0x00
            ]
        );
        assert_eq!(KEYCARD_INSTANCE_AID.len(), 9);
    }

    #[test]
    fn success_returns_the_data_before_the_status_word() {
        assert_eq!(
            response_data(&[0x01, 0x02, 0x90, 0x00]),
            Ok(&[0x01, 0x02][..])
        );
        assert_eq!(response_data(&[0x90, 0x00]), Ok(&[][..]));
    }

    #[test]
    fn missing_applet_status_words_are_distinguished() {
        for status in [0x6A82u16, 0x6A81, 0x6D00, 0x6E00] {
            let response = status.to_be_bytes();
            assert_eq!(
                response_data(&response),
                Err(KeycardError::AppletUnavailable)
            );
        }
        assert_eq!(
            response_data(&[0x69, 0x85]),
            Err(KeycardError::CardRejected(0x6985))
        );
    }

    #[test]
    fn a_response_shorter_than_a_status_word_is_malformed() {
        assert_eq!(response_data(&[]), Err(KeycardError::InvalidResponse));
        assert_eq!(response_data(&[0x90]), Err(KeycardError::InvalidResponse));
    }
}
