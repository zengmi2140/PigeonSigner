use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use crate::{
    CardChannel, CardChannelAdapter, CardChannelError, KeycardCredentialSetup, SessionError,
};

fn hex(text: &str) -> Vec<u8> {
    let digits: Vec<u8> = text
        .bytes()
        .map(|byte| match byte {
            b'0'..=b'9' => byte - b'0',
            b'a'..=b'f' => byte - b'a' + 10,
            _ => panic!("hex"),
        })
        .collect();
    digits
        .chunks(2)
        .map(|pair| (pair[0] << 4) | pair[1])
        .collect()
}

fn certificate() -> Vec<u8> {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/keycard/init-vectors.json"
    ))
    .unwrap();
    hex(values["certificate"].as_str().unwrap())
}

/// Answers SELECT with the fixed uninitialized certificate and refuses everything else.
struct Script {
    certificate: Vec<u8>,
    instructions: Mutex<Vec<u8>>,
    connected: AtomicBool,
}

impl Script {
    fn new() -> Arc<Self> {
        Arc::new(Self {
            certificate: certificate(),
            instructions: Mutex::new(Vec::new()),
            connected: AtomicBool::new(true),
        })
    }

    fn adapter(self: &Arc<Self>) -> Arc<CardChannelAdapter> {
        CardChannelAdapter::new(Box::new(self.clone()))
    }

    fn instructions(&self) -> Vec<u8> {
        self.instructions.lock().unwrap().clone()
    }
}

impl CardChannel for Arc<Script> {
    fn transmit(&self, data: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        self.instructions.lock().unwrap().push(data[1]);
        if data[1] == 0xa4 {
            let mut response = vec![
                0xa4, 111, 2, 2, 4, 0, 0x8c, 1, 0, 0x8e, 0, 0x8d, 1, 1, 0x8a, 98,
            ];
            response.extend_from_slice(&self.certificate);
            response.extend_from_slice(&[0x90, 0]);
            return Ok(response);
        }
        Err(CardChannelError::Transport)
    }

    fn is_connected(&self) -> bool {
        self.connected.load(Ordering::SeqCst)
    }

    fn set_timeout(&self, _: u32) -> Result<(), CardChannelError> {
        Ok(())
    }

    fn close(&self) {
        self.connected.store(false, Ordering::SeqCst);
    }
}

fn trusted() -> Vec<Vec<u8>> {
    // A different identity than the fixed certificate, so the card is not registered.
    vec![vec![0x02; 33]]
}

#[test]
fn an_unconfirmed_setup_never_transmits() {
    let setup = KeycardCredentialSetup::new(b"123456".to_vec(), trusted()).unwrap();
    let card = Script::new();
    assert!(matches!(
        setup.write(card.adapter()),
        Err(SessionError::InvalidState)
    ));
    assert!(card.instructions().is_empty());
    assert!(!setup.attempted());
    assert!(matches!(
        setup.verify_status(card.adapter()),
        Err(SessionError::InvalidState)
    ));
    assert!(card.instructions().is_empty());
}

#[test]
fn a_mismatched_confirmation_drops_the_pin_and_the_puk() {
    let setup = KeycardCredentialSetup::new(b"123456".to_vec(), trusted()).unwrap();
    assert!(matches!(
        setup.confirm(b"123457".to_vec()),
        Err(SessionError::PinMismatch)
    ));
    assert!(matches!(setup.puk_len(), Err(SessionError::InvalidState)));
    assert!(matches!(
        setup.puk_digit_at(0),
        Err(SessionError::InvalidState)
    ));
    assert!(matches!(
        setup.write(Script::new().adapter()),
        Err(SessionError::InvalidState)
    ));
}

#[test]
fn a_matching_confirmation_exposes_twelve_puk_digits() {
    let setup = KeycardCredentialSetup::new(b"123456".to_vec(), trusted()).unwrap();
    setup.confirm(b"123456".to_vec()).unwrap();
    assert_eq!(setup.puk_len(), Ok(12));
    let digits: Vec<u8> = (0..12)
        .map(|i| {
            let d = setup.puk_digit_at(i).unwrap();
            assert!(d <= 9);
            b'0' + d
        })
        .collect();
    assert_eq!(setup.puk_digit_at(12), Err(SessionError::InvalidPosition));
    assert_ne!(&digits[..6], b"123456");
    assert!(matches!(
        setup.confirm(b"123456".to_vec()),
        Err(SessionError::InvalidState)
    ));
}

#[test]
fn invalid_inputs_and_empty_registrations_are_refused() {
    assert!(matches!(
        KeycardCredentialSetup::new(b"12345".to_vec(), trusted()),
        Err(SessionError::InvalidPin)
    ));
    assert!(matches!(
        KeycardCredentialSetup::new(b"12345a".to_vec(), trusted()),
        Err(SessionError::InvalidPin)
    ));
    assert!(matches!(
        KeycardCredentialSetup::new(b"123456".to_vec(), Vec::new()),
        Err(SessionError::InvalidCardIdentity)
    ));
    assert!(matches!(
        KeycardCredentialSetup::new(b"123456".to_vec(), vec![vec![0x02; 32]]),
        Err(SessionError::InvalidCardIdentity)
    ));
}

#[test]
fn a_card_outside_the_registration_receives_no_credentials() {
    let setup = KeycardCredentialSetup::new(b"123456".to_vec(), trusted()).unwrap();
    setup.confirm(b"123456".to_vec()).unwrap();
    let card = Script::new();
    assert!(matches!(
        setup.write(card.adapter()),
        Err(SessionError::InvalidCardIdentity)
    ));
    assert!(!setup.attempted());
    assert_eq!(card.instructions(), vec![0xa4]);
}

#[test]
fn cancellation_discards_the_credentials() {
    let setup = KeycardCredentialSetup::new(b"123456".to_vec(), trusted()).unwrap();
    setup.confirm(b"123456".to_vec()).unwrap();
    setup.cancel();
    assert!(matches!(setup.puk_len(), Err(SessionError::InvalidState)));
    assert!(matches!(
        setup.puk_digit_at(0),
        Err(SessionError::InvalidState)
    ));
    assert!(matches!(
        setup.write(Script::new().adapter()),
        Err(SessionError::InvalidState)
    ));
}
