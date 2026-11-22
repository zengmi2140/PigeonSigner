//! Satochip status, identity bootstrap, account derivation and signing.

use std::fmt;
use std::sync::{Arc, Mutex, MutexGuard};

use bitcoin::hashes::{Hash, hash160};
use bitcoin::secp256k1::PublicKey;
use oms_signer_api::{
    AccountInfo, CancellationToken, Capabilities, DerivationPath, InterruptReason, ItemFailure,
    ItemResult, ScriptType, SignOutcome, SignProgressListener, Signature, SignatureAlgorithm,
    Signer, SignerError, SigningItem, SigningPlan,
};

use crate::{
    CardProfile, ProtocolError, RandomSource, SatochipError, SecretPin,
    apdu::{self, CommandApdu},
    random::SystemRandom,
    secure_channel::{
        SecureChannel, parse_der_signature, recover_key_for_x, verify_prehashed_signature,
        verify_signature,
    },
};

const MAX_CARD_PATH_DEPTH: usize = 10;
const MAX_DER_SIGNATURE_LEN: usize = 72;

/// Result of a zero-PIN handshake identity probe against registered Satochip keys.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SatochipProbeOutcome {
    /// Handshake signature verified against a candidate key supplied by the caller.
    Matched {
        profile: CardProfile,
        authentikey: [u8; 33],
    },
    /// Protocol 0.16 recovered a valid Authentikey that signed the handshake,
    /// but it was not in the registered candidate list.
    UnregisteredV0_16 { authentikey: [u8; 33] },
    /// Protocol 0.12 did not match any registered candidate key and cannot
    /// expose its Authentikey before PIN verification.
    UnregisteredV0_12,
}

/// Result of a zero-PIN Satochip probe on a channel left open for cross-family
/// dispatch when `AppletUnavailable` is returned.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SatochipAutoProbe {
    /// Card needs SETUP or seed import and cannot sign yet.
    Uninitialized {
        profile: CardProfile,
        state: crate::InitializationCardState,
        identity: Option<SatochipProbeOutcome>,
    },
    /// Card is seeded and ready for signing; handshake identity probe completed without PIN.
    Ready(SatochipProbeOutcome),
}

/// Read-only Satochip SELECT + (0.12) GET STATUS on a still-open channel.
/// Never sends a PIN, opens a secure channel, writes to the card, or closes `channel`.
pub fn read_status_open(
    channel: &dyn oms_signer_api::CardChannel,
) -> Result<(CardProfile, crate::InitializationCardState), SatochipError> {
    let status = crate::profile::read_status(channel)?;
    let state = classify_auto_probe_state(&status)?;
    Ok((status.profile, state))
}

/// Zero-PIN Satochip identity and readiness probe on a still-open channel.
/// Returns `Err(SatochipError::AppletUnavailable)` without closing `channel` so
/// cross-family callers can probe another card family on the same tap.
pub fn probe_open_channel(
    channel: &dyn oms_signer_api::CardChannel,
    registered: &[(CardProfile, [u8; 33])],
) -> Result<SatochipAutoProbe, SatochipError> {
    for (_, bytes) in registered {
        crate::backup::parse_compressed_public_key(bytes)?;
    }
    let status = crate::profile::read_status(channel)?;
    let state = classify_auto_probe_state(&status)?;
    match state {
        crate::InitializationCardState::NeedsSetup => Ok(SatochipAutoProbe::Uninitialized {
            profile: status.profile,
            state,
            identity: None,
        }),
        crate::InitializationCardState::NeedsSeed => {
            let mut random = SystemRandom;
            let outcome =
                probe_identity_for_status_open(channel, &mut random, &status, registered)?;
            Ok(SatochipAutoProbe::Uninitialized {
                profile: status.profile,
                state,
                identity: Some(outcome),
            })
        }
        crate::InitializationCardState::Seeded => {
            let mut random = SystemRandom;
            let outcome =
                probe_identity_for_status_open(channel, &mut random, &status, registered)?;
            Ok(SatochipAutoProbe::Ready(outcome))
        }
    }
}

fn classify_auto_probe_state(
    status: &crate::profile::CardStatus,
) -> Result<crate::InitializationCardState, SatochipError> {
    if status.two_factor {
        return Err(SatochipError::TwoFactorEnabled);
    }
    if !status.secure_channel {
        return Err(SatochipError::SecureChannelNotRequired);
    }
    if status.nfc_policy != 0 {
        return Err(SatochipError::NfcDisabled);
    }
    match (status.setup, status.seeded) {
        (false, false) => Ok(crate::InitializationCardState::NeedsSetup),
        (true, false) => Ok(crate::InitializationCardState::NeedsSeed),
        (true, true) => Ok(crate::InitializationCardState::Seeded),
        (false, true) => Err(SatochipError::InvalidResponse),
    }
}

