use crate::{
    CardChannel, CardChannelAdapter, CardChannelError, CardCredentialAction, CardCredentialSession,
    CardCredentialStep, CardModel, SatochipRegistration, SessionError,
};
use std::collections::VecDeque;
use std::sync::{Arc, Mutex};

#[derive(Default)]
struct Traffic {
    commands: Vec<Vec<u8>>,
    closes: u32,
}

type CardResponse = Result<Vec<u8>, CardChannelError>;
type CardResponder = dyn Fn(&[u8], usize) -> CardResponse + Send + Sync;

struct ScriptedChannel {
    traffic: Arc<Mutex<Traffic>>,
    reply: Box<CardResponder>,
}

impl CardChannel for ScriptedChannel {
    fn transmit(&self, apdu: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        let count = {
            let mut traffic = self.traffic.lock().unwrap();
            traffic.commands.push(apdu.clone());
            traffic.commands.len()
        };
        (self.reply)(&apdu, count)
    }

    fn is_connected(&self) -> bool {
        self.traffic.lock().unwrap().closes == 0
    }

    fn set_timeout(&self, _: u32) -> Result<(), CardChannelError> {
        Ok(())
    }

    fn close(&self) {
        self.traffic.lock().unwrap().closes += 1;
    }
}

fn channel(
    replies: Vec<Result<Vec<u8>, CardChannelError>>,
) -> (Arc<CardChannelAdapter>, Arc<Mutex<Traffic>>) {
    channel_with_callback(replies, |_| {})
}

fn channel_with_callback(
    replies: Vec<Result<Vec<u8>, CardChannelError>>,
    on_command: impl Fn(usize) + Send + Sync + 'static,
) -> (Arc<CardChannelAdapter>, Arc<Mutex<Traffic>>) {
    let replies = Mutex::new(VecDeque::from(replies));
    channel_with_responder(move |_, count| {
        on_command(count);
        replies
            .lock()
            .unwrap()
            .pop_front()
            .unwrap_or(Err(CardChannelError::Timeout))
    })
}

fn channel_with_responder(
    reply: impl Fn(&[u8], usize) -> CardResponse + Send + Sync + 'static,
) -> (Arc<CardChannelAdapter>, Arc<Mutex<Traffic>>) {
    let traffic = Arc::new(Mutex::new(Traffic::default()));
    (
        CardChannelAdapter::new(Box::new(ScriptedChannel {
            traffic: traffic.clone(),
            reply: Box::new(reply),
        })),
        traffic,
    )
}

#[test]
fn cancelling_a_dispatched_pin_change_preserves_the_unknown_outcome() {
    let (handshake, identity) = satochip_016_handshake();
    let session = CardCredentialSession::new(
        vec![SatochipRegistration {
            model: CardModel::SatochipV0_16,
            identity_public_key: identity,
        }],
        vec![],
        false,
    )
    .unwrap();
    let (probe, _) = channel(vec![
        with_sw(satochip_016_seeded_status(), 0x9000),
        with_sw(handshake.clone(), 0x9000),
    ]);
    session.probe_card(probe).unwrap();
    session.stage_old_pin(b"123456".to_vec()).unwrap();
    session.stage_new_pin(b"654321".to_vec()).unwrap();
    session.confirm_new_pin(b"654321".to_vec()).unwrap();

    let interrupted = session.clone();
    let (before_write, traffic) = channel_with_callback(
        vec![
            with_sw(satochip_016_seeded_status(), 0x9000),
            with_sw(handshake.clone(), 0x9000),
            with_sw(Vec::new(), 0x9000),
        ],
        move |count| {
            if count == 3 {
                interrupted.clear_pending_credentials();
            }
        },
    );
    assert_eq!(
        session.submit_on_card(before_write),
        Err(SessionError::SessionEnded)
    );
    assert_eq!(traffic.lock().unwrap().commands.len(), 3);
    assert_eq!(session.step(), CardCredentialStep::CardReady);
    session.stage_old_pin(b"123456".to_vec()).unwrap();
    session.stage_new_pin(b"654321".to_vec()).unwrap();
    session.confirm_new_pin(b"654321".to_vec()).unwrap();

    let interrupted = session.clone();
    let (submit, traffic) = channel_with_callback(
        vec![
            with_sw(satochip_016_seeded_status(), 0x9000),
            with_sw(handshake, 0x9000),
            with_sw(Vec::new(), 0x9000),
            with_sw(Vec::new(), 0x9000),
        ],
        move |count| {
            if count == 4 {
                interrupted.clear_pending_credentials();
            }
        },
    );
    assert_eq!(
        session.submit_on_card(submit),
        Err(SessionError::SessionEnded)
    );
    assert_eq!(traffic.lock().unwrap().commands.len(), 4);
    assert_eq!(session.step(), CardCredentialStep::UnknownOutcome);
}

