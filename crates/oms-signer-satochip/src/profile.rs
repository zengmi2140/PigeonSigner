//! Version selection and unauthenticated status parsing. Status can only reject.
use oms_signer_api::{CardChannel, ChannelError};

use crate::{
    ProtocolError, SatochipError,
    apdu::{self, CommandApdu},
};

/// The exact protocol/applet pair expected by a caller and locked for a session.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CardProfile {
    V0_12,
    V0_16,
}

#[derive(Debug, PartialEq, Eq)]
pub(crate) struct CardStatus {
    pub(crate) profile: CardProfile,
    pub(crate) tries: [u8; 4],
    pub(crate) two_factor: bool,
    pub(crate) seeded: bool,
    pub(crate) setup: bool,
    pub(crate) secure_channel: bool,
    pub(crate) nfc_policy: u8,
    pub(crate) random_policy: u8,
    pub(crate) schnorr_policy: u8,
}

impl CardStatus {
    pub(crate) fn parse(profile: CardProfile, bytes: &[u8]) -> Result<Self, SatochipError> {
        let (length, minor, applet) = match profile {
            CardProfile::V0_12 => (12, 12, 5),
            CardProfile::V0_16 => (18, 16, 1),
        };
        if bytes.len() != length || bytes[8..12].iter().any(|v| *v > 1) {
            return Err(SatochipError::InvalidResponse);
        }
        if bytes[..2] != [0, minor] {
            return Err(SatochipError::UnsupportedProtocol);
        }
        if bytes[2..4] != [0, applet] {
            return Err(SatochipError::UnsupportedApplet);
        }
        if profile == CardProfile::V0_16
            && (bytes[6..8] != [0, 0]
                || bytes[11] != 1
                || bytes[4..6].iter().any(|v| *v > 16)
                || bytes[12..].iter().any(|v| *v > 2)
                || (bytes[10] == 0 && (bytes[4..8] != [0; 4] || bytes[9] != 0)))
        {
            return Err(SatochipError::InvalidResponse);
        }
        Ok(Self {
            profile,
            tries: [bytes[4], bytes[5], bytes[6], bytes[7]],
            two_factor: bytes[8] != 0,
            seeded: bytes[9] != 0,
            setup: bytes[10] != 0,
            secure_channel: bytes[11] != 0,
            nfc_policy: if length == 18 { bytes[12] } else { 0 },
            random_policy: if length == 18 { bytes[17] } else { 0 },
            schnorr_policy: if length == 18 { bytes[13] } else { 1 },
        })
    }

    pub(crate) fn validate_signing(&self) -> Result<(), SatochipError> {
        if self.two_factor {
            return Err(SatochipError::TwoFactorEnabled);
        }
        if !self.seeded {
            return Err(SatochipError::Uninitialized);
        }
        if !self.setup {
            return Err(SatochipError::SetupIncomplete);
        }
        if !self.secure_channel {
            return Err(SatochipError::SecureChannelNotRequired);
        }
        if self.nfc_policy != 0 {
            return Err(SatochipError::NfcDisabled);
        }
        Ok(())
    }
}

/// Reads the profile from the card's own response shape, without expecting one:
/// 0.16 returns the status inside SELECT, while 0.12 needs the follow-up GET_STATUS.
/// The result only selects a protocol rule set; it authenticates nothing.
pub fn identify(channel: &dyn CardChannel) -> Result<CardProfile, SatochipError> {
    Ok(read_status(channel)?.profile)
}

pub(crate) fn select(
    channel: &dyn CardChannel,
    expected: CardProfile,
) -> Result<CardStatus, SatochipError> {
    let status = read_status(channel)?;
    if status.profile != expected {
        return Err(SatochipError::ProfileMismatch);
    }
    Ok(status)
}

/// Reads the status without expecting a profile. Callers that must stay on one
/// profile compare it themselves; the result authenticates nothing.
pub(crate) fn read_status(channel: &dyn CardChannel) -> Result<CardStatus, SatochipError> {
    let selected = transmit_plain(
        channel,
        &CommandApdu::new(
            apdu::CLA_ISO7816,
            apdu::INS_SELECT,
            4,
            0,
            apdu::SATOCHIP_AID,
        ),
    )
    .map_err(|e| match e {
        SatochipError::CardRejected(0x9C48) => SatochipError::NfcDisabled,
        SatochipError::CardRejected(0x9C49) => e,
        SatochipError::CardRejected(_) => SatochipError::AppletUnavailable,
        _ => e,
    })?;
    let status = if selected.is_empty() {
        let bytes = transmit_plain(
            channel,
            &CommandApdu::new(apdu::CLA_SATOCHIP, apdu::INS_GET_STATUS, 0, 0, &[]),
        )?;
        CardStatus::parse(CardProfile::V0_12, &bytes)?
    } else {
        CardStatus::parse(CardProfile::V0_16, &selected)?
    };
    Ok(status)
}

fn transmit_plain(
    channel: &dyn CardChannel,
    command: &CommandApdu<'_>,
) -> Result<Vec<u8>, SatochipError> {
    if !channel.is_connected() {
        return Err(SatochipError::Channel(ChannelError::Disconnected));
    }
    let encoded = apdu::encode_short(command).map_err(SatochipError::from_protocol)?;
    let response = channel
        .transmit(encoded.as_slice())
        .map_err(SatochipError::Channel)?;
    let response = apdu::parse_response(&response).map_err(SatochipError::from_protocol)?;
    if response.status_word != 0x9000 {
        return Err(SatochipError::from_protocol(ProtocolError::StatusWord(
            response.status_word,
        )));
    }
    Ok(response.data.to_vec())
}
