//! Satochip card family: authorization, identity trust, PIN rules and error mapping.

use super::CardIdentity;
use crate::backend::CardAuthorization;
use crate::secret::SessionPin;
use crate::{
    AccountType, CardChannelAdapter, CardModel, CardModelInfo, CardTapAuthorization,
    PendingCardPin, SessionError,
};
use oms_signer_api::{CardChannel as SignerCardChannel, ChannelError, Signer};
use oms_signer_satochip::{
    CardProfile, ConfirmedCardIdentity, SatochipError, SatochipProbeOutcome, SatochipSigner,
    SecretPin,
};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

const PROBE_LIFETIME: Duration = Duration::from_secs(120);

/// Registered Satochip card entry supplied by the host's verified registry.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SatochipRegistration {
    pub model: CardModel,
    pub identity_public_key: Vec<u8>,
}

/// Decoded Satochip public identity backup.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SatochipIdentityBackup {
    pub model: CardModel,
    pub identity_public_key: Vec<u8>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum SatochipIdentityStatus {
    Registered,
    UnregisteredV0_16,
    UnregisteredV0_12,
    Mismatch,
}

#[uniffi::export]
pub fn satochip_identity_backup(model: CardModel, key: Vec<u8>) -> Result<String, SessionError> {
    let profile = backend_profile(model).map_err(|_| SessionError::InvalidCardIdentity)?;
    oms_signer_satochip::encode_identity_backup(profile, &key)
        .map_err(|_| SessionError::InvalidCardIdentity)
}

#[uniffi::export]
pub fn parse_satochip_identity_backup(
    text: String,
) -> Result<SatochipIdentityBackup, SessionError> {
    let (profile, key) = oms_signer_satochip::parse_identity_backup(&text)
        .map_err(|_| SessionError::InvalidCardIdentity)?;
    Ok(SatochipIdentityBackup {
        model: model_from_profile(profile),
        identity_public_key: key.to_vec(),
    })
}

pub(crate) fn parse_registered_entries(
    registered: Vec<SatochipRegistration>,
) -> Result<Vec<(CardProfile, [u8; 33])>, SessionError> {
    registered
        .into_iter()
        .map(|entry| {
            let profile =
                backend_profile(entry.model).map_err(|_| SessionError::InvalidCardIdentity)?;
            let key = <[u8; 33]>::try_from(entry.identity_public_key.as_slice())
                .map_err(|_| SessionError::InvalidCardIdentity)?;
            oms_signer_satochip::encode_identity_backup(profile, &key)
                .map_err(|_| SessionError::InvalidCardIdentity)?;
            Ok((profile, key))
        })
        .collect()
}

enum ProbeState {
    Unconfirmed([u8; 33]),
    Confirmed([u8; 33]),
    InFlight(Arc<CardChannelAdapter>),
    Done,
}

/// Zero-PIN Satochip identity probe handle. Valid for 120 seconds in memory and
/// consumed on a single `authorize` attempt.
#[derive(uniffi::Object)]
pub struct SatochipIdentityProbe {
    model: CardModel,
    status: SatochipIdentityStatus,
    identity_key: Option<[u8; 33]>,
    deadline: Instant,
    state: Mutex<ProbeState>,
}

#[uniffi::export]
impl SatochipIdentityProbe {
    /// First tap for Satochip signing: identifies protocol version and runs
    /// `INIT_SECURE_CHANNEL` without sending a PIN. Matches registered cards
    /// (both 0.12 and 0.16) or extracts self-reported key on 0.16.
    #[uniffi::constructor]
    pub fn probe_against_registry(
        channel: Arc<CardChannelAdapter>,
        expected_model: Option<CardModel>,
        registered: Vec<SatochipRegistration>,
    ) -> Result<Arc<Self>, SessionError> {
        let result = (|| {
            let expected_profile = expected_model
                .map(backend_profile)
                .transpose()
                .map_err(|_| SessionError::CardUnsupportedVersion)?;
            let pairs = parse_registered_entries(registered)?;
            let outcome = oms_signer_satochip::probe_signing_identity(
                channel.as_ref(),
                expected_profile,
                &pairs,
            )
            .map_err(map_card_error)?;
            Ok(Arc::new(Self::from_probe_outcome(outcome, true)))
        })();
        SignerCardChannel::close(channel.as_ref());
        result
    }

