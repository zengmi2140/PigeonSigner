use bitcoin::bip32::Xpub;
use bitcoin::secp256k1::PublicKey;
use oms_signer_api::{CardChannel, ChannelError, DerivationPath};
use zeroize::Zeroizing;

use crate::apdu::{self, CommandApdu};
use crate::secret::{CardRandom, SecretBuffer};
use crate::secure_channel::SecureChannel;
use crate::signer::parse_extended_key_response;
use crate::{CardProfile, ProtocolError, RandomSource, SatochipError};

use super::{ExpectedCardAccount, InitializationCardState, InitializationError};

#[cfg(test)]
pub(crate) fn parse_initialization_status(
    status: &[u8],
) -> Result<InitializationCardState, InitializationError> {
    let status =
        crate::profile::CardStatus::parse(CardProfile::V0_12, status).map_err(map_status)?;
    validate_initialization_status(&status)
}

pub(super) fn map_status(error: SatochipError) -> InitializationError {
    match error {
        SatochipError::InvalidResponse => InitializationError::InvalidResponse,
        other => other.into(),
    }
}

pub(super) fn validate_initialization_status(
    status: &crate::profile::CardStatus,
) -> Result<InitializationCardState, InitializationError> {
    if status.two_factor {
        return Err(SatochipError::TwoFactorEnabled.into());
    }
    if !status.secure_channel {
        return Err(SatochipError::SecureChannelNotRequired.into());
    }
    match (status.seeded, status.setup) {
        (true, false) => Err(InitializationError::InvalidResponse),
        (true, true) => Ok(InitializationCardState::Seeded),
        (false, true) => Ok(InitializationCardState::NeedsSeed),
        _ => Ok(InitializationCardState::NeedsSetup),
    }
}

pub(super) fn select_status(
    channel: &dyn CardChannel,
    profile: CardProfile,
) -> Result<(crate::profile::CardStatus, InitializationCardState), InitializationError> {
    read_status_state(channel, Some(profile))
}

/// Reads the status with an expected profile when one is known, and without an
/// expectation when the caller still has to learn it. The status is
/// unauthenticated and only selects a branch (docs/zh-CN/protocols/satochip.md identification and status parsing).
pub(super) fn read_status_state(
    channel: &dyn CardChannel,
    expected: Option<CardProfile>,
) -> Result<(crate::profile::CardStatus, InitializationCardState), InitializationError> {
    let status = match expected {
        Some(profile) => crate::profile::select(channel, profile),
        None => crate::profile::read_status(channel),
    }
    .map_err(map_status)?;
    let state = validate_initialization_status(&status)?;
    if status.nfc_policy != 0 {
        return Err(SatochipError::NfcDisabled.into());
    }
    Ok((status, state))
}

pub(super) fn parse_pki(bytes: &[u8]) -> Result<PublicKey, InitializationError> {
    if bytes.len() != 65 || bytes[0] != 0x04 {
        return Err(SatochipError::InvalidAuthentikey.into());
    }
    PublicKey::from_slice(bytes).map_err(|_| SatochipError::InvalidAuthentikey.into())
}

const PKI_CHALLENGE_PREFIX: &[u8] = b"Challenge:";

pub(super) fn parse_pki_challenge_response(
    bytes: &[u8],
    host_challenge: &[u8; 32],
    identity: &PublicKey,
) -> Result<CardRandom, InitializationError> {
    if bytes.len() < 34 {
        return Err(InitializationError::InvalidResponse);
    }
    let sig_len = usize::from(u16::from_be_bytes([bytes[32], bytes[33]]));
    if sig_len == 0 || bytes.len() != 34 + sig_len {
        return Err(InitializationError::InvalidResponse);
    }
    let mut message = Zeroizing::new(Vec::with_capacity(PKI_CHALLENGE_PREFIX.len() + 64));
    message.extend_from_slice(PKI_CHALLENGE_PREFIX);
    message.extend_from_slice(&bytes[..32]);
    message.extend_from_slice(host_challenge);
    crate::secure_channel::verify_signature(message.as_slice(), &bytes[34..], identity)
        .map_err(map_protocol)?;
    CardRandom::from_slice(&bytes[..32]).ok_or(InitializationError::InvalidResponse)
}

