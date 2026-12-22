//! Satochip 0.12 / 0.5 and 0.16 / 0.1 secure-channel framing.
//!
//! Card responses have no MAC. The response IV counter is checked for ordering,
//! but that check does not authenticate ciphertext or its source.

use aes::Aes128;
use aes::cipher::{BlockModeDecrypt, BlockModeEncrypt, KeyIvInit, block_padding::Pkcs7};
use bitcoin::secp256k1::{
    Message, PublicKey, Secp256k1, SecretKey, ecdh,
    ecdsa::{RecoverableSignature, RecoveryId, Signature},
};
use hmac::{Hmac, KeyInit, Mac};
use oms_signer_api::CardChannel;
use sha1::Sha1;
use sha2::{Digest, Sha256};
use zeroize::Zeroizing;

use crate::{
    CardProfile, ProtocolError, RandomSource, apdu,
    random::SystemRandom,
    secret::{SecretArray, SecretBuffer, UpstreamSecretKey},
};

type HmacSha1 = Hmac<Sha1>;
type Aes128CbcEnc = cbc::Encryptor<Aes128>;
type Aes128CbcDec = cbc::Decryptor<Aes128>;

const IV_RANDOM_LEN: usize = 12;
const IV_LEN: usize = 16;
const AES_BLOCK_LEN: usize = 16;
const MAC_LEN: usize = 20;
const MAX_RESPONSE_CIPHERTEXT_LEN: usize = 224;
const MAX_REQUEST_CIPHERTEXT_LEN: usize = 208;
const MAX_DER_SIGNATURE_LEN: usize = 72;
const MAX_EPHEMERAL_KEY_ATTEMPTS: usize = 128;

pub(crate) struct SessionKeys {
    pub(crate) encryption: SecretArray<16>,
    pub(crate) mac: SecretArray<20>,
}

impl SessionKeys {
    fn clear(&mut self) {
        self.encryption.clear();
        self.mac.clear();
    }

    #[cfg(test)]
    fn is_zeroized(&self) -> bool {
        self.encryption.is_zeroized() && self.mac.is_zeroized()
    }
}

pub(crate) struct SecureChannel {
    keys: SessionKeys,
    next_request_counter: u32,
    identity_state: IdentityState,
    pending_binding: Option<HandshakeProof>,
    active: bool,
    initialization: bool,
    profile: CardProfile,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum IdentityState {
    Verified,
    NeedSetup,
    NeedPin,
    NeedFirstInitializationIdentity,
    NeedSecondInitializationIdentity,
    NeedAuthentikey,
    NeedBinding,
    Closed,
}

/// The handshake bytes signed by the card's Authentikey, retained so a
/// first-use channel can later bind the Authentikey it reads after the PIN.
struct HandshakeProof {
    signed_message: Vec<u8>,
    authentikey_signature: Vec<u8>,
    recovered_authentikey: Option<PublicKey>,
}

pub(crate) struct Handshake {
    peer_ephemeral_key: PublicKey,
    authentikey_signature_verified: bool,
    proof: Option<HandshakeProof>,
}

impl Handshake {
    /// False means the handshake signature has not been tied to a
    /// user-confirmed card identity.
    pub(crate) fn authentikey_signature_verified(&self) -> bool {
        self.authentikey_signature_verified
    }
}

impl SecureChannel {
    /// Opens a channel. Without a previously trusted Authentikey, the session
    /// can only verify the PIN, retrieve the Authentikey, and then must bind
    /// that key to this handshake before any other command. This first-use
    /// path cannot authenticate the card before the PIN is sent.
    #[cfg(test)]
    pub(crate) fn open(
        channel: &dyn CardChannel,
        expected_authentikey: Option<&PublicKey>,
    ) -> Result<(Self, Handshake), ProtocolError> {
        let mut random = SystemRandom;
        Self::open_with_random(channel, &mut random, expected_authentikey)
    }

    /// Reset identification reads the 0.16 Authentikey without a PIN.
    pub(crate) fn open_reset(
        channel: &dyn CardChannel,
        random: &mut dyn RandomSource,
        expected: Option<&PublicKey>,
    ) -> Result<Self, ProtocolError> {
        let (mut secure, _) =
            Self::open_for_profile(channel, random, expected, CardProfile::V0_16)?;
        if expected.is_none() {
            secure.identity_state = IdentityState::NeedAuthentikey;
        }
        Ok(secure)
    }

