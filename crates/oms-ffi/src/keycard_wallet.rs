//! One-use Keycard wallet installation from the existing seed flows.
//!
//! The mnemonic, backup re-entry, import and passphrase steps stay in the initialization
//! flow that already produces a `CardInitMaterial`. This object takes that material's seed
//! once, sends it as the single LOAD KEY on a card that proved the registered identity and
//! accepted the PIN, and keeps only the public expectation for a read-only check after a
//! lost result. A write attempt never repeats; a failed tap before the seed leaves the
//! material in place so the same PIN can be used with the right card.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};

use oms_card_provisioning::ExternalEntropy;
use oms_signer_api::CardChannel as _;
use oms_signer_keycard::{
    BIP39_SEED_LEN, CardPin, CardTrust, ExpectedWalletAccount, KeycardError, PendingWallet,
    TrustAnchors, WalletSetupStatus, authorize, verify_wallet,
};
use zeroize::{Zeroize, Zeroizing};

use crate::{CardChannelAdapter, CardEntropyHandle, CardInitError, CardInitMaterial};

/// What the card reported about its wallet.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct KeycardWalletStatus {
    pub has_wallet: bool,
}

impl From<WalletSetupStatus> for KeycardWalletStatus {
    fn from(value: WalletSetupStatus) -> Self {
        Self {
            has_wallet: value.has_wallet,
        }
    }
}

/// The card-side wallet operations. Production uses the Keycard backend; the seam keeps
/// the FFI's one-attempt and seed-lifecycle rules testable without a card.
pub(crate) trait WalletCard: Send + Sync {
    /// Sends the seed at most once, invoking the caller's gate immediately before it.
    fn write(
        &self,
        channel: Arc<CardChannelAdapter>,
        pin: &CardPin,
        before_send: &mut dyn FnMut() -> bool,
    ) -> Result<WalletSetupStatus, KeycardError>;

    /// Read-only account check on a new connection; never sends the seed.
    fn verify(
        &self,
        channel: Arc<CardChannelAdapter>,
        pin: &CardPin,
    ) -> Result<WalletSetupStatus, KeycardError>;
}

struct KeycardWallet {
    /// Taken by the one write attempt and put back only when no seed byte was sent.
    wallet: Mutex<Option<PendingWallet>>,
    expected: ExpectedWalletAccount,
    trusted: [u8; 33],
}