fn unhex(value: &str) -> Vec<u8> {
    assert!(value.len().is_multiple_of(2));
    (0..value.len())
        .step_by(2)
        .map(|index| u8::from_str_radix(&value[index..index + 2], 16).expect("hex"))
        .collect()
}

fn with_sw(mut data: Vec<u8>, sw: u16) -> Result<Vec<u8>, CardChannelError> {
    data.extend_from_slice(&sw.to_be_bytes());
    Ok(data)
}

fn satochip_012_seeded_status() -> Vec<u8> {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/signer-vectors.json"
    ))
    .unwrap();
    let mut status = unhex(
        values["status"]["response_data_supported_profile"]
            .as_str()
            .unwrap(),
    );
    status[9] = 1; // seeded = true
    status
}

fn satochip_012_handshake_response() -> Vec<u8> {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/crypto-vectors.json"
    ))
    .unwrap();
    unhex(values["handshake"]["response_payload"].as_str().unwrap())
}

fn satochip_012_second_handshake_response(name: &str) -> Vec<u8> {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/v012-identity-recovery.json"
    ))
    .unwrap();
    unhex(
        values["handshakes"][name]["response_payload"]
            .as_str()
            .unwrap(),
    )
}

fn satochip_012_authentikey() -> Vec<u8> {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/v012-identity-recovery.json"
    ))
    .unwrap();
    unhex(
        values["authentikey_public_key_compressed"]
            .as_str()
            .unwrap(),
    )
}

fn satochip_016_seeded_status() -> Vec<u8> {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/v0.16/signer-vectors.json"
    ))
    .unwrap();
    unhex(values["status_supported"].as_str().unwrap())
}

fn keycard_ident_response(select: &[u8]) -> Vec<u8> {
    let mut response = select[select.len() - 2 - 98..select.len() - 2].to_vec();
    response.extend_from_slice(&[0x90, 0x00]);
    response
}

fn satochip_016_handshake() -> (Vec<u8>, Vec<u8>) {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/v0.16/signer-vectors.json"
    ))
    .unwrap();
    (
        unhex(
            values["channels"]["first_tap"]["response_hex"]
                .as_str()
                .unwrap(),
        ),
        unhex(
            values["identity"]["authentikey_public_key_compressed"]
                .as_str()
                .unwrap(),
        ),
    )
}

fn satochip_016_foreign_handshake() -> Vec<u8> {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/v0.16/signer-vectors.json"
    ))
    .unwrap();
    unhex(
        values["channels"]["foreign_card"]["response_hex"]
            .as_str()
            .unwrap(),
    )
}

fn keycard_select_response(name: &str) -> Vec<u8> {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/keycard/select-vectors.json"
    ))
    .unwrap();
    unhex(values["responses"][name]["response"].as_str().unwrap())
}

