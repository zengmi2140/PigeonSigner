use super::*;

use crate::initialization::parse_initialization_status;

#[test]
fn interrupted_write_never_imports_and_requires_identity_and_account() {
    let identity =
        crate::signer::parse_authentikey_response(&bytes(&json("readback")["import_response"]))
            .unwrap()
            .serialize();
    for case in ["blank", "match", "account-mismatch", "wrong-card"] {
        let mut steps = prefix(if case == "blank" {
            "setup_unseeded"
        } else {
            "setup_seeded"
        });
        if case == "wrong-card" {
            steps.last_mut().unwrap().response.as_mut().unwrap()[35] ^= 1;
        } else {
            steps.push(Step::empty(0x42));
            if case == "match" {
                steps.extend(readback_steps());
            } else if case == "account-mismatch" {
                steps.extend(readback_steps().into_iter().take(2));
            }
        }
        let card = Arc::new(ScriptCard::new(steps));
        let mut account = expected();
        if case == "account-mismatch" {
            account.account_xpub[5] ^= 1;
        }
        let result = InitializationSession::verify_interrupted_write_with_random(
            card.clone(),
            SecretPin::new(b"1234".to_vec()).unwrap(),
            account,
            crate::CardProfile::V0_12,
            identity,
            &mut FixtureRandom,
        );
        match case {
            "blank" => assert_eq!(result, Ok(false)),
            "match" => assert_eq!(result, Ok(true)),
            "account-mismatch" => assert_eq!(result, Err(InitializationError::ReadbackMismatch)),
            _ => assert!(result.is_err()),
        }
        assert!(
            !card
                .commands()
                .iter()
                .any(|command| command[1] == 0x6C || case == "wrong-card" && command[1] == 0x42)
        );
        card.assert_finished();
    }
}

#[test]
fn initialization_status_replays_m7_vectors() {
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/m7-init-vectors.json"
    ))
    .unwrap();
    for case in vectors["get_status"]["cases"].as_array().unwrap() {
        let Some(hex) = case["response_hex"].as_str() else {
            continue;
        };
        let bytes: Vec<u8> = (0..hex.len())
            .step_by(2)
            .map(|offset| u8::from_str_radix(&hex[offset..offset + 2], 16).unwrap())
            .collect();
        let result = parse_initialization_status(&bytes);
        match case["expect"].as_str().unwrap() {
            "not_setup" => assert_eq!(result, Ok(InitializationCardState::NeedsSetup)),
            "setup_unseeded" => assert_eq!(result, Ok(InitializationCardState::NeedsSeed)),
            "reject_seeded" => assert_eq!(result, Ok(InitializationCardState::Seeded)),
            _ => assert!(result.is_err(), "{}", case["id"]),
        }
    }
    assert_eq!(
        parse_initialization_status(&[0; 13]),
        Err(InitializationError::InvalidResponse)
    );
}

#[test]
fn card_setup_completes_without_a_seed_and_cannot_import() {
    let session = InitializationSession::new_setup(
        SecretPin::new(b"1234".to_vec()).unwrap(),
        InitializationPinKind::New,
    );
    let card = Arc::new(ScriptCard::new(first_steps(true)));
    let error = session
        .connect_with_random(card.clone(), &mut FixtureRandom)
        .unwrap_err();
    assert_eq!(
        format!("{error:?}"),
        two_stage_case("setup_without_risk")["expected_error"]
    );
    assert_eq!(
        session.setup_sent(),
        two_stage_case("setup_without_risk")["setup_sent"]
    );
    assert!(card.commands().is_empty());
    session.confirm_setup_risk(true).unwrap();
    assert_eq!(
        session.connect_with_random(card.clone(), &mut FixtureRandom),
        Ok(InitializationProgress::AwaitingIdentity)
    );
    assert_eq!(
        session.confirm_risk(true),
        Err(InitializationError::NotReady)
    );
    assert_eq!(
        format!("{:?}", session.verify_identity().unwrap()),
        two_stage_case("verified_setup")["expected_progress"]
    );
    assert_eq!(
        session.has_session_pin(),
        two_stage_case("verified_setup")["retains_session_pin"]
            .as_bool()
            .unwrap()
    );
    assert_eq!(
        format!("{:?}", session.write_and_verify().unwrap_err()),
        two_stage_case("setup_cannot_import")["expected_error"]
    );
    assert_eq!(
        session.termination(),
        InitializationTermination::SeedNotSent
    );
    assert_eq!(
        session.termination() != InitializationTermination::SeedNotSent,
        two_stage_case("verified_setup")["seed_sent"]
    );
    card.assert_finished();
    assert_eq!(
        session.card_random_availability(),
        Err(InitializationError::NotReady)
    );
    assert!(
        !card
            .commands()
            .iter()
            .any(|command| command[1] == 0x30 || command[1] == 0x9A)
    );
}