    /// Read-only identity probe for "核验其他卡" in identity management.
    /// Does not authorize PIN input.
    #[uniffi::constructor]
    pub fn verify_other_card(
        channel: Arc<CardChannelAdapter>,
        expected_model: Option<CardModel>,
        registered: Vec<SatochipRegistration>,
    ) -> Result<Arc<Self>, SessionError> {
        let result = (|| {
            let expected_profile = expected_model
                .map(backend_profile)
                .transpose()
                .map_err(|_| SessionError::CardUnsupportedVersion)?;
            let pairs = parse_registered_entries(registered)?;
            let outcome = oms_signer_satochip::probe_card_identity(
                channel.as_ref(),
                expected_profile,
                &pairs,
            )
            .map_err(map_card_error)?;
            Ok(Arc::new(Self::from_probe_outcome(outcome, false)))
        })();
        SignerCardChannel::close(channel.as_ref());
        result
    }

    /// Verifies without PIN that the presented card matches an imported
    /// `PIGEON-SC1:` backup before saving it into the device registry.
    #[uniffi::constructor]
    pub fn verify_backup_match(
        channel: Arc<CardChannelAdapter>,
        model: CardModel,
        expected_identity: Vec<u8>,
    ) -> Result<Arc<Self>, SessionError> {
        let result = (|| {
            let profile =
                backend_profile(model).map_err(|_| SessionError::CardUnsupportedVersion)?;
            let key = <[u8; 33]>::try_from(expected_identity.as_slice())
                .map_err(|_| SessionError::InvalidCardIdentity)?;
            oms_signer_satochip::encode_identity_backup(profile, &key)
                .map_err(|_| SessionError::InvalidCardIdentity)?;
            let outcome = oms_signer_satochip::probe_card_identity(
                channel.as_ref(),
                Some(profile),
                &[(profile, key)],
            )
            .map_err(map_card_error)?;
            let status = match outcome {
                SatochipProbeOutcome::Matched { .. } => SatochipIdentityStatus::Registered,
                _ => SatochipIdentityStatus::Mismatch,
            };
            Ok(Arc::new(Self {
                model,
                status,
                identity_key: match outcome {
                    SatochipProbeOutcome::UnregisteredV0_16 { authentikey } => Some(authentikey),
                    SatochipProbeOutcome::Matched { authentikey, .. } => Some(authentikey),
                    SatochipProbeOutcome::UnregisteredV0_12 => None,
                },
                deadline: Instant::now() + PROBE_LIFETIME,
                state: Mutex::new(ProbeState::Done),
            }))
        })();
        SignerCardChannel::close(channel.as_ref());
        result
    }

    pub fn status(&self) -> SatochipIdentityStatus {
        self.status
    }

    pub fn model(&self) -> CardModel {
        self.model
    }

    pub fn identity_public_key(&self) -> Option<Vec<u8>> {
        self.identity_key.map(|key| key.to_vec())
    }

    pub fn is_confirmed(&self) -> bool {
        Instant::now() < self.deadline && matches!(*self.lock(), ProbeState::Confirmed(_))
    }

    pub fn confirm(&self) -> Result<(), SessionError> {
        self.confirm_status(self.status == SatochipIdentityStatus::Registered)
    }

    pub fn can_confirm_unknown_risk(&self) -> bool {
        self.status == SatochipIdentityStatus::UnregisteredV0_16
            && Instant::now() < self.deadline
            && matches!(*self.lock(), ProbeState::Unconfirmed(_))
    }

    pub fn confirm_unknown_risk(&self) -> Result<(), SessionError> {
        self.confirm_status(self.status == SatochipIdentityStatus::UnregisteredV0_16)
    }