    /// Separate bootstrap policy; the signing bootstrap remains unchanged.
    pub(crate) fn open_initialization(
        channel: &dyn CardChannel,
        random: &mut dyn RandomSource,
        expected_authentikey: Option<&PublicKey>,
        needs_setup: bool,
        profile: CardProfile,
    ) -> Result<Self, ProtocolError> {
        let (mut secure, _) =
            Self::open_for_profile(channel, random, expected_authentikey, profile)?;
        secure.initialization = true;
        if expected_authentikey.is_none() && needs_setup {
            secure.identity_state = IdentityState::NeedSetup;
        }
        Ok(secure)
    }

    #[cfg(test)]
    pub(crate) fn open_with_random(
        channel: &dyn CardChannel,
        random: &mut dyn RandomSource,
        expected_authentikey: Option<&PublicKey>,
    ) -> Result<(Self, Handshake), ProtocolError> {
        Self::open_for_profile(channel, random, expected_authentikey, CardProfile::V0_12)
    }

    pub(crate) fn open_for_profile(
        channel: &dyn CardChannel,
        random: &mut dyn RandomSource,
        expected_authentikey: Option<&PublicKey>,
        profile: CardProfile,
    ) -> Result<(Self, Handshake), ProtocolError> {
        let result = establish_inner(channel, random, expected_authentikey, profile);
        if result.is_err() {
            channel.close();
        }
        result
    }

    /// Matches the card against `candidates` or recovers its self-reported key
    /// without a PIN. Protocol 0.16 reports its key in the handshake. Protocol
    /// 0.12 does not, so an unregistered 0.12 card is asked for a second
    /// handshake and its key is recovered from the two signatures.
    /// No session keys are retained and no encrypted commands are sent.
    pub(crate) fn probe_handshake(
        channel: &dyn CardChannel,
        random: &mut dyn RandomSource,
        profile: CardProfile,
        candidates: &[PublicKey],
    ) -> Result<HandshakeProbeResult, ProtocolError> {
        let result = probe_handshake_inner(channel, random, profile, candidates);
        if result.is_err() {
            channel.close();
        }
        result
    }

