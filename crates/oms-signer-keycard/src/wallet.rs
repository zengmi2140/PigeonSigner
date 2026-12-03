//! One-time BIP39 wallet installation on a card the caller already trusts.
//!
//! LOAD KEY is the only command that installs a master key. It is sent once, only on a
//! card that proved the registered identity, accepted the PIN and reported an empty
//! wallet on that same authenticated channel. The card then reports the account the
//! phone derived independently from the backup: master fingerprint, parent fingerprint,
//! account public key with chain code, and the representative child `0/0` key. A card
//! whose readback differs is never treated as holding that wallet, and nothing is resent.
//!
//! A lost LOAD KEY response leaves the result unknown. The only recovery is a new
//! authorization on a new connection that reads the account and compares it; this module
//! never rewrites the seed.

use std::sync::Arc;

use bitcoin::bip32::Xpub;
use oms_signer_api::{CardChannel, ChildNumber, DerivationPath};
use sha2::{Digest, Sha256};

use crate::authorize::{AuthorizedSession, CardTrust, authorize_with_random};
use crate::error::KeycardError;
use crate::identity::COMPRESSED_PUBLIC_KEY_LEN;
use crate::secret::{CardPin, PendingWallet};
use crate::{RandomSource, SystemRandom};

/// Bytes in the key UID the applet returns from LOAD KEY.
const KEY_UID_LEN: usize = 32;

/// The public account a card must report after its wallet is installed, derived on the
/// phone before any card command.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ExpectedWalletAccount {
    /// Registered identity the presented card must prove; a different card is refused
    /// before the PIN and before any seed byte.
    pub identity_public_key: [u8; COMPRESSED_PUBLIC_KEY_LEN],
    pub path: DerivationPath,
    pub master_fingerprint: [u8; 4],
    /// BIP32 extended public key, including its chain code and network version.
    pub account_xpub: [u8; 78],
    pub child_0_0_public_key: [u8; 33],
}

/// What the card reported about its wallet.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct WalletSetupStatus {
    /// The card holds a master key.
    pub has_wallet: bool,
}

impl PendingWallet {
    /// Sends the one LOAD KEY and reads the account back on the same channel.
    pub fn write(
        &self,
        channel: Arc<dyn CardChannel>,
        trust: &CardTrust<'_>,
        pin: &CardPin,
    ) -> Result<WalletSetupStatus, KeycardError> {
        self.write_if(channel, trust, pin, || true)
    }

    /// Invokes the caller's cancellation gate immediately before transmitting the seed.
    pub fn write_if(
        &self,
        channel: Arc<dyn CardChannel>,
        trust: &CardTrust<'_>,
        pin: &CardPin,
        before_send: impl FnOnce() -> bool,
    ) -> Result<WalletSetupStatus, KeycardError> {
        self.write_with_random(channel, trust, pin, &mut SystemRandom, before_send)
    }

    pub(crate) fn write_with_random(
        &self,
        channel: Arc<dyn CardChannel>,
        trust: &CardTrust<'_>,
        pin: &CardPin,
        random: &mut impl RandomSource,
        before_send: impl FnOnce() -> bool,
    ) -> Result<WalletSetupStatus, KeycardError> {
        let mut session = authorize_with_random(
            channel,
            trust,
            random,
            Some(&self.expected().identity_public_key),
        )?;
        if !session.identification().application().initialized() {
            return Err(KeycardError::NotInitialized);
        }
        session.verify_pin(pin)?;
        if session.read_status()?.keys_initialized() {
            return Err(KeycardError::AlreadySeeded);
        }
        if !before_send() {
            return Err(KeycardError::SessionEnded);
        }
        let seed = self.take_seed()?;
        let key_uid = session.load_seed(seed.as_slice());
        drop(seed);
        let key_uid = key_uid?;
        read_and_match(&mut session, self.expected(), &key_uid)?;
        Ok(WalletSetupStatus { has_wallet: true })
    }
}

/// Read-only check on a new connection: re-authorizes the same card, verifies the PIN
/// and compares the account. Never sends LOAD KEY, so a card that already holds a wallet
/// is only read.
pub fn verify_wallet(
    channel: Arc<dyn CardChannel>,
    trust: &CardTrust<'_>,
    pin: &CardPin,
    expected: &ExpectedWalletAccount,
) -> Result<WalletSetupStatus, KeycardError> {
    verify_wallet_with_random(channel, trust, pin, expected, &mut SystemRandom)
}

pub(crate) fn verify_wallet_with_random(
    channel: Arc<dyn CardChannel>,
    trust: &CardTrust<'_>,
    pin: &CardPin,
    expected: &ExpectedWalletAccount,
    random: &mut impl RandomSource,
) -> Result<WalletSetupStatus, KeycardError> {
    let mut session =
        authorize_with_random(channel, trust, random, Some(&expected.identity_public_key))?;
    if !session.identification().application().initialized() {
        return Err(KeycardError::NotInitialized);
    }
    session.verify_pin(pin)?;
    if !session.read_status()?.keys_initialized() {
        return Ok(WalletSetupStatus { has_wallet: false });
    }
    read_account_and_match(&mut session, expected)?;
    Ok(WalletSetupStatus { has_wallet: true })
}

/// Reads the account the card reports and requires it to equal the expected one.
fn read_and_match(
    session: &mut AuthorizedSession,
    expected: &ExpectedWalletAccount,
    key_uid: &[u8; KEY_UID_LEN],
) -> Result<(), KeycardError> {
    // The applet answers LOAD KEY with SHA-256 of the master public key it now holds.
    let master = session.read_public_key(&empty_path()?)?;
    let master = secp256k1::PublicKey::from_slice(&master)
        .map_err(|_| KeycardError::InvalidResponse)?
        .serialize_uncompressed();
    if Sha256::digest(master).as_slice() != key_uid {
        return Err(KeycardError::ReadbackMismatch);
    }
    read_account_and_match(session, expected)
}

fn read_account_and_match(
    session: &mut AuthorizedSession,
    expected: &ExpectedWalletAccount,
) -> Result<(), KeycardError> {
    let expected_xpub =
        Xpub::decode(&expected.account_xpub).map_err(|_| KeycardError::InvalidExpectedAccount)?;
    let account = session.read_account(&expected.path)?;
    if account.master_fingerprint != expected.master_fingerprint
        || account.parent_fingerprint != expected_xpub.parent_fingerprint.to_bytes()
        || account.chain_code != expected_xpub.chain_code.to_bytes()
        || account.public_key != expected_xpub.public_key.serialize()
    {
        return Err(KeycardError::ReadbackMismatch);
    }
    let mut children = expected.path.children().to_vec();
    for _ in 0..2 {
        children.push(ChildNumber::normal(0).map_err(|_| KeycardError::InvalidExpectedAccount)?);
    }
    let child_path =
        DerivationPath::new(children).map_err(|_| KeycardError::InvalidExpectedAccount)?;
    if session.read_public_key(&child_path)? != expected.child_0_0_public_key {
        return Err(KeycardError::ReadbackMismatch);
    }
    Ok(())
}

fn empty_path() -> Result<DerivationPath, KeycardError> {
    DerivationPath::new(Vec::new()).map_err(|_| KeycardError::InvalidExpectedAccount)
}