    pub fn authorize(
        &self,
        channel: Arc<CardChannelAdapter>,
        pin: Arc<PendingCardPin>,
    ) -> Result<Arc<CardTapAuthorization>, SessionError> {
        let result = (|| {
            let key = {
                let mut state = self.lock();
                let ProbeState::Confirmed(key) = *state else {
                    return Err(SessionError::InvalidState);
                };
                *state = ProbeState::Done;
                if Instant::now() >= self.deadline {
                    return Err(SessionError::InvalidState);
                }
                *state = ProbeState::InFlight(channel.clone());
                key
            };
            let result = (|| {
                let unknown = self.status != SatochipIdentityStatus::Registered;
                let pin = pin.take()?;
                if !matches!(*self.lock(), ProbeState::InFlight(_))
                    || Instant::now() >= self.deadline
                {
                    return Err(SessionError::InvalidState);
                }
                let authorization = authorize_locked(self.model, &key, channel.clone(), &pin)?;
                Ok(CardTapAuthorization::verified(
                    authorization,
                    CardIdentity::Satochip {
                        model: self.model,
                        authentikey: key,
                        unknown,
                    },
                    pin,
                ))
            })();
            let mut state = self.lock();
            if !matches!(
                std::mem::replace(&mut *state, ProbeState::Done),
                ProbeState::InFlight(_)
            ) || (result.is_ok() && Instant::now() >= self.deadline)
            {
                return Err(SessionError::InvalidState);
            }
            result
        })();
        pin.cancel();
        if result.is_err() {
            SignerCardChannel::close(channel.as_ref());
        }
        result
    }

    pub fn cancel(&self) {
        let state = std::mem::replace(&mut *self.lock(), ProbeState::Done);
        if let ProbeState::InFlight(channel) = state {
            SignerCardChannel::close(channel.as_ref());
        }
    }
}

impl SatochipIdentityProbe {
    pub(crate) fn from_probe_outcome(outcome: SatochipProbeOutcome, authorizable: bool) -> Self {
        match outcome {
            SatochipProbeOutcome::Matched {
                profile,
                authentikey,
            } => Self {
                model: model_from_profile(profile),
                status: SatochipIdentityStatus::Registered,
                identity_key: Some(authentikey),
                deadline: Instant::now() + PROBE_LIFETIME,
                state: Mutex::new(if authorizable {
                    ProbeState::Unconfirmed(authentikey)
                } else {
                    ProbeState::Done
                }),
            },
            SatochipProbeOutcome::UnregisteredV0_16 { authentikey } => Self {
                model: CardModel::SatochipV0_16,
                status: SatochipIdentityStatus::UnregisteredV0_16,
                identity_key: Some(authentikey),
                deadline: Instant::now() + PROBE_LIFETIME,
                state: Mutex::new(if authorizable {
                    ProbeState::Unconfirmed(authentikey)
                } else {
                    ProbeState::Done
                }),
            },
            SatochipProbeOutcome::UnregisteredV0_12 => Self {
                model: CardModel::SatochipV0_12,
                status: SatochipIdentityStatus::UnregisteredV0_12,
                identity_key: None,
                deadline: Instant::now() + PROBE_LIFETIME,
                state: Mutex::new(ProbeState::Done),
            },
        }
    }

    fn confirm_status(&self, allowed: bool) -> Result<(), SessionError> {
        let mut state = self.lock();
        match *state {
            ProbeState::Unconfirmed(key) if allowed && Instant::now() < self.deadline => {
                *state = ProbeState::Confirmed(key);
                Ok(())
            }
            _ => Err(SessionError::InvalidState),
        }
    }

    fn lock(&self) -> MutexGuard<'_, ProbeState> {
        self.state
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }
}

/// The backend profile for a card model. Every conversion between the FFI card
/// model and the Satochip profile lives here.
pub(crate) fn backend_profile(
    model: CardModel,
) -> Result<oms_signer_satochip::CardProfile, SatochipError> {
    match model {
        CardModel::SatochipV0_12 => Ok(oms_signer_satochip::CardProfile::V0_12),
        CardModel::SatochipV0_16 => Ok(oms_signer_satochip::CardProfile::V0_16),
        CardModel::Keycard4 => Err(SatochipError::UnsupportedProtocol),
    }
}

/// The card model of a Satochip profile, for flows that read the profile back.
pub(crate) fn model_from_profile(profile: oms_signer_satochip::CardProfile) -> CardModel {
    match profile {
        oms_signer_satochip::CardProfile::V0_12 => CardModel::SatochipV0_12,
        oms_signer_satochip::CardProfile::V0_16 => CardModel::SatochipV0_16,
    }
}