pub(super) fn is_communication_error(error: &InitializationError) -> bool {
    matches!(
        error,
        InitializationError::Backend(SatochipError::Channel(
            ChannelError::Disconnected
                | ChannelError::NotConnected
                | ChannelError::Timeout
                | ChannelError::Transport
        ))
    )
}

pub(super) fn map_protocol(error: ProtocolError) -> InitializationError {
    if let ProtocolError::StatusWord(status @ 0x63C0..=0x63CF) = error {
        InitializationError::WrongPin {
            remaining: (status & 0xF) as u8,
        }
    } else {
        SatochipError::from_protocol(error).into()
    }
}

pub(crate) fn setup_payload(
    pin: &[u8],
    random: &mut dyn RandomSource,
) -> Result<SecretBuffer, InitializationError> {
    if !(4..=16).contains(&pin.len()) {
        return Err(SatochipError::InvalidPinLength.into());
    }
    let mut random_bytes = Zeroizing::new([0u8; 48]);
    random
        .fill_bytes(&mut random_bytes[..])
        .map_err(map_protocol)?;
    let mut payload = SecretBuffer::new(Vec::with_capacity(88));
    let bytes = payload.as_mut_vec();
    bytes.push(8);
    bytes.extend_from_slice(b"Muscle00");
    bytes.extend_from_slice(&[5, 1, pin.len() as u8]);
    bytes.extend_from_slice(pin);
    bytes.push(16);
    bytes.extend_from_slice(&random_bytes[..16]);
    bytes.extend_from_slice(&[1, 1, 16]);
    bytes.extend_from_slice(&random_bytes[16..32]);
    bytes.push(16);
    bytes.extend_from_slice(&random_bytes[32..]);
    bytes.extend_from_slice(&[0, 32, 0, 0, 1, 1, 1]);
    Ok(payload)
}

pub(super) fn validate_expected(expected: &ExpectedCardAccount) -> Result<(), InitializationError> {
    let xpub = Xpub::decode(&expected.account_xpub)
        .map_err(|_| InitializationError::InvalidExpectedAccount)?;
    if expected.path.children().len() > 8
        || usize::from(xpub.depth) != expected.path.children().len()
        || expected
            .path
            .children()
            .last()
            .is_some_and(|child| child.to_u32() != u32::from(xpub.child_number))
        || (xpub.depth == 0
            && (xpub.parent_fingerprint.to_bytes() != [0; 4] || u32::from(xpub.child_number) != 0))
    {
        return Err(InitializationError::InvalidExpectedAccount);
    }
    let zero = bitcoin::bip32::ChildNumber::Normal { index: 0 };
    let child = xpub
        .derive_pub(
            &bitcoin::secp256k1::Secp256k1::verification_only(),
            &[zero, zero],
        )
        .map_err(|_| InitializationError::InvalidExpectedAccount)?;
    if child.public_key.serialize() != expected.child_0_0_public_key {
        return Err(InitializationError::InvalidExpectedAccount);
    }
    Ok(())
}

pub(super) fn derive(
    secure: &mut SecureChannel,
    channel: &dyn CardChannel,
    path: &DerivationPath,
    identity: &PublicKey,
) -> Result<crate::signer::ExtendedKey, InitializationError> {
    let mut bytes = Vec::with_capacity(path.children().len() * 4);
    for child in path.children() {
        bytes.extend_from_slice(&child.to_u32().to_be_bytes());
    }
    let response = secure
        .transact(
            channel,
            &CommandApdu::new(
                apdu::CLA_SATOCHIP,
                apdu::INS_BIP32_GET_EXTENDED_KEY,
                path.children().len() as u8,
                0,
                &bytes,
            ),
        )
        .map_err(map_protocol)?;
    Ok(parse_extended_key_response(response.as_slice(), identity)?)
}
