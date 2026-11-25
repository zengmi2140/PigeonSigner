//! One-time PIN/PUK installation on a card the caller already trusts.
//!
//! INIT is the only command that creates credentials. It is sent once, only on a
//! production-CA card or an identity the caller registered, and only when SELECT
//! reports no PIN. The applet derives the duress PIN from the first half of the PUK,
//! so a PUK whose first half equals the PIN is redrawn before anything is sent.
//!
//! The status read that follows uses a new connection: a card reporting "initialized"
//! is not proof that its PIN is the one just entered, so verifying the PIN is a
//! separate step the user must start and that sends the PIN exactly once.

use std::fmt;
use std::sync::Arc;

use oms_signer_api::CardChannel;
use zeroize::Zeroizing;

use crate::authorize::{CardTrust, authorize_with_random};
use crate::error::KeycardError;
use crate::secret::{CARD_PIN_LEN, CARD_PUK_LEN, CardPin, CardPuk};
use crate::{RandomSource, SystemRandom};

/// INIT payload bytes with the applet defaults: PIN then PUK.
pub const INIT_PAYLOAD_LEN: usize = CARD_PIN_LEN + CARD_PUK_LEN;

/// How many PUKs to draw before treating a persistent duress collision as a random failure.
const MAX_PUK_ATTEMPTS: usize = 8;

/// What a new authenticated channel reports about the card's credentials.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CredentialSetupStatus {
    /// The applet has a PIN set. This does not prove which PIN.
    pub initialized: bool,
    pub pin_tries: u8,
    pub puk_tries: u8,
    pub keys_initialized: bool,
}

/// A PIN entered by the user and the PUK generated for it, held only for this setup.
pub struct PendingCredentials {
    pin: CardPin,
    puk: CardPuk,
}

impl PendingCredentials {
    /// Generates the PUK from the backend's only system random source.
    pub fn generate(pin: CardPin) -> Result<Self, KeycardError> {
        Self::generate_with_random(pin, &mut SystemRandom)
    }

    pub(crate) fn generate_with_random(
        pin: CardPin,
        random: &mut impl RandomSource,
    ) -> Result<Self, KeycardError> {
        let puk = generate_puk(&pin, random)?;
        Ok(Self { pin, puk })
    }

    pub fn pin(&self) -> &CardPin {
        &self.pin
    }

    pub fn puk(&self) -> &CardPuk {
        &self.puk
    }

    /// Six PIN digits then twelve PUK digits.
    ///
    /// No retry limits and no explicit duress PIN are sent, so the applet uses its
    /// defaults: 3 PIN tries, 5 PUK tries and the PUK's first half as the duress PIN.
    pub fn init_payload(&self) -> Zeroizing<Vec<u8>> {
        let mut payload = Zeroizing::new(Vec::with_capacity(INIT_PAYLOAD_LEN));
        payload.extend_from_slice(self.pin.as_bytes());
        payload.extend_from_slice(self.puk.digits());
        payload
    }

    /// Sends the one INIT. The caller must enforce a single attempt; the applet rejects
    /// a second INIT with `AlreadyInitialized`.
    pub fn write(
        &self,
        channel: Arc<dyn CardChannel>,
        trust: &CardTrust<'_>,
    ) -> Result<(), KeycardError> {
        self.write_if(channel, trust, || true)
    }

    /// Invokes the caller's cancellation gate immediately before transmitting.
    pub fn write_if(
        &self,
        channel: Arc<dyn CardChannel>,
        trust: &CardTrust<'_>,
        before_send: impl FnOnce() -> bool,
    ) -> Result<(), KeycardError> {
        self.write_with_random(channel, trust, &mut SystemRandom, before_send)
    }

    pub(crate) fn write_with_random(
        &self,
        channel: Arc<dyn CardChannel>,
        trust: &CardTrust<'_>,
        random: &mut impl RandomSource,
        before_send: impl FnOnce() -> bool,
    ) -> Result<(), KeycardError> {
        let mut session = authorize_with_random(channel, trust, random, None)?;
        if session.identification().application().initialized() {
            return Err(KeycardError::AlreadyInitialized);
        }
        let payload = self.init_payload();
        if !before_send() {
            return Err(KeycardError::SessionEnded);
        }
        session.initialize(payload.as_slice())
    }
}