#[test]
fn setup_only_rejects_seeded_cards_before_pin_or_setup() {
    let session = InitializationSession::new_setup(
        SecretPin::new(b"1234".to_vec()).unwrap(),
        InitializationPinKind::Existing,
    );
    session.confirm_setup_risk(true).unwrap();
    let card = Arc::new(ScriptCard::new(vec![
        Step::empty(0xA4),
        Step::ok(0x3C, status("setup_seeded")),
    ]));
    assert_eq!(
        format!(
            "{:?}",
            session
                .connect_with_random(card.clone(), &mut FixtureRandom)
                .unwrap_err()
        ),
        two_stage_case("seeded_card")["expected_error"]
    );
    assert_eq!(
        session.setup_sent(),
        two_stage_case("seeded_card")["setup_sent"]
    );
    card.assert_finished();
}

#[test]
fn setup_only_marks_lost_setup_response_as_possibly_written() {
    let session = InitializationSession::new_setup(
        SecretPin::new(b"1234".to_vec()).unwrap(),
        InitializationPinKind::New,
    );
    session.confirm_setup_risk(true).unwrap();
    let mut steps = prefix("not_setup");
    steps.push(Step::lost(0x2A));
    let card = Arc::new(ScriptCard::new(steps));
    assert!(
        session
            .connect_with_random(card.clone(), &mut FixtureRandom)
            .is_err()
    );
    assert_eq!(
        session.setup_sent(),
        two_stage_case("lost_setup_response")["setup_sent"]
    );
    assert_eq!(
        session.termination(),
        InitializationTermination::SeedNotSent
    );
    assert_eq!(
        session.termination() != InitializationTermination::SeedNotSent,
        two_stage_case("lost_setup_response")["seed_sent"]
    );
    card.assert_finished();
}

#[test]
fn initialization_setup_and_import_encode_exact_upstream_vectors() {
    let payload = setup_payload(b"1234", &mut FixtureRandom).unwrap();
    let command = crate::apdu::encode_short(&crate::apdu::CommandApdu::new(
        0xB0,
        0x2A,
        0,
        0,
        payload.as_slice(),
    ))
    .unwrap();
    assert_eq!(
        command.as_slice(),
        bytes(&json("init")["setup"]["synthetic_plain_apdu_from_pysatochip"])
    );
    assert!(setup_payload(b"123", &mut FixtureRandom).is_err());
    assert!(setup_payload(&[1; 17], &mut FixtureRandom).is_err());
    assert!(matches!(
        setup_payload(b"1234", &mut NoRandom),
        Err(InitializationError::Backend(SatochipError::Random))
    ));
    let seed: Vec<u8> = (0..64).collect();
    let command =
        crate::apdu::encode_short(&crate::apdu::CommandApdu::new(0xB0, 0x6C, 64, 0, &seed))
            .unwrap();
    assert_eq!(
        command.as_slice(),
        bytes(&json("init")["import_seed"]["synthetic_plain_apdu_from_pysatochip"])
    );
}

