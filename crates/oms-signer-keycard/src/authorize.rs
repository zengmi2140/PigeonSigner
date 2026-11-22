//! Authorization before any PIN, and the account reads that follow it.
//!
//! Order is the whole point: SELECT, issuer check, v2 handshake, then the PIN. A card
//! that is not a production-CA card and was not explicitly trusted, or a handshake
//! that fails, ends the session before a PIN byte exists. The PIN is sent once; a
//! rejection reports the tries the card authenticated in its answer and is never
//! retried, and a transport failure after the PIN leaves the channel closed rather
//! than resending.

use std::sync::Arc;

use oms_signer_api::{AccountInfo, CardChannel, ChildNumber, DerivationPath};
use zeroize::Zeroizing;

use crate::account::{ExportedKey, SchnorrSignedDigest, SignedDigest, assemble, path_data};
use crate::error::KeycardError;
use crate::identity::{COMPRESSED_PUBLIC_KEY_LEN, CardIssuer, DeclaredIdentity};
use crate::secret::{CARD_PIN_LEN, CARD_PUK_LEN, CardPin, CardPuk};
use crate::secure_channel::SecureChannel;
use crate::{
    ApplicationStatus, Identification, RandomSource, SystemRandom, TrustAnchors, identify,
};

const INS_VERIFY_PIN: u8 = 0x20;
const INS_CHANGE_PIN: u8 = 0x21;
const P1_CHANGE_USER_PIN: u8 = 0x00;
const INS_UNBLOCK_PIN: u8 = 0x22;
const INS_INIT: u8 = 0xFE;
const INS_SIGN: u8 = 0xC0;
/// Applet 4.0 accepts only the derive mode for signing.
const P1_SIGN_DERIVE: u8 = 0x01;
const P2_SIGN_ECDSA: u8 = 0x00;
const P2_SIGN_SCHNORR: u8 = 0x03;
/// `KEY_PATH_MAX_DEPTH` in the pinned applet.
const MAX_CARD_PATH_DEPTH: usize = 10;
const INS_EXPORT_KEY: u8 = 0xC2;
/// Derive from the master key without changing the card's current key.
const P1_DERIVE_FROM_MASTER: u8 = 0x01;
const P2_PUBLIC_ONLY: u8 = 0x01;
const P2_EXTENDED_PUBLIC: u8 = 0x02;
const INS_LOAD_KEY: u8 = 0xD0;
/// `LOAD_KEY_P1_SEED` in the pinned applet: the payload is a BIP39 seed.
const P1_LOAD_KEY_SEED: u8 = 0x03;
/// The applet answers LOAD KEY with the key UID: SHA-256 of the master public key.
const KEY_UID_LEN: usize = 32;
/// `GET CHALLENGE`: the applet returns P1 bytes of its own random data.
const INS_GET_CHALLENGE: u8 = 0x84;
/// Bytes of card randomness mixed into BIP39 entropy, the same size Satochip returns.
pub const CARD_CHALLENGE_LEN: usize = 32;

/// Which cards this session may authorize before a PIN is sent.
pub struct CardTrust<'a> {
    anchors: &'a TrustAnchors,
    trusted_cards: &'a [[u8; COMPRESSED_PUBLIC_KEY_LEN]],
}

impl<'a> CardTrust<'a> {
    /// `anchors` classify the certificate issuer; `trusted_cards` are identity public
    /// keys the caller accepted out of band, which is the only way a non-production
    /// card can authorize.
    pub fn new(
        anchors: &'a TrustAnchors,
        trusted_cards: &'a [[u8; COMPRESSED_PUBLIC_KEY_LEN]],
    ) -> Self {
        Self {
            anchors,
            trusted_cards,
        }
    }

    /// Production-CA cards and explicitly trusted identity keys may authorize. A test
    /// CA card is not enough on its own: it must be trusted explicitly.
    pub fn allows(&self, identity: &DeclaredIdentity) -> bool {
        matches!(identity.issuer(), CardIssuer::Production)
            || self.trusted_cards.contains(identity.identity_public_key())
    }
}

/// An authenticated session that may now take a PIN.
pub struct AuthorizedSession {
    channel: SecureChannel,
    identification: Identification,
}

/// Identifies the card, checks that it may authorize, then proves possession of the
/// declared identity key. Fails without sending a PIN when any step does not hold.
pub fn authorize(
    channel: Arc<dyn CardChannel>,
    trust: &CardTrust<'_>,
) -> Result<AuthorizedSession, KeycardError> {
    authorize_locked(channel, trust, None)
}

