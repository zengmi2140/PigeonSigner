//! Cross-family single-tap card discovery and zero-PIN probing.
//!
//! Probes Satochip (`0.12` / `0.16`) first and, when the card reports that the
//! Satochip applet is absent, probes Keycard `4.0` on the same NFC connection.
//! Never sends a PIN or writes to the card, and always closes the channel before
//! returning.

use std::sync::{Arc, Mutex};

use oms_signer_api::CardChannel;
use oms_signer_keycard::{CardPresence, KeycardError, SecureChannel, TrustAnchors};
use oms_signer_satochip::{InitializationCardState, SatochipAutoProbe, SatochipError};

use super::keycard::{self, KeycardIdentityProbe};
use super::satochip::{self, SatochipIdentityProbe, SatochipRegistration};
use crate::{CardChannelAdapter, CardInitCardState, CardModel, KeycardCardState, SessionError};

/// Applet family selected before first-use wallet enrollment.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum CardFamily {
    Satochip,
    Keycard,
}

/// Wallet readiness reported by the selected applet.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum CardReadiness {
    /// Card has an initialized wallet and can proceed to signing / account reading.
    Ready,
    /// Card is blank or partially initialized and should be routed to initialization.
    Uninitialized,
}

/// Read-only cross-family identification for card management (initialization / reset).
/// Never sends a PIN, opens a secure channel, or writes to the card.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct CardManagementIdentification {
    pub model: CardModel,
    pub readiness: CardReadiness,
    pub satochip_state: Option<CardInitCardState>,
    pub keycard_state: Option<KeycardCardState>,
}

/// Read-only cross-family identification on one NFC tap: SELECT Satochip (plus
/// GET STATUS on 0.12), falling back to Keycard SELECT + IdentApplet on the same
/// connection when Satochip is absent.
#[uniffi::export]
pub fn identify_card_for_management(
    channel: Arc<CardChannelAdapter>,
) -> Result<CardManagementIdentification, SessionError> {
    let result = (|| match oms_signer_satochip::read_status_open(channel.as_ref()) {
        Ok((profile, state)) => Ok(CardManagementIdentification {
            model: satochip::model_from_profile(profile),
            readiness: if state == InitializationCardState::Seeded {
                CardReadiness::Ready
            } else {
                CardReadiness::Uninitialized
            },
            satochip_state: Some(map_init_state(state)),
            keycard_state: None,
        }),
        Err(SatochipError::AppletUnavailable) => {
            let state = identify_keycard_state(channel.as_ref())?;
            let readiness = if state.has_identity && state.pin_set && state.has_wallet {
                CardReadiness::Ready
            } else {
                CardReadiness::Uninitialized
            };
            Ok(CardManagementIdentification {
                model: CardModel::Keycard4,
                readiness,
                satochip_state: None,
                keycard_state: Some(state),
            })
        }
        Err(error) => Err(satochip::map_card_error(error)),
    })();
    CardChannel::close(channel.as_ref());
    result
}

/// Unified single-tap cross-family probe result for signing and "verify other card".
/// Holds the family-specific zero-PIN identity probe handle when applicable.
#[derive(uniffi::Object)]
pub struct CrossFamilyCardProbe {
    model: CardModel,
    readiness: CardReadiness,
    satochip_init_state: Option<CardInitCardState>,
    keycard_state: Option<KeycardCardState>,
    satochip_probe: Mutex<Option<Arc<SatochipIdentityProbe>>>,
    keycard_probe: Mutex<Option<Arc<KeycardIdentityProbe>>>,
}

#[uniffi::export]
impl CrossFamilyCardProbe {
    /// Single-tap cross-family signing probe: identifies Satochip 0.12 / 0.16 or
    /// Keycard 4.0, detects blank / uninitialized cards, and performs zero-PIN
    /// handshake identity verification against the unified on-device registry.
    #[uniffi::constructor]
    pub fn probe_for_signing(
        channel: Arc<CardChannelAdapter>,
        satochip_registered: Vec<SatochipRegistration>,
        keycard_registered: Vec<Vec<u8>>,
    ) -> Result<Arc<Self>, SessionError> {
        Self::probe_inner(channel, satochip_registered, keycard_registered, true, None)
    }