/// Probes a Satochip card for signing without sending any PIN: checks profile,
/// signing readiness, and verifies the `INIT_SECURE_CHANNEL` handshake against
/// `registered` candidate keys. Always closes `channel`.
pub fn probe_signing_identity(
    channel: &dyn oms_signer_api::CardChannel,
    expected_profile: Option<CardProfile>,
    registered: &[(CardProfile, [u8; 33])],
) -> Result<SatochipProbeOutcome, SatochipError> {
    let mut random = SystemRandom;
    probe_identity_inner(channel, &mut random, expected_profile, registered, true)
}

/// Probes any compatible Satochip card's identity without sending any PIN (for
/// identity management or backup verification). Always closes `channel`.
pub fn probe_card_identity(
    channel: &dyn oms_signer_api::CardChannel,
    expected_profile: Option<CardProfile>,
    registered: &[(CardProfile, [u8; 33])],
) -> Result<SatochipProbeOutcome, SatochipError> {
    let mut random = SystemRandom;
    probe_identity_inner(channel, &mut random, expected_profile, registered, false)
}

/// Verifies without PIN that the presented card matches the backup's profile
/// and holds the private key matching `expected_authentikey`. Always closes `channel`.
pub fn verify_backup_identity(
    channel: &dyn oms_signer_api::CardChannel,
    profile: CardProfile,
    expected_authentikey: &[u8; 33],
) -> Result<(), SatochipError> {
    let outcome = probe_card_identity(channel, Some(profile), &[(profile, *expected_authentikey)])?;
    match outcome {
        SatochipProbeOutcome::Matched {
            profile: actual_profile,
            authentikey,
        } if actual_profile == profile && authentikey == *expected_authentikey => Ok(()),
        _ => Err(SatochipError::IdentityMismatch),
    }
}

pub(crate) fn probe_identity_for_status(
    channel: &dyn oms_signer_api::CardChannel,
    random: &mut dyn RandomSource,
    status: &crate::profile::CardStatus,
    registered: &[(CardProfile, [u8; 33])],
) -> Result<SatochipProbeOutcome, SatochipError> {
    let result = probe_identity_for_status_open(channel, random, status, registered);
    channel.close();
    result
}

pub(crate) fn probe_identity_for_status_open(
    channel: &dyn oms_signer_api::CardChannel,
    random: &mut dyn RandomSource,
    status: &crate::profile::CardStatus,
    registered: &[(CardProfile, [u8; 33])],
) -> Result<SatochipProbeOutcome, SatochipError> {
    let candidates = parse_candidate_keys(status.profile, registered)?;
    let result = SecureChannel::probe_handshake(channel, random, status.profile, &candidates)
        .map_err(SatochipError::from_protocol)?;
    Ok(match result {
        crate::secure_channel::HandshakeProbeResult::Matched(key) => {
            SatochipProbeOutcome::Matched {
                profile: status.profile,
                authentikey: key.serialize(),
            }
        }
        crate::secure_channel::HandshakeProbeResult::UnregisteredV0_16(key) => {
            SatochipProbeOutcome::UnregisteredV0_16 {
                authentikey: key.serialize(),
            }
        }
        crate::secure_channel::HandshakeProbeResult::UnregisteredV0_12 => {
            SatochipProbeOutcome::UnregisteredV0_12
        }
    })
}

fn parse_candidate_keys(
    target_profile: CardProfile,
    registered: &[(CardProfile, [u8; 33])],
) -> Result<Vec<PublicKey>, SatochipError> {
    let mut candidates = Vec::new();
    for (profile, bytes) in registered {
        let key = crate::backup::parse_compressed_public_key(bytes)?;
        if *profile == target_profile && !candidates.contains(&key) {
            candidates.push(key);
        }
    }
    Ok(candidates)
}

pub(crate) fn probe_identity_inner(
    channel: &dyn oms_signer_api::CardChannel,
    random: &mut dyn RandomSource,
    expected_profile: Option<CardProfile>,
    registered: &[(CardProfile, [u8; 33])],
    require_signing_ready: bool,
) -> Result<SatochipProbeOutcome, SatochipError> {
    for (_, bytes) in registered {
        if let Err(error) = crate::backup::parse_compressed_public_key(bytes) {
            channel.close();
            return Err(error);
        }
    }
    let status = match crate::profile::read_status(channel) {
        Ok(status) => status,
        Err(error) => {
            channel.close();
            return Err(error);
        }
    };
    if let Some(expected) = expected_profile
        && status.profile != expected
    {
        channel.close();
        return Err(SatochipError::ProfileMismatch);
    }
    let readiness = if require_signing_ready {
        status.validate_signing()
    } else if !status.secure_channel {
        Err(SatochipError::SecureChannelNotRequired)
    } else if status.nfc_policy != 0 {
        Err(SatochipError::NfcDisabled)
    } else {
        Ok(())
    };
    if let Err(error) = readiness {
        channel.close();
        return Err(error);
    }
    probe_identity_for_status(channel, random, &status, registered)
}