    pub(crate) fn transact(
        &mut self,
        channel: &dyn CardChannel,
        command: &apdu::CommandApdu<'_>,
    ) -> Result<SecretBuffer, ProtocolError> {
        let mut random = SystemRandom;
        self.transact_with_random(channel, &mut random, command)
    }
}

pub(crate) enum HandshakeProbeResult {
    Matched(PublicKey),
    UnregisteredV0_16(PublicKey),
    UnregisteredV0_12(PublicKey),
}

fn exchange_handshake(
    channel: &dyn CardChannel,
    random: &mut dyn RandomSource,
    expected_authentikey: Option<&PublicKey>,
    profile: CardProfile,
) -> Result<(Handshake, UpstreamSecretKey), ProtocolError> {
    let ephemeral_secret = random_ephemeral_secret(random)?;
    let secret_key = UpstreamSecretKey::from_bytes(ephemeral_secret.as_array())
        .ok_or(ProtocolError::PublicKey)?;
    let secp = Secp256k1::new();
    let client_public_key = PublicKey::from_secret_key(&secp, secret_key.get());
    let client_public_key_bytes = client_public_key.serialize_uncompressed();
    let command = apdu::encode_short(&apdu::CommandApdu::new(
        apdu::CLA_SATOCHIP,
        apdu::INS_INIT_SECURE_CHANNEL,
        0,
        0,
        &client_public_key_bytes,
    ))?;
    drop(ephemeral_secret);
    let response = channel.transmit(command.as_slice())?;
    let response = apdu::parse_response(&response)?;
    if response.status_word != 0x9000 {
        return Err(ProtocolError::StatusWord(response.status_word));
    }

    let handshake = parse_handshake(response.data, expected_authentikey, profile)?;
    Ok((handshake, secret_key))
}

fn probe_handshake_inner(
    channel: &dyn CardChannel,
    random: &mut dyn RandomSource,
    profile: CardProfile,
    candidates: &[PublicKey],
) -> Result<HandshakeProbeResult, ProtocolError> {
    let (handshake, secret_key) = exchange_handshake(channel, random, None, profile)?;
    drop(secret_key);
    let proof = handshake.proof.ok_or(ProtocolError::UnverifiedIdentity)?;
    match profile {
        CardProfile::V0_16 => {
            let recovered = proof
                .recovered_authentikey
                .ok_or(ProtocolError::UnverifiedIdentity)?;
            if candidates.contains(&recovered) {
                Ok(HandshakeProbeResult::Matched(recovered))
            } else {
                Ok(HandshakeProbeResult::UnregisteredV0_16(recovered))
            }
        }
        CardProfile::V0_12 => {
            for candidate in candidates {
                if verify_signature(
                    &proof.signed_message,
                    &proof.authentikey_signature,
                    candidate,
                )
                .is_ok()
                {
                    return Ok(HandshakeProbeResult::Matched(*candidate));
                }
            }
            let (second, secret_key) = exchange_handshake(channel, random, None, profile)?;
            drop(secret_key);
            let second = second.proof.ok_or(ProtocolError::UnverifiedIdentity)?;
            unique_common_signer(&proof, &second)
                .map(HandshakeProbeResult::UnregisteredV0_12)
                .ok_or(ProtocolError::UnverifiedIdentity)
        }
    }
}

/// One ECDSA signature fits several public keys, so a single 0.12 handshake
/// cannot name its signer. Only a key that fits both handshakes is accepted,
/// and only when no other key does.
fn unique_common_signer(first: &HandshakeProof, second: &HandshakeProof) -> Option<PublicKey> {
    let mut common = possible_signers(first).filter(|key| {
        verify_signature(&second.signed_message, &second.authentikey_signature, key).is_ok()
    });
    let key = common.next()?;
    common.all(|other| other == key).then_some(key)
}

fn possible_signers(proof: &HandshakeProof) -> impl Iterator<Item = PublicKey> + '_ {
    let compact = parse_der_signature(&proof.authentikey_signature)
        .ok()
        .map(|mut signature| {
            signature.normalize_s();
            signature.serialize_compact()
        });
    let message = digest_message(&proof.signed_message);
    let secp = Secp256k1::verification_only();
    (0..4).filter_map(move |id| {
        let recovery_id = RecoveryId::from_i32(id).ok()?;
        let signature = RecoverableSignature::from_compact(&compact?, recovery_id).ok()?;
        let key = secp.recover_ecdsa(&message, &signature).ok()?;
        verify_signature(&proof.signed_message, &proof.authentikey_signature, &key)
            .is_ok()
            .then_some(key)
    })
}

fn establish_inner(
    channel: &dyn CardChannel,
    random: &mut dyn RandomSource,
    expected_authentikey: Option<&PublicKey>,
    profile: CardProfile,
) -> Result<(SecureChannel, Handshake), ProtocolError> {
    let (mut handshake, secret_key) =
        exchange_handshake(channel, random, expected_authentikey, profile)?;
    let keys = derive_keys(&handshake.peer_ephemeral_key, secret_key.get())?;
    drop(secret_key);

    let verified = handshake.authentikey_signature_verified;
    let pending_binding = handshake.proof.take();
    Ok((
        SecureChannel {
            keys,
            next_request_counter: 1,
            identity_state: if verified {
                IdentityState::Verified
            } else {
                IdentityState::NeedPin
            },
            pending_binding,
            active: true,
            initialization: false,
            profile,
        },
        handshake,
    ))
}

impl SecureChannel {
    /// Sends one encrypted APDU. Any transport, status, framing, authentication,
    /// or padding error closes the card channel and ends this session.
    pub(crate) fn transact_with_random(
        &mut self,
        channel: &dyn CardChannel,
        random: &mut dyn RandomSource,
        command: &apdu::CommandApdu<'_>,
    ) -> Result<SecretBuffer, ProtocolError> {
        if !self.active {
            return Err(ProtocolError::Closed);
        }

        let result = self.transact_inner(channel, random, command);
        if result.is_err() {
            self.close(channel);
        }
        result
    }