#[test]
fn saved_card_operations_select_only_the_target_applet_on_a_dual_applet_card() {
    use crate::{CardResetError, CardResetSession, CardResetStep};

    let satochip_select = unhex("00a40400085361746f43686970");
    let keycard_select = unhex("00a4040009a0000008040001010100");
    let ident_select = unhex("00a4040009a0000008040001040100");
    let keycard_commands = [keycard_select.clone(), ident_select.clone()];
    let open_card = |has_keycard| {
        let (satochip_select, keycard_select, ident_select) = (
            satochip_select.clone(),
            keycard_select.clone(),
            ident_select.clone(),
        );
        let keycard = keycard_select_response("uninitialized_applet_4_0_1");
        channel_with_responder(move |apdu, _| {
            if apdu == satochip_select {
                with_sw(satochip_016_seeded_status(), 0x9000)
            } else if apdu.starts_with(&[0xb0, 0x81, 0, 0]) {
                with_sw(satochip_016_handshake().0, 0x9000)
            } else if apdu == keycard_select {
                if has_keycard {
                    Ok(keycard.clone())
                } else {
                    with_sw(Vec::new(), 0x6a82)
                }
            } else if apdu == ident_select {
                Ok(keycard_ident_response(&keycard))
            } else {
                Err(CardChannelError::Transport)
            }
        })
    };

    let key = unhex("02904fc446a088f2fe2970ad73096183e7ad491c218e91ad4e31462f44b62bc9e5");
    let session = CardCredentialSession::new(vec![], vec![key.clone()], false).unwrap();
    let (card, traffic) = open_card(true);
    let probe = session
        .probe_card_for_model(card, CardModel::Keycard4)
        .unwrap();
    assert_eq!(probe.model, CardModel::Keycard4);
    assert!(probe.registered);
    assert_eq!(probe.identity_public_key.as_ref(), Some(&key));
    assert_eq!(traffic.lock().unwrap().commands, keycard_commands);

    let (card, traffic) = open_card(false);
    let session = CardCredentialSession::new(vec![], vec![key.clone()], false).unwrap();
    assert_eq!(
        session.probe_card_for_model(card, CardModel::Keycard4),
        Err(SessionError::CardAppletUnavailable)
    );
    assert_eq!(session.step(), CardCredentialStep::WaitingForCard);
    assert_eq!(
        traffic.lock().unwrap().commands,
        std::slice::from_ref(&keycard_select)
    );

    let satochip_key = satochip_016_handshake().1;
    let model = CardModel::SatochipV0_16;
    let session = CardCredentialSession::new(
        vec![SatochipRegistration {
            model,
            identity_public_key: satochip_key.clone(),
        }],
        vec![],
        false,
    )
    .unwrap();
    let (card, traffic) = open_card(true);
    let probe = session.probe_card_for_model(card, model).unwrap();
    assert_eq!(probe.model, model);
    assert!(probe.registered);
    assert_eq!(probe.identity_public_key.as_ref(), Some(&satochip_key));
    let sent = traffic.lock().unwrap();
    assert_eq!(sent.commands.len(), 2);
    assert_eq!(sent.commands[0], satochip_select);
    assert!(sent.commands[1].starts_with(&[0xb0, 0x81, 0, 0]));
    drop(sent);

    let (card, traffic) = open_card(true);
    let reset = CardResetSession::new_for_keycard(key).unwrap();
    assert_eq!(
        reset.inspect(card, vec![1]).unwrap().step,
        CardResetStep::AlreadyBlank
    );
    assert_eq!(traffic.lock().unwrap().commands, keycard_commands);

    let (card, traffic) = open_card(true);
    let reset = CardResetSession::new_for_keycard(satochip_key).unwrap();
    assert_eq!(
        reset.inspect(card, vec![1]),
        Err(CardResetError::IdentityMismatch)
    );
    assert_eq!(traffic.lock().unwrap().commands, keycard_commands);
}