    /// First-use probe restricted to the applet family selected by the user.
    #[uniffi::constructor]
    pub fn probe_selected_family(
        channel: Arc<CardChannelAdapter>,
        satochip_registered: Vec<SatochipRegistration>,
        keycard_registered: Vec<Vec<u8>>,
        family: CardFamily,
    ) -> Result<Arc<Self>, SessionError> {
        Self::probe_inner(
            channel,
            satochip_registered,
            keycard_registered,
            true,
            Some(family),
        )
    }

    /// Read-only cross-family identity probe for "核验其他卡". Never opens PIN input.
    #[uniffi::constructor]
    pub fn verify_other_card(
        channel: Arc<CardChannelAdapter>,
        satochip_registered: Vec<SatochipRegistration>,
        keycard_registered: Vec<Vec<u8>>,
    ) -> Result<Arc<Self>, SessionError> {
        Self::probe_inner(
            channel,
            satochip_registered,
            keycard_registered,
            false,
            None,
        )
    }

    pub fn model(&self) -> CardModel {
        self.model
    }

    pub fn readiness(&self) -> CardReadiness {
        self.readiness
    }

    pub fn satochip_init_state(&self) -> Option<CardInitCardState> {
        self.satochip_init_state
    }

    pub fn keycard_state(&self) -> Option<KeycardCardState> {
        self.keycard_state.clone()
    }

    /// Takes ownership of the Satochip probe handle (once).
    pub fn take_satochip_probe(&self) -> Option<Arc<SatochipIdentityProbe>> {
        self.satochip_probe
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .take()
    }

    /// Takes ownership of the Keycard probe handle (once).
    pub fn take_keycard_probe(&self) -> Option<Arc<KeycardIdentityProbe>> {
        self.keycard_probe
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .take()
    }

    pub fn cancel(&self) {
        if let Some(probe) = self.take_satochip_probe() {
            probe.cancel();
        }
        if let Some(probe) = self.take_keycard_probe() {
            probe.cancel();
        }
    }
}

impl CrossFamilyCardProbe {
    fn probe_inner(
        channel: Arc<CardChannelAdapter>,
        satochip_registered: Vec<SatochipRegistration>,
        keycard_registered: Vec<Vec<u8>>,
        authorizable: bool,
        family: Option<CardFamily>,
    ) -> Result<Arc<Self>, SessionError> {
        let result = (|| {
            let satochip_pairs = satochip::parse_registered_entries(satochip_registered)?;
            let keycard_keys = KeycardIdentityProbe::parse_registered_keys(&keycard_registered)?;

            if family == Some(CardFamily::Keycard) {
                return probe_keycard_on_open_channel(channel.clone(), &keycard_keys, authorizable);
            }

            match oms_signer_satochip::probe_open_channel(channel.as_ref(), &satochip_pairs) {
                Ok(SatochipAutoProbe::Ready(outcome)) => {
                    let probe = Arc::new(SatochipIdentityProbe::from_probe_outcome(
                        outcome,
                        authorizable,
                    ));
                    Ok(Arc::new(Self {
                        model: probe.model(),
                        readiness: CardReadiness::Ready,
                        satochip_init_state: Some(CardInitCardState::Seeded),
                        keycard_state: None,
                        satochip_probe: Mutex::new(Some(probe)),
                        keycard_probe: Mutex::new(None),
                    }))
                }
                Ok(SatochipAutoProbe::Uninitialized {
                    profile,
                    state,
                    identity,
                }) => {
                    let probe = identity.map(|outcome| {
                        Arc::new(SatochipIdentityProbe::from_probe_outcome(outcome, false))
                    });
                    Ok(Arc::new(Self {
                        model: satochip::model_from_profile(profile),
                        readiness: CardReadiness::Uninitialized,
                        satochip_init_state: Some(map_init_state(state)),
                        keycard_state: None,
                        satochip_probe: Mutex::new(probe),
                        keycard_probe: Mutex::new(None),
                    }))
                }
                Err(SatochipError::AppletUnavailable) if family.is_none() => {
                    probe_keycard_on_open_channel(channel.clone(), &keycard_keys, authorizable)
                }
                Err(error) => Err(satochip::map_card_error(error)),
            }
        })();
        CardChannel::close(channel.as_ref());
        result
    }
}

