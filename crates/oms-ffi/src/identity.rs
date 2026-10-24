//! Session-only Satochip identity proof and tap authorization handles.

use crate::backend::{CardAuthorization, authorize_card, map_card_error, map_card_signer_error};
use crate::{AppNetwork, CardChannelAdapter, PendingCardPin, SessionError};
use oms_core::bip84_account_path;
use oms_signer_api::CardChannel as _;
use oms_signer_satochip::{ConfirmedCardIdentity, SatochipSigner};
use std::fmt;
use std::sync::{
    Arc, Mutex,
    atomic::{AtomicBool, Ordering},
};

/// A compressed Authentikey obtained from a user-held independent reference.
/// The bytes are public and remain in memory only for the current session.
#[derive(uniffi::Object)]
pub struct TrustedCardIdentity {
    authentikey: [u8; 33],
}

/// Result of the restricted first-use bootstrap. It cannot authorize a signer;
/// callers must consume it by matching an independently entered reference.
#[derive(uniffi::Object)]
pub struct CardIdentityBootstrap {
    authentikey: [u8; 33],
    confirmed: AtomicBool,
}

/// An identity-verified, freshly authorized tap, ready for account setup.
#[derive(uniffi::Object)]
pub struct CardTapAuthorization {
    authorization: Mutex<Option<Arc<CardAuthorization>>>,
    operation: Mutex<()>,
    authentikey: [u8; 33],
}

#[uniffi::export]
impl TrustedCardIdentity {
    /// Constructs a trusted identity from a separately stored compressed SEC1 key.
    #[uniffi::constructor]
    pub fn from_reference(reference: Vec<u8>) -> Result<Arc<Self>, SessionError> {
        let authentikey =
            <[u8; 33]>::try_from(reference).map_err(|_| SessionError::InvalidCardIdentity)?;
        ConfirmedCardIdentity::from_trusted_authentikey(&authentikey).map_err(map_card_error)?;
        Ok(Arc::new(Self { authentikey }))
    }

    pub fn authentikey(&self) -> Vec<u8> {
        self.authentikey.to_vec()
    }

    /// Opens a fresh identity-verified channel. The handshake is checked before PIN is sent.
    pub fn authorize(
        &self,
        channel: Arc<CardChannelAdapter>,
        pin: Arc<PendingCardPin>,
    ) -> Result<Arc<CardTapAuthorization>, SessionError> {
        let pin = match pin.take() {
            Ok(pin) => pin,
            Err(error) => {
                channel.close();
                return Err(error);
            }
        };
        let identity = match ConfirmedCardIdentity::from_trusted_authentikey(&self.authentikey) {
            Ok(identity) => identity,
            Err(error) => {
                channel.close();
                return Err(map_card_error(error));
            }
        };
        let authorization = authorize_card(channel, pin, identity)?;
        Ok(Arc::new(CardTapAuthorization {
            authorization: Mutex::new(Some(authorization)),
            operation: Mutex::new(()),
            authentikey: self.authentikey,
        }))
    }
}

#[uniffi::export]
impl CardIdentityBootstrap {
    /// Performs one unverified PIN exchange and one Authentikey read, then closes the channel.
    #[uniffi::constructor]
    pub fn new(
        channel: Arc<CardChannelAdapter>,
        pin: Arc<PendingCardPin>,
    ) -> Result<Arc<Self>, SessionError> {
        let pin = match pin.take() {
            Ok(pin) => pin,
            Err(error) => {
                channel.close();
                return Err(error);
            }
        };
        let result = SatochipSigner::bootstrap_identity(channel.as_ref(), pin);
        channel.close();
        let authentikey = result.map_err(map_card_error)?.authentikey();
        Ok(Arc::new(Self {
            authentikey,
            confirmed: AtomicBool::new(false),
        }))
    }

    pub fn authentikey(&self) -> Vec<u8> {
        self.authentikey.to_vec()
    }

    /// A bootstrap result is consumed even on mismatch; repeated confirmation always fails.
    pub fn confirm_reference(
        &self,
        reference: Arc<TrustedCardIdentity>,
    ) -> Result<Arc<TrustedCardIdentity>, SessionError> {
        if self.confirmed.swap(true, Ordering::AcqRel) {
            return Err(SessionError::InvalidState);
        }
        if self.authentikey != reference.authentikey {
            return Err(SessionError::InvalidCardIdentity);
        }
        Ok(Arc::new(TrustedCardIdentity {
            authentikey: reference.authentikey,
        }))
    }
}

impl CardIdentityBootstrap {
    #[cfg(test)]
    pub(crate) fn from_verified_authentikey_for_test(authentikey: [u8; 33]) -> Arc<Self> {
        Arc::new(Self {
            authentikey,
            confirmed: AtomicBool::new(false),
        })
    }
}

#[uniffi::export]
impl CardTapAuthorization {
    /// Reads the account's BIP32 master fingerprint for confirmation. This is
    /// preview data only; wallet construction later re-reads and verifies it
    /// through `CurrentWallet::establish`.
    pub fn read_master_fingerprint(
        &self,
        network: AppNetwork,
        account: u32,
    ) -> Result<Vec<u8>, SessionError> {
        let path = bip84_account_path(network.into(), account).map_err(SessionError::from)?;
        let _operation = self.operation.lock().map_err(|_| SessionError::Internal)?;
        let authorization = self
            .authorization
            .lock()
            .map_err(|_| SessionError::Internal)?
            .as_ref()
            .cloned()
            .ok_or(SessionError::InvalidState)?;
        match authorization.signer.get_account(&path) {
            Ok(account_info) if account_info.path == path => {
                Ok(account_info.master_fingerprint.to_vec())
            }
            Ok(_) => {
                self.close_after_failed_preview()?;
                Err(SessionError::Internal)
            }
            Err(error) => {
                self.close_after_failed_preview()?;
                Err(map_card_signer_error(error))
            }
        }
    }
}

impl CardTapAuthorization {
    pub(crate) fn take(&self) -> Result<(Arc<CardAuthorization>, [u8; 33]), SessionError> {
        let _operation = self.operation.lock().map_err(|_| SessionError::Internal)?;
        let authorization = self
            .authorization
            .lock()
            .map_err(|_| SessionError::Internal)?
            .take()
            .ok_or(SessionError::InvalidState)?;
        Ok((authorization, self.authentikey))
    }

    fn close_after_failed_preview(&self) -> Result<(), SessionError> {
        let authorization = self
            .authorization
            .lock()
            .map_err(|_| SessionError::Internal)?
            .take();
        if let Some(authorization) = authorization {
            authorization.close(true);
        }
        Ok(())
    }

    #[cfg(test)]
    pub(crate) fn from_authorization_for_test(
        authorization: Arc<CardAuthorization>,
        authentikey: [u8; 33],
    ) -> Arc<Self> {
        Arc::new(Self {
            authorization: Mutex::new(Some(authorization)),
            operation: Mutex::new(()),
            authentikey,
        })
    }
}

impl fmt::Debug for TrustedCardIdentity {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("TrustedCardIdentity(<public key>)")
    }
}

impl fmt::Debug for CardIdentityBootstrap {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("CardIdentityBootstrap(<public key>)")
    }
}

impl fmt::Debug for CardTapAuthorization {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("CardTapAuthorization(<redacted>)")
    }
}

impl Drop for CardTapAuthorization {
    fn drop(&mut self) {
        let authorization = self
            .authorization
            .get_mut()
            .unwrap_or_else(|error| error.into_inner())
            .take();
        if let Some(authorization) = authorization {
            authorization.close(true);
        }
    }
}
