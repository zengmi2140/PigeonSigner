use crate::{
    CardChannel, CardChannelError, CardResetError, identify_keycard, verify_keycard_reset,
};
use std::collections::VecDeque;
use std::sync::{Arc, Mutex};

#[derive(Default)]
struct Calls {
    commands: Vec<Vec<u8>>,
    closes: u32,
}
struct Channel {
    calls: Arc<Mutex<Calls>>,
    replies: Mutex<VecDeque<Vec<u8>>>,
}
impl CardChannel for Channel {
    fn transmit(&self, apdu: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        self.calls.lock().unwrap().commands.push(apdu);
        self.replies
            .lock()
            .unwrap()
            .pop_front()
            .ok_or(CardChannelError::Timeout)
    }
    fn is_connected(&self) -> bool {
        self.calls.lock().unwrap().closes == 0
    }
    fn set_timeout(&self, _: u32) -> Result<(), CardChannelError> {
        Ok(())
    }
    fn close(&self) {
        self.calls.lock().unwrap().closes += 1;
    }
}
fn channel(replies: Vec<Vec<u8>>) -> (Arc<crate::CardChannelAdapter>, Arc<Mutex<Calls>>) {
    let calls = Arc::new(Mutex::new(Calls::default()));
    (
        crate::CardChannelAdapter::new(Box::new(Channel {
            calls: calls.clone(),
            replies: Mutex::new(replies.into()),
        })),
        calls,
    )
}

fn select_response() -> Vec<u8> {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/keycard/select-vectors.json"
    ))
    .expect("select vectors");
    unhex(
        values["responses"]["initialized_applet_4_0"]["response"]
            .as_str()
            .expect("response"),
    )
}

fn ident_response(select: &[u8]) -> Vec<u8> {
    let mut response = select[select.len() - 2 - 98..select.len() - 2].to_vec();
    response.extend_from_slice(&[0x90, 0]);
    response
}

#[test]
fn identification_reports_state_without_a_secure_channel() {
    let select = select_response();
    let (channel, calls) = channel(vec![select.clone(), ident_response(&select)]);
    let state = identify_keycard(channel).expect("identified");
    assert!(state.has_identity);
    assert!(state.pin_set);
    assert!(state.has_wallet);
    assert!(state.factory_reset);
    assert_eq!(state.certificate.len(), 98);
    assert_eq!(state.identity_public_key.len(), 33);
    let calls = calls.lock().unwrap();
    assert_eq!(calls.commands.len(), 2);
    assert!(calls.commands.iter().all(|command| command[1] != 0x10));
    assert_eq!(calls.closes, 1);
}

#[test]
fn identification_reports_a_missing_identity_as_a_state() {
    let (channel, calls) = channel(vec![vec![0x69, 0x85], vec![0x90, 0]]);
    let state = identify_keycard(channel).expect("state");
    assert!(!state.has_identity);
    assert!(state.identity_public_key.is_empty());
    assert!(!state.pin_set);
    assert!(!state.has_wallet);
    assert_eq!(calls.lock().unwrap().commands.len(), 2);
}

#[test]
fn readback_rejects_another_identity_before_the_handshake() {
    let select = select_response();
    let (channel, calls) = channel(vec![select]);
    assert_eq!(
        verify_keycard_reset(channel, vec![0u8; 33]),
        Err(CardResetError::IdentityMismatch)
    );
    let calls = calls.lock().unwrap();
    assert_eq!(calls.commands.len(), 1);
    assert!(calls.commands.iter().all(|command| command[1] != 0x10));
}

#[test]
fn readback_rejects_a_malformed_identity_before_any_command() {
    let (channel, calls) = channel(vec![]);
    assert_eq!(
        verify_keycard_reset(channel, vec![0u8; 32]),
        Err(CardResetError::TargetUnavailable)
    );
    assert!(calls.lock().unwrap().commands.is_empty());
}

fn unhex(text: &str) -> Vec<u8> {
    assert!(text.len().is_multiple_of(2), "even hex length");
    (0..text.len() / 2)
        .map(|index| u8::from_str_radix(&text[index * 2..index * 2 + 2], 16).expect("hex"))
        .collect()
}
