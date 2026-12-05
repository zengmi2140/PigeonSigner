use crate::{
    CardChannel, CardChannelAdapter, CardChannelError, CardResetError, CardResetOutcome,
    CardResetSession, CardResetStep,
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
fn channel(replies: Vec<Vec<u8>>) -> (Arc<CardChannelAdapter>, Arc<Mutex<Calls>>) {
    let calls = Arc::new(Mutex::new(Calls::default()));
    (
        CardChannelAdapter::new(Box::new(Channel {
            calls: calls.clone(),
            replies: Mutex::new(replies.into()),
        })),
        calls,
    )
}
fn inspect(session: &CardResetSession) {
    let (channel, _) = channel(vec![
        vec![0x90, 0],
        vec![0, 12, 0, 5, 5, 1, 1, 1, 0, 1, 1, 1, 0x90, 0],
    ]);
    assert_eq!(
        session.inspect(channel, vec![1, 2, 3, 4]).unwrap().step,
        CardResetStep::AwaitingConfirmation
    );
}

#[test]
fn reset_ffi_rejects_missing_and_changed_target_before_any_apdu() {
    for id in [vec![], vec![0; 33]] {
        let session = CardResetSession::new_for_model(crate::CardModel::SatochipV0_12).unwrap();
        let (channel, calls) = channel(vec![]);
        assert_eq!(
            session.inspect(channel, id),
            Err(CardResetError::TargetUnavailable)
        );
        assert!(calls.lock().unwrap().commands.is_empty());
        assert_eq!(calls.lock().unwrap().closes, 1);
    }
    let session = CardResetSession::new_for_model(crate::CardModel::SatochipV0_12).unwrap();
    inspect(&session);
    session.confirm(true).unwrap();
    let (channel, calls) = channel(vec![]);
    assert_eq!(
        session.reset_tap(channel, vec![4, 3, 2, 1]),
        Err(CardResetError::TargetChanged)
    );
    assert!(calls.lock().unwrap().commands.is_empty());
    assert_eq!(session.progress().unwrap().step, CardResetStep::Ended);
}

#[test]
fn reset_ffi_confirmation_and_final_readback_follow_the_backend() {
    let session = CardResetSession::new_for_model(crate::CardModel::SatochipV0_12).unwrap();
    inspect(&session);
    session.confirm(true).unwrap();
    for remaining in (0..5).rev() {
        let (channel, calls) = channel(vec![vec![0x90, 0], vec![0xff, remaining]]);
        let progress = session.reset_tap(channel, vec![1, 2, 3, 4]).unwrap();
        assert_eq!(progress.completed_rounds, 5 - remaining);
        assert_eq!(calls.lock().unwrap().closes, 1);
    }
    assert_eq!(
        session.progress().unwrap().outcome,
        CardResetOutcome::ResetReported
    );
    let (channel, _) = channel(vec![
        vec![0x90, 0],
        vec![0, 12, 0, 5, 0, 0, 0, 0, 0, 0, 0, 1, 0x90, 0],
    ]);
    let result = session.verify(channel, vec![1, 2, 3, 4]).unwrap();
    assert_eq!(result.step, CardResetStep::Completed);
    assert_eq!(result.outcome, CardResetOutcome::VerifiedBlank);
    session.cancel();
    assert_eq!(session.progress().unwrap().step, CardResetStep::Ended);
    assert_eq!(session.outcome(), CardResetOutcome::VerifiedBlank);
}

#[test]
fn interrupt_revokes_remaining_rounds_and_preserves_same_target_readback() {
    let session = CardResetSession::new_for_model(crate::CardModel::SatochipV0_12).unwrap();
    let target = vec![1, 2, 3, 4];
    inspect(&session);
    session.confirm(true).unwrap();
    let (first, _) = channel(vec![vec![0x90, 0], vec![0xff, 4]]);
    assert_eq!(
        session.reset_tap(first, target.clone()).unwrap().outcome,
        CardResetOutcome::CountdownStarted
    );
    session.interrupt();
    session.interrupt();
    let (repeated, calls) = channel(vec![]);
    assert_eq!(
        session.reset_tap(repeated, target.clone()),
        Err(CardResetError::Ended)
    );
    assert_eq!(session.confirm(true), Err(CardResetError::Ended));
    assert!(calls.lock().unwrap().commands.is_empty());
    let (readback, calls) = channel(vec![
        vec![0x90, 0],
        vec![0, 12, 0, 5, 5, 1, 1, 1, 0, 1, 1, 1, 0x90, 0],
    ]);
    assert_eq!(
        session.verify(readback, target).unwrap().step,
        CardResetStep::NotBlank
    );
    assert_eq!(
        calls
            .lock()
            .unwrap()
            .commands
            .iter()
            .map(|apdu| apdu[1])
            .collect::<Vec<_>>(),
        [0xa4, 0x3c]
    );
}

#[test]
fn reset_ffi_decline_and_transport_failure_never_rearm_reset() {
    let session = CardResetSession::new_for_model(crate::CardModel::SatochipV0_12).unwrap();
    inspect(&session);
    assert_eq!(session.confirm(false), Err(CardResetError::Declined));
    assert_eq!(session.outcome(), CardResetOutcome::NotSent);
    let session = CardResetSession::new_for_model(crate::CardModel::SatochipV0_12).unwrap();
    inspect(&session);
    session.confirm(true).unwrap();
    let (channel, _) = channel(vec![vec![0x90, 0]]);
    assert_eq!(
        session.reset_tap(channel, vec![1, 2, 3, 4]),
        Err(CardResetError::ChannelFailed)
    );
    assert_eq!(
        session.progress().unwrap().step,
        CardResetStep::AwaitingVerification
    );
    assert_eq!(session.outcome(), CardResetOutcome::ResultUnknown);
}

#[test]
fn reset_ffi_auto_identifies_the_profile_on_the_inspect_tap() {
    let session = CardResetSession::new_auto();
    let progress = session.progress().unwrap();
    assert_eq!(progress.model, None);
    assert_eq!(progress.total_steps, 0);
    assert_eq!(progress.step, CardResetStep::AwaitingInspection);
    let (channel, calls) = channel(vec![
        vec![0x90, 0],
        vec![0, 12, 0, 5, 5, 1, 1, 1, 0, 1, 1, 1, 0x90, 0],
        vec![0x90, 0],
        vec![0, 12, 0, 5, 5, 1, 1, 1, 0, 1, 1, 1, 0x90, 0],
    ]);
    let progress = session.inspect(channel, vec![1, 2, 3, 4]).unwrap();
    assert_eq!(progress.model, Some(crate::CardModel::SatochipV0_12));
    assert_eq!(progress.total_steps, 5);
    assert_eq!(progress.step, CardResetStep::AwaitingConfirmation);
    assert_eq!(calls.lock().unwrap().commands.len(), 4);
    assert_eq!(calls.lock().unwrap().closes, 1);
}

#[test]
fn reset_ffi_auto_reads_v016_without_an_extra_tap() {
    let session = CardResetSession::new_auto();
    let status = vec![
        0, 16, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0x90, 0,
    ];
    let (channel, calls) = channel(vec![status.clone(), status]);
    let progress = session.inspect(channel, vec![1]).unwrap();
    assert_eq!(progress.model, Some(crate::CardModel::SatochipV0_16));
    assert_eq!(progress.total_steps, 1);
    assert_eq!(progress.step, CardResetStep::AlreadyBlank);
    assert_eq!(calls.lock().unwrap().commands.len(), 2);
    assert_eq!(calls.lock().unwrap().closes, 1);
}

#[test]
fn reset_profile_progress_and_target_guard_apply_to_v016() {
    let session = CardResetSession::new_for_model(crate::CardModel::SatochipV0_16).unwrap();
    let progress = session.progress().unwrap();
    assert_eq!(progress.model, Some(crate::CardModel::SatochipV0_16));
    assert_eq!(progress.total_steps, 1);
    let satochip_012 = CardResetSession::new_for_model(crate::CardModel::SatochipV0_12).unwrap();
    assert_eq!(satochip_012.progress().unwrap().total_steps, 5);
    let (first_channel, calls) = channel(vec![vec![
        0, 16, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0x90, 0,
    ]]);
    assert_eq!(
        session.inspect(first_channel, vec![1]).unwrap().step,
        CardResetStep::AlreadyBlank
    );
    let (channel, _) = channel(vec![]);
    assert_eq!(
        session.reset_tap(channel, vec![2]),
        Err(CardResetError::TargetChanged)
    );
    assert_eq!(calls.lock().unwrap().commands.len(), 1);
}

fn keycard_select_response(name: &str) -> Vec<u8> {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/keycard/select-vectors.json"
    ))
    .expect("select vectors");
    unhex(
        values["responses"][name]["response"]
            .as_str()
            .expect("response"),
    )
}