/// The card model one read-only identification reports. Nothing here is
/// trusted: authorization still re-checks the profile before sending a PIN.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct SatochipCardInfo {
    pub model: CardModel,
}

/// Read-only identification: SELECT, plus GET_STATUS for 0.12. No PIN, no
/// secure channel and no write; the channel is closed before returning.
#[uniffi::export]
pub fn identify_satochip(
    channel: Arc<CardChannelAdapter>,
) -> Result<SatochipCardInfo, SessionError> {
    let result = oms_signer_satochip::identify(channel.as_ref()).map_err(map_card_error);
    SignerCardChannel::close(channel.as_ref());
    result.map(|profile| SatochipCardInfo {
        model: model_from_profile(profile),
    })
}

/// Session first use: the PIN is sent before the card identity is trusted
/// (session-scoped trust on first use, docs/02 section 5).
pub(crate) fn authorize_first_use(
    model: CardModel,
    channel: Arc<CardChannelAdapter>,
    pin: &SessionPin,
) -> Result<(Arc<CardAuthorization>, CardIdentity), SessionError> {
    let secret = match secret_pin(pin) {
        Ok(secret) => secret,
        Err(error) => {
            channel.close();
            return Err(error);
        }
    };
    let (authorization, authentikey) = authorize_card_first_use(channel, secret, model)?;
    Ok((
        authorization,
        CardIdentity::Satochip {
            model,
            authentikey,
            unknown: true,
        },
    ))
}

/// Later taps: Step ① verifies the card profile and handshake against the locked
/// Authentikey before any one-use PIN copy is made, then Step ② sends `VERIFY_PIN` once.
pub(crate) fn authorize_locked(
    model: CardModel,
    authentikey: &[u8; 33],
    channel: Arc<CardChannelAdapter>,
    pin: &SessionPin,
) -> Result<Arc<CardAuthorization>, SessionError> {
    let identity = match backend_profile(model).and_then(|profile| {
        ConfirmedCardIdentity::from_trusted_authentikey_for_profile(authentikey, profile)
    }) {
        Ok(identity) => identity,
        Err(error) => {
            channel.close();
            return Err(map_card_error(error));
        }
    };
    let signer_channel: Arc<dyn SignerCardChannel> = channel.clone();
    let verified = match SatochipSigner::open_locked_channel(signer_channel, identity) {
        Ok(verified) => verified,
        Err(error) => {
            channel.close();
            return Err(map_locked_authorization_error(error));
        }
    };
    let secret = match secret_pin(pin) {
        Ok(secret) => secret,
        Err(error) => {
            drop(verified);
            channel.close();
            return Err(error);
        }
    };
    let signer = match SatochipSigner::unlock_channel(verified, secret) {
        Ok(signer) => Arc::new(signer),
        Err(error) => {
            channel.close();
            return Err(map_card_error(error));
        }
    };
    let signer_for_close = Arc::clone(&signer);
    let signer: Arc<dyn Signer> = signer;
    Ok(CardAuthorization::new(signer, channel, move || {
        signer_for_close.end_session();
    }))
}

/// Satochip PIN length, the same for 0.12 and 0.16.
const PIN_MIN_LENGTH: u8 = 4;
const PIN_MAX_LENGTH: u8 = 16;

/// Satochip PIN format, the same for 0.12 and 0.16: 4 to 16 ASCII digits.
pub(crate) fn check_pin(pin: &[u8]) -> Result<(), SessionError> {
    if (usize::from(PIN_MIN_LENGTH)..=usize::from(PIN_MAX_LENGTH)).contains(&pin.len())
        && pin.iter().all(u8::is_ascii_digit)
    {
        Ok(())
    } else {
        Err(SessionError::InvalidPin)
    }
}