/// Public identity returned by the one-shot, unverified PIN bootstrap.
/// Callers must compare it with an independent trusted Authentikey before use;
/// `SatochipSigner::authorize_first_use` is the session-only alternative.
pub struct CardIdentity {
    authentikey: PublicKey,
    profile: CardProfile,
}

impl CardIdentity {
    /// Compressed SEC1 Authentikey recovered from the card's self-signature.
    pub fn authentikey(&self) -> [u8; 33] {
        self.authentikey.serialize()
    }

    /// Marks this identity as confirmed only when it matches an independently
    /// stored Authentikey supplied by the caller.
    pub fn confirm(
        &self,
        trusted_authentikey: &[u8; 33],
    ) -> Result<ConfirmedCardIdentity, SatochipError> {
        let trusted = ConfirmedCardIdentity::from_trusted_authentikey_for_profile(
            trusted_authentikey,
            self.profile,
        )?;
        if trusted.authentikey != self.authentikey {
            return Err(SatochipError::IdentityMismatch);
        }
        Ok(trusted)
    }
}

impl fmt::Debug for CardIdentity {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("CardIdentity(<public key>)")
    }
}

/// Authentikey identity trusted for a session: compared with an independent
/// source, or bound to the handshake of a first-use channel.
pub struct ConfirmedCardIdentity {
    authentikey: PublicKey,
    profile: CardProfile,
}

impl ConfirmedCardIdentity {
    /// Compressed SEC1 Authentikey.
    pub fn authentikey(&self) -> [u8; 33] {
        self.authentikey.serialize()
    }

    pub(crate) fn profile(&self) -> CardProfile {
        self.profile
    }

    pub(crate) fn public_key(&self) -> &PublicKey {
        &self.authentikey
    }

    /// Wraps an Authentikey obtained from an independent trusted source.
    /// Callers must not use an unverified card response as that source.
    pub fn from_trusted_authentikey(trusted_authentikey: &[u8; 33]) -> Result<Self, SatochipError> {
        Self::from_trusted_authentikey_for_profile(trusted_authentikey, CardProfile::V0_12)
    }

    /// Wraps an independently trusted key with its expected protocol profile.
    pub fn from_trusted_authentikey_for_profile(
        trusted_authentikey: &[u8; 33],
        profile: CardProfile,
    ) -> Result<Self, SatochipError> {
        let authentikey = PublicKey::from_slice(trusted_authentikey)
            .map_err(|_| SatochipError::InvalidAuthentikey)?;
        Ok(Self {
            authentikey,
            profile,
        })
    }
}

impl fmt::Debug for ConfirmedCardIdentity {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ConfirmedCardIdentity(<public key>)")
    }
}

pub(crate) struct ExtendedKey {
    pub(crate) chain_code: [u8; 32],
    pub(crate) public_key: PublicKey,
}

struct SessionState {
    secure_channel: SecureChannel,
    ended: bool,
}

impl SessionState {
    fn close(&mut self, channel: &dyn oms_signer_api::CardChannel) {
        if !self.ended {
            self.secure_channel.close(channel);
            self.ended = true;
        }
    }
}

/// Authenticated, identity-verified Satochip channel prior to PIN verification.
///
/// Dropping this handle without unlocking closes the underlying card channel and
/// clears the secure-channel session keys.
pub struct VerifiedSatochipChannel {
    channel: Arc<dyn oms_signer_api::CardChannel>,
    authentikey: PublicKey,
    secure_channel: Option<SecureChannel>,
    schnorr: bool,
}

impl fmt::Debug for VerifiedSatochipChannel {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

impl Drop for VerifiedSatochipChannel {
    fn drop(&mut self) {
        if let Some(mut secure_channel) = self.secure_channel.take() {
            secure_channel.close(self.channel.as_ref());
        }
    }
}

/// A single-tap Satochip session. Dropping or ending it closes the card channel
/// and clears the secure-channel keys; reauthorization creates a new instance.
pub struct SatochipSigner {
    channel: Arc<dyn oms_signer_api::CardChannel>,
    authentikey: PublicKey,
    session: Mutex<SessionState>,
    schnorr: bool,
}

impl SatochipSigner {
    /// Runs the restricted first-use flow: SELECT, status rejection checks,
    /// one PIN verification, one Authentikey read, then channel close.
    pub fn bootstrap_identity(
        channel: &dyn oms_signer_api::CardChannel,
        pin: SecretPin,
    ) -> Result<CardIdentity, SatochipError> {
        let mut random = SystemRandom;
        Self::bootstrap_identity_with_random(channel, pin, &mut random)
    }