/// The IdentApplet answers SELECT with the same 98-byte certificate.
fn keycard_ident_response(select: &[u8]) -> Vec<u8> {
    let mut response = select[select.len() - 2 - 98..select.len() - 2].to_vec();
    response.extend_from_slice(&[0x90, 0]);
    response
}

fn keycard_identity(select: &[u8]) -> Vec<u8> {
    let cert = &select[select.len() - 2 - 98..select.len() - 2];
    cert[..33].to_vec()
}

#[test]
fn keycard_reset_requires_bound_identity_constructor() {
    assert!(matches!(
        CardResetSession::new_for_model(crate::CardModel::Keycard4),
        Err(CardResetError::UnsupportedVersion)
    ));
}

#[test]
fn keycard_reset_dispatch_reports_its_own_profile() {
    let select = keycard_select_response("initialized_applet_4_0");
    let session = CardResetSession::new_for_keycard(keycard_identity(&select)).expect("keycard");
    let progress = session.progress().unwrap();
    assert_eq!(progress.model, Some(crate::CardModel::Keycard4));
    assert_eq!(progress.total_steps, 1);
    assert_eq!(progress.completed_rounds, 0);
    assert_eq!(progress.step, CardResetStep::AwaitingInspection);
    assert_eq!(progress.outcome, CardResetOutcome::NotSent);
}