    /// Binds the Authentikey read after the PIN on a first-use channel. The key
    /// must have signed this channel's handshake; otherwise the peer is not the
    /// card that owns that Authentikey and the channel is closed.
    pub(crate) fn bind_identity(
        &mut self,
        channel: &dyn CardChannel,
        authentikey: &PublicKey,
    ) -> Result<(), ProtocolError> {
        if !self.active {
            return Err(ProtocolError::Closed);
        }
        let result = match (self.identity_state, self.pending_binding.take()) {
            (IdentityState::NeedBinding, Some(proof))
                if proof
                    .recovered_authentikey
                    .is_none_or(|key| key == *authentikey) =>
            {
                verify_signature(
                    &proof.signed_message,
                    &proof.authentikey_signature,
                    authentikey,
                )
            }
            (IdentityState::NeedBinding, Some(_)) => Err(ProtocolError::Signature),
            _ => Err(ProtocolError::UnverifiedIdentity),
        };
        match result {
            Ok(()) => {
                self.identity_state = IdentityState::Verified;
                Ok(())
            }
            Err(error) => {
                self.close(channel);
                Err(error)
            }
        }
    }

    pub(crate) fn identity_verified(&self) -> bool {
        self.identity_state == IdentityState::Verified
    }

    pub(crate) fn close(&mut self, channel: &dyn CardChannel) {
        self.keys.clear();
        self.pending_binding = None;
        if self.active {
            self.active = false;
            self.identity_state = IdentityState::Closed;
            channel.close();
        }
    }

    #[cfg(test)]
    pub(crate) fn keys_are_zeroized(&self) -> bool {
        self.keys.is_zeroized()
    }

    fn transact_inner(
        &mut self,
        channel: &dyn CardChannel,
        random: &mut dyn RandomSource,
        command: &apdu::CommandApdu<'_>,
    ) -> Result<SecretBuffer, ProtocolError> {
        let allowed = match self.identity_state {
            IdentityState::Verified => true,
            IdentityState::NeedSetup => is_initialization_command(command, 0x2A),
            IdentityState::NeedPin => is_verify_pin_command(command),
            IdentityState::NeedFirstInitializationIdentity => is_initialization_command(
                command,
                if self.profile == CardProfile::V0_16 {
                    0xAD
                } else {
                    0x98
                },
            ),
            IdentityState::NeedSecondInitializationIdentity => is_initialization_command(
                command,
                if self.profile == CardProfile::V0_16 {
                    0x98
                } else {
                    0xAD
                },
            ),
            IdentityState::NeedAuthentikey => {
                command.cla == apdu::CLA_SATOCHIP
                    && command.ins
                        == match self.profile {
                            CardProfile::V0_12 => apdu::INS_BIP32_GET_AUTHENTIKEY,
                            CardProfile::V0_16 => apdu::INS_GET_AUTHENTIKEY,
                        }
                    && command.p1 == 0
                    && command.p2 == 0
                    && command.data.is_empty()
            }
            IdentityState::NeedBinding | IdentityState::Closed => false,
        };
        if !allowed {
            return Err(ProtocolError::UnverifiedIdentity);
        }

        let plaintext = apdu::encode_short(command)?;
        let counter = self.next_request_counter;
        let next_counter = counter.checked_add(2).ok_or(ProtocolError::Counter)?;
        self.next_request_counter = next_counter;

        let outer = build_request_apdu(&self.keys, random, counter, plaintext.as_slice())?;
        let response = channel.transmit(outer.as_slice())?;
        let response = apdu::parse_response(&response)?;
        if response.status_word != 0x9000 {
            return Err(ProtocolError::StatusWord(response.status_word));
        }

        let plaintext = if is_verify_pin_command(command)
            || (self.identity_state == IdentityState::Verified && is_change_pin_command(command))
            || (self.profile == CardProfile::V0_16
                && self.identity_state == IdentityState::Verified
                && command.cla == apdu::CLA_SATOCHIP
                && command.ins == 0xFD
                && command.p1 == 0xAA
                && command.p2 == 0x55
                && command.data.is_empty())
            || (self.initialization && is_initialization_command(command, 0x2A))
        {
            // VERIFY_PIN, CHANGE_PIN, factory reset, and initialization SETUP return
            // only outer 0x9000 rather than an encrypted empty body.
            if response.data.is_empty() {
                SecretBuffer::new(Vec::new())
            } else {
                return Err(ProtocolError::InvalidEnvelope);
            }
        } else {
            let (iv, ciphertext) = parse_response_envelope(response.data)?;
            let response_counter = counter.checked_add(1).ok_or(ProtocolError::Counter)?;
            if u32::from_be_bytes([iv[12], iv[13], iv[14], iv[15]]) != response_counter {
                return Err(ProtocolError::Counter);
            }
            decrypt_response(&self.keys, iv, ciphertext)?
        };
        match self.identity_state {
            IdentityState::NeedSetup => self.identity_state = IdentityState::NeedPin,
            IdentityState::NeedPin => {
                self.identity_state = if self.initialization {
                    IdentityState::NeedFirstInitializationIdentity
                } else {
                    IdentityState::NeedAuthentikey
                }
            }
            IdentityState::NeedFirstInitializationIdentity => {
                self.identity_state = IdentityState::NeedSecondInitializationIdentity
            }
            IdentityState::NeedSecondInitializationIdentity => {
                self.identity_state = IdentityState::NeedBinding
            }
            IdentityState::NeedAuthentikey => self.identity_state = IdentityState::NeedBinding,
            IdentityState::Verified | IdentityState::NeedBinding | IdentityState::Closed => {}
        }
        Ok(plaintext)
    }
}

