//! One-time identity installation and read-only verification.
use std::sync::Arc;

use oms_signer_api::{CardChannel, ChannelError};
use zeroize::Zeroizing;

pub use crate::secret::PendingIdentity;
use crate::{KeycardError, SecureChannel, TrustAnchors, identify};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct IdentitySetupStatus {
    pub initialized: bool,
    pub has_wallet: bool,
}

fn transmit(channel: &dyn CardChannel, command: &[u8]) -> Result<Vec<u8>, KeycardError> {
    if !channel.is_connected() {
        return Err(KeycardError::Channel(ChannelError::Disconnected));
    }
    channel.transmit(command).map_err(KeycardError::Channel)
}

impl PendingIdentity {
    /// Consumes the key whether or not the one write produces a response.
    pub fn write(self, channel: &dyn CardChannel) -> Result<(), KeycardError> {
        self.write_if(channel, || true)
    }

    /// Invokes the caller's cancellation gate immediately before transmitting.
    pub fn write_if(
        self,
        channel: &dyn CardChannel,
        before_send: impl FnOnce() -> bool,
    ) -> Result<(), KeycardError> {
        if transmit(channel, &crate::apdu::select_command())?
            != crate::apdu::IDENTITY_MISSING_STATUS
        {
            return Err(KeycardError::InvalidResponse);
        }
        if transmit(channel, &crate::apdu::select_ident_command())? != [0x90, 0] {
            return Err(KeycardError::InvalidResponse);
        }
        let mut command = Zeroizing::new(Vec::with_capacity(135));
        command.extend_from_slice(&[0x80, 0xe2, 0, 0, 130]);
        command.extend_from_slice(&self.certificate);
        command.extend_from_slice(self.private.as_ref());
        if !before_send() {
            return Err(KeycardError::SessionEnded);
        }
        if transmit(channel, &command)? != [0x90, 0] {
            return Err(KeycardError::InvalidResponse);
        }
        Ok(())
    }
}

/// Read-only recovery: the caller supplies the previously persisted certificate.
pub fn verify_identity_write(
    channel: Arc<dyn CardChannel>,
    certificate: &[u8],
) -> Result<IdentitySetupStatus, KeycardError> {
    let result = (|| {
        if certificate.len() != crate::CERTIFICATE_LEN {
            return Err(KeycardError::InvalidCertificate);
        }
        let response = transmit(channel.as_ref(), &crate::apdu::select_ident_command())?;
        if crate::apdu::response_data(&response)? != certificate {
            return Err(KeycardError::IdentityMismatch);
        }
        let identification = identify(channel.as_ref(), &TrustAnchors::default())?;
        if identification.identity().certificate() != certificate {
            return Err(KeycardError::IdentityMismatch);
        }
        let status = IdentitySetupStatus {
            initialized: identification.application().initialized(),
            has_wallet: identification.application().key_uid().is_some(),
        };
        drop(SecureChannel::open(channel.clone(), &identification)?);
        Ok(status)
    })();
    channel.close();
    result
}
