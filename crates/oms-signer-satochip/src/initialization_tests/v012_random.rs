use super::*;

fn v012_setup_session() -> InitializationSession {
    let session = InitializationSession::new_setup(
        SecretPin::new(b"1234".to_vec()).unwrap(),
        InitializationPinKind::New,
    );
    session.confirm_setup_risk(true).unwrap();
    let card = Arc::new(ScriptCard::new(first_steps(true)));
    assert_eq!(
        session.connect_with_random(card.clone(), &mut FixtureRandom),
        Ok(InitializationProgress::AwaitingIdentity)
    );
    assert_eq!(
        session.verify_identity(),
        Ok(InitializationProgress::Completed)
    );
    card.assert_finished();
    assert!(session.has_session_pin());
    session
}

#[test]
fn missing_pin_cannot_authorize_phone_only_random() {
    let session = v012_setup_session();
    session.clear_completed_setup_pin().unwrap();
    let card = Arc::new(ScriptCard::new(vec![]));
    assert_eq!(
        session.fetch_card_random_with_random(card.clone(), &mut FixtureRandom),
        Err(InitializationError::NotReady)
    );
    card.assert_finished();
    assert_eq!(
        session.confirm_phone_only(true),
        Err(InitializationError::NotReady)
    );
    assert!(!session.phone_only_confirmed().unwrap());
    assert_eq!(
        session.card_random_availability(),
        Err(InitializationError::NotReady)
    );
}

fn v012_random_tap_steps(pki_step: Step) -> Vec<Step> {
    let mut steps = prefix("setup_unseeded");
    steps.push(Step::empty(0x42));
    steps.push(pki_step);
    steps
}

#[test]
fn v012_fetches_and_verifies_card_random_via_challenge_response_pki() {
    let init = json("init");
    let pki = &init["challenge_response_pki"];
    let session = v012_setup_session();
    let card = Arc::new(ScriptCard::new(v012_random_tap_steps(Step::ok(
        0x9A,
        bytes(&pki["valid_response_plaintext_hex"]),
    ))));
    assert_eq!(
        session.fetch_card_random_with_random(card.clone(), &mut FixtureRandom),
        Ok(InitializationProgress::Completed)
    );
    card.assert_finished();
    assert_eq!(
        session.card_random_availability(),
        Ok(crate::CardRandomAvailability::Collected)
    );
    let random = session.take_card_random().expect("collected card random");
    assert_eq!(
        random.into_bytes().as_slice(),
        bytes(&pki["card_random_hex_test_only"]).as_slice()
    );
    assert_eq!(
        session.take_card_random().unwrap_err(),
        InitializationError::NotReady
    );
    assert!(card.commands().iter().all(|cmd| cmd[1] != 0x30));
    let pki_apdus: Vec<Vec<u8>> = card
        .commands()
        .into_iter()
        .filter(|cmd| cmd[1] == 0x9A)
        .collect();
    assert_eq!(pki_apdus.len(), 1);
    assert_eq!(
        pki_apdus[0].as_slice(),
        bytes(&pki["synthetic_plain_apdu_from_pysatochip"]).as_slice()
    );
}

#[test]
fn v012_challenge_response_pki_vector_cases_and_retry_pin_lifecycle() {
    let init = json("init");
    let pki = &init["challenge_response_pki"];
    let valid = bytes(&pki["valid_response_plaintext_hex"]);
    for case in pki["cases"].as_array().unwrap() {
        let id = case["id"].as_str().unwrap();
        if id == "collected" {
            continue;
        }
        let session = v012_setup_session();
        let step = match id {
            "sw_9c06" => Step::sw(0x9A, 0x9C06),
            "sw_9c21" => Step::sw(0x9A, 0x9C21),
            "sw_6d00" => Step::sw(0x9A, 0x6D00),
            "short_33" => Step::ok(0x9A, valid[..33].to_vec()),
            "trailing_byte" => {
                let mut mutated = valid.clone();
                mutated.push(0x00);
                Step::ok(0x9A, mutated)
            }
            "wrong_key_signature" => {
                Step::ok(0x9A, bytes(&pki["wrong_key_response_plaintext_hex"]))
            }
            "wrong_challenge_signature" => {
                Step::ok(0x9A, bytes(&pki["wrong_challenge_response_plaintext_hex"]))
            }
            other => panic!("unexpected vector case {other}"),
        };
        let card = Arc::new(ScriptCard::new(v012_random_tap_steps(step)));
        assert_eq!(
            session.fetch_card_random_with_random(card.clone(), &mut FixtureRandom),
            Ok(InitializationProgress::AwaitingRiskConfirmation),
            "case {id}"
        );
        card.assert_finished();
        let expected_avail = match case["expect"].as_str().unwrap() {
            "Unavailable" => crate::CardRandomAvailability::Unavailable,
            "Failed" => crate::CardRandomAvailability::Failed,
            other => panic!("unexpected availability {other}"),
        };
        assert_eq!(
            session.card_random_availability(),
            Ok(expected_avail),
            "case {id}"
        );
        assert_eq!(
            session.take_card_random().unwrap_err(),
            InitializationError::NotReady
        );
        if case["pin"].as_str() == Some("erase") {
            assert!(!session.has_session_pin(), "case {id} must erase PIN");
        }
        if expected_avail == crate::CardRandomAvailability::Unavailable {
            assert_eq!(
                session.confirm_phone_only(true),
                Ok(InitializationProgress::Completed)
            );
            assert_eq!(session.phone_only_confirmed(), Ok(true));
        }
    }

    // Communication failure retains the session PIN and allows retry on the locked card.
    let session = v012_setup_session();
    let lost_card = Arc::new(ScriptCard::new(v012_random_tap_steps(Step::lost(0x9A))));
    assert_eq!(
        session.fetch_card_random_with_random(lost_card.clone(), &mut FixtureRandom),
        Ok(InitializationProgress::AwaitingRiskConfirmation)
    );
    lost_card.assert_finished();
    assert!(session.has_session_pin());
    let retry_card = Arc::new(ScriptCard::new(v012_random_tap_steps(Step::ok(
        0x9A, valid,
    ))));
    assert_eq!(
        session.retry_card_random_with_random(retry_card.clone(), &mut FixtureRandom),
        Ok(InitializationProgress::Completed)
    );
    retry_card.assert_finished();
}

#[test]
fn v012_begin_write_reuses_locked_identity_and_session_pin() {
    let session = v012_setup_session();
    let vector = json("readback");
    let seed = Box::new(Zeroizing::new(
        bytes(&vector["seed_hex"]).try_into().unwrap(),
    ));
    let write = session.begin_write(seed, expected()).unwrap();
    assert!(!session.has_session_pin());
    let mut steps = prefix("setup_unseeded");
    steps.extend([
        Step::empty(0x42),
        Step::ok(0x6C, bytes(&vector["import_response"])),
        Step::ok(0x6D, bytes(&vector["account_response"])),
        Step::ok(0x6D, bytes(&vector["parent_response"])),
        Step::ok(0x6D, bytes(&vector["child_response"])),
    ]);
    let write_card = Arc::new(ScriptCard::new(steps));
    assert_eq!(
        write.connect_with_random(write_card.clone(), &mut FixtureRandom),
        Ok(InitializationProgress::AwaitingRiskConfirmation)
    );
    write.confirm_risk(true).unwrap();
    assert_eq!(
        write.write_and_verify(),
        Ok(InitializationProgress::Completed)
    );
    write_card.assert_finished();
}