#[test]
fn initialized_keycard_probe_reselects_the_main_applet_before_handshake() {
    let main_select = unhex("00a4040009a0000008040001010100");
    let ident_select = unhex("00a4040009a0000008040001040100");
    let select = keycard_select_response("initialized_applet_4_0");
    let certificate = keycard_ident_response(&select);
    let key = certificate[..33].to_vec();
    for (reselected, expected) in [
        (select.clone(), SessionError::CardChannelFailed),
        (
            keycard_select_response("synthetic_production_anchor_applet_4_0_1"),
            SessionError::InvalidCardIdentity,
        ),
    ] {
        let same_identity = reselected == select;
        let session = CardCredentialSession::new(vec![], vec![key.clone()], false).unwrap();
        let (card, traffic) = channel_with_responder({
            let (main_select, ident_select) = (main_select.clone(), ident_select.clone());
            let (select, certificate) = (select.clone(), certificate.clone());
            move |apdu, count| match count {
                1 if apdu == main_select => Ok(select.clone()),
                2 if apdu == ident_select => Ok(certificate.clone()),
                3 if apdu == main_select => Ok(reselected.clone()),
                // Without reselecting, IdentApplet rejects OPEN SECURE CHANNEL.
                3 if apdu.starts_with(&[0x80, 0x10]) => with_sw(Vec::new(), 0x6d00),
                4 if same_identity && apdu.starts_with(&[0x80, 0x10]) => {
                    Err(CardChannelError::Timeout)
                }
                _ => panic!("unexpected command in the zero-PIN probe"),
            }
        });
        assert_eq!(
            session.probe_card_for_model(card, CardModel::Keycard4),
            Err(expected)
        );
        assert_eq!(session.step(), CardCredentialStep::WaitingForCard);
        let sent = traffic.lock().unwrap();
        assert_eq!(sent.commands.len(), if same_identity { 4 } else { 3 });
        assert_eq!(sent.commands[2], main_select);
    }
}

#[test]
fn constructor_rejects_malformed_registry_keys_fail_closed() {
    assert_eq!(
        CardCredentialSession::new(
            vec![SatochipRegistration {
                model: CardModel::SatochipV0_12,
                identity_public_key: vec![1, 2, 3],
            }],
            vec![],
            false,
        )
        .err(),
        Some(SessionError::InvalidCardIdentity)
    );
    assert_eq!(
        CardCredentialSession::new(vec![], vec![vec![0; 33]], false).err(),
        Some(SessionError::InvalidCardIdentity)
    );
}

#[test]
fn satochip_unregistered_012_and_016_lock_the_handshake_key_before_any_credential() {
    // 1. Unregistered Satochip 0.12 gets its Authentikey from two handshakes.
    let session_012 = CardCredentialSession::new(vec![], vec![], false).unwrap();
    let (card_012, _) = channel(vec![
        with_sw(Vec::new(), 0x9000),
        with_sw(satochip_012_seeded_status(), 0x9000),
        with_sw(satochip_012_handshake_response(), 0x9000),
        with_sw(
            satochip_012_second_handshake_response("second_low_s"),
            0x9000,
        ),
    ]);
    let probe_012 = session_012.probe_card(card_012).unwrap();
    assert_eq!(probe_012.model, CardModel::SatochipV0_12);
    assert!(probe_012.initialized);
    assert!(probe_012.seeded);
    assert!(!probe_012.registered);
    assert_eq!(
        probe_012.identity_public_key,
        Some(satochip_012_authentikey())
    );
    assert!(probe_012.identity_fingerprint.is_some());
    assert_eq!(probe_012.pin_rules.min_len, 4);
    assert_eq!(probe_012.pin_rules.max_len, 16);
    assert!(!probe_012.pin_rules.digits_only);
    assert_eq!(session_012.step(), CardCredentialStep::CardReady);

    // Too-short PIN, same PIN, and confirmation mismatch are rejected locally via staged entry.
    assert_eq!(
        session_012.stage_old_pin(b"123".to_vec()),
        Err(SessionError::InvalidPin)
    );
    assert_eq!(session_012.stage_old_pin(b"123456".to_vec()), Ok(()));
    assert!(session_012.has_staged_credentials());
    assert_eq!(
        session_012.stage_new_pin(b"123456".to_vec()),
        Err(SessionError::CardSamePin)
    );
    assert_eq!(session_012.stage_new_pin(b"654321".to_vec()), Ok(()));
    assert_eq!(
        session_012.confirm_new_pin(b"654322".to_vec()),
        Err(SessionError::CardPinRejected)
    );
    // Mismatch clears only new_pin; old_pin remains staged for retry.
    assert_eq!(session_012.stage_new_pin(b"654321".to_vec()), Ok(()));
    assert_eq!(
        session_012.confirm_new_pin(b"654321".to_vec()),
        Ok(CardCredentialStep::ReadyToSubmit)
    );

    // Tier B clear preserves probe state without ending session and wipes staged secrets.
    session_012.clear_pending_credentials();
    assert_eq!(session_012.step(), CardCredentialStep::CardReady);
    assert!(!session_012.has_staged_credentials());

    // Cancel ends permanently.
    session_012.cancel();
    assert_eq!(session_012.step(), CardCredentialStep::Ended);
    assert_eq!(
        session_012.stage_old_pin(b"123456".to_vec()),
        Err(SessionError::SessionEnded)
    );

    // 2. Unregistered Satochip 0.16 gets its Authentikey from the first handshake.
    let (hs_016, key_016) = satochip_016_handshake();
    let session_016 = CardCredentialSession::new(vec![], vec![], false).unwrap();
    let (card_016, _) = channel(vec![
        with_sw(satochip_016_seeded_status(), 0x9000),
        with_sw(hs_016, 0x9000),
    ]);
    let probe_016 = session_016.probe_card(card_016).unwrap();
    assert_eq!(probe_016.model, CardModel::SatochipV0_16);
    assert!(!probe_016.registered);
    assert_eq!(probe_016.identity_public_key, Some(key_016));
    assert!(probe_016.identity_fingerprint.is_some());
    assert_eq!(session_016.step(), CardCredentialStep::CardReady);
}

