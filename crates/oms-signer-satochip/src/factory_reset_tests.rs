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
        if (command == hex(vectors()["reset_hex"].as_str().unwrap())
            || command.get(1) == Some(&0x82))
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
fn auto_reset_identifies_a_v012_profile_in_the_first_inspect_tap() {
    let session = FactoryResetSession::new_auto();
    assert_eq!(session.profile(), None);
    let status = hex(vectors()["states"]["seeded"].as_str().unwrap());
    let mut seeded = status.clone();
    seeded.extend_from_slice(&[0x90, 0]);
    let channel = Channel::new(vec![vec![0x90, 0], seeded.clone(), vec![0x90, 0], seeded]);
    assert_eq!(
        session.inspect(channel.clone()),
        Ok(FactoryResetStep::AwaitingConfirmation)
    );
    assert_eq!(session.profile(), Some(crate::CardProfile::V0_12));
    let commands = channel.commands.lock().unwrap();
    assert_eq!(commands.len(), 4);
    assert_eq!(commands[1][..2], [0xB0, 0x3C]);
    assert_eq!(commands[3][..2], [0xB0, 0x3C]);
    assert_eq!(channel.closed.load(Ordering::SeqCst), 1);
}

#[test]
fn auto_reset_reads_a_v016_profile_on_the_same_inspect_tap() {
    let session = FactoryResetSession::new_auto();
    assert_eq!(session.profile(), None);
    let vectors = v016_vectors();
    let blank = vectors["states"]["blank"].as_str().unwrap();
    let channel = Channel::new(vec![v016_response(blank), v016_response(blank)]);
    assert_eq!(
        session.inspect(channel.clone()),
        Ok(FactoryResetStep::AlreadyBlank)
    );
    assert_eq!(session.profile(), Some(crate::CardProfile::V0_16));
    assert_eq!(channel.commands.lock().unwrap().len(), 2);
    assert_eq!(channel.closed.load(Ordering::SeqCst), 1);
}

