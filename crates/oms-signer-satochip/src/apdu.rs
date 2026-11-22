use crate::{ProtocolError, SecretBuffer};

pub(crate) const CLA_SATOCHIP: u8 = 0xB0;
pub(crate) const CLA_ISO7816: u8 = 0x00;
pub(crate) const INS_SELECT: u8 = 0xA4;
pub(crate) const INS_GET_RANDOM: u8 = 0x30;
pub(crate) const INS_GET_STATUS: u8 = 0x3C;
pub(crate) const INS_GET_AUTHENTIKEY: u8 = 0xAD;
pub(crate) const INS_CHALLENGE_RESPONSE_PKI: u8 = 0x9A;
pub(crate) const INS_BIP32_GET_AUTHENTIKEY: u8 = 0x73;
pub(crate) const INS_BIP32_GET_EXTENDED_KEY: u8 = 0x6D;
pub(crate) const INS_INIT_SECURE_CHANNEL: u8 = 0x81;
pub(crate) const INS_PROCESS_SECURE_CHANNEL: u8 = 0x82;
pub(crate) const INS_VERIFY_PIN: u8 = 0x42;
pub(crate) const INS_CHANGE_PIN: u8 = 0x44;
pub(crate) const INS_SIGN_TRANSACTION_HASH: u8 = 0x7A;
pub(crate) const SATOCHIP_AID: &[u8] = b"SatoChip";
const MAX_SHORT_LC: usize = u8::MAX as usize;
const MAX_SHORT_RESPONSE_DATA: usize = 256;

pub(crate) struct CommandApdu<'a> {
    pub(crate) cla: u8,
    pub(crate) ins: u8,
    pub(crate) p1: u8,
    pub(crate) p2: u8,
    pub(crate) data: &'a [u8],
}

impl<'a> CommandApdu<'a> {
    pub(crate) const fn new(cla: u8, ins: u8, p1: u8, p2: u8, data: &'a [u8]) -> Self {
        Self {
            cla,
            ins,
            p1,
            p2,
            data,
        }
    }
}

pub(crate) struct ResponseApdu<'a> {
    pub(crate) data: &'a [u8],
    pub(crate) status_word: u16,
}

pub(crate) fn encode_short(command: &CommandApdu<'_>) -> Result<SecretBuffer, ProtocolError> {
    if command.data.len() > MAX_SHORT_LC {
        return Err(ProtocolError::InvalidCommand);
    }

    let mut encoded = Vec::with_capacity(5 + command.data.len());
    encoded.extend_from_slice(&[command.cla, command.ins, command.p1, command.p2]);
    if !command.data.is_empty()
        || (command.cla == CLA_SATOCHIP
            && command.ins == 0xFD
            && command.p1 == 0xAA
            && command.p2 == 0x55)
    {
        encoded.push(command.data.len() as u8);
        encoded.extend_from_slice(command.data);
    }
    Ok(SecretBuffer::new(encoded))
}

pub(crate) fn parse_response(response: &[u8]) -> Result<ResponseApdu<'_>, ProtocolError> {
    if response.len() < 2 || response.len() > MAX_SHORT_RESPONSE_DATA + 2 {
        return Err(ProtocolError::InvalidResponse);
    }
    let status_index = response.len() - 2;
    let status_word = u16::from_be_bytes([response[status_index], response[status_index + 1]]);
    Ok(ResponseApdu {
        data: &response[..status_index],
        status_word,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encodes_short_case_one_and_case_three_commands() {
        let case_one =
            encode_short(&CommandApdu::new(CLA_SATOCHIP, 0x73, 0, 0, &[])).expect("valid command");
        assert_eq!(case_one.as_slice(), &[0xB0, 0x73, 0, 0]);

        let case_three = encode_short(&CommandApdu::new(CLA_SATOCHIP, 0x81, 0, 0, &[1, 2, 3]))
            .expect("valid command");
        assert_eq!(case_three.as_slice(), &[0xB0, 0x81, 0, 0, 3, 1, 2, 3]);
    }

    #[test]
    fn rejects_long_lc_and_short_or_oversized_responses() {
        assert!(matches!(
            encode_short(&CommandApdu::new(CLA_SATOCHIP, 0x81, 0, 0, &[0; 256])),
            Err(ProtocolError::InvalidCommand)
        ));
        assert!(matches!(
            parse_response(&[]),
            Err(ProtocolError::InvalidResponse)
        ));
        assert!(matches!(
            parse_response(&[0x90]),
            Err(ProtocolError::InvalidResponse)
        ));
        assert!(matches!(
            parse_response(&vec![0; MAX_SHORT_RESPONSE_DATA + 3]),
            Err(ProtocolError::InvalidResponse)
        ));
    }

    #[test]
    fn separates_response_data_and_status_word() {
        let parsed = parse_response(&[0x01, 0x02, 0x90, 0x00]).expect("valid response");
        assert_eq!(parsed.data, &[0x01, 0x02]);
        assert_eq!(parsed.status_word, 0x9000);
    }
}