/// Re-authorization for a session that already locked one card: the identity the card
/// declares must be the locked one before any PIN byte exists.
pub fn authorize_locked(
    channel: Arc<dyn CardChannel>,
    trust: &CardTrust<'_>,
    locked: Option<&[u8; COMPRESSED_PUBLIC_KEY_LEN]>,
) -> Result<AuthorizedSession, KeycardError> {
    authorize_with_random(channel, trust, &mut SystemRandom, locked)
}

pub(crate) fn authorize_with_random(
    channel: Arc<dyn CardChannel>,
    trust: &CardTrust<'_>,
    random: &mut impl RandomSource,
    locked: Option<&[u8; COMPRESSED_PUBLIC_KEY_LEN]>,
) -> Result<AuthorizedSession, KeycardError> {
    let identification = identify(channel.as_ref(), trust.anchors)?;
    if !trust.allows(identification.identity()) {
        channel.close();
        return Err(KeycardError::UntrustedCard);
    }
    if locked.is_some_and(|locked| locked != identification.identity().identity_public_key()) {
        channel.close();
        return Err(KeycardError::IdentityMismatch);
    }
    let channel = SecureChannel::open_with_random(channel, &identification, random)?;
    Ok(AuthorizedSession {
        channel,
        identification,
    })
}

impl AuthorizedSession {
    /// What SELECT reported, including the issuer label.
    pub fn identification(&self) -> &Identification {
        &self.identification
    }

    /// Sends the one INIT that installs PIN and PUK.
    ///
    /// The caller must already know the card reports no PIN; the applet rejects a second
    /// INIT, and `0x6D00` is reported as an already initialized card rather than a
    /// transport failure.
    pub(crate) fn initialize(&mut self, payload: &[u8]) -> Result<(), KeycardError> {
        match self.channel.exchange([0x80, INS_INIT, 0, 0], payload) {
            Ok(_) => Ok(()),
            Err(KeycardError::CardRejected(0x6D00)) => Err(KeycardError::AlreadyInitialized),
            Err(error) => Err(error),
        }
    }

    /// Sends the six-digit PIN exactly once. A rejection carries the tries the card
    /// reported inside the authenticated answer; nothing is retried here.
    pub fn verify_pin(&mut self, pin: &CardPin) -> Result<(), KeycardError> {
        match self
            .channel
            .exchange([0x00, INS_VERIFY_PIN, 0, 0], pin.as_bytes())
        {
            Ok(_) => Ok(()),
            Err(KeycardError::CardRejected(status)) => Err(pin_rejection(status)),
            Err(error) => Err(error),
        }
    }

    /// Sends `CHANGE_PIN` (P1 = user PIN) once inside an already PIN-verified session.
    pub fn change_user_pin(&mut self, new_pin: &CardPin) -> Result<(), KeycardError> {
        match self.channel.exchange(
            [0x80, INS_CHANGE_PIN, P1_CHANGE_USER_PIN, 0],
            new_pin.as_bytes(),
        ) {
            Ok(response) if response.is_empty() => Ok(()),
            Ok(_) => Err(KeycardError::InvalidResponse),
            Err(KeycardError::CardRejected(0x6985)) => Err(KeycardError::PinBlocked),
            Err(KeycardError::CardRejected(status)) => Err(KeycardError::CardRejected(status)),
            Err(error) => Err(error),
        }
    }

    /// Sends `UNBLOCK_PIN` once when the user PIN is blocked (`pin_tries == 0`).
    pub fn unblock_pin(&mut self, puk: &CardPuk, new_pin: &CardPin) -> Result<(), KeycardError> {
        if puk.matches_duress_prefix(new_pin) {
            return Err(KeycardError::PinMatchesDuressDefault);
        }
        let mut payload = Zeroizing::new([0u8; CARD_PUK_LEN + CARD_PIN_LEN]);
        payload[..CARD_PUK_LEN].copy_from_slice(puk.digits());
        payload[CARD_PUK_LEN..].copy_from_slice(new_pin.as_bytes());
        let result = self
            .channel
            .exchange([0x80, INS_UNBLOCK_PIN, 0, 0], payload.as_slice());
        drop(payload);
        match result {
            Ok(response) if response.is_empty() => Ok(()),
            Ok(_) => Err(KeycardError::InvalidResponse),
            Err(KeycardError::CardRejected(status)) => Err(puk_rejection(status)),
            Err(error) => Err(error),
        }
    }