#[test]
fn initialization_new_and_existing_cards_match_external_account_readback() {
    for new in [false, true] {
        let session = session(if new {
            InitializationPinKind::New
        } else {
            InitializationPinKind::Existing
        });
        let mut steps = first_steps(new);
        steps.push(Step::ok(0x6C, bytes(&json("readback")["import_response"])));
        steps.extend(readback_steps());
        let card = Arc::new(ScriptCard::new(steps));
        ready(&session, card.clone());
        assert_eq!(
            session.write_and_verify(),
            Ok(InitializationProgress::Completed)
        );
        assert_eq!(
            session.termination(),
            InitializationTermination::ReadbackMatched
        );
        assert_eq!(
            session.write_and_verify(),
            Err(InitializationError::NotReady)
        );
        card.assert_finished();
        let commands = card.commands();
        assert_eq!(commands.iter().filter(|c| c[1] == 0x6C).count(), 1);
        let import = commands.iter().find(|c| c[1] == 0x6C).unwrap();
        assert_eq!(&import[..5], &[0xB0, 0x6C, 64, 0, 64]);
        assert_eq!(&import[5..], bytes(&json("readback")["seed_hex"]));
        let paths: Vec<Vec<u8>> = commands
            .iter()
            .filter(|c| c[1] == 0x6D)
            .map(|c| c[5..].to_vec())
            .collect();
        assert_eq!(paths[0], hex("800000548000000180000000"));
        assert_eq!(paths[1], hex("8000005480000001"));
        assert_eq!(paths[2], hex("8000005480000001800000000000000000000000"));
    }
}

#[test]
fn initialization_rejects_entry_profiles_and_changed_pin_branch_before_authorization() {
    for id in [
        "setup_seeded",
        "wrong_version",
        "two_factor_enabled",
        "no_secure_channel",
        "truncated",
    ] {
        let session = session(InitializationPinKind::Existing);
        let card = Arc::new(ScriptCard::new(vec![
            Step::empty(0xA4),
            Step::ok(0x3C, status(id)),
        ]));
        assert!(
            session
                .connect_with_random(card.clone(), &mut FixtureRandom)
                .is_err()
        );
        assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
        card.assert_finished();
    }
    for (kind, id) in [
        (InitializationPinKind::New, "setup_unseeded"),
        (InitializationPinKind::Existing, "not_setup"),
    ] {
        let session = session(kind);
        let card = Arc::new(ScriptCard::new(vec![
            Step::empty(0xA4),
            Step::ok(0x3C, status(id)),
        ]));
        assert_eq!(
            session.connect_with_random(card.clone(), &mut FixtureRandom),
            Err(InitializationError::CardStateChanged)
        );
        card.assert_finished();
    }
}

#[test]
fn initialization_partial_setup_stops_without_retrying_setup_or_either_pin() {
    let session = session(InitializationPinKind::New);
    let mut steps = prefix("not_setup");
    steps.push(Step::lost(0x2A));
    let mut raw = ScriptCard::new(steps);
    raw.partial_setup = true;
    let card = Arc::new(raw);
    assert!(
        session
            .connect_with_random(card.clone(), &mut FixtureRandom)
            .is_err()
    );
    let storage = card.storage.lock().unwrap();
    assert!(storage.pin_written && !storage.setup);
    drop(storage);
    assert_eq!(session.progress(), Ok(InitializationProgress::AwaitingCard));
    let reconnected = Arc::new(ScriptCard::new(vec![
        Step::empty(0xA4),
        Step::ok(0x3C, status("not_setup")),
    ]));
    assert_eq!(
        session.connect_with_random(reconnected.clone(), &mut FixtureRandom),
        Err(InitializationError::PartialSetup)
    );
    assert_eq!(
        session.termination(),
        InitializationTermination::SeedNotSent
    );
    reconnected.assert_finished();
}

