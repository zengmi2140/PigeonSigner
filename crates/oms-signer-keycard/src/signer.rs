//! The `Signer` implementation: one authorized session, account reads and ECDSA signing.
//!
//! Every signature carries the card's own derived public key, so a signature for a key
//! the plan did not ask for is refused here instead of reaching the core. The core still
//! verifies each signature independently before it counts; this backend can only refuse.

use std::sync::{Arc, Mutex, MutexGuard};

use bitcoin::key::TapTweak;
use bitcoin::taproot::TapTweakHash;
use oms_signer_api::{
    AccountInfo, CancellationToken, Capabilities, CardChannel, DerivationPath, ItemFailure,
    ItemResult, ScriptType, SignOutcome, SignProgressListener, Signature, SignatureAlgorithm,
    Signer, SignerError, SigningItem, SigningPlan,
};
use secp256k1::{Message, Secp256k1};

use crate::authorize::{AuthorizedSession, CardTrust};
use crate::error::KeycardError;
use crate::identity::COMPRESSED_PUBLIC_KEY_LEN;
use crate::secret::CardPin;
use crate::{RandomSource, SystemRandom};

/// `KEY_PATH_MAX_DEPTH` in the pinned applet.
const MAX_CARD_PATH_DEPTH: usize = 10;

/// A Keycard backend that has already identified the card and verified its PIN.
pub struct KeycardSigner {
    session: Mutex<Session>,
    identity_public_key: [u8; COMPRESSED_PUBLIC_KEY_LEN],
}

struct Session {
    authorized: Option<AuthorizedSession>,
    ended: bool,
}

impl KeycardSigner {
    /// Identifies the card, checks that it may authorize, proves possession of its
    /// identity key and verifies the six-digit PIN once.
    pub fn authorize(
        channel: Arc<dyn CardChannel>,
        trust: &CardTrust<'_>,
        pin: &CardPin,
    ) -> Result<Self, KeycardError> {
        Self::authorize_locked(channel, trust, pin, None)
    }

    /// Re-authorizes a session that already locked one card. A different card is refused
    /// after SELECT, before the handshake and before any PIN byte.
    pub fn authorize_locked(
        channel: Arc<dyn CardChannel>,
        trust: &CardTrust<'_>,
        pin: &CardPin,
        locked: Option<&[u8; COMPRESSED_PUBLIC_KEY_LEN]>,
    ) -> Result<Self, KeycardError> {
        Self::authorize_with_random(channel, trust, pin, locked, &mut SystemRandom)
    }

    pub(crate) fn authorize_with_random(
        channel: Arc<dyn CardChannel>,
        trust: &CardTrust<'_>,
        pin: &CardPin,
        locked: Option<&[u8; COMPRESSED_PUBLIC_KEY_LEN]>,
        random: &mut impl RandomSource,
    ) -> Result<Self, KeycardError> {
        let authorized = crate::authorize::authorize_with_random(channel, trust, random, locked)?;
        Self::unlock(authorized, pin)
    }

    /// Sends one PIN on a channel that already passed the trust and handshake checks.
    pub fn unlock(mut authorized: AuthorizedSession, pin: &CardPin) -> Result<Self, KeycardError> {
        let identity_public_key = *authorized.identification().identity().identity_public_key();
        authorized.verify_pin(pin)?;
        Ok(Self {
            session: Mutex::new(Session {
                authorized: Some(authorized),
                ended: false,
            }),
            identity_public_key,
        })
    }

    /// The identity this signer locked; a resume must present the same card.
    pub fn identity_public_key(&self) -> &[u8; COMPRESSED_PUBLIC_KEY_LEN] {
        &self.identity_public_key
    }

    pub fn end_session(&self) {
        self.end(&mut self.lock());
    }

    fn lock(&self) -> MutexGuard<'_, Session> {
        self.session
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    fn sign_item(
        &self,
        state: &mut Session,
        item: &SigningItem,
    ) -> Result<Signature, KeycardError> {
        match item.algorithm {
            SignatureAlgorithm::Ecdsa => self.sign_ecdsa(state, item),
            SignatureAlgorithm::Schnorr => self.sign_schnorr(state, item),
        }
    }

    /// Signs one BIP86 key-path item: the plan's internal key fixes the tweak, the card
    /// signs with that tweak, and the result must verify against the plan's output key.
    fn sign_schnorr(
        &self,
        state: &mut Session,
        item: &SigningItem,
    ) -> Result<Signature, KeycardError> {
        if item.path.children().len() > MAX_CARD_PATH_DEPTH {
            return Err(KeycardError::PathTooDeep);
        }
        let output = item.bip86_output_key.ok_or(KeycardError::TweakMismatch)?;
        let internal = secp256k1::PublicKey::from_slice(&item.expected_public_key)
            .map_err(|_| KeycardError::PublicKeyMismatch)?;
        let secp = Secp256k1::verification_only();
        let x_only = internal.x_only_public_key().0;
        let tweak = TapTweakHash::from_key_and_tweak(x_only, None)
            .to_scalar()
            .to_be_bytes();
        // The plan carries an independently derived output key; a plan whose tweak does
        // not reach it is refused before the card sees a command.
        if x_only
            .tap_tweak(&secp, None)
            .0
            .to_x_only_public_key()
            .serialize()
            != output
        {
            return Err(KeycardError::TweakMismatch);
        }
        let session = state
            .authorized
            .as_mut()
            .ok_or(KeycardError::SessionEnded)?;
        let signed = session.sign_schnorr_digest(&item.path, &item.sighash, &tweak)?;
        if signed.public_key != item.expected_public_key {
            return Err(KeycardError::PublicKeyMismatch);
        }
        // The card returns the untweaked key; the signature must verify against the
        // plan's output key before the core sees it.
        let signature = secp256k1::schnorr::Signature::from_slice(&signed.signature)
            .map_err(|_| KeycardError::InvalidSignature)?;
        let output_key = secp256k1::XOnlyPublicKey::from_slice(&output)
            .map_err(|_| KeycardError::TweakMismatch)?;
        secp.verify_schnorr(&signature, &Message::from_digest(item.sighash), &output_key)
            .map_err(|_| KeycardError::InvalidSignature)?;
        Ok(Signature {
            algorithm: SignatureAlgorithm::Schnorr,
            bytes: signed.signature.to_vec(),
        })
    }

