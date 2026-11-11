//! Session-only Satochip identity and tap authorization handles.

use crate::backend::{CardAuthorization, map_card_signer_error};
use crate::card_family::{authorize_card, authorize_card_first_use, map_card_error};
use crate::secret::SessionPin;
use crate::{AppNetwork, CardChannelAdapter, CardProfile, PendingCardPin, SessionError};
use oms_core::bip84_account_path;
use oms_signer_api::CardChannel as _;
use oms_signer_satochip::ConfirmedCardIdentity;
use std::fmt;
use std::sync::{Arc, Mutex};

/// The Authentikey bound on this session's first-use tap. Platform code cannot
/// construct it from bytes; it only comes from `CardTapAuthorization::first_use`
/// and lives for the current session.
#[derive(uniffi::Object)]
pub struct CardSessionIdentity {
    authentikey: [u8; 33],
    profile: CardProfile,
}

/// The open authorization, locked Authentikey and accepted PIN moved out of a tap.
pub(crate) type TakenTap = (
    Arc<CardAuthorization>,
    [u8; 33],
    Option<SessionPin>,
    CardProfile,
);

/// An identity-verified, freshly authorized tap, ready for account setup.
#[derive(uniffi::Object)]
pub struct CardTapAuthorization {
    authorization: Mutex<Option<Arc<CardAuthorization>>>,
    operation: Mutex<()>,
    authentikey: [u8; 33],
    profile: CardProfile,
    /// The PIN the card accepted on this tap; it becomes the wallet's session PIN.
    pin: Mutex<Option<SessionPin>>,
}

#[uniffi::export]
impl CardSessionIdentity {
    /// Compressed SEC1 Authentikey, public and shown only for this session.
    pub fn authentikey(&self) -> Vec<u8> {
        self.authentikey.to_vec()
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
        let identity = match ConfirmedCardIdentity::from_trusted_authentikey_for_profile(
            &self.authentikey,
            self.profile.into(),
        ) {
            Ok(identity) => identity,
            Err(error) => {
                channel.close();
                return Err(map_card_error(error));
            }
        };
        let secret = match pin.secret_pin() {
            Ok(secret) => secret,
            Err(error) => {
                channel.close();
                return Err(error);
            }
        };
        let authorization = authorize_card(channel, secret, identity)?;
        Ok(Arc::new(CardTapAuthorization {
            authorization: Mutex::new(Some(authorization)),
            operation: Mutex::new(()),
            authentikey: self.authentikey,
            profile: self.profile,
            pin: Mutex::new(Some(pin)),
        }))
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
        Self::first_use_for_profile(channel, pin, CardProfile::V0_12)
    }

    #[uniffi::constructor]
    pub fn first_use_for_profile(
        channel: Arc<CardChannelAdapter>,
        pin: Arc<PendingCardPin>,
        profile: CardProfile,
    ) -> Result<Arc<Self>, SessionError> {
        let pin = match pin.take() {
            Ok(pin) => pin,
            Err(error) => {
                channel.close();
                return Err(error);
            }
        };
        let secret = match pin.secret_pin() {
            Ok(secret) => secret,
            Err(error) => {
                channel.close();
                return Err(error);
            }
        };
        let (authorization, authentikey) = authorize_card_first_use(channel, secret, profile)?;
        Ok(Arc::new(Self {
            authorization: Mutex::new(Some(authorization)),
            operation: Mutex::new(()),
            authentikey,
            profile,
            pin: Mutex::new(Some(pin)),
        }))
    }

    /// The session identity this tap is bound to, for later taps in the same session.
    pub fn identity(&self) -> Arc<CardSessionIdentity> {
        Arc::new(CardSessionIdentity {
            authentikey: self.authentikey,
            profile: self.profile,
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
    pub(crate) fn take(&self) -> Result<TakenTap, SessionError> {
        let _operation = self.operation.lock().map_err(|_| SessionError::Internal)?;
        let authorization = self
            .authorization
            .lock()
            .map_err(|_| SessionError::Internal)?
            .take()
            .ok_or(SessionError::InvalidState)?;
        let pin = self.pin.lock().map_err(|_| SessionError::Internal)?.take();
        Ok((authorization, self.authentikey, pin, self.profile))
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
        Self::from_authorization_with_profile_for_test(
            authorization,
            authentikey,
            pin,
            CardProfile::V0_12,
        )
    }

    #[cfg(test)]
    pub(crate) fn from_authorization_with_profile_for_test(
        authorization: Arc<CardAuthorization>,
        authentikey: [u8; 33],
        pin: Option<SessionPin>,
        profile: CardProfile,
    ) -> Arc<Self> {
        Arc::new(Self {
            authorization: Mutex::new(Some(authorization)),
            operation: Mutex::new(()),
            authentikey,
            profile,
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
