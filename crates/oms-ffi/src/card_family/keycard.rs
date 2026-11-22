//! Keycard identity-first authorization. The first connection never carries a PIN.

use super::CardIdentity;
use crate::backend::CardAuthorization;
use crate::secret::SessionPin;
use crate::{
    AccountType, CardChannelAdapter, CardModelInfo, CardTapAuthorization, PendingCardPin,
    SessionError,
};
use oms_signer_api::CardChannel;
use oms_signer_keycard::{
    AuthorizedSession, CARD_PIN_LEN, CardIssuer, CardPin, CardTrust, KeycardError, KeycardSigner,
    SecureChannel, TrustAnchors, identify,
};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

const PROBE_LIFETIME: Duration = Duration::from_secs(120);

/// Encode a public identity key as a single-frame backup.
#[uniffi::export]
pub fn keycard_identity_backup(key: Vec<u8>) -> Result<String, SessionError> {
    oms_signer_keycard::encode_identity_backup(&key).map_err(|_| SessionError::InvalidCardIdentity)
}

/// Parse and validate a public identity backup before attempting card discovery.
#[uniffi::export]
pub fn parse_keycard_identity_backup(text: String) -> Result<Vec<u8>, SessionError> {
    oms_signer_keycard::parse_identity_backup(&text)
        .map(|key| key.to_vec())
        .map_err(|_| SessionError::InvalidCardIdentity)
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum KeycardIdentityStatus {
    Registered,
    TestCertificate,
    UnknownIssuer,
    Mismatch,
}

impl KeycardIdentityStatus {
    fn is_unknown(self) -> bool {
        matches!(self, Self::TestCertificate | Self::UnknownIssuer)
    }

    pub(super) fn classify(
        issuer: CardIssuer,
        key: &[u8; 33],
        expected: Option<[u8; 33]>,
        registered: &[[u8; 33]],
    ) -> Self {
        if let Some(expected) = expected {
            return if expected == *key {
                Self::Registered
            } else {
                Self::Mismatch
            };
        }
        if registered.contains(key) {
            return Self::Registered;
        }
        // Production CA auto-trust is intentionally disabled (SEC-08):
        // non-test unregistered cards all follow UnknownIssuer risk confirmation.
        match issuer {
            CardIssuer::Test => Self::TestCertificate,
            CardIssuer::Production | CardIssuer::Other => Self::UnknownIssuer,
        }
    }
}

enum ProbeState {
    Unconfirmed([u8; 33]),
    Confirmed([u8; 33]),
    InFlight(Arc<CardChannelAdapter>),
    Done,
}

#[derive(uniffi::Object)]
pub struct KeycardIdentityProbe {
    status: KeycardIdentityStatus,
    issuer_status: KeycardIdentityStatus,
    identity_key: [u8; 33],
    deadline: Instant,
    state: Mutex<ProbeState>,
}

#[uniffi::export]
impl KeycardIdentityProbe {
    /// Expected identity must come from the previously selected registration, never this tap.
    #[uniffi::constructor]
    pub fn probe(
        channel: Arc<CardChannelAdapter>,
        expected_identity: Option<Vec<u8>>,
    ) -> Result<Arc<Self>, SessionError> {
        let expected = match expected_identity.map(<[u8; 33]>::try_from).transpose() {
            Ok(expected) => expected,
            Err(_) => {
                channel.close();
                return Err(SessionError::InvalidCardIdentity);
            }
        };
        Self::probe_with(channel, expected, &[])
    }

    /// Every key must come from the on-device registry, never this tap. A match is `Registered`;
    /// otherwise the issuer class is reported so an unregistered card still needs the per-use
    /// risk confirmation.
    #[uniffi::constructor]
    pub fn probe_against_registry(
        channel: Arc<CardChannelAdapter>,
        registered: Vec<Vec<u8>>,
    ) -> Result<Arc<Self>, SessionError> {
        let registered = match registered
            .iter()
            .map(|key| {
                let key = <[u8; 33]>::try_from(key.as_slice())
                    .map_err(|_| SessionError::InvalidCardIdentity)?;
                oms_signer_keycard::encode_identity_backup(&key)
                    .map_err(|_| SessionError::InvalidCardIdentity)?;
                Ok(key)
            })
            .collect::<Result<Vec<_>, _>>()
        {
            Ok(registered) => registered,
            Err(error) => {
                channel.close();
                return Err(error);
            }
        };
        Self::probe_with(channel, None, &registered)
    }

    pub fn status(&self) -> KeycardIdentityStatus {
        self.status
    }

    /// The issuer classification does not itself grant trust.
    pub fn issuer_status(&self) -> KeycardIdentityStatus {
        self.issuer_status
    }

    /// Public identity obtained from the successfully verified first handshake.
    pub fn identity_public_key(&self) -> Vec<u8> {
        self.identity_key.to_vec()
    }

    pub fn is_confirmed(&self) -> bool {
        Instant::now() < self.deadline && matches!(*self.lock(), ProbeState::Confirmed(_))
    }

    pub fn confirm(&self) -> Result<(), SessionError> {
        self.confirm_status(self.status == KeycardIdentityStatus::Registered)
    }

    pub fn can_confirm_unknown_risk(&self) -> bool {
        self.status.is_unknown()
            && Instant::now() < self.deadline
            && matches!(*self.lock(), ProbeState::Unconfirmed(_))
    }

    pub fn confirm_unknown_risk(&self) -> Result<(), SessionError> {
        self.confirm_status(self.status.is_unknown())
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
                let unknown = self.status.is_unknown();
                let verified = recheck_identity(&key, unknown, channel.clone())?;
                if !matches!(*self.lock(), ProbeState::InFlight(_))
                    || Instant::now() >= self.deadline
                {
                    return Err(SessionError::InvalidState);
                }
                let pin = pin.take()?;
                let authorization = unlock(verified, channel.clone(), &pin)?;
                Ok(CardTapAuthorization::verified(
                    authorization,
                    CardIdentity::Keycard4 { key, unknown },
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
            channel.close();
        }
        result
    }

    pub fn cancel(&self) {
        let state = std::mem::replace(&mut *self.lock(), ProbeState::Done);
        if let ProbeState::InFlight(channel) = state {
            channel.close();
        }
    }
}

impl KeycardIdentityProbe {
    pub(crate) fn parse_registered_keys(
        registered: &[Vec<u8>],
    ) -> Result<Vec<[u8; 33]>, SessionError> {
        registered
            .iter()
            .map(|key| {
                let key = <[u8; 33]>::try_from(key.as_slice())
                    .map_err(|_| SessionError::InvalidCardIdentity)?;
                oms_signer_keycard::encode_identity_backup(&key)
                    .map_err(|_| SessionError::InvalidCardIdentity)?;
                Ok(key)
            })
            .collect()
    }

    pub(crate) fn from_verified_identification(
        identification: &oms_signer_keycard::Identification,
        registered: &[[u8; 33]],
        authorizable: bool,
    ) -> Self {
        let key = *identification.identity().identity_public_key();
        let has_wallet = identification.application().initialized()
            && identification.application().key_uid().is_some();
        let status = KeycardIdentityStatus::classify(
            identification.identity().issuer(),
            &key,
            None,
            registered,
        );
        let mut probe = Self::verified(
            status,
            key,
            Instant::now() + PROBE_LIFETIME,
            authorizable && has_wallet,
        );
        if !authorizable || !has_wallet {
            *probe.lock() = ProbeState::Done;
        }
        probe.issuer_status =
            KeycardIdentityStatus::classify(identification.identity().issuer(), &key, None, &[]);
        probe
    }

    fn probe_with(
        channel: Arc<CardChannelAdapter>,
        expected: Option<[u8; 33]>,
        registered: &[[u8; 33]],
    ) -> Result<Arc<Self>, SessionError> {
        let result = (|| {
            let anchors = TrustAnchors::test_cards_only();
            let identification = identify(channel.as_ref(), &anchors).map_err(map_error)?;
            drop(SecureChannel::open(channel.clone(), &identification).map_err(map_error)?);
            let key = *identification.identity().identity_public_key();
            let has_wallet = identification.application().initialized()
                && identification.application().key_uid().is_some();
            let status = KeycardIdentityStatus::classify(
                identification.identity().issuer(),
                &key,
                expected,
                registered,
            );
            let mut probe =
                Self::verified(status, key, Instant::now() + PROBE_LIFETIME, has_wallet);
            probe.issuer_status = KeycardIdentityStatus::classify(
                identification.identity().issuer(),
                &key,
                None,
                &[],
            );
            Ok(Arc::new(probe))
        })();
        channel.close();
        result
    }

    pub(super) fn verified(
        status: KeycardIdentityStatus,
        key: [u8; 33],
        deadline: Instant,
        has_wallet: bool,
    ) -> Self {
        Self {
            status,
            issuer_status: status,
            identity_key: key,
            deadline,
            state: Mutex::new(
                if status == KeycardIdentityStatus::Registered
                    || (status.is_unknown() && has_wallet)
                {
                    ProbeState::Unconfirmed(key)
                } else {
                    ProbeState::Done
                },
            ),
        }
    }

    fn lock(&self) -> MutexGuard<'_, ProbeState> {
        self.state
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }
}

pub(super) fn check_pin(pin: &[u8]) -> Result<(), SessionError> {
    if pin.len() == CARD_PIN_LEN && pin.iter().all(u8::is_ascii_digit) {
        Ok(())
    } else {
        Err(SessionError::InvalidPin)
    }
}

pub(super) fn model_info() -> CardModelInfo {
    let mut account_types = vec![
        AccountType::P2pkh,
        AccountType::P2shP2wpkh,
        AccountType::P2wpkh,
    ];
    // The backend signs BIP86, but Android's entry stays closed in the product build;
    // only the dedicated acceptance build compiles it in (docs/04 section 8.6).
    if cfg!(feature = "keycard-bip86-acceptance") {
        account_types.push(AccountType::P2tr);
    }
    account_types.push(AccountType::P2wsh);
    CardModelInfo {
        pin_min_length: CARD_PIN_LEN as u8,
        pin_max_length: CARD_PIN_LEN as u8,
        account_types,
        pin_before_identity: false,
    }
}

pub(super) fn authorize_locked(
    key: &[u8; 33],
    unknown: bool,
    channel: Arc<CardChannelAdapter>,
    pin: &SessionPin,
) -> Result<Arc<CardAuthorization>, SessionError> {
    let verified = recheck_identity(key, unknown, channel.clone())?;
    unlock(verified, channel, pin)
}

fn recheck_identity(
    key: &[u8; 33],
    _unknown: bool,
    channel: Arc<CardChannelAdapter>,
) -> Result<AuthorizedSession, SessionError> {
    // The production candidate is deliberately excluded from authorization.
    let anchors = TrustAnchors::test_cards_only();
    let trust = CardTrust::new(&anchors, std::slice::from_ref(key));
    let verified = oms_signer_keycard::authorize_locked(channel.clone(), &trust, Some(key))
        .map_err(map_error)?;
    let info = verified.identification().application();
    if !info.initialized() || info.key_uid().is_none() {
        channel.close();
        return Err(SessionError::CardUninitialized);
    }
    Ok(verified)
}

fn unlock(
    verified: AuthorizedSession,
    channel: Arc<CardChannelAdapter>,
    pin: &SessionPin,
) -> Result<Arc<CardAuthorization>, SessionError> {
    let pin = CardPin::new(&pin.one_use_copy()).map_err(map_error)?;
    let signer = Arc::new(KeycardSigner::unlock(verified, &pin).map_err(map_error)?);
    Ok(CardAuthorization::new(signer.clone(), channel, move || {
        signer.end_session()
    }))
}

pub(crate) fn map_error(error: KeycardError) -> SessionError {
    match error {
        KeycardError::AppletUnavailable => SessionError::CardAppletUnavailable,
        KeycardError::UnsupportedVersion(_) | KeycardError::SecureChannelUnavailable => {
            SessionError::CardUnsupportedVersion
        }
        KeycardError::UntrustedCard | KeycardError::IdentityMismatch => {
            SessionError::InvalidCardIdentity
        }
        KeycardError::InvalidPin => SessionError::InvalidPin,
        KeycardError::WrongPin { .. } => SessionError::CardPinRejected,
        KeycardError::PinBlocked => SessionError::CardPinBlocked,
        KeycardError::Channel(_) => SessionError::CardChannelFailed,
        KeycardError::SessionEnded => SessionError::SessionEnded,
        _ => SessionError::CardSecurityFailure,
    }
}
