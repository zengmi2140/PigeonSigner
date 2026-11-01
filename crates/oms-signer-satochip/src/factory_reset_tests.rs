use crate::{FactoryResetError, FactoryResetOutcome, FactoryResetSession, FactoryResetStep};
use oms_signer_api::{CardChannel, ChannelError};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Barrier, Mutex};
use std::time::Duration;

fn vectors() -> serde_json::Value {
    serde_json::from_str(include_str!(
        "../../../test-vectors/satochip/factory-reset.json"
    ))
    .unwrap()
}
fn hex(text: &str) -> Vec<u8> {
    (0..text.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&text[i..i + 2], 16).unwrap())
        .collect()
}

struct Channel {
    replies: Mutex<VecDeque<Vec<u8>>>,
    commands: Mutex<Vec<Vec<u8>>>,
    closed: AtomicUsize,
    block: Option<(Arc<Barrier>, Arc<Barrier>)>,
}
impl Channel {
    fn new(replies: Vec<Vec<u8>>) -> Arc<Self> {
        Arc::new(Self {
            replies: Mutex::new(replies.into()),
            commands: Mutex::new(vec![]),
            closed: AtomicUsize::new(0),
            block: None,
        })
    }
    fn status(name: &str) -> Arc<Self> {
        let mut status = hex(vectors()["states"][name].as_str().unwrap());
        status.extend_from_slice(&[0x90, 0]);
        Self::new(vec![vec![0x90, 0], status])
    }
    fn round(response: &[u8]) -> Arc<Self> {
        Self::new(vec![vec![0x90, 0], response.to_vec()])
    }
}
impl CardChannel for Channel {
    fn transmit(&self, command: &[u8]) -> Result<Vec<u8>, ChannelError> {
        self.commands.lock().unwrap().push(command.to_vec());
        if command == hex(vectors()["reset_hex"].as_str().unwrap())
            && let Some((entered, release)) = &self.block
        {
            entered.wait();
            release.wait();
        }
        self.replies
            .lock()
            .unwrap()
            .pop_front()
            .ok_or(ChannelError::Timeout)
    }
    fn is_connected(&self) -> bool {
        self.closed.load(Ordering::SeqCst) == 0
    }
    fn set_timeout(&self, _: Duration) -> Result<(), ChannelError> {
        Ok(())
    }
    fn close(&self) {
        self.closed.fetch_add(1, Ordering::SeqCst);
    }
}
fn ready() -> FactoryResetSession {
    let session = FactoryResetSession::new();
    assert_eq!(
        session.inspect(Channel::status("seeded")),
        Ok(FactoryResetStep::AwaitingConfirmation)
    );
    session.confirm(true).unwrap();
    session
}

#[test]
fn factory_reset_replays_five_rounds_and_checks_blank_on_a_separate_tap() {
    let session = ready();
    for (i, response) in vectors()["round_responses"]
        .as_array()
        .unwrap()
        .iter()
        .enumerate()
    {
        let channel = Channel::round(&hex(response.as_str().unwrap()));
        let result = session.reset_tap(channel.clone());
        assert_eq!(
            result,
            Ok(if i == 4 {
                FactoryResetStep::AwaitingVerification
            } else {
                FactoryResetStep::AwaitingReset
            })
        );
        assert_eq!(session.completed_rounds().unwrap(), i as u8 + 1);
        assert_eq!(
            *channel.commands.lock().unwrap(),
            vec![
                hex(vectors()["select_hex"].as_str().unwrap()),
                hex(vectors()["reset_hex"].as_str().unwrap())
            ]
        );
        assert_eq!(channel.closed.load(Ordering::SeqCst), 1);
    }
    assert_eq!(session.outcome(), FactoryResetOutcome::ResetReported);
    assert_eq!(
        session.reset_tap(Channel::round(&[0xff, 0])),
        Err(FactoryResetError::NotReady)
    );
    assert_eq!(
        session.verify(Channel::status("blank")),
        Ok(FactoryResetStep::Completed)
    );
    assert_eq!(session.outcome(), FactoryResetOutcome::VerifiedBlank);
}