#[test]
fn initialization_lost_setup_response_continues_only_when_setup_flag_is_set() {
    let session = session(InitializationPinKind::New);
    let mut steps = prefix("not_setup");
    steps.push(Step::lost(0x2A));
    let card = Arc::new(ScriptCard::new(steps));
    assert!(
        session
            .connect_with_random(card.clone(), &mut FixtureRandom)
            .is_err()
    );
    assert!(card.storage.lock().unwrap().setup);
    let reconnect = Arc::new(ScriptCard::new(first_steps(false)));
    ready(&session, reconnect.clone());
    assert!(!reconnect.commands().iter().any(|c| c[1] == 0x2A));
    reconnect.assert_finished();
}

#[test]
fn initialization_disconnect_before_setup_can_restart() {
    let session = session(InitializationPinKind::New);
    let card = Arc::new(ScriptCard::new(vec![Step::lost(0xA4)]));
    assert!(
        session
            .connect_with_random(card, &mut FixtureRandom)
            .is_err()
    );
    let next = Arc::new(ScriptCard::new(first_steps(true)));
    ready(&session, next.clone());
    assert!(next.storage.lock().unwrap().setup);
}

#[test]
fn initialization_lost_import_response_reads_back_or_resends_only_if_unseeded() {
    for (failure, written) in [
        (ChannelError::Disconnected, false),
        (ChannelError::Disconnected, true),
        (ChannelError::Transport, false),
        (ChannelError::Transport, true),
    ] {
        let session = session(InitializationPinKind::Existing);
        let mut steps = first_steps(false);
        steps.push(Step {
            response: Err(failure),
            ..Step::lost(0x6C)
        });
        let card = Arc::new(ScriptCard::new(steps));
        ready(&session, card.clone());
        assert!(session.write_and_verify().is_err());
        assert!(card.storage.lock().unwrap().seeded);
        assert_eq!(
            session.termination(),
            InitializationTermination::ResultUnknownKeepBackup
        );
        let mut steps = prefix(if written {
            "setup_seeded"
        } else {
            "setup_unseeded"
        });
        steps.push(Step::empty(0x42));
        if !written {
            steps.push(Step::ok(0x6C, bytes(&json("readback")["import_response"])));
        }
        steps.extend(readback_steps());
        let next = Arc::new(ScriptCard::new(steps));
        assert_eq!(
            session.connect_with_random(next.clone(), &mut FixtureRandom),
            Ok(InitializationProgress::ReadyToWrite)
        );
        assert_eq!(
            session.write_and_verify(),
            Ok(InitializationProgress::Completed)
        );
        assert_eq!(
            next.commands().iter().filter(|c| c[1] == 0x6C).count(),
            usize::from(!written)
        );
        next.assert_finished();
    }
}

#[test]
fn initialization_pin_rejection_reports_remaining_and_never_retries() {
    for ins in [0x2A, 0x42] {
        for sw in [0x63C0, 0x63C4, 0x9C0C, 0x9C06, 0x9C07, 0x6700, 0x9C0F] {
            let session = session(if ins == 0x2A {
                InitializationPinKind::New
            } else {
                InitializationPinKind::Existing
            });
            let mut steps = prefix(if ins == 0x2A {
                "not_setup"
            } else {
                "setup_unseeded"
            });
            steps.push(Step::sw(ins, sw));
            let card = Arc::new(ScriptCard::new(steps));
            let result = session.connect_with_random(card.clone(), &mut FixtureRandom);
            if sw & 0xFFF0 == 0x63C0 {
                assert_eq!(
                    result,
                    Err(InitializationError::WrongPin {
                        remaining: (sw & 15) as u8
                    })
                );
            } else {
                assert!(result.is_err());
            }
            assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
            card.assert_finished();
        }
    }
}

#[test]
fn initialization_refuses_import_before_identity_and_risk_and_decline_ends_session() {
    let session = session(InitializationPinKind::Existing);
    let card = Arc::new(ScriptCard::new(first_steps(false)));
    assert_eq!(
        session.connect_with_random(card.clone(), &mut FixtureRandom),
        Ok(InitializationProgress::AwaitingIdentity)
    );
    assert_eq!(
        session.write_and_verify(),
        Err(InitializationError::NotReady)
    );
    assert_eq!(
        session.confirm_risk(true),
        Err(InitializationError::NotReady)
    );
    bind_fixture(&session);
    assert_eq!(
        session.confirm_risk(false),
        Err(InitializationError::RiskDeclined)
    );
    assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
    card.assert_finished();
}