    /// Session first-use authorization on one tap with one PIN: SELECT, status
    /// rejection checks, one PIN verification, one Authentikey read, then the
    /// Authentikey must have signed this channel's handshake. The returned
    /// identity is trusted only for the current session.
    pub fn authorize_first_use(
        channel: Arc<dyn oms_signer_api::CardChannel>,
        pin: SecretPin,
    ) -> Result<(Self, ConfirmedCardIdentity), SatochipError> {
        let mut random = SystemRandom;
        Self::authorize_first_use_with_random(channel, pin, &mut random)
    }

    /// Opens a fresh, identity-verified secure channel and explicitly verifies
    /// the PIN. The PIN is discarded before the signer is returned.
    pub fn authorize(
        channel: Arc<dyn oms_signer_api::CardChannel>,
        pin: SecretPin,
        identity: ConfirmedCardIdentity,
    ) -> Result<Self, SatochipError> {
        let mut random = SystemRandom;
        Self::authorize_with_random(channel, pin, identity, &mut random)
    }

    /// Ends this tap session and immediately clears the channel keys.
    pub fn end_session(&self) {
        let mut state = self.lock_session();
        state.close(self.channel.as_ref());
    }

    pub(crate) fn bootstrap_identity_with_random(
        channel: &dyn oms_signer_api::CardChannel,
        pin: SecretPin,
        random: &mut dyn RandomSource,
    ) -> Result<CardIdentity, SatochipError> {
        let (mut secure_channel, authentikey, _schnorr) =
            read_unbound_identity(channel, pin, random, CardProfile::V0_12)?;
        secure_channel.close(channel);
        Ok(CardIdentity {
            authentikey,
            profile: CardProfile::V0_12,
        })
    }

    pub(crate) fn authorize_first_use_with_random(
        channel: Arc<dyn oms_signer_api::CardChannel>,
        pin: SecretPin,
        random: &mut dyn RandomSource,
    ) -> Result<(Self, ConfirmedCardIdentity), SatochipError> {
        Self::authorize_first_use_for_profile_with_random(channel, pin, CardProfile::V0_12, random)
    }

    /// Authorizes the selected profile; a mismatch is rejected before sending PIN.
    pub fn authorize_first_use_for_profile(
        channel: Arc<dyn oms_signer_api::CardChannel>,
        pin: SecretPin,
        profile: CardProfile,
    ) -> Result<(Self, ConfirmedCardIdentity), SatochipError> {
        Self::authorize_first_use_for_profile_with_random(channel, pin, profile, &mut SystemRandom)
    }

    pub(crate) fn authorize_first_use_for_profile_with_random(
        channel: Arc<dyn oms_signer_api::CardChannel>,
        pin: SecretPin,
        profile: CardProfile,
        random: &mut dyn RandomSource,
    ) -> Result<(Self, ConfirmedCardIdentity), SatochipError> {
        let (mut secure_channel, authentikey, schnorr) =
            read_unbound_identity(channel.as_ref(), pin, random, profile)?;
        secure_channel
            .bind_identity(channel.as_ref(), &authentikey)
            .map_err(|error| match error {
                ProtocolError::Signature => SatochipError::IdentityMismatch,
                other => SatochipError::from_protocol(other),
            })?;
        Ok((
            Self {
                channel,
                authentikey,
                schnorr,
                session: Mutex::new(SessionState {
                    secure_channel,
                    ended: false,
                }),
            },
            ConfirmedCardIdentity {
                authentikey,
                profile,
            },
        ))
    }

    /// Opens a fresh, identity-verified secure channel before touching any PIN.
    pub fn open_locked_channel(
        channel: Arc<dyn oms_signer_api::CardChannel>,
        identity: ConfirmedCardIdentity,
    ) -> Result<VerifiedSatochipChannel, SatochipError> {
        let mut random = SystemRandom;
        Self::open_locked_channel_with_random(channel, identity, &mut random)
    }

    /// Sends one PIN inside a pre-verified secure channel and returns an active signer.
    pub fn unlock_channel(
        mut verified: VerifiedSatochipChannel,
        pin: SecretPin,
    ) -> Result<Self, SatochipError> {
        let mut secure_channel = verified
            .secure_channel
            .take()
            .ok_or(SatochipError::SessionEnded)?;
        let channel = Arc::clone(&verified.channel);
        let authentikey = verified.authentikey;
        let schnorr = verified.schnorr;

        let pin_command = CommandApdu::new(
            apdu::CLA_SATOCHIP,
            apdu::INS_VERIFY_PIN,
            0,
            0,
            pin.as_slice(),
        );
        let pin_result = secure_channel.transact(channel.as_ref(), &pin_command);
        drop(pin);
        match pin_result {
            Ok(response) if response.as_slice().is_empty() => {}
            Ok(_) => {
                secure_channel.close(channel.as_ref());
                return Err(SatochipError::InvalidResponse);
            }
            Err(error) => return Err(SatochipError::from_protocol(error)),
        }

        Ok(Self {
            channel,
            authentikey,
            schnorr,
            session: Mutex::new(SessionState {
                secure_channel,
                ended: false,
            }),
        })
    }