#[test]
fn auto_reset_rejects_an_unknown_profile_without_setting_one() {
    let session = FactoryResetSession::new_auto();
    let channel = Channel::new(vec![vec![0x6a, 0x82]]);
    assert_eq!(
        session.inspect(channel.clone()),
        Err(FactoryResetError::AppletUnavailable)
    );
    assert_eq!(session.profile(), None);
    assert_eq!(channel.closed.load(Ordering::SeqCst), 1);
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

fn v016_vectors() -> serde_json::Value {
    serde_json::from_str(include_str!(
        "../../../test-vectors/satochip/v0.16/factory-reset.json"
    ))
    .unwrap()
}
fn v016_signer() -> serde_json::Value {
    serde_json::from_str(include_str!(
        "../../../test-vectors/satochip/v0.16/signer-vectors.json"
    ))
    .unwrap()
}
fn v016_random(tap: &str, request: &str) -> crate::tests::FixedRandom {
    use sha2::{Digest, Sha256};
    let mut scalar = Sha256::digest(format!(
        "PigeonSigner/test-vector/satochip-v0.16/key/{tap}-client-ephemeral"
    ))
    .to_vec();
    for byte in scalar.iter_mut().rev() {
        let (value, carry) = byte.overflowing_add(1);
        *byte = value;
        if !carry {
            break;
        }
    }
    let request = hex(request);
    crate::tests::FixedRandom::new(vec![scalar, request[5..17].to_vec()])
}
fn v016_response(value: &str) -> Vec<u8> {
    let mut data = hex(value);
    data.extend_from_slice(&[0x90, 0]);
    data
}
fn v016_inspect(session: &FactoryResetSession, identity: &str) -> Arc<Channel> {
    let vectors = v016_vectors();
    let signer = v016_signer();
    let channel = Channel::new(vec![
        v016_response(vectors["states"]["seeded"].as_str().unwrap()),
        v016_response(
            signer["channels"]["first_tap"]["response_hex"]
                .as_str()
                .unwrap(),
        ),
        v016_response(vectors["identify_tap"][identity].as_str().unwrap()),
    ]);
    let mut random = v016_random(
        "first-tap",
        vectors["identify_tap"]["export_authentikey_request_counter_1"]
            .as_str()
            .unwrap(),
    );
    session
        .inspect_with_random(channel.clone(), &mut random)
        .unwrap();
    channel
}

#[test]
fn v016_external_reset_vector_completes_on_same_tap() {
    let vectors = v016_vectors();
    let signer = v016_signer();
    let session = FactoryResetSession::new_for_profile(crate::CardProfile::V0_16);
    let first = v016_inspect(&session, "export_authentikey_response_counter_2");
    assert_eq!(
        session.progress().unwrap(),
        FactoryResetStep::AwaitingConfirmation
    );
    assert_eq!(
        first.commands.lock().unwrap()[2],
        hex(
            vectors["identify_tap"]["export_authentikey_request_counter_1"]
                .as_str()
                .unwrap()
        )
    );
    session.confirm(true).unwrap();
    let channel = Channel::new(vec![
        v016_response(vectors["states"]["seeded"].as_str().unwrap()),
        v016_response(
            signer["channels"]["second_tap"]["response_hex"]
                .as_str()
                .unwrap(),
        ),
        hex(vectors["reset_tap"]["reset_response_hex"].as_str().unwrap()),
        hex(vectors["reset_tap"]["readback_status_hex"]
            .as_str()
            .unwrap()),
    ]);
    let mut random = v016_random(
        "second-tap",
        vectors["reset_tap"]["reset_request_counter_1"]
            .as_str()
            .unwrap(),
    );
    assert_eq!(
        session.reset_tap_with_random(channel.clone(), &mut random),
        Ok(FactoryResetStep::Completed)
    );
    assert_eq!(
        channel.commands.lock().unwrap()[2],
        hex(vectors["reset_tap"]["reset_request_counter_1"]
            .as_str()
            .unwrap())
    );
    assert_eq!(
        channel.commands.lock().unwrap()[3],
        hex(vectors["get_status_hex"].as_str().unwrap())
    );
    assert_eq!(session.outcome(), FactoryResetOutcome::VerifiedBlank);
}

#[test]
fn v016_preflight_rejects_identity_and_two_factor_and_allows_locked_cards() {
    let vectors = v016_vectors();
    let signer = v016_signer();
    for name in ["blank", "two_factor"] {
        let session = FactoryResetSession::new_for_profile(crate::CardProfile::V0_16);
        let channel = Channel::new(vec![v016_response(
            vectors["states"][name].as_str().unwrap(),
        )]);
        let mut random = v016_random(
            "first-tap",
            vectors["identify_tap"]["export_authentikey_request_counter_1"]
                .as_str()
                .unwrap(),
        );
        let result = session.inspect_with_random(channel.clone(), &mut random);
        if name == "blank" {
            assert_eq!(result, Ok(FactoryResetStep::AlreadyBlank));
        } else {
            assert_eq!(result, Err(FactoryResetError::TwoFactorEnabled));
        }
        assert_eq!(channel.commands.lock().unwrap().len(), 1);
    }
    for name in ["locked", "puk_locked", "setup_unseeded"] {
        let session = FactoryResetSession::new_for_profile(crate::CardProfile::V0_16);
        let channel = Channel::new(vec![
            v016_response(vectors["states"][name].as_str().unwrap()),
            v016_response(
                signer["channels"]["first_tap"]["response_hex"]
                    .as_str()
                    .unwrap(),
            ),
            v016_response(
                vectors["identify_tap"]["export_authentikey_response_counter_2"]
                    .as_str()
                    .unwrap(),
            ),
        ]);
        let mut random = v016_random(
            "first-tap",
            vectors["identify_tap"]["export_authentikey_request_counter_1"]
                .as_str()
                .unwrap(),
        );
        assert_eq!(
            session.inspect_with_random(channel, &mut random),
            Ok(FactoryResetStep::AwaitingConfirmation)
        );
    }
    let session = FactoryResetSession::new_for_profile(crate::CardProfile::V0_16);
    let channel = Channel::new(vec![
        v016_response(vectors["states"]["seeded"].as_str().unwrap()),
        v016_response(
            signer["channels"]["first_tap"]["response_hex"]
                .as_str()
                .unwrap(),
        ),
        v016_response(
            vectors["identify_tap"]["foreign_export_authentikey_response_counter_2"]
                .as_str()
                .unwrap(),
        ),
    ]);
    let mut random = v016_random(
        "first-tap",
        vectors["identify_tap"]["export_authentikey_request_counter_1"]
            .as_str()
            .unwrap(),
    );
    assert!(
        session
            .inspect_with_random(channel.clone(), &mut random)
            .is_err()
    );
    assert_eq!(session.outcome(), FactoryResetOutcome::NotSent);
    assert_eq!(channel.commands.lock().unwrap().len(), 3);
    assert_eq!(session.confirm(true), Err(FactoryResetError::NotReady));
}

#[test]
fn v016_rejects_failed_reset_and_readback_without_resending() {
    let vectors = v016_vectors();
    let signer = v016_signer();
    for (reset, readback, expected_step) in [
        (
            vec![0, 0x90, 0],
            None,
            FactoryResetStep::AwaitingVerification,
        ),
        (
            vec![0x6a, 0x86],
            None,
            FactoryResetStep::AwaitingVerification,
        ),
        (
            vec![0x9c, 0x04],
            None,
            FactoryResetStep::AwaitingVerification,
        ),
        (vec![], None, FactoryResetStep::AwaitingVerification),
        (vec![0x90, 0], None, FactoryResetStep::AwaitingVerification),
        (vec![0x90, 0], Some("seeded"), FactoryResetStep::NotBlank),
        (
            vec![0x90, 0],
            Some("setup_unseeded"),
            FactoryResetStep::NotBlank,
        ),
        (
            vec![0x90, 0],
            Some("two_factor"),
            FactoryResetStep::AwaitingVerification,
        ),
    ] {
        let session = FactoryResetSession::new_for_profile(crate::CardProfile::V0_16);
        v016_inspect(&session, "export_authentikey_response_counter_2");
        session.confirm(true).unwrap();
        let mut replies = vec![
            v016_response(vectors["states"]["seeded"].as_str().unwrap()),
            v016_response(
                signer["channels"]["second_tap"]["response_hex"]
                    .as_str()
                    .unwrap(),
            ),
        ];
        if !reset.is_empty() {
            replies.push(reset);
        }
        if let Some(name) = readback {
            replies.push(v016_response(vectors["states"][name].as_str().unwrap()));
        }
        let channel = Channel::new(replies);
        let mut random = v016_random(
            "second-tap",
            vectors["reset_tap"]["reset_request_counter_1"]
                .as_str()
                .unwrap(),
        );
        let result = session.reset_tap_with_random(channel.clone(), &mut random);
        assert_eq!(session.progress().unwrap(), expected_step);
        if expected_step == FactoryResetStep::NotBlank {
            assert_eq!(result, Ok(expected_step));
        } else {
            assert!(result.is_err());
        }
        assert_ne!(session.outcome(), FactoryResetOutcome::VerifiedBlank);
        let retry = Channel::new(vec![]);
        assert_eq!(
            session.reset_tap(retry.clone()),
            Err(FactoryResetError::NotReady)
        );
        assert!(retry.commands.lock().unwrap().is_empty());
        let verify = Channel::new(vec![v016_response(
            vectors["states"]["blank"].as_str().unwrap(),
        )]);
        assert_eq!(
            session.verify(verify.clone()),
            Ok(FactoryResetStep::Completed)
        );
        assert_eq!(verify.commands.lock().unwrap().len(), 1);
    }
}

#[test]
fn v016_rejects_changed_handshake_before_reset_command() {
    let vectors = v016_vectors();
    let session = FactoryResetSession::new_for_profile(crate::CardProfile::V0_16);
    v016_inspect(&session, "export_authentikey_response_counter_2");
    session.confirm(true).unwrap();
    let facts: serde_json::Value = serde_json::from_str(include_str!(
        "../../../test-vectors/satochip/v0.16/protocol-facts.json"
    ))
    .unwrap();
    let foreign = facts["init_secure_channel"]["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|case| case["id"] == "foreign_authentikey_valid_shape")
        .unwrap();
    let handshake = v016_response(foreign["response_hex"].as_str().unwrap());
    let channel = Channel::new(vec![
        v016_response(vectors["states"]["seeded"].as_str().unwrap()),
        handshake,
    ]);
    let mut random = v016_random(
        "second-tap",
        vectors["reset_tap"]["reset_request_counter_1"]
            .as_str()
            .unwrap(),
    );
    assert!(
        session
            .reset_tap_with_random(channel.clone(), &mut random)
            .is_err()
    );
    assert_eq!(session.outcome(), FactoryResetOutcome::NotSent);
    assert_eq!(session.progress().unwrap(), FactoryResetStep::Ended);
    assert_eq!(channel.commands.lock().unwrap().len(), 2);
    assert_eq!(
        session.verify(Channel::new(vec![])),
        Err(FactoryResetError::NotReady)
    );
}

#[test]
fn v016_cancel_during_reset_discards_late_success() {
    let vectors = v016_vectors();
    let signer = v016_signer();
    let session = Arc::new(FactoryResetSession::new_for_profile(
        crate::CardProfile::V0_16,
    ));
    v016_inspect(&session, "export_authentikey_response_counter_2");
    session.confirm(true).unwrap();
    let entered = Arc::new(Barrier::new(2));
    let release = Arc::new(Barrier::new(2));
    let channel = Arc::new(Channel {
        replies: Mutex::new(
            vec![
                v016_response(vectors["states"]["seeded"].as_str().unwrap()),
                v016_response(
                    signer["channels"]["second_tap"]["response_hex"]
                        .as_str()
                        .unwrap(),
                ),
                vec![0x90, 0],
                hex(vectors["reset_tap"]["readback_status_hex"]
                    .as_str()
                    .unwrap()),
            ]
            .into(),
        ),
        commands: Mutex::new(vec![]),
        closed: AtomicUsize::new(0),
        block: Some((entered.clone(), release.clone())),
    });
    let mut random = v016_random(
        "second-tap",
        vectors["reset_tap"]["reset_request_counter_1"]
            .as_str()
            .unwrap(),
    );
    let worker = {
        let session = session.clone();
        let channel = channel.clone();
        std::thread::spawn(move || session.reset_tap_with_random(channel, &mut random))
    };
    entered.wait();
    session.cancel();
    assert_eq!(session.outcome(), FactoryResetOutcome::ResultUnknown);
    release.wait();
    assert_eq!(worker.join().unwrap(), Err(FactoryResetError::Ended));
    assert_eq!(session.progress().unwrap(), FactoryResetStep::Ended);
    assert_eq!(channel.commands.lock().unwrap().len(), 3);
    assert_eq!(channel.closed.load(Ordering::SeqCst), 1);
}