#[test]
fn keycard_inspect_without_identity_is_refused_before_any_write() {
    let select = keycard_select_response("initialized_applet_4_0");
    let session = CardResetSession::new_for_keycard(keycard_identity(&select)).expect("keycard");
    let (channel, calls) = channel(vec![vec![0x69, 0x85], vec![0x90, 0]]);
    assert_eq!(
        session.inspect(channel, vec![1, 2, 3, 4]),
        Err(CardResetError::NoIdentity)
    );
    assert!(
        calls
            .lock()
            .unwrap()
            .commands
            .iter()
            .all(|command| command.get(1) != Some(&0xFD))
    );
    assert_eq!(calls.lock().unwrap().closes, 1);
}

#[test]
fn keycard_inspect_reads_the_configured_state_and_keeps_the_target() {
    let select = keycard_select_response("initialized_applet_4_0");
    let session = CardResetSession::new_for_keycard(keycard_identity(&select)).expect("keycard");
    let select = keycard_select_response("initialized_applet_4_0");
    let (first, first_calls) = channel(vec![select.clone(), keycard_ident_response(&select)]);
    let progress = session.inspect(first, vec![1, 2, 3, 4]).unwrap();
    assert_eq!(progress.step, CardResetStep::AwaitingConfirmation);
    assert_eq!(first_calls.lock().unwrap().commands.len(), 2);
    assert_eq!(
        session.confirm(true).unwrap().step,
        CardResetStep::AwaitingReset
    );
    let (second, second_calls) = channel(vec![]);
    assert_eq!(
        session.reset_tap(second, vec![9, 9]),
        Err(CardResetError::TargetChanged)
    );
    assert!(second_calls.lock().unwrap().commands.is_empty());
    assert_eq!(session.outcome(), CardResetOutcome::NotSent);
}

fn unhex(text: &str) -> Vec<u8> {
    assert!(text.len().is_multiple_of(2), "even hex length");
    (0..text.len() / 2)
        .map(|index| u8::from_str_radix(&text[index * 2..index * 2 + 2], 16).expect("hex"))
        .collect()
}