    pub(crate) fn open_locked_channel_with_random(
        channel: Arc<dyn oms_signer_api::CardChannel>,
        identity: ConfirmedCardIdentity,
        random: &mut dyn RandomSource,
    ) -> Result<VerifiedSatochipChannel, SatochipError> {
        let status = match select_and_validate(channel.as_ref(), identity.profile) {
            Ok(status) => status,
            Err(error) => {
                channel.close();
                return Err(error);
            }
        };
        let schnorr = status.profile == CardProfile::V0_16 && status.schnorr_policy == 0;

        let (mut secure_channel, handshake) = SecureChannel::open_for_profile(
            channel.as_ref(),
            random,
            Some(&identity.authentikey),
            identity.profile,
        )
        .map_err(SatochipError::from_protocol)?;
        if !handshake.authentikey_signature_verified() {
            secure_channel.close(channel.as_ref());
            return Err(SatochipError::InvalidAuthentikey);
        }

        Ok(VerifiedSatochipChannel {
            channel,
            authentikey: identity.authentikey,
            secure_channel: Some(secure_channel),
            schnorr,
        })
    }

    pub(crate) fn authorize_with_random(
        channel: Arc<dyn oms_signer_api::CardChannel>,
        pin: SecretPin,
        identity: ConfirmedCardIdentity,
        random: &mut dyn RandomSource,
    ) -> Result<Self, SatochipError> {
        let verified = Self::open_locked_channel_with_random(channel, identity, random)?;
        Self::unlock_channel(verified, pin)
    }

    fn lock_session(&self) -> MutexGuard<'_, SessionState> {
        self.session
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    fn get_account_inner(
        &self,
        state: &mut SessionState,
        path: &DerivationPath,
    ) -> Result<AccountInfo, SatochipError> {
        if state.ended {
            return Err(SatochipError::SessionEnded);
        }
        let root_path = DerivationPath::new(Vec::new()).map_err(|_| SatochipError::Internal)?;
        let root = derive_extended_key(
            &mut state.secure_channel,
            self.channel.as_ref(),
            &root_path,
            &self.authentikey,
        )?;
        let target = if path.children().is_empty() {
            ExtendedKey {
                chain_code: root.chain_code,
                public_key: root.public_key,
            }
        } else {
            derive_extended_key(
                &mut state.secure_channel,
                self.channel.as_ref(),
                path,
                &self.authentikey,
            )?
        };

        let parent_fingerprint = if path.children().is_empty() {
            [0; 4]
        } else if path.children().len() == 1 {
            fingerprint(&root.public_key)
        } else {
            let parent_path =
                DerivationPath::new(path.children()[..path.children().len() - 1].to_vec())
                    .map_err(|_| SatochipError::Internal)?;
            let parent = derive_extended_key(
                &mut state.secure_channel,
                self.channel.as_ref(),
                &parent_path,
                &self.authentikey,
            )?;
            fingerprint(&parent.public_key)
        };

        Ok(AccountInfo {
            master_fingerprint: fingerprint(&root.public_key),
            path: path.clone(),
            parent_fingerprint,
            chain_code: target.chain_code,
            public_key: target.public_key.serialize(),
        })
    }