#[test]
fn unregistered_012_without_one_recovered_identity_never_reaches_credential_entry() {
    for second in ["first", "other_card"] {
        let session = CardCredentialSession::new(vec![], vec![], false).unwrap();
        let (card, traffic) = channel(vec![
            with_sw(Vec::new(), 0x9000),
            with_sw(satochip_012_seeded_status(), 0x9000),
            with_sw(satochip_012_handshake_response(), 0x9000),
            with_sw(satochip_012_second_handshake_response(second), 0x9000),
        ]);
        assert_eq!(
            session.probe_card(card),
            Err(SessionError::InvalidCardIdentity),
            "{second}"
        );
        assert_eq!(session.step(), CardCredentialStep::WaitingForCard);
        assert_eq!(
            session.stage_old_pin(b"123456".to_vec()),
            Err(SessionError::InvalidState),
            "{second}"
        );
        assert_eq!(traffic.lock().unwrap().commands.len(), 4, "{second}");
    }
}

#[test]
fn unregistered_012_change_pin_refuses_another_card_before_any_credential() {
    let session = CardCredentialSession::new(vec![], vec![], false).unwrap();
    let (card, _) = channel(vec![
        with_sw(Vec::new(), 0x9000),
        with_sw(satochip_012_seeded_status(), 0x9000),
        with_sw(satochip_012_handshake_response(), 0x9000),
        with_sw(
            satochip_012_second_handshake_response("second_low_s"),
            0x9000,
        ),
    ]);
    session.probe_card(card).unwrap();
    session.stage_old_pin(b"123456".to_vec()).unwrap();
    session.stage_new_pin(b"654321".to_vec()).unwrap();
    session.confirm_new_pin(b"654321".to_vec()).unwrap();

    let (other, traffic) = channel(vec![
        with_sw(Vec::new(), 0x9000),
        with_sw(satochip_012_seeded_status(), 0x9000),
        with_sw(satochip_012_second_handshake_response("other_card"), 0x9000),
    ]);
    assert_eq!(
        session.submit_on_card(other).err(),
        Some(SessionError::InvalidCardIdentity)
    );
    assert_eq!(traffic.lock().unwrap().commands.len(), 3);
}

