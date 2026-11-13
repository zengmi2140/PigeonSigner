use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use crate::{CardChannel, CardChannelAdapter, CardChannelError, KeycardIdentitySetup};

struct Script {
    instructions: Mutex<Vec<u8>>,
    connected: AtomicBool,
    reject_main: bool,
}

impl CardChannel for Arc<Script> {
    fn transmit(&self, data: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        let mut instructions = self.instructions.lock().unwrap();
        instructions.push(data[1]);
        if instructions.len() == 1 && !self.reject_main {
            return Ok(vec![0x69, 0x85]);
        }
        if instructions.len() == 2 {
            return Ok(vec![0x90, 0]);
        }
        if data[1] == 0xe2 {
            return Ok(vec![0x90, 0]);
        }
        Err(CardChannelError::Disconnected)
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

fn channel(reject_main: bool) -> (Arc<Script>, Arc<CardChannelAdapter>) {
    let script = Arc::new(Script {
        instructions: Mutex::new(Vec::new()),
        connected: AtomicBool::new(true),
        reject_main,
    });
    (script.clone(), CardChannelAdapter::new(Box::new(script)))
}

#[test]
fn unconfirmed_or_cancelled_session_never_transmits() {
    let setup = KeycardIdentitySetup::new().unwrap();
    let (card, adapter) = channel(false);
    assert!(setup.write(adapter).is_err());
    assert!(card.instructions.lock().unwrap().is_empty());
    assert!(!setup.attempted());
    setup.cancel();
    assert!(setup.confirm().is_err());
}

#[test]
fn refused_channel_can_cancel_reentrantly_on_close() {
    struct CancelOnClose(Arc<KeycardIdentitySetup>);
    impl CardChannel for CancelOnClose {
        fn transmit(&self, _: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
            panic!("no transmission is permitted")
        }
        fn is_connected(&self) -> bool {
            true
        }
        fn set_timeout(&self, _: u32) -> Result<(), CardChannelError> {
            Ok(())
        }
        fn close(&self) {
            self.0.cancel();
        }
    }
    let setup = KeycardIdentitySetup::new().unwrap();
    let adapter = CardChannelAdapter::new(Box::new(CancelOnClose(setup.clone())));
    assert!(setup.write(adapter).is_err());
    assert!(setup.confirm().is_err());
}

#[test]
fn failed_preflight_does_not_mark_or_send_a_write() {
    let setup = KeycardIdentitySetup::new().unwrap();
    setup.confirm().unwrap();
    let (card, adapter) = channel(true);
    assert!(setup.write(adapter).is_err());
    assert!(!setup.attempted());
    assert_eq!(*card.instructions.lock().unwrap(), [0xa4]);
}

#[test]
fn write_is_single_use_even_if_readback_fails() {
    let setup = KeycardIdentitySetup::new().unwrap();
    assert_eq!(setup.certificate().len(), 98);
    setup.confirm().unwrap();
    let (card, adapter) = channel(false);
    assert!(setup.write(adapter).is_err());
    assert!(setup.attempted());
    assert_eq!(*card.instructions.lock().unwrap(), [0xa4, 0xa4, 0xe2, 0xa4]);
    let (again, adapter) = channel(false);
    assert!(setup.write(adapter).is_err());
    assert!(again.instructions.lock().unwrap().is_empty());
}

#[test]
fn cancellation_during_preflight_blocks_the_write() {
    struct CancelOnIdentitySelect {
        setup: Arc<KeycardIdentitySetup>,
        instructions: Mutex<Vec<u8>>,
        connected: AtomicBool,
    }
    impl CardChannel for Arc<CancelOnIdentitySelect> {
        fn transmit(&self, data: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
            let count = {
                let mut instructions = self.instructions.lock().unwrap();
                instructions.push(data[1]);
                instructions.len()
            };
            if count == 1 {
                return Ok(vec![0x69, 0x85]);
            }
            self.setup.cancel();
            Ok(vec![0x90, 0])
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
    let setup = KeycardIdentitySetup::new().unwrap();
    setup.confirm().unwrap();
    let card = Arc::new(CancelOnIdentitySelect {
        setup: setup.clone(),
        instructions: Mutex::new(Vec::new()),
        connected: AtomicBool::new(true),
    });
    let adapter = CardChannelAdapter::new(Box::new(card.clone()));
    assert!(setup.write(adapter).is_err());
    assert!(!setup.attempted());
    assert_eq!(*card.instructions.lock().unwrap(), [0xa4, 0xa4]);
}

#[test]
fn cancellation_during_write_discards_the_late_success_and_marks_it_unknown() {
    struct CancelDuringWrite {
        setup: Arc<KeycardIdentitySetup>,
        instructions: Mutex<Vec<u8>>,
        connected: AtomicBool,
    }
    impl CardChannel for Arc<CancelDuringWrite> {
        fn transmit(&self, data: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
            let count = {
                let mut instructions = self.instructions.lock().unwrap();
                instructions.push(data[1]);
                instructions.len()
            };
            match count {
                1 => Ok(vec![0x69, 0x85]),
                2 => Ok(vec![0x90, 0]),
                _ => {
                    self.setup.cancel();
                    Ok(vec![0x90, 0])
                }
            }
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
    let setup = KeycardIdentitySetup::new().unwrap();
    setup.confirm().unwrap();
    let card = Arc::new(CancelDuringWrite {
        setup: setup.clone(),
        instructions: Mutex::new(Vec::new()),
        connected: AtomicBool::new(true),
    });
    let adapter = CardChannelAdapter::new(Box::new(card.clone()));
    assert!(setup.write(adapter).is_err());
    assert!(setup.attempted());
    assert_eq!(*card.instructions.lock().unwrap(), [0xa4, 0xa4, 0xe2]);
}