    fn sign_item(
        &self,
        state: &mut SessionState,
        item: &SigningItem,
    ) -> Result<Signature, SatochipError> {
        if item.path.children().len() > MAX_CARD_PATH_DEPTH {
            return Err(SatochipError::PathTooDeep);
        }
        let expected = PublicKey::from_slice(&item.expected_public_key)
            .map_err(|_| SatochipError::PublicKeyMismatch)?;
        let derived = derive_extended_key(
            &mut state.secure_channel,
            self.channel.as_ref(),
            &item.path,
            &self.authentikey,
        )?;
        if derived.public_key != expected {
            return Err(SatochipError::PublicKeyMismatch);
        }

        if item.algorithm == SignatureAlgorithm::Schnorr {
            if !self.schnorr {
                return Err(SatochipError::InvalidSignature);
            }
            let output = item
                .bip86_output_key
                .ok_or(SatochipError::PublicKeyMismatch)?;
            // Stage a fresh no-tree tweak for every signature, including after reconnection.
            let tweak = CommandApdu::new(apdu::CLA_SATOCHIP, 0x7C, 0xFF, 0, &[0]);
            let response = state
                .secure_channel
                .transact(self.channel.as_ref(), &tweak)
                .map_err(SatochipError::from_protocol)?;
            let bytes = response.as_slice();
            if bytes.len() < 2 + 65 + 2 || bytes[..2] != [0, 65] {
                return Err(SatochipError::InvalidResponse);
            }
            let public =
                PublicKey::from_slice(&bytes[2..67]).map_err(|_| SatochipError::InvalidResponse)?;
            let length = read_signature_length(bytes, 67)?;
            if bytes.len() != 69 + length {
                return Err(SatochipError::InvalidResponse);
            }
            verify_signature(&bytes[..67], &bytes[69..], &self.authentikey)
                .map_err(SatochipError::from_protocol)?;
            if public.x_only_public_key().0.serialize() != output {
                return Err(SatochipError::PublicKeyMismatch);
            }
            let command = CommandApdu::new(apdu::CLA_SATOCHIP, 0x7B, 0, 0, &item.sighash);
            let response = state
                .secure_channel
                .transact(self.channel.as_ref(), &command)
                .map_err(SatochipError::from_protocol)?;
            let signature = bitcoin::secp256k1::schnorr::Signature::from_slice(response.as_slice())
                .map_err(|_| SatochipError::InvalidSignature)?;
            bitcoin::secp256k1::Secp256k1::verification_only()
                .verify_schnorr(
                    &signature,
                    &bitcoin::secp256k1::Message::from_digest(item.sighash),
                    &public.x_only_public_key().0,
                )
                .map_err(|_| SatochipError::InvalidSignature)?;
            return Ok(Signature {
                algorithm: SignatureAlgorithm::Schnorr,
                bytes: response.as_slice().to_vec(),
            });
        }
        if item.bip86_output_key.is_some() {
            return Err(SatochipError::PublicKeyMismatch);
        }
        let command = CommandApdu::new(
            apdu::CLA_SATOCHIP,
            apdu::INS_SIGN_TRANSACTION_HASH,
            0xFF,
            0,
            &item.sighash,
        );
        let response = state
            .secure_channel
            .transact(self.channel.as_ref(), &command)
            .map_err(SatochipError::from_protocol)?;
        if response.as_slice().is_empty() || response.as_slice().len() > MAX_DER_SIGNATURE_LEN {
            return Err(SatochipError::InvalidSignature);
        }
        let signature =
            verify_prehashed_signature(&item.sighash, response.as_slice(), &derived.public_key)
                .map_err(SatochipError::from_protocol)?;
        Ok(Signature {
            algorithm: SignatureAlgorithm::Ecdsa,
            bytes: signature.serialize_der().to_vec(),
        })
    }

    #[cfg(test)]
    pub(crate) fn session_is_closed_and_zeroized(&self) -> bool {
        let state = self.lock_session();
        state.ended && state.secure_channel.keys_are_zeroized()
    }
}

impl fmt::Debug for SatochipSigner {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

impl Drop for SatochipSigner {
    fn drop(&mut self) {
        let state = self
            .session
            .get_mut()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        state.close(self.channel.as_ref());
    }
}

impl Signer for SatochipSigner {
    fn capabilities(&self) -> Capabilities {
        Capabilities {
            backend_id: "satochip",
            algorithms: if self.schnorr {
                vec![SignatureAlgorithm::Ecdsa, SignatureAlgorithm::Schnorr]
            } else {
                vec![SignatureAlgorithm::Ecdsa]
            },
            script_types: {
                let mut types = vec![
                    ScriptType::P2pkh,
                    ScriptType::P2shP2wpkh,
                    ScriptType::P2wpkh,
                ];
                if self.schnorr {
                    types.push(ScriptType::P2tr);
                }
                types
            },
        }
    }

    fn get_account(&self, path: &DerivationPath) -> Result<AccountInfo, SignerError> {
        if path.children().len() > MAX_CARD_PATH_DEPTH {
            return Err(SignerError::InvalidPath);
        }
        let mut state = self.lock_session();
        let result = self.get_account_inner(&mut state, path);
        if result.is_err() {
            state.close(self.channel.as_ref());
        }
        result.map_err(SatochipError::signer_error)
    }