impl fmt::Debug for PendingCredentials {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

fn generate_puk(pin: &CardPin, random: &mut impl RandomSource) -> Result<CardPuk, KeycardError> {
    const REJECTION_LIMIT: u8 = 250; // 250 = 25 * 10, eliminating modulo bias on u8 -> 0..=9.
    const MAX_REJECTIONS_PER_ATTEMPT: usize = CARD_PUK_LEN * 8;
    let mut digits = Zeroizing::new([0u8; CARD_PUK_LEN]);
    let mut byte = Zeroizing::new([0u8; 1]);
    for _ in 0..MAX_PUK_ATTEMPTS {
        random
            .fill_bytes(digits.as_mut())
            .map_err(|_| KeycardError::RandomUnavailable)?;
        let mut rejections = 0;
        for slot in digits.iter_mut() {
            while *slot >= REJECTION_LIMIT {
                if rejections >= MAX_REJECTIONS_PER_ATTEMPT {
                    return Err(KeycardError::RandomUnavailable);
                }
                random
                    .fill_bytes(byte.as_mut())
                    .map_err(|_| KeycardError::RandomUnavailable)?;
                rejections += 1;
                *slot = byte[0];
            }
            *slot = b'0' + (*slot % 10);
        }
        if !pin.matches(&digits[..CARD_PIN_LEN]) {
            return CardPuk::new(digits.as_ref());
        }
    }
    Err(KeycardError::RandomUnavailable)
}

/// Read-only status through a new SELECT and handshake; never sends a credential.
pub fn verify_credential_setup(
    channel: Arc<dyn CardChannel>,
    trust: &CardTrust<'_>,
) -> Result<CredentialSetupStatus, KeycardError> {
    verify_credential_setup_with_random(channel, trust, &mut SystemRandom)
}

/// Read-only status on an expected card identity; never sends a credential.
pub fn verify_credential_setup_locked(
    channel: Arc<dyn CardChannel>,
    trust: &CardTrust<'_>,
    expected_identity: Option<&[u8; 33]>,
) -> Result<CredentialSetupStatus, KeycardError> {
    verify_credential_setup_locked_with_random(channel, trust, expected_identity, &mut SystemRandom)
}

pub(crate) fn verify_credential_setup_with_random(
    channel: Arc<dyn CardChannel>,
    trust: &CardTrust<'_>,
    random: &mut impl RandomSource,
) -> Result<CredentialSetupStatus, KeycardError> {
    verify_credential_setup_locked_with_random(channel, trust, None, random)
}

pub(crate) fn verify_credential_setup_locked_with_random(
    channel: Arc<dyn CardChannel>,
    trust: &CardTrust<'_>,
    expected_identity: Option<&[u8; 33]>,
    random: &mut impl RandomSource,
) -> Result<CredentialSetupStatus, KeycardError> {
    let mut session = authorize_with_random(channel, trust, random, expected_identity)?;
    if !session.identification().application().initialized() {
        // The applet exposes no status before INIT; the authenticated SELECT already
        // proves the card holds the registered identity.
        return Ok(CredentialSetupStatus {
            initialized: false,
            pin_tries: 0,
            puk_tries: 0,
            keys_initialized: false,
        });
    }
    let status = session.read_status()?;
    Ok(CredentialSetupStatus {
        initialized: true,
        pin_tries: status.pin_tries(),
        puk_tries: status.puk_tries(),
        keys_initialized: status.keys_initialized(),
    })
}

/// Sends the PIN exactly once on a card that already reports a PIN. Never retries.
pub fn verify_pin_once(
    channel: Arc<dyn CardChannel>,
    trust: &CardTrust<'_>,
    pin: &CardPin,
) -> Result<(), KeycardError> {
    verify_pin_once_with_random(channel, trust, pin, &mut SystemRandom)
}

/// Sends the PIN once on an expected identity after verifying status is not blocked.
pub fn verify_pin_locked_once(
    channel: Arc<dyn CardChannel>,
    trust: &CardTrust<'_>,
    expected_identity: Option<&[u8; 33]>,
    pin: &CardPin,
) -> Result<(), KeycardError> {
    verify_pin_locked_once_with_random(channel, trust, expected_identity, pin, &mut SystemRandom)
}

pub(crate) fn verify_pin_once_with_random(
    channel: Arc<dyn CardChannel>,
    trust: &CardTrust<'_>,
    pin: &CardPin,
    random: &mut impl RandomSource,
) -> Result<(), KeycardError> {
    verify_pin_inner(channel, trust, None, pin, random, false)
}

pub(crate) fn verify_pin_locked_once_with_random(
    channel: Arc<dyn CardChannel>,
    trust: &CardTrust<'_>,
    expected_identity: Option<&[u8; 33]>,
    pin: &CardPin,
    random: &mut impl RandomSource,
) -> Result<(), KeycardError> {
    verify_pin_inner(channel, trust, expected_identity, pin, random, true)
}

fn verify_pin_inner(
    channel: Arc<dyn CardChannel>,
    trust: &CardTrust<'_>,
    expected_identity: Option<&[u8; 33]>,
    pin: &CardPin,
    random: &mut impl RandomSource,
    check_status_first: bool,
) -> Result<(), KeycardError> {
    let mut session = authorize_with_random(channel, trust, random, expected_identity)?;
    if !session.identification().application().initialized() {
        return Err(KeycardError::NotInitialized);
    }
    if check_status_first && session.read_status()?.pin_tries() == 0 {
        return Err(KeycardError::PinBlocked);
    }
    session.verify_pin(pin)
}

/// Result details when PIN modification or PUK unblock fails, explicitly distinguishing
/// pre-send / definite card rejections from uncertain post-send channel failures.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
#[error("{error}")]
pub struct CredentialMutationError {
    pub error: KeycardError,
    pub uncertain_outcome: bool,
}

impl CredentialMutationError {
    fn definite(error: KeycardError) -> Self {
        Self {
            error,
            uncertain_outcome: false,
        }
    }