impl WalletCard for KeycardWallet {
    fn write(
        &self,
        channel: Arc<CardChannelAdapter>,
        pin: &CardPin,
        before_send: &mut dyn FnMut() -> bool,
    ) -> Result<WalletSetupStatus, KeycardError> {
        let wallet = self
            .wallet
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .take()
            .ok_or(KeycardError::SessionEnded)?;
        let anchors = TrustAnchors::default();
        let trust = CardTrust::new(&anchors, std::slice::from_ref(&self.trusted));
        let mut sent = false;
        let result = wallet.write_if(channel, &trust, pin, || {
            sent = before_send();
            sent
        });
        if !sent {
            *self
                .wallet
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner()) = Some(wallet);
        }
        result
    }

    fn verify(
        &self,
        channel: Arc<CardChannelAdapter>,
        pin: &CardPin,
    ) -> Result<WalletSetupStatus, KeycardError> {
        let anchors = TrustAnchors::default();
        let trust = CardTrust::new(&anchors, std::slice::from_ref(&self.trusted));
        verify_wallet(channel, &trust, pin, &self.expected)
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Phase {
    Ready,
    InFlight,
    Attempted,
    Done,
}

struct Inner {
    card: Option<Arc<dyn WalletCard>>,
    pin: Option<Zeroizing<Vec<u8>>>,
    phase: Phase,
    in_flight: Option<Arc<CardChannelAdapter>>,
}

/// One Keycard wallet write. The PIN is retained only for this setup session so the same
/// card can be re-presented for the read-only check after an unknown result.
#[derive(uniffi::Object)]
pub struct KeycardWalletSetup {
    inner: Mutex<Inner>,
    attempted: AtomicBool,
}

pub(crate) type WalletFactory = dyn Fn(
    Box<Zeroizing<[u8; BIP39_SEED_LEN]>>,
    ExpectedWalletAccount,
    [u8; 33],
) -> Arc<dyn WalletCard>;

#[uniffi::export]
impl KeycardWalletSetup {
    /// `trusted` is the registered identity key of the selected card; it is the only
    /// identity this setup will ever authorize.
    #[uniffi::constructor]
    pub fn new(
        material: Arc<CardInitMaterial>,
        pin: Vec<u8>,
        trusted: Vec<u8>,
    ) -> Result<Arc<Self>, CardInitError> {
        Self::new_with(&material, pin, trusted, &|seed, expected, trusted| {
            Arc::new(KeycardWallet {
                wallet: Mutex::new(Some(PendingWallet::new(seed, expected.clone()))),
                expected,
                trusted,
            })
        })
    }

    pub fn attempted(&self) -> bool {
        self.attempted.load(Ordering::SeqCst)
    }

    /// Replaces the PIN after a refusal that sent no seed byte. Only before the one write;
    /// a refused PIN is never reused, so the user must enter it again.
    pub fn retry(&self, pin: Vec<u8>) -> Result<(), CardInitError> {
        let mut pin = pin;
        let result = (|| {
            let card_pin = CardPin::new(&pin).map_err(map_error)?;
            drop(card_pin);
            let mut inner = self.lock();
            if inner.phase != Phase::Ready || inner.card.is_none() || inner.pin.is_some() {
                return Err(CardInitError::InvalidState);
            }
            inner.pin = Some(Zeroizing::new(pin.clone()));
            Ok(())
        })();
        pin.zeroize();
        result
    }

    /// Sends the single LOAD KEY and reads the account back on the same channel.
    pub fn write(
        &self,
        channel: Arc<CardChannelAdapter>,
    ) -> Result<KeycardWalletStatus, CardInitError> {
        let (card, pin) = {
            let mut inner = self.lock();
            if inner.phase != Phase::Ready {
                drop(inner);
                channel.close();
                return Err(CardInitError::InvalidState);
            }
            let Some(card) = inner.card.clone() else {
                inner.phase = Phase::Done;
                drop(inner);
                channel.close();
                return Err(CardInitError::InvalidState);
            };
            let Some(pin) = inner.pin.take() else {
                drop(inner);
                channel.close();
                return Err(CardInitError::InvalidState);
            };
            inner.phase = Phase::InFlight;
            inner.in_flight = Some(channel.clone());
            (card, pin)
        };
        let card_pin = CardPin::new(&pin);
        let result = match &card_pin {
            Ok(card_pin) => card.write(channel.clone(), card_pin, &mut || {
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
            }),
            Err(error) => Err(*error),
        };
        let attempted = self.attempted.load(Ordering::SeqCst);
        let active = {
            let mut inner = self.lock();
            let active = inner.phase == Phase::InFlight
                && inner
                    .in_flight
                    .as_ref()
                    .is_some_and(|active| Arc::ptr_eq(active, &channel));
            if active {
                inner.in_flight = None;
                match (result.as_ref().err().copied(), attempted) {
                    // A completed readback already proves the wallet; the PIN is not kept.
                    (None, _) => {
                        inner.pin = None;
                        inner.card = None;
                        inner.phase = Phase::Done;
                    }
                    // Only a transport interruption after LOAD KEY may be resolved by a
                    // new read-only authorization, which needs the already verified PIN.
                    (Some(KeycardError::Channel(_)), true) => {
                        inner.pin = Some(pin);
                        inner.phase = Phase::Attempted;
                    }
                    // A retryable PIN refusal clears the rejected bytes but keeps the
                    // pre-write wallet so the user can enter a different PIN.
                    (Some(KeycardError::WrongPin { remaining }), false) if remaining > 0 => {
                        inner.pin = None;
                        inner.phase = Phase::Ready;
                    }
                    (Some(KeycardError::InvalidPin), false) => {
                        inner.pin = None;
                        inner.phase = Phase::Ready;
                    }
                    // A different card or a transport failure before LOAD KEY is safe to
                    // retry with the same PIN and pending seed.
                    (
                        Some(
                            KeycardError::Channel(_)
                            | KeycardError::IdentityMismatch
                            | KeycardError::InvalidCertificate
                            | KeycardError::UntrustedCard,
                        ),
                        false,
                    ) => {
                        inner.pin = Some(pin);
                        inner.phase = Phase::Ready;
                    }
                    // Readback mismatch and every other terminal failure end the setup.
                    (Some(_), _) => {
                        inner.pin = None;
                        inner.card = None;
                        inner.phase = Phase::Done;
                    }
                }
            }
            active
        };
        channel.close();
        if !active {
            return Err(CardInitError::InvalidState);
        }
        result.map(Into::into).map_err(map_error)
    }

    /// Read-only check on a new connection after a write attempt whose result is unknown.
    /// Never sends LOAD KEY; a transport failure leaves the check available again.
    pub fn verify(
        &self,
        channel: Arc<CardChannelAdapter>,
    ) -> Result<KeycardWalletStatus, CardInitError> {
        let (card, pin) = {
            let mut inner = self.lock();
            if inner.phase != Phase::Attempted {
                drop(inner);
                channel.close();
                return Err(CardInitError::InvalidState);
            }
            let (Some(card), Some(pin)) = (inner.card.clone(), inner.pin.take()) else {
                inner.phase = Phase::Done;
                drop(inner);
                channel.close();
                return Err(CardInitError::InvalidState);
            };
            inner.phase = Phase::InFlight;
            inner.in_flight = Some(channel.clone());
            (card, pin)
        };
        let card_pin = CardPin::new(&pin);
        let result = match &card_pin {
            Ok(card_pin) => card.verify(channel.clone(), card_pin),
            Err(error) => Err(*error),
        };
        let active = {
            let mut inner = self.lock();
            let active = inner.phase == Phase::InFlight
                && inner
                    .in_flight
                    .as_ref()
                    .is_some_and(|active| Arc::ptr_eq(active, &channel));
            if active {
                inner.in_flight = None;
                match &result {
                    // A transport failure consumed nothing; the user may present the card again.
                    Err(KeycardError::Channel(_)) => {
                        inner.pin = Some(pin);
                        inner.phase = Phase::Attempted;
                    }
                    _ => {
                        inner.pin = None;
                        inner.card = None;
                        inner.phase = Phase::Done;
                    }
                }
            }
            active
        };
        channel.close();
        if !active {
            return Err(CardInitError::InvalidState);
        }
        result.map(Into::into).map_err(map_error)
    }

    pub fn cancel(&self) {
        let in_flight = {
            let mut inner = self.lock();
            inner.phase = Phase::Done;
            inner.pin = None;
            inner.card = None;
            inner.in_flight.take()
        };
        if let Some(channel) = in_flight {
            channel.close();
        }
    }
}

impl KeycardWalletSetup {
    pub(crate) fn new_with(
        material: &Arc<CardInitMaterial>,
        pin: Vec<u8>,
        trusted: Vec<u8>,
        factory: &WalletFactory,
    ) -> Result<Arc<Self>, CardInitError> {
        let mut pin = pin;
        let result = (|| {
            let card_pin = CardPin::new(&pin).map_err(map_error)?;
            drop(card_pin);
            let trusted =
                <[u8; 33]>::try_from(trusted).map_err(|_| CardInitError::InvalidCardIdentity)?;
            let seed = material
                .seed
                .lock()
                .map_err(|_| CardInitError::Internal)?
                .take()
                .ok_or(CardInitError::InvalidState)?;
            let fingerprint = material
                .account
                .master_fingerprint
                .as_slice()
                .try_into()
                .map_err(|_| CardInitError::Internal)?;
            let expected = ExpectedWalletAccount {
                identity_public_key: trusted,
                path: material.expected.path.clone(),
                master_fingerprint: fingerprint,
                account_xpub: material.expected.account_xpub,
                child_0_0_public_key: material.expected.child_0_0_public_key,
            };
            Ok(Arc::new(Self {
                inner: Mutex::new(Inner {
                    card: Some(factory(seed, expected, trusted)),
                    pin: Some(Zeroizing::new(pin.clone())),
                    phase: Phase::Ready,
                    in_flight: None,
                }),
                attempted: AtomicBool::new(false),
            }))
        })();
        pin.zeroize();
        result
    }

    fn lock(&self) -> MutexGuard<'_, Inner> {
        self.inner
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}

impl Drop for KeycardWalletSetup {
    fn drop(&mut self) {
        self.cancel();
    }
}

/// Reads the card's 32-byte `GET CHALLENGE` answer for BIP39 entropy mixing.
///
/// Only the v2 handshake and the identity the caller already authorized are needed: the
/// pinned applet allows this command before a PIN and on an uninitialized card. The
/// returned handle is one-use and is consumed by `CardInitGeneration::new_mixed`.
#[uniffi::export]
pub fn fetch_keycard_card_entropy(
    channel: Arc<CardChannelAdapter>,
    trusted: Vec<u8>,
) -> Result<Arc<CardEntropyHandle>, CardInitError> {
    let trusted = <[u8; 33]>::try_from(trusted).map_err(|_| CardInitError::InvalidCardIdentity)?;
    let anchors = TrustAnchors::default();
    let trust = CardTrust::new(&anchors, std::slice::from_ref(&trusted));
    let result =
        authorize(channel.clone(), &trust).and_then(|mut session| session.card_challenge());
    channel.close();
    match result {
        Ok(challenge) => Ok(CardEntropyHandle::new(ExternalEntropy::new(challenge))),
        // The applet refused the command itself, which is a card-side rejection rather
        // than a malformed response.
        Err(KeycardError::CardRejected(_)) => Err(CardInitError::CardSecurityFailure),
        Err(error) => Err(map_error(error)),
    }
}

pub(crate) fn map_error(error: KeycardError) -> CardInitError {
    match error {
        KeycardError::Channel(_) => CardInitError::CardChannelFailed,
        KeycardError::IdentityMismatch
        | KeycardError::InvalidCertificate
        | KeycardError::UntrustedCard => CardInitError::InvalidCardIdentity,
        KeycardError::AlreadySeeded => CardInitError::AlreadySeeded,
        KeycardError::ReadbackMismatch => CardInitError::ReadbackMismatch,
        KeycardError::InvalidExpectedAccount => CardInitError::InvalidAccount,
        KeycardError::NotInitialized => CardInitError::CardStateChanged,
        KeycardError::InvalidPin => CardInitError::InvalidPin,
        KeycardError::WrongPin { remaining } => CardInitError::WrongPin { remaining },
        KeycardError::PinBlocked => CardInitError::CardPinBlocked,
        KeycardError::SessionEnded => CardInitError::Ended,
        KeycardError::AppletUnavailable => CardInitError::CardAppletUnavailable,
        KeycardError::UnsupportedVersion(_) | KeycardError::SecureChannelUnavailable => {
            CardInitError::CardUnsupportedVersion
        }
        KeycardError::InvalidResponse
        | KeycardError::AuthenticationFailed
        | KeycardError::OuterStatus(_)
        | KeycardError::UnexpectedResponse
        | KeycardError::CounterExhausted
        | KeycardError::SecureChannelClosed
        | KeycardError::ExchangeInProgress => CardInitError::CardSecurityFailure,
        _ => CardInitError::Internal,
    }
}