    fn sign(
        &self,
        plan: &SigningPlan,
        listener: &dyn SignProgressListener,
        cancel: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        let mut state = self.lock_session();
        if state.ended {
            return Err(SignerError::SessionEnded);
        }
        for (item_index, item) in plan.items().iter().enumerate() {
            if cancel.is_cancelled() {
                state.close(self.channel.as_ref());
                return Ok(SignOutcome::Cancelled);
            }
            if !self.channel.is_connected() {
                state.close(self.channel.as_ref());
                return Ok(SignOutcome::Interrupted(InterruptReason::Disconnected));
            }
            if item.algorithm == SignatureAlgorithm::Schnorr && !self.schnorr {
                listener.on_item(ItemResult {
                    id: item.id,
                    outcome: Err(ItemFailure::UnsupportedAlgorithm),
                });
                continue;
            }
            if item.path.children().len() > MAX_CARD_PATH_DEPTH {
                listener.on_item(ItemResult {
                    id: item.id,
                    outcome: Err(ItemFailure::DeviceRejected),
                });
                continue;
            }

            match self.sign_item(&mut state, item) {
                Ok(signature) => listener.on_item(ItemResult {
                    id: item.id,
                    outcome: Ok(signature),
                }),
                Err(SatochipError::PublicKeyMismatch) => listener.on_item(ItemResult {
                    id: item.id,
                    outcome: Err(ItemFailure::PublicKeyMismatch),
                }),
                Err(error) => {
                    if let Some(reason) = error.interrupt_reason() {
                        state.close(self.channel.as_ref());
                        return Ok(SignOutcome::Interrupted(reason));
                    }
                    state.close(self.channel.as_ref());
                    let failure = match error {
                        SatochipError::CardRejected(_) | SatochipError::InvalidSignature => {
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
                state.close(self.channel.as_ref());
                return Ok(SignOutcome::Cancelled);
            }
        }
        Ok(SignOutcome::Completed)
    }
}

/// Runs SELECT, status checks, one PIN and one Authentikey read on a channel
/// opened without a trusted Authentikey. On success the channel is still open
/// but accepts no further command until the returned key is bound; every
/// failure closes the channel.
fn read_unbound_identity(
    channel: &dyn oms_signer_api::CardChannel,
    pin: SecretPin,
    random: &mut dyn RandomSource,
    profile: CardProfile,
) -> Result<(SecureChannel, PublicKey, bool), SatochipError> {
    let status = match select_and_validate(channel, profile) {
        Ok(status) => status,
        Err(error) => {
            channel.close();
            return Err(error);
        }
    };
    let schnorr = status.profile == CardProfile::V0_16 && status.schnorr_policy == 0;

    let (mut secure_channel, handshake) =
        SecureChannel::open_for_profile(channel, random, None, profile)
            .map_err(SatochipError::from_protocol)?;
    if handshake.authentikey_signature_verified() {
        secure_channel.close(channel);
        return Err(SatochipError::InvalidAuthentikey);
    }

    let pin_command = CommandApdu::new(
        apdu::CLA_SATOCHIP,
        apdu::INS_VERIFY_PIN,
        0,
        0,
        pin.as_slice(),
    );
    let pin_result = secure_channel.transact(channel, &pin_command);
    drop(pin);
    match pin_result {
        Ok(response) if response.as_slice().is_empty() => {}
        Ok(_) => {
            secure_channel.close(channel);
            return Err(SatochipError::InvalidResponse);
        }
        Err(error) => return Err(SatochipError::from_protocol(error)),
    }

    let command = CommandApdu::new(
        apdu::CLA_SATOCHIP,
        match profile {
            CardProfile::V0_12 => apdu::INS_BIP32_GET_AUTHENTIKEY,
            CardProfile::V0_16 => apdu::INS_GET_AUTHENTIKEY,
        },
        0,
        0,
        &[],
    );
    let response = secure_channel
        .transact(channel, &command)
        .map_err(SatochipError::from_protocol)?;
    match parse_authentikey_response(response.as_slice()) {
        Ok(authentikey) => Ok((secure_channel, authentikey, schnorr)),
        Err(error) => {
            secure_channel.close(channel);
            Err(error)
        }
    }
}

fn select_and_validate(
    channel: &dyn oms_signer_api::CardChannel,
    profile: CardProfile,
) -> Result<crate::profile::CardStatus, SatochipError> {
    let status = crate::profile::select(channel, profile)?;
    status.validate_signing()?;
    Ok(status)
}

#[cfg(test)]
pub(crate) fn validate_status(status: &[u8]) -> Result<(), SatochipError> {
    let profile = if status.len() == 18 {
        CardProfile::V0_16
    } else {
        CardProfile::V0_12
    };
    crate::profile::CardStatus::parse(profile, status)?.validate_signing()
}

pub(crate) fn parse_authentikey_response(response: &[u8]) -> Result<PublicKey, SatochipError> {
    if response.len() < 2 + 32 + 2 + 8 {
        return Err(SatochipError::InvalidAuthentikey);
    }
    let data_len = usize::from(u16::from_be_bytes([response[0], response[1]]));
    if data_len != 32 {
        return Err(SatochipError::InvalidAuthentikey);
    }
    let signature_length_offset = 2 + data_len;
    let signature_len = read_signature_length(response, signature_length_offset)?;
    let signature_start = signature_length_offset + 2;
    let signature_end = signature_start
        .checked_add(signature_len)
        .ok_or(SatochipError::InvalidAuthentikey)?;
    if signature_end != response.len() || signature_len > MAX_DER_SIGNATURE_LEN {
        return Err(SatochipError::InvalidAuthentikey);
    }
    let signature = &response[signature_start..signature_end];
    parse_der_signature(signature).map_err(SatochipError::from_protocol)?;
    let public_key = recover_key_for_x(&response[..2 + data_len], signature, &response[2..34])
        .map_err(|error| match error {
            ProtocolError::Signature => SatochipError::InvalidSignature,
            _ => SatochipError::InvalidAuthentikey,
        })?;
    Ok(public_key)
}

pub(crate) fn parse_extended_key_response(
    response: &[u8],
    authentikey: &PublicKey,
) -> Result<ExtendedKey, SatochipError> {
    if response.len() < 32 + 2 + 32 + 2 + 8 + 2 + 8 {
        return Err(SatochipError::InvalidExtendedKey);
    }
    let chain_code = response[..32]
        .try_into()
        .map_err(|_| SatochipError::InvalidExtendedKey)?;
    let key_length_word = u16::from_be_bytes([response[32], response[33]]);
    if key_length_word != 32 {
        return Err(SatochipError::InvalidExtendedKey);
    }
    let x_coordinate = &response[34..66];
    let child_signature_length_offset = 66;
    let child_signature_len = read_signature_length(response, child_signature_length_offset)?;
    if child_signature_len > MAX_DER_SIGNATURE_LEN {
        return Err(SatochipError::InvalidExtendedKey);
    }
    let child_signature_start = child_signature_length_offset + 2;
    let child_signature_end = child_signature_start
        .checked_add(child_signature_len)
        .ok_or(SatochipError::InvalidExtendedKey)?;
    let child_signature = response
        .get(child_signature_start..child_signature_end)
        .ok_or(SatochipError::InvalidExtendedKey)?;
    let authentikey_signature_len = read_signature_length(response, child_signature_end)?;
    if authentikey_signature_len > MAX_DER_SIGNATURE_LEN {
        return Err(SatochipError::InvalidExtendedKey);
    }
    let authentikey_signature_start = child_signature_end + 2;
    let authentikey_signature_end = authentikey_signature_start
        .checked_add(authentikey_signature_len)
        .ok_or(SatochipError::InvalidExtendedKey)?;
    let authentikey_signature = response
        .get(authentikey_signature_start..authentikey_signature_end)
        .ok_or(SatochipError::InvalidExtendedKey)?;
    if authentikey_signature_end != response.len() {
        return Err(SatochipError::InvalidExtendedKey);
    }

    parse_der_signature(child_signature).map_err(SatochipError::from_protocol)?;
    let public_key = recover_key_for_x(
        &response[..child_signature_length_offset],
        child_signature,
        x_coordinate,
    )
    .map_err(|error| match error {
        ProtocolError::Signature => SatochipError::InvalidSignature,
        _ => SatochipError::InvalidExtendedKey,
    })?;
    verify_signature(
        &response[..child_signature_end],
        authentikey_signature,
        authentikey,
    )
    .map_err(|_| SatochipError::InvalidSignature)?;

    Ok(ExtendedKey {
        chain_code,
        public_key,
    })
}

fn read_signature_length(input: &[u8], offset: usize) -> Result<usize, SatochipError> {
    let length_end = offset
        .checked_add(2)
        .ok_or(SatochipError::InvalidResponse)?;
    let length_bytes = input
        .get(offset..length_end)
        .ok_or(SatochipError::InvalidResponse)?;
    let length = usize::from(u16::from_be_bytes([length_bytes[0], length_bytes[1]]));
    if length == 0 || length > MAX_DER_SIGNATURE_LEN {
        return Err(SatochipError::InvalidResponse);
    }
    Ok(length)
}

fn derive_extended_key(
    secure_channel: &mut SecureChannel,
    channel: &dyn oms_signer_api::CardChannel,
    path: &DerivationPath,
    authentikey: &PublicKey,
) -> Result<ExtendedKey, SatochipError> {
    let depth = path.children().len();
    if depth > MAX_CARD_PATH_DEPTH {
        return Err(SatochipError::PathTooDeep);
    }
    let mut path_bytes = Vec::with_capacity(depth * 4);
    for child in path.children() {
        path_bytes.extend_from_slice(&child.to_u32().to_be_bytes());
    }
    let command = CommandApdu::new(
        apdu::CLA_SATOCHIP,
        apdu::INS_BIP32_GET_EXTENDED_KEY,
        depth as u8,
        0,
        &path_bytes,
    );
    let response = secure_channel
        .transact(channel, &command)
        .map_err(SatochipError::from_protocol)?;
    parse_extended_key_response(response.as_slice(), authentikey)
}

fn fingerprint(public_key: &PublicKey) -> [u8; 4] {
    let hash = hash160::Hash::hash(&public_key.serialize()).to_byte_array();
    hash[..4]
        .try_into()
        .expect("HASH160 fingerprint has at least four bytes")
}