    /// Reads the authenticated status: PIN and PUK tries left, key present or not.
    pub fn read_status(&mut self) -> Result<ApplicationStatus, KeycardError> {
        self.channel.read_status()
    }

    /// Reads one card-generated 32-byte challenge for BIP39 entropy mixing.
    ///
    /// The pinned applet allows `GET CHALLENGE` before a PIN and on an uninitialized
    /// card, so this needs only the authenticated channel. The bytes come back inside
    /// the v2 envelope, so the CCM tag covers what the card produced.
    pub fn card_challenge(&mut self) -> Result<Zeroizing<[u8; CARD_CHALLENGE_LEN]>, KeycardError> {
        let response = self
            .channel
            .exchange([0x80, INS_GET_CHALLENGE, CARD_CHALLENGE_LEN as u8, 0], &[])?;
        let bytes: [u8; CARD_CHALLENGE_LEN] = response
            .as_slice()
            .try_into()
            .map_err(|_| KeycardError::InvalidResponse)?;
        Ok(Zeroizing::new(bytes))
    }

    /// Reads the public account data the `Signer` contract requires.
    ///
    /// Needs a verified PIN, which the applet enforces. The master chain code is never
    /// requested: applet 4.0 refuses it and the backend does not need it.
    pub fn read_account(&mut self, path: &DerivationPath) -> Result<AccountInfo, KeycardError> {
        let children = path.children();
        if children.is_empty() {
            return Err(KeycardError::ChainCodeUnavailable);
        }
        let master = self.export(&[], false)?;
        let parent = if children.len() == 1 {
            master.clone()
        } else {
            self.export(&children[..children.len() - 1], false)?
        };
        let account = self.export(children, true)?;
        assemble(&master, &parent, &account, path)
    }

    /// Reads one compressed public key without its chain code.
    pub(crate) fn read_public_key(
        &mut self,
        path: &DerivationPath,
    ) -> Result<[u8; COMPRESSED_PUBLIC_KEY_LEN], KeycardError> {
        Ok(*self.export(path.children(), false)?.public_key())
    }

    /// Sends the one LOAD KEY that installs a BIP39 seed as the master key.
    ///
    /// Needs a verified PIN, which the applet enforces. The response is the key UID the
    /// applet computed from the master public key it now holds; a card that answers
    /// anything else has produced an unusable result and must not be retried here.
    pub(crate) fn load_seed(&mut self, seed: &[u8]) -> Result<[u8; KEY_UID_LEN], KeycardError> {
        let response = self
            .channel
            .exchange([0x80, INS_LOAD_KEY, P1_LOAD_KEY_SEED, 0], seed)?;
        if response.len() != KEY_UID_LEN {
            return Err(KeycardError::InvalidResponse);
        }
        let mut key_uid = [0u8; KEY_UID_LEN];
        key_uid.copy_from_slice(&response);
        Ok(key_uid)
    }

    /// Signs one digest with the key derived at `path`.
    ///
    /// The card returns the public key it derived with the signature, so the caller can
    /// refuse a signature that does not belong to the planned key. The digest is signed
    /// as given: the applet does not hash it again.
    pub(crate) fn sign_digest(
        &mut self,
        path: &DerivationPath,
        sighash: &[u8; 32],
    ) -> Result<SignedDigest, KeycardError> {
        if path.children().len() > MAX_CARD_PATH_DEPTH {
            return Err(KeycardError::PathTooDeep);
        }
        let mut data = Vec::with_capacity(32 + path.children().len() * 4);
        data.extend_from_slice(sighash);
        data.extend_from_slice(&path_data(path.children()));
        let response = self
            .channel
            .exchange([0x00, INS_SIGN, P1_SIGN_DERIVE, P2_SIGN_ECDSA], &data)?;
        SignedDigest::parse(&response)
    }

    /// Signs one digest with the BIP340 key derived at `path`, applying the caller's
    /// TapTweak inside the applet.
    ///
    /// The applet returns the untweaked derived public key and a 64-byte `R || S`
    /// signature wrapped in its own tag; the caller checks both against the plan.
    pub(crate) fn sign_schnorr_digest(
        &mut self,
        path: &DerivationPath,
        sighash: &[u8; 32],
        tweak: &[u8; 32],
    ) -> Result<SchnorrSignedDigest, KeycardError> {
        if path.children().len() > MAX_CARD_PATH_DEPTH {
            return Err(KeycardError::PathTooDeep);
        }
        let mut data = Vec::with_capacity(64 + path.children().len() * 4);
        data.extend_from_slice(sighash);
        data.extend_from_slice(tweak);
        data.extend_from_slice(&path_data(path.children()));
        let response = self
            .channel
            .exchange([0x00, INS_SIGN, P1_SIGN_DERIVE, P2_SIGN_SCHNORR], &data)?;
        SchnorrSignedDigest::parse(&response)
    }

