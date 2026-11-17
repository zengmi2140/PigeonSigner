//! Session-only card identity and tap authorization handles.

use crate::backend::{CardAuthorization, map_card_signer_error};
use crate::card_family::{CardIdentity, authorize_first_use, authorize_locked};
use crate::secret::SessionPin;
use crate::{AppNetwork, CardChannelAdapter, CardModel, PendingCardPin, SessionError};
use oms_core::bip84_account_path;
use oms_signer_api::CardChannel as _;
use std::fmt;
use std::sync::{Arc, Mutex};

/// The Authentikey bound on this session's first-use tap. Platform code cannot
/// construct it from bytes; it only comes from `CardTapAuthorization::first_use`
/// and lives for the current session.
#[derive(uniffi::Object)]
pub struct CardSessionIdentity {
    identity: CardIdentity,
}

/// The open authorization, locked card identity and accepted PIN moved out of a tap.
pub(crate) type TakenTap = (Arc<CardAuthorization>, CardIdentity, Option<SessionPin>);

/// An identity-verified, freshly authorized tap, ready for account setup.
#[derive(uniffi::Object)]
pub struct CardTapAuthorization {
    authorization: Mutex<Option<Arc<CardAuthorization>>>,
    operation: Mutex<()>,
    identity: CardIdentity,
    /// An accepted PIN only when the locked identity permits retaining it.
    pin: Mutex<Option<SessionPin>>,
}

#[uniffi::export]
impl CardSessionIdentity {
    /// The card model this session locked on its first tap.
    pub fn model(&self) -> CardModel {
        match self.identity {
            CardIdentity::Satochip { model, .. } => model,
            CardIdentity::Keycard4 { .. } => CardModel::Keycard4,
        }
    }

    /// Public compressed key of the locked identity, for display only. Trust
    /// decisions stay inside Rust; this value cannot rebuild an identity.
    pub fn identity_public_key(&self) -> Vec<u8> {
        match self.identity {
            CardIdentity::Satochip { authentikey, .. } => authentikey.to_vec(),
            CardIdentity::Keycard4 { key, .. } => key.to_vec(),
        }
    }

    /// Opens a fresh channel that must be signed by this session's locked
    /// Authentikey; the handshake is checked before the PIN is sent.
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
        let authorization = authorize_locked(&self.identity, channel, &pin)?;
        Ok(CardTapAuthorization::verified(
            authorization,
            self.identity,
            pin,
        ))
    }
}

#[uniffi::export]
impl CardTapAuthorization {
    /// Session first use: one tap, one PIN. The Authentikey read after the PIN
    /// must have signed this channel's handshake and is then locked for the
    /// session. This cannot detect a relay that is present on the first tap.
    #[uniffi::constructor]
    pub fn first_use(
        channel: Arc<CardChannelAdapter>,
        pin: Arc<PendingCardPin>,
    ) -> Result<Arc<Self>, SessionError> {
        Self::first_use_for_model(channel, pin, CardModel::SatochipV0_12)
    }

    #[uniffi::constructor]
    pub fn first_use_for_model(
        channel: Arc<CardChannelAdapter>,
        pin: Arc<PendingCardPin>,
        model: CardModel,
    ) -> Result<Arc<Self>, SessionError> {
        let pin = match pin.take() {
            Ok(pin) => pin,
            Err(error) => {
                channel.close();
                return Err(error);
            }
        };
        let (authorization, identity) = authorize_first_use(model, channel, &pin)?;
        Ok(Self::verified(authorization, identity, pin))
    }

    /// The session identity this tap is bound to, for later taps in the same session.
    pub fn identity(&self) -> Arc<CardSessionIdentity> {
        Arc::new(CardSessionIdentity {
            identity: self.identity,
        })
    }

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
    pub(crate) fn verified(
        authorization: Arc<CardAuthorization>,
        identity: CardIdentity,
        pin: SessionPin,
    ) -> Arc<Self> {
        Arc::new(Self {
            authorization: Mutex::new(Some(authorization)),
            operation: Mutex::new(()),
            identity,
            pin: Mutex::new(identity.retains_pin().then_some(pin)),
        })
    }

    pub(crate) fn take(&self) -> Result<TakenTap, SessionError> {
        let _operation = self.operation.lock().map_err(|_| SessionError::Internal)?;
        let authorization = self
            .authorization
            .lock()
            .map_err(|_| SessionError::Internal)?
            .take()
            .ok_or(SessionError::InvalidState)?;
        let pin = self.pin.lock().map_err(|_| SessionError::Internal)?.take();
        Ok((authorization, self.identity, pin))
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
        Self::from_authorization_with_pin_for_test(authorization, authentikey, None)
    }

    #[cfg(test)]
    pub(crate) fn from_authorization_with_pin_for_test(
        authorization: Arc<CardAuthorization>,
        authentikey: [u8; 33],
        pin: Option<SessionPin>,
    ) -> Arc<Self> {
        Self::from_authorization_with_model_for_test(
            authorization,
            authentikey,
            pin,
            CardModel::SatochipV0_12,
        )
    }

    #[cfg(test)]
    pub(crate) fn from_authorization_with_model_for_test(
        authorization: Arc<CardAuthorization>,
        authentikey: [u8; 33],
        pin: Option<SessionPin>,
        model: CardModel,
    ) -> Arc<Self> {
        Arc::new(Self {
            authorization: Mutex::new(Some(authorization)),
            operation: Mutex::new(()),
            identity: CardIdentity::Satochip {
                model,
                authentikey,
                unknown: false,
            },
            pin: Mutex::new(pin),
        })
    }
}

impl fmt::Debug for CardSessionIdentity {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("CardSessionIdentity(<public key>)")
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