fn is_initialization_command(command: &apdu::CommandApdu<'_>, ins: u8) -> bool {
    command.cla == apdu::CLA_SATOCHIP
        && command.ins == ins
        && command.p1 == 0
        && command.p2 == 0
        && (ins == 0x2A || command.data.is_empty())
}

fn is_verify_pin_command(command: &apdu::CommandApdu<'_>) -> bool {
    command.cla == apdu::CLA_SATOCHIP
        && command.ins == apdu::INS_VERIFY_PIN
        && command.p1 == 0
        && command.p2 == 0
        && !command.data.is_empty()
}

fn is_change_pin_command(command: &apdu::CommandApdu<'_>) -> bool {
    command.cla == apdu::CLA_SATOCHIP
        && command.ins == apdu::INS_CHANGE_PIN
        && command.p1 == 0
        && command.p2 == 0
        && !command.data.is_empty()
}

fn random_ephemeral_secret(
    random: &mut dyn RandomSource,
) -> Result<SecretArray<32>, ProtocolError> {
    for _ in 0..MAX_EPHEMERAL_KEY_ATTEMPTS {
        let mut bytes = Zeroizing::new([0u8; 32]);
        random.fill_bytes(&mut bytes[..])?;
        if let Some(key) = UpstreamSecretKey::from_bytes(&bytes) {
            drop(key);
            return Ok(SecretArray::new(*bytes));
        }
    }
    Err(ProtocolError::Random)
}

pub(crate) fn derive_keys(
    peer_public_key: &PublicKey,
    ephemeral_secret: &SecretKey,
) -> Result<SessionKeys, ProtocolError> {
    // Satochip uses the raw ECDH point's X coordinate. `SharedSecret::new`
    // hashes it, so use the explicitly documented raw-point API instead.
    let shared_point =
        SecretArray::new(ecdh::shared_secret_point(peer_public_key, ephemeral_secret));
    let mut encryption = Zeroizing::new([0u8; 16]);
    let mut mac = Zeroizing::new([0u8; 20]);
    hmac_sha1(
        &shared_point.as_array()[..32],
        b"sc_key",
        &mut encryption[..],
    )?;
    hmac_sha1(&shared_point.as_array()[..32], b"sc_mac", &mut mac[..])?;

    Ok(SessionKeys {
        encryption: SecretArray::new(*encryption),
        mac: SecretArray::new(*mac),
    })
}

fn hmac_sha1(key: &[u8], data: &[u8], output: &mut [u8]) -> Result<(), ProtocolError> {
    let mut mac = HmacSha1::new_from_slice(key).map_err(|_| ProtocolError::Encryption)?;
    mac.update(data);
    let result = Zeroizing::new(mac.finalize().into_bytes());
    if output.len() > result.len() {
        return Err(ProtocolError::Encryption);
    }
    output.copy_from_slice(&result[..output.len()]);
    Ok(())
}