    fn export(
        &mut self,
        children: &[ChildNumber],
        extended: bool,
    ) -> Result<ExportedKey, KeycardError> {
        let p2 = if extended {
            P2_EXTENDED_PUBLIC
        } else {
            P2_PUBLIC_ONLY
        };
        let data = path_data(children);
        let response = self
            .channel
            .exchange([0x00, INS_EXPORT_KEY, P1_DERIVE_FROM_MASTER, p2], &data)?;
        ExportedKey::parse(&response, extended)
    }
}

/// Maps the authenticated status word of a PIN rejection.
fn pin_rejection(status: u16) -> KeycardError {
    match status {
        0x63C0..=0x63CF => KeycardError::WrongPin {
            remaining: (status & 0x000F) as u8,
        },
        0x6983 => KeycardError::PinBlocked,
        other => KeycardError::CardRejected(other),
    }
}

/// Maps the authenticated status word of a PUK unblock rejection.
fn puk_rejection(status: u16) -> KeycardError {
    match status {
        0x63C0 => KeycardError::PukBlocked,
        0x63C1..=0x63CF => KeycardError::WrongPuk {
            remaining: (status & 0x000F) as u8,
        },
        0x6983 => KeycardError::PukBlocked,
        0x6985 => KeycardError::PinNotBlocked,
        other => KeycardError::CardRejected(other),
    }
}

#[cfg(test)]
mod tests {
    use super::{CardTrust, authorize, authorize_locked, pin_rejection};
    use crate::{CardIssuer, KeycardError, TEST_CA_ANCHOR, TrustAnchors, identify};
    use oms_signer_api::{CardChannel, ChannelError};
    use std::sync::Mutex;
    use std::time::Duration;

    fn decode_key(hex_str: &str) -> [u8; 33] {
        hex::decode(hex_str)
            .expect("valid hex")
            .try_into()
            .expect("33-byte key")
    }

    struct MatrixCard {
        select_response: Vec<u8>,
        commands: Mutex<Vec<u8>>,
        closed: Mutex<bool>,
    }

    impl MatrixCard {
        fn new(select_response: Vec<u8>) -> Self {
            Self {
                select_response,
                commands: Mutex::new(Vec::new()),
                closed: Mutex::new(false),
            }
        }
    }

    impl CardChannel for MatrixCard {
        fn transmit(&self, apdu: &[u8]) -> Result<Vec<u8>, ChannelError> {
            self.commands.lock().unwrap().push(apdu[1]);
            if apdu[1] == 0xA4 {
                Ok(self.select_response.clone())
            } else {
                Err(ChannelError::Disconnected)
            }
        }

        fn is_connected(&self) -> bool {
            !*self.closed.lock().unwrap()
        }

        fn set_timeout(&self, _timeout: Duration) -> Result<(), ChannelError> {
            Ok(())
        }

        fn close(&self) {
            *self.closed.lock().unwrap() = true;
        }
    }

    #[test]
    fn pin_rejections_report_the_authenticated_tries() {
        assert_eq!(
            pin_rejection(0x63C2),
            KeycardError::WrongPin { remaining: 2 }
        );
        assert_eq!(
            pin_rejection(0x63C0),
            KeycardError::WrongPin { remaining: 0 }
        );
    }

    #[test]
    fn a_blocked_or_unrelated_status_is_not_reported_as_a_wrong_pin() {
        assert_eq!(pin_rejection(0x6983), KeycardError::PinBlocked);
        assert_eq!(pin_rejection(0x6985), KeycardError::CardRejected(0x6985));
    }

