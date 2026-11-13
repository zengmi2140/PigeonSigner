//! One-use Keycard identity writing, with cancellation before or during NFC.
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};

use oms_signer_api::CardChannel as _;
use oms_signer_keycard::{
    IdentitySetupStatus, KeycardError, PendingIdentity, verify_identity_write,
};

use crate::{CardChannelAdapter, SessionError};

#[derive(uniffi::Record)]
pub struct KeycardSetupStatus {
    pub initialized: bool,
    pub has_wallet: bool,
}

impl From<IdentitySetupStatus> for KeycardSetupStatus {
    fn from(value: IdentitySetupStatus) -> Self {
        Self {
            initialized: value.initialized,
            has_wallet: value.has_wallet,
        }
    }
}

enum State {
    Prepared(PendingIdentity),
    Confirmed(PendingIdentity),
    InFlight(Arc<CardChannelAdapter>),
    Done,
}

#[derive(uniffi::Object)]
pub struct KeycardIdentitySetup {
    certificate: [u8; 98],
    state: Mutex<State>,
    attempted: AtomicBool,
}

#[uniffi::export]
impl KeycardIdentitySetup {
    #[uniffi::constructor]
    pub fn new() -> Result<Arc<Self>, SessionError> {
        let identity = PendingIdentity::generate().map_err(map_error)?;
        Ok(Arc::new(Self {
            certificate: *identity.certificate(),
            state: Mutex::new(State::Prepared(identity)),
            attempted: AtomicBool::new(false),
        }))
    }

    pub fn certificate(&self) -> Vec<u8> {
        self.certificate.to_vec()
    }

    pub fn confirm(&self) -> Result<(), SessionError> {
        let mut state = self.lock();
        match std::mem::replace(&mut *state, State::Done) {
            State::Prepared(identity) => {
                *state = State::Confirmed(identity);
                Ok(())
            }
            other => {
                *state = other;
                Err(SessionError::InvalidState)
            }
        }
    }

    pub fn attempted(&self) -> bool {
        self.attempted.load(Ordering::SeqCst)
    }

    pub fn write(
        &self,
        channel: Arc<CardChannelAdapter>,
    ) -> Result<KeycardSetupStatus, SessionError> {
        let identity = {
            let mut state = self.lock();
            match std::mem::replace(&mut *state, State::Done) {
                State::Confirmed(identity) => {
                    *state = State::InFlight(channel.clone());
                    identity
                }
                other => {
                    *state = other;
                    drop(state);
                    channel.close();
                    return Err(SessionError::InvalidState);
                }
            }
        };
        let result = identity
            .write_if(channel.as_ref(), || {
                let state = self.lock();
                let active =
                    matches!(&*state, State::InFlight(active) if Arc::ptr_eq(active, &channel));
                if active {
                    self.attempted.store(true, Ordering::SeqCst);
                }
                active
            })
            .and_then(|()| verify_identity_write(channel.clone(), &self.certificate));
        let active = matches!(
            std::mem::replace(&mut *self.lock(), State::Done),
            State::InFlight(_)
        );
        channel.close();
        if !active {
            return Err(SessionError::InvalidState);
        }
        result.map(Into::into).map_err(map_error)
    }

    pub fn cancel(&self) {
        let state = std::mem::replace(&mut *self.lock(), State::Done);
        if let State::InFlight(channel) = state {
            channel.close();
        }
    }
}

impl KeycardIdentitySetup {
    fn lock(&self) -> MutexGuard<'_, State> {
        self.state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}

impl Drop for KeycardIdentitySetup {
    fn drop(&mut self) {
        self.cancel();
    }
}

#[uniffi::export]
pub fn verify_keycard_setup(
    channel: Arc<CardChannelAdapter>,
    certificate: Vec<u8>,
) -> Result<KeycardSetupStatus, SessionError> {
    verify_identity_write(channel, &certificate)
        .map(Into::into)
        .map_err(map_error)
}

fn map_error(error: KeycardError) -> SessionError {
    match error {
        KeycardError::Channel(_) => SessionError::CardChannelFailed,
        KeycardError::IdentityMismatch | KeycardError::InvalidCertificate => {
            SessionError::InvalidCardIdentity
        }
        KeycardError::SessionEnded => SessionError::SessionEnded,
        KeycardError::AppletUnavailable => SessionError::CardAppletUnavailable,
        KeycardError::UnsupportedVersion(_) | KeycardError::SecureChannelUnavailable => {
            SessionError::CardUnsupportedVersion
        }
        _ => SessionError::CardSecurityFailure,
    }
}
