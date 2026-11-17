use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use oms_signer_api::{CardChannel, ChannelError};
use secp256k1::{Message, PublicKey, Secp256k1, SecretKey};
use sha2::{Digest, Sha256};

use crate::{PendingIdentity, RandomError, RandomSource, verify_identity_write};

fn vector(name: &str) -> Vec<u8> {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/keycard/init-vectors.json"
    ))
    .unwrap();
    hex::decode(values[name].as_str().unwrap()).unwrap()
}

struct FixedRandom(usize);
impl RandomSource for FixedRandom {
    fn fill_bytes(&mut self, out: &mut [u8]) -> Result<(), RandomError> {
        let name = match self.0 {
            0 => "identity_secret",
            1 => "issuer_secret",
            _ => return Err(RandomError),
        };
        self.0 += 1;
        out.copy_from_slice(&vector(name));
        Ok(())
    }
}

struct CardState {
    certificate: Option<Vec<u8>>,
    secret: Option<Vec<u8>>,
    commands: Vec<Vec<u8>>,
    main_response: Option<Vec<u8>>,
    ident_response: Option<Vec<u8>>,
    lose_write_response: bool,
    configured: bool,
}

struct Card {
    state: Mutex<CardState>,
    connected: AtomicBool,
}

impl Card {
    fn empty() -> Arc<Self> {
        Arc::new(Self {
            state: Mutex::new(CardState {
                certificate: None,
                secret: None,
                commands: Vec::new(),
                main_response: None,
                ident_response: None,
                lose_write_response: false,
                configured: false,
            }),
            connected: AtomicBool::new(true),
        })
    }

    fn writes(&self) -> usize {
        self.state
            .lock()
            .unwrap()
            .commands
            .iter()
            .filter(|x| x.get(1) == Some(&0xe2))
            .count()
    }
}

impl CardChannel for Card {
    fn transmit(&self, apdu: &[u8]) -> Result<Vec<u8>, ChannelError> {
        let mut state = self.state.lock().unwrap();
        state.commands.push(apdu.to_vec());
        if apdu == vector("select_ident") {
            if let Some(response) = &state.ident_response {
                return Ok(response.clone());
            }
            let mut response = state.certificate.clone().unwrap_or_default();
            response.extend_from_slice(&[0x90, 0]);
            return Ok(response);
        }
        if apdu.get(1) == Some(&0xa4) {
            if let Some(response) = &state.main_response {
                return Ok(response.clone());
            }
            let Some(certificate) = &state.certificate else {
                return Ok(vec![0x69, 0x85]);
            };
            let mut response = vec![
                0xa4,
                111,
                2,
                2,
                4,
                0,
                0x8c,
                1,
                if state.configured { 0x13 } else { 0 },
                0x8e,
                0,
                0x8d,
                1,
                1,
                0x8a,
                98,
            ];
            response.extend_from_slice(certificate);
            response.extend_from_slice(&[0x90, 0]);
            return Ok(response);
        }
        if apdu.get(1) == Some(&0xe2) {
            if state.certificate.is_some() {
                return Ok(vec![0x69, 0x85]);
            }
            state.certificate = Some(apdu[5..103].to_vec());
            state.secret = Some(apdu[103..135].to_vec());
            if state.lose_write_response {
                return Err(ChannelError::Timeout);
            }
            return Ok(vec![0x90, 0]);
        }
        if apdu.get(1) == Some(&0x10) {
            let secp = Secp256k1::new();
            let identity = SecretKey::from_slice(state.secret.as_ref().unwrap()).unwrap();
            let ephemeral = SecretKey::from_slice(&[3; 32]).unwrap();
            let public = PublicKey::from_secret_key(&secp, &ephemeral).serialize_uncompressed();
            let mut transcript = Sha256::new();
            transcript.update(b"sc_v2_ccm");
            transcript.update(&apdu[5..]);
            transcript.update(public);
            let signature = secp.sign_ecdsa(
                &Message::from_digest(transcript.finalize().into()),
                &identity,
            );
            let mut response = public.to_vec();
            response.extend_from_slice(&signature.serialize_der());
            response.extend_from_slice(&[0x90, 0]);
            return Ok(response);
        }
        Err(ChannelError::Transport)
    }
    fn is_connected(&self) -> bool {
        self.connected.load(Ordering::SeqCst)
    }
    fn set_timeout(&self, _: Duration) -> Result<(), ChannelError> {
        Ok(())
    }
    fn close(&self) {
        self.connected.store(false, Ordering::SeqCst);
    }
}

#[test]
fn sdk_certificate_and_single_write_then_readback_and_handshake() {
    let card = Card::empty();
    let identity = PendingIdentity::generate_with_random(&mut FixedRandom(0)).unwrap();
    assert_eq!(identity.certificate().as_slice(), vector("certificate"));
    identity.write(card.as_ref()).unwrap();
    let expected = vector("store_data");
    assert_eq!(card.state.lock().unwrap().commands[2], expected);
    let status = verify_identity_write(card.clone(), &vector("certificate")).unwrap();
    assert!(!status.initialized && !status.has_wallet);
    assert_eq!(card.writes(), 1);
}