#[test]
fn factory_reset_needs_inspection_and_explicit_confirmation() {
    let session = FactoryResetSession::new();
    assert_eq!(session.confirm(true), Err(FactoryResetError::NotReady));
    let no_write = Channel::round(&[0xff, 4]);
    assert_eq!(
        session.reset_tap(no_write.clone()),
        Err(FactoryResetError::NotReady)
    );
    assert!(no_write.commands.lock().unwrap().is_empty());
    assert_eq!(no_write.closed.load(Ordering::SeqCst), 1);
    session.inspect(Channel::status("locked")).unwrap();
    assert_eq!(session.confirm(false), Err(FactoryResetError::Declined));
    assert_eq!(session.progress().unwrap(), FactoryResetStep::Ended);
    assert_eq!(session.outcome(), FactoryResetOutcome::NotSent);
}

#[test]
fn factory_reset_rejects_bad_progress_and_only_allows_read_only_resolution() {
    for response in vectors()["reject_responses"].as_array().unwrap() {
        let session = ready();
        assert!(
            session
                .reset_tap(Channel::round(&hex(response.as_str().unwrap())))
                .is_err()
        );
        assert_eq!(
            session.progress().unwrap(),
            FactoryResetStep::AwaitingVerification
        );
        assert_eq!(session.outcome(), FactoryResetOutcome::ResultUnknown);
        let retry = Channel::round(&[0xff, 4]);
        assert_eq!(
            session.reset_tap(retry.clone()),
            Err(FactoryResetError::NotReady)
        );
        assert!(retry.commands.lock().unwrap().is_empty());
        assert_eq!(
            session.verify(Channel::status("seeded")),
            Ok(FactoryResetStep::NotBlank)
        );
        assert_eq!(
            session.verify(Channel::status("blank")),
            Ok(FactoryResetStep::Completed)
        );
    }
}

#[test]
fn factory_reset_preflight_checks_profile_and_does_not_reset_blank_cards() {
    for name in ["two_factor", "unsupported"] {
        let channel = Channel::status(name);
        assert!(FactoryResetSession::new().inspect(channel.clone()).is_err());
        assert_eq!(channel.commands.lock().unwrap().len(), 2);
        assert_eq!(channel.closed.load(Ordering::SeqCst), 1);
    }
    let session = FactoryResetSession::new();
    assert_eq!(
        session.inspect(Channel::status("blank")),
        Ok(FactoryResetStep::AlreadyBlank)
    );
    assert_eq!(session.confirm(true), Err(FactoryResetError::NotReady));
    assert_eq!(session.outcome(), FactoryResetOutcome::NotSent);
    let unavailable = Channel::new(vec![vec![0x6a, 0x82]]);
    assert!(
        FactoryResetSession::new()
            .inspect(unavailable.clone())
            .is_err()
    );
    assert_eq!(unavailable.commands.lock().unwrap().len(), 1);
}

#[test]
fn factory_reset_cancel_closes_in_flight_and_discards_the_late_reply() {
    let session = Arc::new(ready());
    let entered = Arc::new(Barrier::new(2));
    let release = Arc::new(Barrier::new(2));
    let channel = Arc::new(Channel {
        replies: Mutex::new(vec![vec![0x90, 0], vec![0xff, 4]].into()),
        commands: Mutex::new(vec![]),
        closed: AtomicUsize::new(0),
        block: Some((entered.clone(), release.clone())),
    });
    let worker = {
        let session = session.clone();
        let channel = channel.clone();
        std::thread::spawn(move || session.reset_tap(channel))
    };
    entered.wait();
    let duplicate = Channel::round(&[0xff, 4]);
    assert_eq!(
        session.reset_tap(duplicate.clone()),
        Err(FactoryResetError::Busy)
    );
    assert!(duplicate.commands.lock().unwrap().is_empty());
    session.cancel();
    assert_eq!(channel.closed.load(Ordering::SeqCst), 1);
    assert_eq!(session.outcome(), FactoryResetOutcome::ResultUnknown);
    assert_eq!(session.progress().unwrap(), FactoryResetStep::Ended);
    release.wait();
    assert_eq!(worker.join().unwrap(), Err(FactoryResetError::Ended));
    assert_eq!(channel.closed.load(Ordering::SeqCst), 1);
    assert_eq!(session.progress().unwrap(), FactoryResetStep::Ended);
}