fn build_request_apdu(
    keys: &SessionKeys,
    random: &mut dyn RandomSource,
    counter: u32,
    plaintext: &[u8],
) -> Result<SecretBuffer, ProtocolError> {
    let mut iv = Zeroizing::new([0u8; IV_LEN]);
    random.fill_bytes(&mut iv[..IV_RANDOM_LEN])?;
    iv[IV_RANDOM_LEN..].copy_from_slice(&counter.to_be_bytes());
    let ciphertext = encrypt_cbc(keys.encryption.as_array(), &iv[..], plaintext)?;
    if ciphertext.len() > MAX_REQUEST_CIPHERTEXT_LEN {
        return Err(ProtocolError::InvalidCommand);
    }
    let ciphertext_length =
        u16::try_from(ciphertext.len()).map_err(|_| ProtocolError::InvalidCommand)?;

    let mut mac_input = Zeroizing::new(Vec::with_capacity(IV_LEN + 2 + ciphertext.len()));
    mac_input.extend_from_slice(&iv[..]);
    mac_input.extend_from_slice(&ciphertext_length.to_be_bytes());
    mac_input.extend_from_slice(&ciphertext);

    let mut mac = Zeroizing::new([0u8; MAC_LEN]);
    hmac_sha1(keys.mac.as_array(), &mac_input, &mut mac[..])?;

    let mut envelope = Zeroizing::new(Vec::with_capacity(
        IV_LEN + 2 + ciphertext.len() + 2 + MAC_LEN,
    ));
    envelope.extend_from_slice(&iv[..]);
    envelope.extend_from_slice(&ciphertext_length.to_be_bytes());
    envelope.extend_from_slice(&ciphertext);
    envelope.extend_from_slice(&(MAC_LEN as u16).to_be_bytes());
    envelope.extend_from_slice(&mac[..]);
    apdu::encode_short(&apdu::CommandApdu::new(
        apdu::CLA_SATOCHIP,
        apdu::INS_PROCESS_SECURE_CHANNEL,
        0,
        0,
        &envelope,
    ))
}

pub(crate) fn parse_response_envelope(response: &[u8]) -> Result<(&[u8], &[u8]), ProtocolError> {
    if response.len() < IV_LEN + 2 {
        return Err(ProtocolError::InvalidEnvelope);
    }
    let ciphertext_len = usize::from(u16::from_be_bytes([response[16], response[17]]));
    if ciphertext_len == 0
        || ciphertext_len > MAX_RESPONSE_CIPHERTEXT_LEN
        || ciphertext_len % AES_BLOCK_LEN != 0
        || response.len() != IV_LEN + 2 + ciphertext_len
    {
        return Err(ProtocolError::InvalidEnvelope);
    }
    Ok((&response[..IV_LEN], &response[IV_LEN + 2..]))
}

fn encrypt_cbc(key: &[u8; 16], iv: &[u8], plaintext: &[u8]) -> Result<Vec<u8>, ProtocolError> {
    let padding = AES_BLOCK_LEN - (plaintext.len() % AES_BLOCK_LEN);
    let mut buffer = Zeroizing::new(vec![0u8; plaintext.len() + padding]);
    buffer[..plaintext.len()].copy_from_slice(plaintext);
    let encrypted = Aes128CbcEnc::new_from_slices(key, iv)
        .map_err(|_| ProtocolError::Encryption)?
        .encrypt_padded::<Pkcs7>(&mut buffer, plaintext.len())
        .map_err(|_| ProtocolError::Encryption)?;
    Ok(encrypted.to_vec())
}

fn decrypt_response(
    keys: &SessionKeys,
    iv: &[u8],
    ciphertext: &[u8],
) -> Result<SecretBuffer, ProtocolError> {
    let mut plaintext = SecretBuffer::new(ciphertext.to_vec());
    let decrypted = Aes128CbcDec::new_from_slices(keys.encryption.as_array(), iv)
        .map_err(|_| ProtocolError::Decryption)?
        .decrypt_padded::<Pkcs7>(plaintext.as_mut_vec())
        .map_err(|_| ProtocolError::Decryption)?;
    let length = decrypted.len();
    plaintext.as_mut_vec().truncate(length);
    Ok(plaintext)
}