/// Rules the shell needs before the first tap: the PIN bounds, the account
/// types to offer, and whether an unregistered card must send the first PIN
/// before its identity can be confirmed (only 0.12; 0.16 recovers its
/// Authentikey from the handshake before any PIN is sent).
pub(crate) fn model_info(model: CardModel) -> CardModelInfo {
    let mut account_types = vec![
        AccountType::P2pkh,
        AccountType::P2shP2wpkh,
        AccountType::P2wpkh,
    ];
    if model == CardModel::SatochipV0_16 {
        account_types.push(AccountType::P2tr);
    }
    account_types.push(AccountType::P2wsh);
    CardModelInfo {
        pin_min_length: PIN_MIN_LENGTH,
        pin_max_length: PIN_MAX_LENGTH,
        account_types,
        pin_before_identity: model == CardModel::SatochipV0_12,
    }
}

/// One-use Satochip PIN built from a fresh copy of the session PIN; the
/// bytes move into `SecretPin` and the emptied copy is dropped.
pub(crate) fn secret_pin(pin: &SessionPin) -> Result<SecretPin, SessionError> {
    let mut copy = pin.one_use_copy();
    SecretPin::new(std::mem::take(&mut *copy)).map_err(|_| SessionError::InvalidPin)
}

fn authorize_card_first_use(
    channel: Arc<CardChannelAdapter>,
    pin: SecretPin,
    model: CardModel,
) -> Result<(Arc<CardAuthorization>, [u8; 33]), SessionError> {
    let signer_channel: Arc<dyn SignerCardChannel> = channel.clone();
    let (signer, identity) = match backend_profile(model).and_then(|profile| {
        SatochipSigner::authorize_first_use_for_profile(signer_channel, pin, profile)
    }) {
        Ok((signer, identity)) => (Arc::new(signer), identity),
        Err(error) => {
            channel.close();
            return Err(map_card_error(error));
        }
    };
    let signer_for_close = Arc::clone(&signer);
    let signer: Arc<dyn Signer> = signer;
    Ok((
        CardAuthorization::new(signer, channel, move || {
            signer_for_close.end_session();
        }),
        identity.authentikey(),
    ))
}

/// Before the PIN, a locked authorization checks only the handshake signature
/// against the locked Authentikey, so a signature failure there means the
/// presented card is not the locked one.
pub(crate) fn map_locked_authorization_error(error: SatochipError) -> SessionError {
    match error {
        SatochipError::InvalidSignature => SessionError::InvalidCardIdentity,
        other => map_card_error(other),
    }
}

pub(crate) fn map_card_error(error: SatochipError) -> SessionError {
    match error {
        SatochipError::InvalidPinLength => SessionError::InvalidPin,
        SatochipError::AppletUnavailable => SessionError::CardAppletUnavailable,
        SatochipError::InvalidAuthentikey | SatochipError::IdentityMismatch => {
            SessionError::InvalidCardIdentity
        }
        SatochipError::Uninitialized | SatochipError::SetupIncomplete => {
            SessionError::CardUninitialized
        }
        // The backend keeps its own `ProfileMismatch` name; the FFI reports the user-visible
        // condition, a card version that differs from the one selected.
        SatochipError::ProfileMismatch => SessionError::CardVersionMismatch,
        SatochipError::NfcDisabled => SessionError::CardNfcDisabled,
        SatochipError::UnsupportedApplet
        | SatochipError::UnsupportedProtocol
        | SatochipError::SecureChannelNotRequired => SessionError::CardUnsupportedVersion,
        SatochipError::TwoFactorEnabled => SessionError::CardTwoFactorEnabled,
        SatochipError::WrongPin => SessionError::CardPinRejected,
        SatochipError::PinBlocked => SessionError::CardPinBlocked,
        SatochipError::AuthorizationRequired => SessionError::CardAuthorizationRequired,
        SatochipError::Channel(
            ChannelError::NotConnected
            | ChannelError::Disconnected
            | ChannelError::Timeout
            | ChannelError::Transport,
        ) => SessionError::CardChannelFailed,
        SatochipError::DerivedKeyExpired
        | SatochipError::DeprecatedCommand
        | SatochipError::InvalidExtendedKey
        | SatochipError::InvalidSignature
        | SatochipError::PublicKeyMismatch
        | SatochipError::InvalidResponse
        | SatochipError::CardRejected(_)
        | SatochipError::Random
        | SatochipError::UnsupportedAlgorithm => SessionError::CardSecurityFailure,
        SatochipError::SessionEnded => SessionError::SessionEnded,
        _ => SessionError::CardAuthorizationFailed,
    }
}