    #[test]
    fn keycard_production_ca_matrix() {
        let sources: serde_json::Value =
            serde_json::from_str(include_str!("../../../test-vectors/keycard/sources.json"))
                .expect("sources parse");
        let prod_entry = sources["identity_anchors"]
            .as_array()
            .unwrap()
            .iter()
            .find(|entry| entry["id"] == "production")
            .expect("production anchor entry");
        let sdk_candidate = decode_key(prod_entry["candidate"]["public_key"].as_str().unwrap());
        let doc_conflict = decode_key(prod_entry["documented_public_key"].as_str().unwrap());
        assert_ne!(sdk_candidate, doc_conflict);

        // 1. Default/product anchor set refuses to treat either conflicting production key as Production.
        for anchors in [TrustAnchors::default(), TrustAnchors::test_cards_only()] {
            assert_eq!(anchors.classify(&sdk_candidate), CardIssuer::Other);
            assert_eq!(anchors.classify(&doc_conflict), CardIssuer::Other);
        }
        assert_eq!(
            TrustAnchors::test_cards_only().classify(&TEST_CA_ANCHOR),
            CardIssuer::Test
        );

        // Even with an explicit production CA passed by caller, the conflicting third-byte key is excluded.
        let sdk_only = TrustAnchors::new(vec![sdk_candidate], vec![TEST_CA_ANCHOR]);
        assert_eq!(sdk_only.classify(&sdk_candidate), CardIssuer::Production);
        assert_eq!(sdk_only.classify(&doc_conflict), CardIssuer::Other);
        let doc_only = TrustAnchors::new(vec![doc_conflict], vec![TEST_CA_ANCHOR]);
        assert_eq!(doc_only.classify(&doc_conflict), CardIssuer::Production);
        assert_eq!(doc_only.classify(&sdk_candidate), CardIssuer::Other);

        // 2. Applet 4.0 and 4.0.1 SELECT matrix: test-cards-only never authorizes without explicit card trust.
        let vectors: serde_json::Value = serde_json::from_str(include_str!(
            "../../../test-vectors/keycard/select-vectors.json"
        ))
        .expect("select vectors parse");
        let synth_prod = decode_key(
            vectors["issuers"]["synthetic_production_public_key"]
                .as_str()
                .unwrap(),
        );
        let prod_anchors = TrustAnchors::test_cards_only();
        let caller_prod_anchors = TrustAnchors::new(vec![synth_prod], vec![TEST_CA_ANCHOR]);

        for case_name in [
            "initialized_applet_4_0",
            "initialized_applet_4_0_1",
            "unknown_issuer_applet_4_0_1",
            "synthetic_production_anchor_applet_4_0_1",
        ] {
            let case = &vectors["responses"][case_name];
            let select = hex::decode(case["response"].as_str().unwrap()).unwrap();
            let card_id = decode_key(case["expect"]["identity_public_key"].as_str().unwrap());

            // Unregistered authorize() stops on SELECT with UntrustedCard and zero handshake/PIN traffic.
            let card = std::sync::Arc::new(MatrixCard::new(select.clone()));
            let empty_trust = CardTrust::new(&prod_anchors, &[]);
            assert_eq!(
                authorize(card.clone(), &empty_trust).err(),
                Some(KeycardError::UntrustedCard),
                "{case_name} must refuse untrusted authorize without handshake or PIN"
            );
            assert_eq!(*card.commands.lock().unwrap(), vec![0xA4]);
            assert!(*card.closed.lock().unwrap());

            // Explicit registration allows the card to proceed into v2 handshake (and fails here only because scripted card disconnects on 0x10).
            let card = std::sync::Arc::new(MatrixCard::new(select.clone()));
            let reg_trust = CardTrust::new(&prod_anchors, std::slice::from_ref(&card_id));
            assert_eq!(
                authorize_locked(card.clone(), &reg_trust, Some(&card_id)).err(),
                Some(KeycardError::Channel(ChannelError::Disconnected)),
                "{case_name} explicit registration passes SELECT+trust gate into v2 handshake"
            );
            assert_eq!(*card.commands.lock().unwrap(), vec![0xA4, 0x10]);

            // Wrong locked key still fails before handshake even when registered set contains card_id.
            let wrong_key = [0x02; 33];
            assert_ne!(wrong_key, card_id);
            let card = std::sync::Arc::new(MatrixCard::new(select.clone()));
            assert_eq!(
                authorize_locked(card.clone(), &reg_trust, Some(&wrong_key)).err(),
                Some(KeycardError::IdentityMismatch),
            );
            assert_eq!(*card.commands.lock().unwrap(), vec![0xA4]);

            // Explicit production CA only marks synthetic_production_anchor_applet_4_0_1 as Production; others remain refused without card trust.
            let card = std::sync::Arc::new(MatrixCard::new(select));
            let identified = identify(card.as_ref(), &caller_prod_anchors).unwrap();
            let caller_trust = CardTrust::new(&caller_prod_anchors, &[]);
            let allowed = case_name == "synthetic_production_anchor_applet_4_0_1";
            assert_eq!(caller_trust.allows(identified.identity()), allowed);
        }
    }
}