#[test]
fn initialization_wrong_reconnect_identity_is_rejected_before_pin() {
    let session = session(InitializationPinKind::Existing);
    let mut steps = first_steps(false);
    steps.push(Step::lost(0x6C));
    ready(&session, Arc::new(ScriptCard::new(steps)));
    assert!(session.write_and_verify().is_err());
    let mut steps = prefix("setup_seeded");
    let response = steps.last_mut().unwrap().response.as_mut().unwrap();
    let last = response.len() - 1;
    response[last] ^= 1;
    let next = Arc::new(ScriptCard::new(steps));
    assert!(
        session
            .connect_with_random(next.clone(), &mut FixtureRandom)
            .is_err()
    );
    assert!(!next.commands().iter().any(|c| c[1] == 0x42));
    next.assert_finished();
}

#[test]
fn initialization_mainnet_readback_matches_external_vector_and_rejects_mismatches() {
    let vector: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/m7-readback-mainnet.json"
    ))
    .unwrap();
    for mismatch in 0..3 {
        let expected = ExpectedCardAccount {
            path: vector["account_path"].as_str().unwrap().parse().unwrap(),
            account_xpub: vector["account_xpub"]
                .as_str()
                .unwrap()
                .parse::<Xpub>()
                .unwrap()
                .encode(),
            child_0_0_public_key: bytes(&vector["child_0_0_public_key"]).try_into().unwrap(),
        };
        let session = InitializationSession::new(
            Box::new(Zeroizing::new(
                bytes(&vector["seed_hex"]).try_into().unwrap(),
            )),
            SecretPin::new(b"1234".to_vec()).unwrap(),
            InitializationPinKind::Existing,
            expected,
        )
        .unwrap();
        let mut steps = first_steps(false);
        steps.push(Step::ok(0x6C, bytes(&vector["import_response"])));
        let wrong = json("readback");
        let account_vector = if mismatch == 1 { &wrong } else { &vector };
        steps.push(Step::ok(0x6D, bytes(&account_vector["account_response"])));
        if mismatch != 1 {
            steps.push(Step::ok(0x6D, bytes(&account_vector["parent_response"])));
            let child_vector = if mismatch == 2 { &wrong } else { &vector };
            steps.push(Step::ok(0x6D, bytes(&child_vector["child_response"])));
        }
        let card = Arc::new(ScriptCard::new(steps));
        ready(&session, card.clone());
        if mismatch == 0 {
            assert_eq!(
                session.write_and_verify(),
                Ok(InitializationProgress::Completed)
            );
            assert_eq!(
                session.termination(),
                InitializationTermination::ReadbackMatched
            );
            let paths: Vec<Vec<u8>> = card
                .commands()
                .iter()
                .filter(|c| c[1] == 0x6D)
                .map(|c| c[5..].to_vec())
                .collect();
            assert_eq!(paths[0], hex("800000548000000080000000"));
            assert_eq!(paths[1], hex("8000005480000000"));
            assert_eq!(paths[2], hex("8000005480000000800000000000000000000000"));
        } else {
            assert_eq!(
                session.write_and_verify(),
                Err(InitializationError::ReadbackMismatch)
            );
            assert_eq!(
                session.termination(),
                InitializationTermination::ResultUnknownKeepBackup
            );
        }
        card.assert_finished();
    }
}

