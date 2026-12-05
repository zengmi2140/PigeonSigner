use bitcoin::bip32::Xpub;
use bitcoin::hashes::{Hash, hash160};
use oms_signer_api::CardChannel;
use oms_signer_api::DerivationPath;
use std::sync::Arc;
use zeroize::Zeroizing;

use crate::SatochipError;
use crate::apdu::{self, CommandApdu};
use crate::signer::parse_authentikey_response;
use crate::{CardProfile, SecretPin};

use super::lifecycle::{IMPORT_SENT, MATCHED, Tap, lock};
use super::protocol::{derive, map_protocol};
use super::{
    ExpectedCardAccount, InitializationError, InitializationPinKind, InitializationProgress,
    InitializationSession, State,
};

impl InitializationSession {
    /// Read back a possibly completed import without accepting any seed.
    pub fn verify_interrupted_write(
        channel: Arc<dyn CardChannel>,
        pin: SecretPin,
        expected: ExpectedCardAccount,
        profile: CardProfile,
        identity: [u8; 33],
    ) -> Result<bool, InitializationError> {
        Self::verify_interrupted_write_with_random(
            channel,
            pin,
            expected,
            profile,
            identity,
            &mut crate::random::SystemRandom,
        )
    }

    pub(crate) fn verify_interrupted_write_with_random(
        channel: Arc<dyn CardChannel>,
        pin: SecretPin,
        expected: ExpectedCardAccount,
        profile: CardProfile,
        identity: [u8; 33],
        random: &mut dyn crate::RandomSource,
    ) -> Result<bool, InitializationError> {
        super::protocol::validate_expected(&expected)?;
        let identity = crate::identity::parse_compressed_public_key(&identity)?;
        let session = Self::create(
            pin,
            InitializationPinKind::Existing,
            None,
            Some(expected),
            Some(identity),
            profile,
        );
        // Permit connection to a seeded card, and keep this session unable to import.
        session.lifecycle.mark(IMPORT_SENT);
        {
            let mut state = session.lock_state()?;
            state.identity = Some(identity);
            state.risk_confirmed = true;
        }
        session.connect_with_random(channel, random)?;
        let mut state = session.lock_state()?;
        if !state.seeded {
            return Ok(false);
        }
        let channel = lock(&session.active)
            .clone()
            .ok_or(InitializationError::NotReady)?;
        let tap = Tap {
            channel: channel.as_ref(),
            lifecycle: &session.lifecycle,
            sent: None,
        };
        session.verify_account(&mut state, &tap)?;
        Ok(true)
    }

    /// Sends IMPORT at most once per tap, then independently compares account
    /// public key, chain code, parent fingerprint and the /0/0 child public key.
    pub fn write_and_verify(&self) -> Result<InitializationProgress, InitializationError> {
        let mut state = self.lock_state()?;
        self.require_active()?;
        if self.expected.is_none()
            || state.progress != InitializationProgress::ReadyToWrite
            || !state.risk_confirmed
        {
            return Err(InitializationError::NotReady);
        }
        let channel = lock(&self.active)
            .clone()
            .ok_or(InitializationError::NotReady)?;
        let tap = Tap {
            channel: channel.as_ref(),
            lifecycle: &self.lifecycle,
            sent: None,
        };
        let result = self.write_inner(&mut state, &tap);
        self.finish_operation(&mut state, result)
    }

    fn write_inner(
        &self,
        state: &mut State,
        tap: &Tap<'_>,
    ) -> Result<InitializationProgress, InitializationError> {
        let identity = state.identity.ok_or(InitializationError::NotReady)?;
        let secure = state.secure.as_mut().ok_or(InitializationError::NotReady)?;
        if !state.seeded {
            // A new tap's status cannot reopen a confirmed write.
            if state.import_confirmed {
                return Err(InitializationError::ReadbackMismatch);
            }
            let seed = {
                let secrets = lock(&self.secrets);
                let source = secrets
                    .as_ref()
                    .ok_or(InitializationError::Ended)?
                    .seed
                    .as_ref()
                    .ok_or(InitializationError::NotReady)?;
                let mut copied = Box::new(Zeroizing::new([0u8; 64]));
                copied.copy_from_slice(source.as_slice());
                copied
            };
            let import_tap = Tap {
                sent: Some(IMPORT_SENT),
                ..*tap
            };
            let response = secure
                .transact(
                    &import_tap,
                    &CommandApdu::new(apdu::CLA_SATOCHIP, 0x6C, 64, 0, &seed[..]),
                )
                .map_err(map_protocol);
            drop(seed);
            let returned_identity = parse_authentikey_response(response?.as_slice())?;
            if returned_identity != identity {
                return Err(SatochipError::IdentityMismatch.into());
            }
            state.import_confirmed = true;
            if let Some(secrets) = lock(&self.secrets).as_mut() {
                secrets.seed.take();
            }
            state.seeded = true;
        }
        self.verify_account(state, tap)
    }

    fn verify_account(
        &self,
        state: &mut State,
        tap: &Tap<'_>,
    ) -> Result<InitializationProgress, InitializationError> {
        let identity = state.identity.ok_or(InitializationError::NotReady)?;
        let secure = state.secure.as_mut().ok_or(InitializationError::NotReady)?;
        let expected_account = self
            .expected
            .as_ref()
            .ok_or(InitializationError::NotReady)?;
        let expected = Xpub::decode(&expected_account.account_xpub)
            .map_err(|_| InitializationError::InvalidExpectedAccount)?;
        let account = derive(secure, tap, &expected_account.path, &identity)?;
        if account.public_key != expected.public_key
            || account.chain_code != expected.chain_code.to_bytes()
        {
            return Err(InitializationError::ReadbackMismatch);
        }
        if !expected_account.path.children().is_empty() {
            let path = DerivationPath::new(
                expected_account.path.children()[..expected_account.path.children().len() - 1]
                    .to_vec(),
            )
            .map_err(|_| InitializationError::InvalidExpectedAccount)?;
            let parent = derive(secure, tap, &path, &identity)?;
            let hash = hash160::Hash::hash(&parent.public_key.serialize()).to_byte_array();
            if hash[..4] != expected.parent_fingerprint.to_bytes() {
                return Err(InitializationError::ReadbackMismatch);
            }
        }
        let mut children = expected_account.path.children().to_vec();
        for _ in 0..2 {
            children.push(
                oms_signer_api::ChildNumber::normal(0)
                    .map_err(|_| InitializationError::InvalidExpectedAccount)?,
            );
        }
        let path = DerivationPath::new(children)
            .map_err(|_| InitializationError::InvalidExpectedAccount)?;
        let child = derive(secure, tap, &path, &identity)?;
        if child.public_key.serialize() != expected_account.child_0_0_public_key {
            return Err(InitializationError::ReadbackMismatch);
        }
        if !self.lifecycle.mark(MATCHED) {
            return Err(InitializationError::Ended);
        }
        lock(&self.secrets).take();
        self.close_tap(state);
        state.progress = InitializationProgress::Completed;
        Ok(state.progress)
    }
}