fn probe_keycard_on_open_channel(
    channel: Arc<CardChannelAdapter>,
    registered: &[[u8; 33]],
    authorizable: bool,
) -> Result<Arc<CrossFamilyCardProbe>, SessionError> {
    let anchors = TrustAnchors::test_cards_only();
    match oms_signer_keycard::identify(channel.as_ref(), &anchors) {
        Ok(identification) => {
            drop(SecureChannel::open(channel, &identification).map_err(keycard::map_error)?);
            let card_state = KeycardCardState {
                has_identity: true,
                certificate: identification.identity().certificate().to_vec(),
                identity_public_key: identification.identity().identity_public_key().to_vec(),
                pin_set: identification.application().initialized(),
                has_wallet: identification.application().key_uid().is_some(),
                factory_reset: identification.application().capabilities().factory_reset(),
            };
            let ready = card_state.pin_set && card_state.has_wallet;
            let probe = Arc::new(KeycardIdentityProbe::from_verified_identification(
                &identification,
                registered,
                authorizable && ready,
            ));
            Ok(Arc::new(CrossFamilyCardProbe {
                model: CardModel::Keycard4,
                readiness: if ready {
                    CardReadiness::Ready
                } else {
                    CardReadiness::Uninitialized
                },
                satochip_init_state: None,
                keycard_state: Some(card_state),
                satochip_probe: Mutex::new(None),
                keycard_probe: Mutex::new(Some(probe)),
            }))
        }
        Err(KeycardError::CardRejected(0x6985)) => {
            let state = identify_keycard_state(channel.as_ref())?;
            if state.has_identity {
                return Err(SessionError::CardSecurityFailure);
            }
            Ok(Arc::new(CrossFamilyCardProbe {
                model: CardModel::Keycard4,
                readiness: CardReadiness::Uninitialized,
                satochip_init_state: None,
                keycard_state: Some(state),
                satochip_probe: Mutex::new(None),
                keycard_probe: Mutex::new(None),
            }))
        }
        Err(error) => Err(keycard::map_error(error)),
    }
}

fn identify_keycard_state(channel: &dyn CardChannel) -> Result<KeycardCardState, SessionError> {
    match oms_signer_keycard::identify_presence(channel, &TrustAnchors::test_cards_only())
        .map_err(keycard::map_error)?
    {
        CardPresence::NoIdentity => Ok(KeycardCardState {
            has_identity: false,
            certificate: Vec::new(),
            identity_public_key: Vec::new(),
            pin_set: false,
            has_wallet: false,
            factory_reset: false,
        }),
        CardPresence::Identified(identification) => Ok(KeycardCardState {
            has_identity: true,
            certificate: identification.identity().certificate().to_vec(),
            identity_public_key: identification.identity().identity_public_key().to_vec(),
            pin_set: identification.application().initialized(),
            has_wallet: identification.application().key_uid().is_some(),
            factory_reset: identification.application().capabilities().factory_reset(),
        }),
    }
}

fn map_init_state(state: InitializationCardState) -> CardInitCardState {
    match state {
        InitializationCardState::NeedsSetup => CardInitCardState::NeedsSetup,
        InitializationCardState::NeedsSeed => CardInitCardState::NeedsSeed,
        InitializationCardState::Seeded => CardInitCardState::Seeded,
    }
}