#[test]
fn initialization_readback_mismatch_and_bad_import_responses_end_without_success() {
    for mode in 0..5 {
        let session = session(InitializationPinKind::Existing);
        let mut steps = first_steps(false);
        if mode == 0 {
            steps.push(Step::ok(0x6C, vec![0; 10]));
        } else if mode == 1 {
            steps.push(Step::sw(0x6C, 0x9C17));
        } else {
            steps.push(Step::ok(0x6C, bytes(&json("readback")["import_response"])));
            let v: serde_json::Value = serde_json::from_str(include_str!(
                "../../../../test-vectors/satochip/signer-vectors.json"
            ))
            .unwrap();
            if mode == 2 {
                steps.push(Step::ok(
                    0x6D,
                    bytes(&v["accounts"]["account"]["response_plaintext_test_only"]),
                ));
            } else if mode == 3 {
                steps.push(Step::ok(0x6D, bytes(&json("readback")["account_response"])));
                steps.push(Step::ok(
                    0x6D,
                    bytes(&v["accounts"]["parent"]["response_plaintext_test_only"]),
                ));
            } else {
                steps.extend(readback_steps().into_iter().take(2));
                steps.push(Step::ok(
                    0x6D,
                    bytes(&v["accounts"]["root"]["response_plaintext_test_only"]),
                ));
            }
        }
        let card = Arc::new(ScriptCard::new(steps));
        ready(&session, card.clone());
        assert!(session.write_and_verify().is_err());
        assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
        assert_eq!(
            session.termination(),
            InitializationTermination::ResultUnknownKeepBackup
        );
        card.assert_finished();
    }
}

#[test]
fn initialization_busy_cancel_and_late_response_do_not_advance_or_affect_new_session() {
    let session = session(InitializationPinKind::Existing);
    let entered = Arc::new(Barrier::new(2));
    let release = Arc::new(Barrier::new(2));
    let mut steps = first_steps(false);
    steps.push(Step::ok(0x6C, bytes(&json("readback")["import_response"])));
    let mut raw = ScriptCard::new(steps);
    raw.block = Some((0x6C, entered.clone(), release.clone()));
    let card = Arc::new(raw);
    ready(&session, card.clone());
    let worker = {
        let session = session.clone();
        std::thread::spawn(move || session.write_and_verify())
    };
    entered.wait();
    assert_eq!(session.write_and_verify(), Err(InitializationError::Busy));
    assert_eq!(
        session.connect(Arc::new(ScriptCard::new(vec![]))),
        Err(InitializationError::Busy)
    );
    assert_eq!(
        session.cancel(),
        InitializationTermination::ResultUnknownKeepBackup
    );
    assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
    assert!(!card.is_connected());
    let fresh = super::session(InitializationPinKind::Existing);
    let fresh_card = Arc::new(ScriptCard::new(first_steps(false)));
    ready(&fresh, fresh_card.clone());
    release.wait();
    assert_eq!(worker.join().unwrap(), Err(InitializationError::Ended));
    assert_eq!(fresh.progress(), Ok(InitializationProgress::ReadyToWrite));
    assert!(fresh_card.is_connected());
    assert_eq!(card.closes.load(Ordering::SeqCst), 1);
    assert_eq!(session.write_and_verify(), Err(InitializationError::Ended));
    assert_eq!(card.commands().iter().filter(|c| c[1] == 0x6C).count(), 1);
}

#[test]
fn initialization_inspection_and_expected_input_validation() {
    let card = ScriptCard::new(vec![Step::empty(0xA4), Step::ok(0x3C, status("not_setup"))]);
    assert_eq!(
        InitializationSession::inspect(&card),
        Ok(InitializationCardState::NeedsSetup)
    );
    assert!(!card.is_connected());
    let mut account = expected();
    account.child_0_0_public_key[1] ^= 1;
    assert!(matches!(
        InitializationSession::new(
            Box::new(Zeroizing::new([0; 64])),
            SecretPin::new(vec![1; 4]).unwrap(),
            InitializationPinKind::New,
            account
        ),
        Err(InitializationError::InvalidExpectedAccount)
    ));
    let session = session(InitializationPinKind::New);
    assert_eq!(format!("{session:?}"), "<redacted>");
    assert_eq!(session.cancel(), InitializationTermination::SeedNotSent);
    assert_eq!(
        session.connect(Arc::new(ScriptCard::new(vec![]))),
        Err(InitializationError::Ended)
    );
}