    fn from_mutation_send(error: KeycardError) -> Self {
        let uncertain_outcome = !matches!(
            error,
            KeycardError::PinBlocked
                | KeycardError::PinNotBlocked
                | KeycardError::WrongPuk { .. }
                | KeycardError::PukBlocked
        );
        Self {
            error,
            uncertain_outcome,
        }
    }
}

/// Changes the user PIN once after verifying trust, expected identity, `GET STATUS`,
/// and `VERIFY_PIN(old_pin)`. Never retries on failure or uncertainty.
pub fn change_pin_once_if(
    channel: Arc<dyn CardChannel>,
    trust: &CardTrust<'_>,
    expected_identity: Option<&[u8; 33]>,
    old_pin: &CardPin,
    new_pin: &CardPin,
    before_send: impl FnOnce() -> bool,
) -> Result<(), CredentialMutationError> {
    change_pin_once_with_random(
        channel,
        trust,
        expected_identity,
        old_pin,
        new_pin,
        &mut SystemRandom,
        before_send,
    )
}

pub(crate) fn change_pin_once_with_random(
    channel: Arc<dyn CardChannel>,
    trust: &CardTrust<'_>,
    expected_identity: Option<&[u8; 33]>,
    old_pin: &CardPin,
    new_pin: &CardPin,
    random: &mut impl RandomSource,
    before_send: impl FnOnce() -> bool,
) -> Result<(), CredentialMutationError> {
    if old_pin.matches(new_pin.as_bytes()) {
        return Err(CredentialMutationError::definite(KeycardError::SamePin));
    }
    let mut session = authorize_with_random(channel, trust, random, expected_identity)
        .map_err(CredentialMutationError::definite)?;
    if !session.identification().application().initialized() {
        return Err(CredentialMutationError::definite(
            KeycardError::NotInitialized,
        ));
    }
    let status = session
        .read_status()
        .map_err(CredentialMutationError::definite)?;
    if status.pin_tries() == 0 {
        return Err(CredentialMutationError::definite(KeycardError::PinBlocked));
    }
    session
        .verify_pin(old_pin)
        .map_err(CredentialMutationError::definite)?;
    if !before_send() {
        return Err(CredentialMutationError::definite(
            KeycardError::SessionEnded,
        ));
    }
    session
        .change_user_pin(new_pin)
        .map_err(CredentialMutationError::from_mutation_send)
}

/// Unblocks a blocked user PIN using PUK once (`pin_tries == 0`), enforcing
/// identity before credential bytes and rejecting `new_pin == puk[..6]`.
pub fn unblock_pin_once_if(
    channel: Arc<dyn CardChannel>,
    trust: &CardTrust<'_>,
    expected_identity: Option<&[u8; 33]>,
    puk: &CardPuk,
    new_pin: &CardPin,
    before_send: impl FnOnce() -> bool,
) -> Result<(), CredentialMutationError> {
    unblock_pin_once_with_random(
        channel,
        trust,
        expected_identity,
        puk,
        new_pin,
        &mut SystemRandom,
        before_send,
    )
}

pub(crate) fn unblock_pin_once_with_random(
    channel: Arc<dyn CardChannel>,
    trust: &CardTrust<'_>,
    expected_identity: Option<&[u8; 33]>,
    puk: &CardPuk,
    new_pin: &CardPin,
    random: &mut impl RandomSource,
    before_send: impl FnOnce() -> bool,
) -> Result<(), CredentialMutationError> {
    let mut session = authorize_with_random(channel, trust, random, expected_identity)
        .map_err(CredentialMutationError::definite)?;
    if !session.identification().application().initialized() {
        return Err(CredentialMutationError::definite(
            KeycardError::NotInitialized,
        ));
    }
    let status = session
        .read_status()
        .map_err(CredentialMutationError::definite)?;
    if status.pin_tries() != 0 {
        return Err(CredentialMutationError::definite(
            KeycardError::PinNotBlocked,
        ));
    }
    if status.puk_tries() == 0 {
        return Err(CredentialMutationError::definite(KeycardError::PukBlocked));
    }
    if puk.matches_duress_prefix(new_pin) {
        return Err(CredentialMutationError::definite(
            KeycardError::PinMatchesDuressDefault,
        ));
    }
    if !before_send() {
        return Err(CredentialMutationError::definite(
            KeycardError::SessionEnded,
        ));
    }
    session
        .unblock_pin(puk, new_pin)
        .map_err(CredentialMutationError::from_mutation_send)
}

#[cfg(test)]
mod mutation_response_tests {
    use super::*;