fn parse_handshake(
    response: &[u8],
    expected_authentikey: Option<&PublicKey>,
    profile: CardProfile,
) -> Result<Handshake, ProtocolError> {
    let mut cursor = 0usize;
    let (x_coordinate, _) = take_sized(response, &mut cursor, 32)?;
    if x_coordinate.len() != 32 {
        return Err(ProtocolError::InvalidEnvelope);
    }
    let (self_signature, _) = take_sized(response, &mut cursor, MAX_DER_SIGNATURE_LEN)?;
    let self_signature_end = cursor;
    let (authentikey_signature, _) = take_sized(response, &mut cursor, MAX_DER_SIGNATURE_LEN)?;
    let recovered_authentikey = if profile == CardProfile::V0_16 {
        let (x, _) = take_sized(response, &mut cursor, 32)?;
        if x.len() != 32 {
            return Err(ProtocolError::InvalidEnvelope);
        }
        Some(recover_key_for_x(
            &response[..self_signature_end],
            authentikey_signature,
            x,
        )?)
    } else {
        None
    };
    if authentikey_signature.is_empty() || cursor != response.len() {
        return Err(ProtocolError::InvalidEnvelope);
    }

    let self_signed_message_end = 2usize
        .checked_add(x_coordinate.len())
        .ok_or(ProtocolError::InvalidEnvelope)?;
    let ephemeral_key = recover_key_for_x(
        &response[..self_signed_message_end],
        self_signature,
        x_coordinate,
    )?;
    parse_der_signature(authentikey_signature)?;
    let authentikey_signature_verified = if let Some(authentikey) = expected_authentikey {
        if recovered_authentikey.is_some_and(|key| key != *authentikey) {
            return Err(ProtocolError::Signature);
        }
        verify_signature(
            &response[..self_signature_end],
            authentikey_signature,
            authentikey,
        )?;
        true
    } else {
        false
    };

    Ok(Handshake {
        peer_ephemeral_key: ephemeral_key,
        authentikey_signature_verified,
        proof: (!authentikey_signature_verified).then(|| HandshakeProof {
            signed_message: response[..self_signature_end].to_vec(),
            authentikey_signature: authentikey_signature.to_vec(),
            recovered_authentikey,
        }),
    })
}

fn take_sized<'a>(
    input: &'a [u8],
    cursor: &mut usize,
    max_length: usize,
) -> Result<(&'a [u8], usize), ProtocolError> {
    let length_end = cursor
        .checked_add(2)
        .ok_or(ProtocolError::InvalidEnvelope)?;
    let length_bytes = input
        .get(*cursor..length_end)
        .ok_or(ProtocolError::InvalidEnvelope)?;
    let length = usize::from(u16::from_be_bytes([length_bytes[0], length_bytes[1]]));
    if length == 0 || length > max_length {
        return Err(ProtocolError::InvalidEnvelope);
    }
    let end = length_end
        .checked_add(length)
        .ok_or(ProtocolError::InvalidEnvelope)?;
    let data = input
        .get(length_end..end)
        .ok_or(ProtocolError::InvalidEnvelope)?;
    *cursor = end;
    Ok((data, length))
}

pub(crate) fn parse_der_signature(der: &[u8]) -> Result<Signature, ProtocolError> {
    let signature = Signature::from_der(der).map_err(|_| ProtocolError::Signature)?;
    if signature.serialize_der().as_ref() != der {
        return Err(ProtocolError::Signature);
    }
    Ok(signature)
}

fn digest_message(message: &[u8]) -> Message {
    let digest = Sha256::digest(message);
    Message::from_digest(digest.into())
}

pub(crate) fn recover_key_for_x(
    message: &[u8],
    der_signature: &[u8],
    expected_x: &[u8],
) -> Result<PublicKey, ProtocolError> {
    if expected_x.len() != 32 {
        return Err(ProtocolError::PublicKey);
    }
    let mut compressed = [0u8; 33];
    compressed[1..].copy_from_slice(expected_x);
    for prefix in [0x02, 0x03] {
        compressed[0] = prefix;
        if let Ok(public_key) = PublicKey::from_slice(&compressed)
            && verify_signature(message, der_signature, &public_key).is_ok()
        {
            return Ok(public_key);
        }
    }
    Err(ProtocolError::Signature)
}

pub(crate) fn verify_signature(
    message: &[u8],
    der_signature: &[u8],
    public_key: &PublicKey,
) -> Result<(), ProtocolError> {
    let mut signature = parse_der_signature(der_signature)?;
    signature.normalize_s();
    Secp256k1::verification_only()
        .verify_ecdsa(&digest_message(message), &signature, public_key)
        .map_err(|_| ProtocolError::Signature)
}

pub(crate) fn verify_prehashed_signature(
    digest: &[u8; 32],
    der_signature: &[u8],
    public_key: &PublicKey,
) -> Result<Signature, ProtocolError> {
    let mut signature = parse_der_signature(der_signature)?;
    signature.normalize_s();
    Secp256k1::verification_only()
        .verify_ecdsa(&Message::from_digest(*digest), &signature, public_key)
        .map_err(|_| ProtocolError::Signature)?;
    Ok(signature)
}