struct RejectRandomSize(usize);
impl RandomSource for RejectRandomSize {
    fn fill_bytes(&mut self, out: &mut [u8]) -> Result<(), ProtocolError> {
        if out.len() == self.0 {
            Err(ProtocolError::Random)
        } else {
            FixtureRandom.fill_bytes(out)
        }
    }
}

#[test]
fn initialization_puk_random_failure_stops_before_setup_is_dispatched() {
    let session = session(InitializationPinKind::New);
    let card = Arc::new(ScriptCard::new(prefix("not_setup")));
    assert_eq!(
        session.connect_with_random(card.clone(), &mut RejectRandomSize(48)),
        Err(InitializationError::Backend(SatochipError::Random))
    );
    assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
    assert_eq!(
        session.termination(),
        InitializationTermination::SeedNotSent
    );
    assert!(!card.storage.lock().unwrap().pin_written);
    card.assert_finished();
}

#[test]
fn initialization_import_non_success_statuses_end_without_automatic_retry() {
    let v = json("init");
    for case in v["import_seed"]["cases"].as_array().unwrap() {
        let Some(sw) = case["expect_sw"].as_str() else {
            continue;
        };
        let sw = u16::from_str_radix(sw, 16).unwrap();
        if sw == 0x9000 {
            continue;
        }
        let session = session(InitializationPinKind::Existing);
        let mut steps = first_steps(false);
        steps.push(Step::sw(0x6C, sw));
        let card = Arc::new(ScriptCard::new(steps));
        ready(&session, card.clone());
        assert!(session.write_and_verify().is_err(), "{}", case["id"]);
        assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
        assert_eq!(
            session.termination(),
            InitializationTermination::ResultUnknownKeepBackup
        );
        card.assert_finished();
    }
}

#[test]
fn initialization_cancel_discards_a_late_setup_response_and_keeps_seed_not_sent() {
    let session = session(InitializationPinKind::New);
    let entered = Arc::new(Barrier::new(2));
    let release = Arc::new(Barrier::new(2));
    let mut steps = prefix("not_setup");
    steps.push(Step::empty(0x2A));
    let mut raw = ScriptCard::new(steps);
    raw.block = Some((0x2A, entered.clone(), release.clone()));
    let card = Arc::new(raw);
    let worker = {
        let session = session.clone();
        let card = card.clone();
        std::thread::spawn(move || session.connect_with_random(card, &mut FixtureRandom))
    };
    entered.wait();
    assert_eq!(session.cancel(), InitializationTermination::SeedNotSent);
    release.wait();
    assert_eq!(worker.join().unwrap(), Err(InitializationError::Ended));
    assert!(card.storage.lock().unwrap().setup);
    assert!(!card.commands().iter().any(|c| c[1] == 0x42));
    assert_eq!(card.closes.load(Ordering::SeqCst), 1);
}

#[test]
fn initialization_disconnect_after_first_pin_before_identity_lock_ends_session() {
    for lost in [0x42, 0x98, 0xAD] {
        let session = session(InitializationPinKind::Existing);
        let mut steps = prefix("setup_unseeded");
        if lost == 0x42 {
            steps.push(Step::lost(0x42));
        } else {
            steps.push(Step::empty(0x42));
            if lost == 0xAD {
                steps.push(identity_steps().remove(0));
            }
            steps.push(Step::lost(lost));
        }
        let card = Arc::new(ScriptCard::new(steps));
        if lost == 0x42 {
            assert!(
                session
                    .connect_with_random(card.clone(), &mut FixtureRandom)
                    .is_err()
            );
        } else {
            session
                .connect_with_random(card.clone(), &mut FixtureRandom)
                .unwrap();
            assert!(session.verify_identity().is_err());
        }
        assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
        let next = Arc::new(ScriptCard::new(vec![]));
        assert_eq!(
            session.connect_with_random(next.clone(), &mut FixtureRandom),
            Err(InitializationError::Ended)
        );
        assert!(next.commands().is_empty());
        card.assert_finished();
    }
}