    #[test]
    fn only_documented_authenticated_rejections_are_definitive_after_submission() {
        assert!(
            CredentialMutationError::from_mutation_send(KeycardError::AuthenticationFailed)
                .uncertain_outcome
        );
        assert!(
            CredentialMutationError::from_mutation_send(KeycardError::OuterStatus(0x6F00))
                .uncertain_outcome
        );
        assert!(
            !CredentialMutationError::from_mutation_send(KeycardError::WrongPuk { remaining: 4 })
                .uncertain_outcome
        );
    }

    #[test]
    fn generate_puk_rejects_biased_bytes_and_duress_prefix() {
        struct SeqRandom {
            bytes: Vec<u8>,
            pos: usize,
        }
        impl RandomSource for SeqRandom {
            fn fill_bytes(&mut self, out: &mut [u8]) -> Result<(), crate::random::RandomError> {
                for slot in out {
                    *slot = *self.bytes.get(self.pos).ok_or(crate::random::RandomError)?;
                    self.pos += 1;
                }
                Ok(())
            }
        }

        let pin = CardPin::new(b"123456").unwrap();
        // Bytes >= 250 (250..=255) must be discarded rather than wrapped into 0..=5.
        let mut seq = vec![250, 251, 252, 253, 254, 255];
        // Remaining 12 unbiased bytes: 6..=9 twice + 0..=5, avoiding pin "123456".
        seq.extend_from_slice(&[6, 7, 8, 9, 0, 1, 2, 3, 4, 5, 8, 9]);
        let mut rng = SeqRandom { bytes: seq, pos: 0 };
        let puk = generate_puk(&pin, &mut rng).unwrap();
        assert_eq!(puk.digits(), b"234589678901");
        assert_eq!(rng.pos, 18);

        // Pathological RNG stuck in 250..=255 fails closed instead of looping forever.
        let mut stuck = SeqRandom {
            bytes: vec![255; 256],
            pos: 0,
        };
        assert!(matches!(
            generate_puk(&pin, &mut stuck),
            Err(KeycardError::RandomUnavailable)
        ));
    }
}
