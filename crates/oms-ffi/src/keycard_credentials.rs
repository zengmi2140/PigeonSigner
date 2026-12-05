//! One-use Keycard PIN/PUK setup on a card the phone has registered.
//!
//! The PIN is entered twice and compared in Rust; the PUK is generated only after the
//! confirmation matches. INIT is sent at most once. A lost response is followed by a
//! read-only status check on a new connection, never by another write, and verifying
//! the PIN is a separate action the user must start.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};

use oms_signer_api::CardChannel as _;
use oms_signer_keycard::{
    CardPin, CardTrust, CredentialSetupStatus, KeycardError, PendingCredentials, TrustAnchors,
    verify_credential_setup, verify_pin_once,
};
use zeroize::Zeroize;

use crate::{CardChannelAdapter, SessionError};

/// Public result of a read-only credential status check.
#[derive(uniffi::Record)]
pub struct KeycardCredentialStatus {
    pub initialized: bool,
    pub pin_tries: u8,
    pub puk_tries: u8,
    pub keys_initialized: bool,
}

impl From<CredentialSetupStatus> for KeycardCredentialStatus {
    fn from(value: CredentialSetupStatus) -> Self {
        Self {
            initialized: value.initialized,
            pin_tries: value.pin_tries,
            puk_tries: value.puk_tries,
            keys_initialized: value.keys_initialized,
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Phase {
    Prepared,
    Confirmed,
    InFlight,
    Verifying,
    Attempted,
    Done,
}

struct Inner {
    pin: Option<CardPin>,
    credentials: Option<PendingCredentials>,
    trusted: Vec<[u8; 33]>,
    phase: Phase,
    status: Option<CredentialSetupStatus>,
    in_flight: Option<Arc<CardChannelAdapter>>,
}

#[derive(uniffi::Object)]
pub struct KeycardCredentialSetup {
    inner: Mutex<Inner>,
    attempted: AtomicBool,
    verify_attempted: AtomicBool,
}

#[uniffi::export]
impl KeycardCredentialSetup {
    /// `trusted_cards` are the registered identity keys; an empty list accepts nothing.
    #[uniffi::constructor]
    pub fn new(pin: Vec<u8>, trusted_cards: Vec<Vec<u8>>) -> Result<Arc<Self>, SessionError> {
        let mut pin = pin;
        let result = (|| {
            let pin = CardPin::new(&pin).map_err(map_error)?;
            let trusted = parse_trusted(trusted_cards)?;
            Ok(Arc::new(Self {
                inner: Mutex::new(Inner {
                    pin: Some(pin),
                    credentials: None,
                    trusted,
                    phase: Phase::Prepared,
                    status: None,
                    in_flight: None,
                }),
                attempted: AtomicBool::new(false),
                verify_attempted: AtomicBool::new(false),
            }))
        })();
        pin.zeroize();
        result
    }

    /// Compares the second PIN entry and only then draws the PUK.
    pub fn confirm(&self, confirmation: Vec<u8>) -> Result<(), SessionError> {
        let mut confirmation = confirmation;
        let result = (|| {
            let mut inner = self.lock();
            if inner.phase != Phase::Prepared {
                return Err(SessionError::InvalidState);
            }
            let pin = inner.pin.take().ok_or(SessionError::InvalidState)?;
            if !pin.matches(&confirmation) {
                inner.phase = Phase::Done;
                return Err(SessionError::PinMismatch);
            }
            let credentials = PendingCredentials::generate(pin).map_err(map_error)?;
            inner.credentials = Some(credentials);
            inner.phase = Phase::Confirmed;
            Ok(())
        })();
        confirmation.zeroize();
        result
    }

    /// Length of the generated PUK while credentials remain active; never exposes digits.
    pub fn puk_len(&self) -> Result<u32, SessionError> {
        let inner = self.lock();
        match &inner.credentials {
            Some(credentials) if inner.phase != Phase::Done => {
                Ok(credentials.puk().digits().len() as u32)
            }
            _ => Err(SessionError::InvalidState),
        }
    }

    /// Reads one numeric PUK digit (`0..=9`) for controlled display; the full PUK stays in Rust.
    pub fn puk_digit_at(&self, index: u32) -> Result<u8, SessionError> {
        let inner = self.lock();
        match &inner.credentials {
            Some(credentials) if inner.phase != Phase::Done => {
                let digit = credentials
                    .puk()
                    .digits()
                    .get(index as usize)
                    .copied()
                    .ok_or(SessionError::InvalidPosition)?;
                if digit.is_ascii_digit() {
                    Ok(digit - b'0')
                } else {
                    Err(SessionError::Internal)
                }
            }
            _ => Err(SessionError::InvalidState),
        }
    }

    pub fn attempted(&self) -> bool {
        self.attempted.load(Ordering::SeqCst)
    }

    /// Sends the single INIT. The caller must have shown the PUK and confirmed it is recorded.
    pub fn write(&self, channel: Arc<CardChannelAdapter>) -> Result<(), SessionError> {
        let (credentials, trusted) = {
            let mut inner = self.lock();
            if inner.phase != Phase::Confirmed {
                drop(inner);
                channel.close();
                return Err(SessionError::InvalidState);
            }
            let Some(credentials) = inner.credentials.take() else {
                inner.phase = Phase::Done;
                drop(inner);
                channel.close();
                return Err(SessionError::InvalidState);
            };
            let trusted = inner.trusted.clone();
            inner.phase = Phase::InFlight;
            inner.in_flight = Some(channel.clone());
            (credentials, trusted)
        };
        let anchors = TrustAnchors::default();
        let trust = CardTrust::new(&anchors, &trusted);
        let result = credentials.write_if(channel.clone(), &trust, || {
            let inner = self.lock();
            let active = inner.phase == Phase::InFlight
                && inner
                    .in_flight
                    .as_ref()
                    .is_some_and(|active| Arc::ptr_eq(active, &channel));
            if active {
                self.attempted.store(true, Ordering::SeqCst);
            }
            active
        });
        let active = {
            let mut inner = self.lock();
            let active = inner.phase == Phase::InFlight
                && inner
                    .in_flight
                    .as_ref()
                    .is_some_and(|active| Arc::ptr_eq(active, &channel));
            if active {
                inner.in_flight = None;
                inner.credentials = Some(credentials);
                inner.phase = if result.is_ok() || self.attempted.load(Ordering::SeqCst) {
                    Phase::Attempted
                } else {
                    Phase::Confirmed
                };
            }
            active
        };
        channel.close();
        if !active {
            return Err(SessionError::InvalidState);
        }
        result.map_err(map_error)
    }

    /// Read-only status on a new connection. Never sends a credential.
    pub fn verify_status(
        &self,
        channel: Arc<CardChannelAdapter>,
    ) -> Result<KeycardCredentialStatus, SessionError> {
        let trusted = {
            let inner = self.lock();
            let allowed = inner.phase == Phase::Attempted
                || (inner.phase == Phase::Done && self.attempted.load(Ordering::SeqCst));
            if !allowed {
                drop(inner);
                channel.close();
                return Err(SessionError::InvalidState);
            }
            inner.trusted.clone()
        };
        let anchors = TrustAnchors::default();
        let trust = CardTrust::new(&anchors, &trusted);
        let result = verify_credential_setup(channel.clone(), &trust);
        channel.close();
        let status = result.map_err(map_error)?;
        let mut inner = self.lock();
        if matches!(inner.phase, Phase::Attempted | Phase::Done) {
            inner.status = Some(status);
            if !status.initialized {
                inner.credentials = None;
                inner.phase = Phase::Done;
            }
        }
        Ok(status.into())
    }

    /// Arms verification with a fresh PIN after cancellation and a new read-only check.
    pub fn reenter_pin(&self, pin: Vec<u8>) -> Result<(), SessionError> {
        let mut pin = pin;
        let validated = CardPin::new(&pin).map_err(map_error);
        pin.zeroize();
        let pin = validated?;
        let mut inner = self.lock();
        if inner.phase != Phase::Done
            || !self.attempted.load(Ordering::SeqCst)
            || self.verify_attempted.load(Ordering::SeqCst)
            || !inner.status.is_some_and(|status| status.initialized)
            || inner.pin.is_some()
        {
            return Err(SessionError::InvalidState);
        }
        inner.pin = Some(pin);
        Ok(())
    }

    /// Sends the PIN once, only after a status check reported a PIN. Never retries.
    pub fn verify_pin(&self, channel: Arc<CardChannelAdapter>) -> Result<(), SessionError> {
        if self.verify_attempted.swap(true, Ordering::SeqCst) {
            channel.close();
            return Err(SessionError::InvalidState);
        }
        let (credentials, reentered, trusted) = {
            let mut inner = self.lock();
            if !matches!(inner.phase, Phase::Attempted | Phase::Done)
                || !inner.status.is_some_and(|status| status.initialized)
            {
                drop(inner);
                channel.close();
                return Err(SessionError::InvalidState);
            }
            let credentials = inner.credentials.take();
            let reentered = inner.pin.take();
            if credentials.is_none() && reentered.is_none() {
                inner.phase = Phase::Done;
                drop(inner);
                channel.close();
                return Err(SessionError::InvalidState);
            }
            let trusted = inner.trusted.clone();
            inner.phase = Phase::Verifying;
            inner.in_flight = Some(channel.clone());
            (credentials, reentered, trusted)
        };
        let anchors = TrustAnchors::default();
        let trust = CardTrust::new(&anchors, &trusted);
        let pin = credentials
            .as_ref()
            .map(PendingCredentials::pin)
            .or(reentered.as_ref());
        let result = match pin {
            Some(pin) => verify_pin_once(channel.clone(), &trust, pin).map_err(map_error),
            None => Err(SessionError::InvalidState),
        };
        channel.close();
        let active = {
            let mut inner = self.lock();
            let active = inner.phase == Phase::Verifying
                && inner
                    .in_flight
                    .as_ref()
                    .is_some_and(|active| Arc::ptr_eq(active, &channel));
            if active {
                inner.in_flight = None;
                if let Some(credentials) = credentials {
                    if settle_verification(&mut inner, credentials, &result) {
                        self.verify_attempted.store(false, Ordering::SeqCst);
                    }
                } else {
                    inner.phase = Phase::Done;
                }
            }
            active
        };
        if !active {
            return Err(SessionError::InvalidState);
        }
        result
    }

    pub fn cancel(&self) {
        let in_flight = {
            let mut inner = self.lock();
            inner.phase = Phase::Done;
            inner.pin = None;
            inner.credentials = None;
            inner.status = None;
            inner.in_flight.take()
        };
        if let Some(channel) = in_flight {
            channel.close();
        }
    }
}

impl KeycardCredentialSetup {
    fn lock(&self) -> MutexGuard<'_, Inner> {
        self.inner
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}

impl Drop for KeycardCredentialSetup {
    fn drop(&mut self) {
        self.cancel();
    }
}

// Keep the grouped PIN/PUK only when card identity or initialization was rejected
// before a PIN could be sent. Every other result may have consumed an attempt.
fn settle_verification(
    inner: &mut Inner,
    credentials: PendingCredentials,
    result: &Result<(), SessionError>,
) -> bool {
    let retain = matches!(
        result,
        Err(SessionError::InvalidCardIdentity | SessionError::CardUninitialized)
    );
    if retain {
        inner.credentials = Some(credentials);
        inner.phase = Phase::Attempted;
    } else {
        inner.credentials = None;
        inner.phase = Phase::Done;
    }
    retain
}

fn parse_trusted(cards: Vec<Vec<u8>>) -> Result<Vec<[u8; 33]>, SessionError> {
    if cards.is_empty() {
        return Err(SessionError::InvalidCardIdentity);
    }
    cards
        .into_iter()
        .map(|key| <[u8; 33]>::try_from(key).map_err(|_| SessionError::InvalidCardIdentity))
        .collect()
}

fn map_error(error: KeycardError) -> SessionError {
    match error {
        KeycardError::Channel(_) => SessionError::CardChannelFailed,
        KeycardError::IdentityMismatch
        | KeycardError::InvalidCertificate
        | KeycardError::UntrustedCard => SessionError::InvalidCardIdentity,
        KeycardError::AlreadyInitialized => SessionError::CardAlreadyInitialized,
        KeycardError::NotInitialized => SessionError::CardUninitialized,
        KeycardError::InvalidPin => SessionError::InvalidPin,
        KeycardError::WrongPin { remaining } => SessionError::CardWrongPin { remaining },
        KeycardError::PinBlocked => SessionError::CardPinBlocked,
        KeycardError::SessionEnded => SessionError::SessionEnded,
        KeycardError::AppletUnavailable => SessionError::CardAppletUnavailable,
        KeycardError::UnsupportedVersion(_) | KeycardError::SecureChannelUnavailable => {
            SessionError::CardUnsupportedVersion
        }
        _ => SessionError::CardSecurityFailure,
    }
}

#[cfg(test)]
mod tests {
    use super::{Inner, KeycardCredentialSetup, Phase, settle_verification};
    use crate::{CardChannel, CardChannelAdapter, CardChannelError, SessionError};
    use oms_signer_keycard::{CardPin, CredentialSetupStatus, PendingCredentials};
    use serde_json::Value;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::{Arc, Mutex};

    fn decode_hex(value: &str) -> Vec<u8> {
        value
            .as_bytes()
            .as_chunks::<2>()
            .0
            .iter()
            .map(|pair| {
                let digit = |byte| match byte {
                    b'0'..=b'9' => byte - b'0',
                    b'a'..=b'f' => byte - b'a' + 10,
                    _ => panic!("invalid hex"),
                };
                (digit(pair[0]) << 4) | digit(pair[1])
            })
            .collect()
    }

    fn select_vectors() -> Value {
        serde_json::from_str(include_str!(
            "../../../test-vectors/keycard/select-vectors.json"
        ))
        .expect("select vectors")
    }

    fn setup_for_verification(trusted: Vec<u8>) -> Arc<KeycardCredentialSetup> {
        let setup = KeycardCredentialSetup::new(b"123456".to_vec(), vec![trusted]).unwrap();
        setup.confirm(b"123456".to_vec()).unwrap();
        {
            let mut inner = setup.inner.lock().unwrap();
            inner.phase = Phase::Attempted;
            inner.status = Some(CredentialSetupStatus {
                initialized: true,
                pin_tries: 3,
                puk_tries: 5,
                keys_initialized: false,
            });
        }
        setup.attempted.store(true, Ordering::SeqCst);
        setup
    }

    fn pending_credentials() -> PendingCredentials {
        PendingCredentials::generate(CardPin::new(b"123456").unwrap()).unwrap()
    }

    fn empty_inner() -> Inner {
        Inner {
            pin: None,
            credentials: None,
            trusted: Vec::new(),
            phase: Phase::Verifying,
            status: None,
            in_flight: None,
        }
    }

    struct SelectThenFail {
        response: Vec<u8>,
        instructions: Mutex<Vec<u8>>,
        closed: AtomicBool,
    }

    impl SelectThenFail {
        fn new(response: Vec<u8>) -> Arc<Self> {
            Arc::new(Self {
                response,
                instructions: Mutex::new(Vec::new()),
                closed: AtomicBool::new(false),
            })
        }

        fn adapter(self: &Arc<Self>) -> Arc<CardChannelAdapter> {
            CardChannelAdapter::new(Box::new(Arc::clone(self)))
        }
    }

    impl CardChannel for Arc<SelectThenFail> {
        fn transmit(&self, apdu: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
            self.instructions.lock().unwrap().push(apdu[1]);
            if apdu[1] == 0xa4 {
                Ok(self.response.clone())
            } else {
                Err(CardChannelError::Transport)
            }
        }

        fn is_connected(&self) -> bool {
            !self.closed.load(Ordering::SeqCst)
        }

        fn set_timeout(&self, _: u32) -> Result<(), CardChannelError> {
            Ok(())
        }

        fn close(&self) {
            self.closed.store(true, Ordering::SeqCst);
        }
    }

    #[test]
    fn a_pre_pin_identity_refusal_retains_credentials() {
        let vectors = select_vectors();
        let response = decode_hex(
            vectors["responses"]["initialized_applet_4_0_1"]["response"]
                .as_str()
                .unwrap(),
        );
        let wrong_identity = decode_hex(
            vectors["certificates"]["synthetic_issuer"]["identity_public_key"]
                .as_str()
                .unwrap(),
        );
        let setup = setup_for_verification(wrong_identity);
        let card = SelectThenFail::new(response);

        assert!(matches!(
            setup.verify_pin(card.adapter()),
            Err(SessionError::InvalidCardIdentity)
        ));
        assert_eq!(card.instructions.lock().unwrap().as_slice(), &[0xa4]);
        assert_eq!(setup.puk_len(), Ok(12));
        assert!(!setup.verify_attempted.load(Ordering::SeqCst));
        assert!(setup.inner.lock().unwrap().credentials.is_some());
    }

    #[test]
    fn consumed_or_uncertain_verification_drops_the_grouped_credentials() {
        let results = [
            Ok(()),
            Err(SessionError::CardWrongPin { remaining: 2 }),
            Err(SessionError::CardPinBlocked),
            Err(SessionError::CardChannelFailed),
        ];
        for result in results {
            let mut inner = empty_inner();
            let credentials = pending_credentials();
            assert!(!settle_verification(&mut inner, credentials, &result));
            assert!(inner.credentials.is_none());
            assert!(matches!(inner.phase, Phase::Done));
        }
    }

    #[test]
    fn recovery_can_accept_a_new_pin_only_after_status_and_before_any_verification() {
        let setup = setup_for_verification(vec![2; 33]);
        let status = setup.inner.lock().unwrap().status;
        setup.cancel();
        assert!(setup.puk_len().is_err());
        assert_eq!(
            setup.reenter_pin(b"135790".to_vec()),
            Err(SessionError::InvalidState)
        );
        // The next authenticated status check restores only the public status.
        setup.inner.lock().unwrap().status = status;
        assert_eq!(setup.reenter_pin(b"135790".to_vec()), Ok(()));
        assert!(setup.inner.lock().unwrap().credentials.is_none());
        setup.cancel();
        assert!(setup.inner.lock().unwrap().pin.is_none());
        setup.inner.lock().unwrap().status = status;
        setup.verify_attempted.store(true, Ordering::SeqCst);
        assert_eq!(
            setup.reenter_pin(b"135790".to_vec()),
            Err(SessionError::InvalidState)
        );
    }

    #[test]
    fn only_definite_pre_pin_refusals_retain_the_grouped_credentials() {
        for result in [
            Err(SessionError::InvalidCardIdentity),
            Err(SessionError::CardUninitialized),
        ] {
            let mut inner = empty_inner();
            let credentials = pending_credentials();
            assert!(settle_verification(&mut inner, credentials, &result));
            assert!(inner.credentials.is_some());
            assert!(matches!(inner.phase, Phase::Attempted));
        }
    }
}