#[test]
fn preflight_refuses_nonempty_identity_and_unexpected_main_status() {
    for (main, ident) in [
        (Some(vec![0x90, 0]), None),
        (Some(vec![0x6a, 0x82]), None),
        (None, Some(vec![1, 0x90, 0])),
        (None, Some(vec![0x69, 0x85])),
    ] {
        let card = Card::empty();
        card.state.lock().unwrap().main_response = main;
        card.state.lock().unwrap().ident_response = ident;
        let identity = PendingIdentity::generate_with_random(&mut FixedRandom(0)).unwrap();
        assert!(identity.write(card.as_ref()).is_err());
        assert_eq!(card.writes(), 0);
    }
}

#[test]
fn cancelled_gate_sends_no_identity_material() {
    let card = Card::empty();
    let identity = PendingIdentity::generate_with_random(&mut FixedRandom(0)).unwrap();
    assert!(identity.write_if(card.as_ref(), || false).is_err());
    assert_eq!(card.writes(), 0);
}

#[test]
fn configured_state_is_reported_after_the_identity_has_been_written() {
    let card = Card::empty();
    card.state.lock().unwrap().configured = true;
    let identity = PendingIdentity::generate_with_random(&mut FixedRandom(0)).unwrap();
    identity.write(card.as_ref()).unwrap();
    let status = verify_identity_write(card.clone(), &vector("certificate")).unwrap();
    assert!(status.initialized);
    assert_eq!(card.writes(), 1);
}

#[test]
fn response_loss_is_recovered_read_only_and_never_rewrites() {
    let card = Card::empty();
    card.state.lock().unwrap().lose_write_response = true;
    let identity = PendingIdentity::generate_with_random(&mut FixedRandom(0)).unwrap();
    assert!(identity.write(card.as_ref()).is_err());
    let status = verify_identity_write(card.clone(), &vector("certificate")).unwrap();
    assert!(!status.initialized);
    assert_eq!(card.writes(), 1);
}

#[test]
fn wrong_certificate_and_random_failure_fail_closed() {
    let card = Card::empty();
    let identity = PendingIdentity::generate_with_random(&mut FixedRandom(0)).unwrap();
    identity.write(card.as_ref()).unwrap();
    let mut wrong = vector("certificate");
    wrong[3] ^= 1;
    assert!(verify_identity_write(card.clone(), &wrong).is_err());
    assert_eq!(card.writes(), 1);
    assert!(PendingIdentity::generate_with_random(&mut FixedRandom(2)).is_err());
}

#[test]
fn keycard_identity_provisioning_capture() {
    // Capture wire APDUs during identity provisioning.
    let real_card = Card::empty();
    let identity = PendingIdentity::generate_with_random(&mut FixedRandom(0)).unwrap();
    let expected_pubkey: [u8; 33] = identity.certificate()[..33].try_into().unwrap();
    identity.write(real_card.as_ref()).unwrap();

    let commands = real_card.state.lock().unwrap().commands.clone();
    let store_apdu = commands
        .iter()
        .find(|apdu| apdu.get(1) == Some(&0xe2))
        .expect("STORE DATA APDU transmitted during identity write");

    // 1. Plaintext APDU leaks the exact 98-byte cert + 32-byte identity private key,
    //    and carries no PIN (0x20) or BIP39 seed (0xD0) commands.
    assert_eq!(store_apdu.len(), 5 + 130);
    assert_eq!(&store_apdu[..5], &[0x80, 0xe2, 0, 0, 130]);
    let captured_cert = &store_apdu[5..103];
    let captured_secret = &store_apdu[103..135];
    assert_eq!(captured_cert, vector("certificate").as_slice());
    assert_eq!(captured_secret, vector("identity_secret").as_slice());
    assert!(
        commands
            .iter()
            .all(|apdu| !matches!(apdu.get(1), Some(0x20 | 0xd0)))
    );

    // 2. An attacker cloning those captured bytes onto another card passes
    //    identification, read-only check, and SecureChannel v2 handshake.
    let clone_card = Card::empty();
    {
        let mut clone_state = clone_card.state.lock().unwrap();
        clone_state.certificate = Some(captured_cert.to_vec());
        clone_state.secret = Some(captured_secret.to_vec());
    }
    let anchors = crate::TrustAnchors::test_cards_only();
    let trust = crate::CardTrust::new(&anchors, std::slice::from_ref(&expected_pubkey));
    let session = crate::authorize_locked(clone_card.clone(), &trust, Some(&expected_pubkey))
        .expect("captured identity secret lets a cloned card pass v2 handshake");
    assert_eq!(
        session.identification().identity().issuer(),
        crate::CardIssuer::Other
    );
    assert_eq!(
        session.identification().identity().identity_public_key(),
        &expected_pubkey
    );
    assert!(verify_identity_write(clone_card, captured_cert).is_ok());

    // 3. Without the captured identity private key, another card cannot pass v2 handshake.
    let wrong_secret_card = Card::empty();
    {
        let mut state = wrong_secret_card.state.lock().unwrap();
        state.certificate = Some(captured_cert.to_vec());
        state.secret = Some(vec![0x77; 32]);
    }
    assert!(crate::authorize_locked(wrong_secret_card, &trust, Some(&expected_pubkey)).is_err());
}