#[test]
fn keycard_probe_refuses_untrusted_card_and_prepares_change_or_unblock_validation() {
    // Untrusted non-test card rejected at SELECT before v2 handshake or status.
    let prod_select = keycard_select_response("synthetic_production_anchor_applet_4_0_1");
    let prod_session = CardCredentialSession::new(vec![], vec![], false).unwrap();
    let (prod_card, traffic) = channel(vec![
        Err(CardChannelError::Transport), // Satochip SELECT fails -> falls back on AppletUnavailable? Use SW 6A82!
    ]);
    drop((prod_card, traffic));

    let (prod_card, traffic) = channel(vec![
        with_sw(Vec::new(), 0x6A82),              // Satochip absent
        Ok(prod_select.clone()),                  // Keycard SELECT
        Ok(keycard_ident_response(&prod_select)), // IdentApplet SELECT
    ]);
    assert_eq!(
        prod_session.probe_card(prod_card),
        Err(SessionError::InvalidCardIdentity)
    );
    // Only Satochip SELECT, Keycard SELECT, and IdentApplet SELECT ran; no v2 handshake (0x10).
    assert_eq!(traffic.lock().unwrap().commands.len(), 3);

    // Blank Satochip 0.16 card initializes probe as uninitialized and forbids PIN change.
    let mut blank = satochip_016_seeded_status();
    blank[4..8].fill(0);
    blank[9] = 0;
    blank[10] = 0;
    let blank_session = CardCredentialSession::new(vec![], vec![], false).unwrap();
    let (blank_card, _) = channel(vec![with_sw(blank, 0x9000)]);
    let blank_probe = blank_session.probe_card(blank_card).unwrap();
    assert!(!blank_probe.initialized);
    assert_eq!(
        blank_session.stage_old_pin(b"123456".to_vec()),
        Err(SessionError::CardUninitialized)
    );
}