    fn sign_ecdsa(
        &self,
        state: &mut Session,
        item: &SigningItem,
    ) -> Result<Signature, KeycardError> {
        if item.path.children().len() > MAX_CARD_PATH_DEPTH {
            return Err(KeycardError::PathTooDeep);
        }
        let session = state
            .authorized
            .as_mut()
            .ok_or(KeycardError::SessionEnded)?;
        let signed = session.sign_digest(&item.path, &item.sighash)?;
        if signed.public_key != item.expected_public_key {
            return Err(KeycardError::PublicKeyMismatch);
        }
        // Refuse a malformed or non-matching signature before it reaches the core, which
        // verifies it again independently.
        let signature = secp256k1::ecdsa::Signature::from_der(&signed.signature)
            .map_err(|_| KeycardError::InvalidSignature)?;
        let expected = secp256k1::PublicKey::from_slice(&item.expected_public_key)
            .map_err(|_| KeycardError::PublicKeyMismatch)?;
        Secp256k1::verification_only()
            .verify_ecdsa(&Message::from_digest(item.sighash), &signature, &expected)
            .map_err(|_| KeycardError::InvalidSignature)?;
        Ok(Signature {
            algorithm: SignatureAlgorithm::Ecdsa,
            bytes: signed.signature,
        })
    }

    fn end(&self, state: &mut Session) {
        if let Some(authorized) = state.authorized.take() {
            drop(authorized);
        }
        state.ended = true;
    }
}

impl Signer for KeycardSigner {
    fn capabilities(&self) -> Capabilities {
        Capabilities {
            backend_id: "keycard",
            algorithms: vec![SignatureAlgorithm::Ecdsa, SignatureAlgorithm::Schnorr],
            // Native P2WSH inputs map to `P2wpkh` in the core's script-type table.
            script_types: vec![
                ScriptType::P2pkh,
                ScriptType::P2shP2wpkh,
                ScriptType::P2wpkh,
                ScriptType::P2tr,
            ],
        }
    }

    fn get_account(&self, path: &DerivationPath) -> Result<AccountInfo, SignerError> {
        let mut state = self.lock();
        if state.ended {
            return Err(SignerError::SessionEnded);
        }
        let result = state
            .authorized
            .as_mut()
            .ok_or(SignerError::SessionEnded)
            .and_then(|session| {
                session
                    .read_account(path)
                    .map_err(KeycardError::signer_error)
            });
        if result.is_err() {
            self.end(&mut state);
        }
        result
    }

    fn sign(
        &self,
        plan: &SigningPlan,
        listener: &dyn SignProgressListener,
        cancel: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        let mut state = self.lock();
        if state.ended {
            return Err(SignerError::SessionEnded);
        }
        for (item_index, item) in plan.items().iter().enumerate() {
            if cancel.is_cancelled() {
                self.end(&mut state);
                return Ok(SignOutcome::Cancelled);
            }
            match self.sign_item(&mut state, item) {
                Ok(signature) => listener.on_item(ItemResult {
                    id: item.id,
                    outcome: Ok(signature),
                }),
                Err(KeycardError::PublicKeyMismatch) => listener.on_item(ItemResult {
                    id: item.id,
                    outcome: Err(ItemFailure::PublicKeyMismatch),
                }),
                Err(KeycardError::UnsupportedAlgorithm) => listener.on_item(ItemResult {
                    id: item.id,
                    outcome: Err(ItemFailure::UnsupportedAlgorithm),
                }),
                Err(KeycardError::TweakMismatch) => listener.on_item(ItemResult {
                    id: item.id,
                    outcome: Err(ItemFailure::PublicKeyMismatch),
                }),
                Err(KeycardError::PathTooDeep) => listener.on_item(ItemResult {
                    id: item.id,
                    outcome: Err(ItemFailure::DeviceRejected),
                }),
                Err(error) => {
                    if let Some(reason) = error.interrupt_reason() {
                        self.end(&mut state);
                        return Ok(SignOutcome::Interrupted(reason));
                    }
                    self.end(&mut state);
                    let failure = match error {
                        KeycardError::CardRejected(_) | KeycardError::InvalidSignature => {
                            ItemFailure::DeviceRejected
                        }
                        _ => ItemFailure::Internal,
                    };
                    listener.on_item(ItemResult {
                        id: item.id,
                        outcome: Err(failure),
                    });
                    for unprocessed in &plan.items()[item_index + 1..] {
                        if cancel.is_cancelled() {
                            return Ok(SignOutcome::Cancelled);
                        }
                        listener.on_item(ItemResult {
                            id: unprocessed.id,
                            outcome: Err(ItemFailure::Internal),
                        });
                    }
                    return Ok(SignOutcome::Completed);
                }
            }
            if cancel.is_cancelled() {
                self.end(&mut state);
                return Ok(SignOutcome::Cancelled);
            }
        }
        Ok(SignOutcome::Completed)
    }
}