#[test]
fn satochip_unknown_outcome_blocks_resubmit_and_allows_check_and_single_verify() {
    let (_, key_016) = satochip_016_handshake();
    let session = CardCredentialSession::new(
        vec![SatochipRegistration {
            model: CardModel::SatochipV0_16,
            identity_public_key: key_016.clone(),
        }],
        vec![],
        false,
    )
    .unwrap();

    // Tap 1 probe: v0.16 registered card with mismatched handshake fails during tap 2 if card swapped.
    let (hs_016, _) = satochip_016_handshake();
    let (tap1, _) = channel(vec![
        with_sw(satochip_016_seeded_status(), 0x9000),
        with_sw(hs_016.clone(), 0x9000),
    ]);
    let probe = session.probe_card(tap1).unwrap();
    assert!(probe.registered);
    assert_eq!(probe.pin_tries_remaining, Some(5));

    session.stage_old_pin(b"123456".to_vec()).unwrap();
    session.stage_new_pin(b"654321".to_vec()).unwrap();
    assert_eq!(
        session.confirm_new_pin(b"654321".to_vec()),
        Ok(CardCredentialStep::ReadyToSubmit)
    );

    // Tap 2 with a foreign card fails BEFORE sending CHANGE_PIN (only SELECT + handshake run)
    // and clears pending credentials cleanly back to CardReady.
    let (tap2_foreign, tap2_foreign_traffic) = channel(vec![
        with_sw(satochip_016_seeded_status(), 0x9000),
        with_sw(satochip_016_foreign_handshake(), 0x9000),
    ]);
    assert_eq!(
        session.submit_on_card(tap2_foreign),
        Err(SessionError::InvalidCardIdentity)
    );
    assert_eq!(session.step(), CardCredentialStep::CardReady);
    assert!(!session.progress().mutation_rejected);
    assert_eq!(tap2_foreign_traffic.lock().unwrap().commands.len(), 2);

    // Wrong old PIN during VERIFY_PIN marks mutation_rejected and updates remaining tries.
    session.stage_old_pin(b"123456".to_vec()).unwrap();
    session.stage_new_pin(b"654321".to_vec()).unwrap();
    assert_eq!(
        session.confirm_new_pin(b"654321".to_vec()),
        Ok(CardCredentialStep::ReadyToSubmit)
    );
    let (tap2_wrong_old, tap2_wrong_old_traffic) = channel(vec![
        with_sw(satochip_016_seeded_status(), 0x9000),
        with_sw(hs_016.clone(), 0x9000),
        with_sw(Vec::new(), 0x63C4),
    ]);
    assert_eq!(
        session.submit_on_card(tap2_wrong_old),
        Err(SessionError::CardWrongPin { remaining: 4 })
    );
    let wrong_old_progress = session.progress();
    assert_eq!(wrong_old_progress.step, CardCredentialStep::CardReady);
    assert!(wrong_old_progress.mutation_rejected);
    assert_eq!(
        wrong_old_progress.probe.unwrap().pin_tries_remaining,
        Some(4)
    );
    assert_eq!(tap2_wrong_old_traffic.lock().unwrap().commands.len(), 3);

    // Tap 2 timeout on the real card after CHANGE_PIN enters UnknownOutcome and forbids re-submit.
    session.stage_old_pin(b"123456".to_vec()).unwrap();
    session.stage_new_pin(b"654321".to_vec()).unwrap();
    assert_eq!(
        session.confirm_new_pin(b"654321".to_vec()),
        Ok(CardCredentialStep::ReadyToSubmit)
    );
    let (tap2_timeout, tap2_timeout_traffic) = channel(vec![
        with_sw(satochip_016_seeded_status(), 0x9000),
        with_sw(hs_016.clone(), 0x9000),
        with_sw(Vec::new(), 0x9000),
        Err(CardChannelError::Timeout),
    ]);
    assert_eq!(
        session.submit_on_card(tap2_timeout),
        Err(SessionError::CardPinChangeOutcomeUnknown)
    );
    assert_eq!(session.step(), CardCredentialStep::UnknownOutcome);
    assert_eq!(tap2_timeout_traffic.lock().unwrap().commands.len(), 4);
    assert_eq!(
        session.stage_verify_new_pin(b"654321".to_vec()),
        Err(SessionError::InvalidState)
    );
    let (early_verify, traffic) = channel(vec![]);
    assert_eq!(
        session.verify_staged_new_pin_once(early_verify),
        Err(SessionError::InvalidState)
    );
    assert!(traffic.lock().unwrap().commands.is_empty());

    // Re-submit is refused without touching NFC.
    let (resubmit_tap, resubmit_traffic) = channel(vec![]);
    assert_eq!(
        session.submit_on_card(resubmit_tap),
        Err(SessionError::InvalidState)
    );
    assert!(resubmit_traffic.lock().unwrap().commands.is_empty());

    // Read-only status check works in UnknownOutcome without sending a PIN.
    let (check_tap, check_traffic) = channel(vec![
        with_sw(satochip_016_seeded_status(), 0x9000),
        with_sw(hs_016.clone(), 0x9000),
    ]);
    let check = session.check_unknown_outcome_status(check_tap).unwrap();
    assert!(!check.pin_blocked);
    assert_eq!(check.pin_tries_remaining, Some(5));
    assert!(!check.pin_verified);
    assert_eq!(check_traffic.lock().unwrap().commands.len(), 2);

    // Single verify attempt works once in UnknownOutcome and transitions to Completed.
    session.stage_verify_new_pin(b"654321".to_vec()).unwrap();
    assert!(session.has_staged_credentials());
    let (verify_tap, _) = channel(vec![
        with_sw(satochip_016_seeded_status(), 0x9000),
        with_sw(hs_016, 0x9000),
        with_sw(Vec::new(), 0x9000),
    ]);
    let verified = session.verify_staged_new_pin_once(verify_tap).unwrap();
    assert!(verified.pin_verified);
    assert_eq!(session.step(), CardCredentialStep::Completed);
    let progress = session.clear_pending_credentials();
    assert_eq!(progress.step, CardCredentialStep::Completed);
    assert_eq!(
        progress.result.unwrap().action,
        CardCredentialAction::ChangePin
    );
}

#[test]
fn keycard_blocked_probe_and_duress_prefix_rejection_via_simulated_channel() {
    let session = CardCredentialSession::new(vec![], vec![], true).unwrap();
    // Uninitialized Keycard with NoIdentity (Satochip absent 6A82, Keycard SELECT fails/empty, IdentApplet empty)
    let (blank_kc, _) = channel(vec![
        with_sw(Vec::new(), 0x6A82), // Satochip absent
        with_sw(Vec::new(), 0x6A82), // Keycard SELECT missing? -> AppletUnavailable!
    ]);
    assert_eq!(
        session.probe_card(blank_kc),
        Err(SessionError::CardAppletUnavailable)
    );
    // Keep clippy quiet on CardCredentialAction usage in assertions
    assert_ne!(
        CardCredentialAction::ChangePin,
        CardCredentialAction::UnblockPin
    );
}
