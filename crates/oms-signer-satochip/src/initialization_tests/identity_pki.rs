use super::*;

#[test]
fn initialization_identity_verification_consumes_both_card_responses_before_risk() {
    let session = session(InitializationPinKind::Existing);
    let card = Arc::new(ScriptCard::new(first_steps(false)));
    assert_eq!(
        session.connect_with_random(card.clone(), &mut FixtureRandom),
        Ok(InitializationProgress::AwaitingIdentity)
    );
    assert_eq!(
        session.confirm_risk(true),
        Err(InitializationError::NotReady)
    );
    assert_eq!(
        session.verify_identity(),
        Ok(InitializationProgress::AwaitingRiskConfirmation)
    );
    assert_eq!(
        session.write_and_verify(),
        Err(InitializationError::NotReady)
    );
    assert_eq!(
        session.verify_identity(),
        Err(InitializationError::NotReady)
    );
    assert!(!card.commands().iter().any(|c| c[1] == 0x6C));
    card.assert_finished();
}

#[test]
fn initialization_identity_replays_all_external_positive_and_negative_vectors() {
    let vectors = json("init");
    let cases = vectors["identity"]["cases"].as_array().unwrap();
    let wrong_length_response = bytes(
        &cases
            .iter()
            .find(|case| case["id"] == "wrong_authentikey_x_length")
            .unwrap()["authentikey_response_hex"],
    );
    assert!(
        wrong_length_response.len() >= 2 + 32 + 2 + 8,
        "wrong-length vector must pass the parser minimum-size guard"
    );
    assert_eq!(&wrong_length_response[..2], &[0, 31]);
    let alternate = cases
        .iter()
        .find(|case| case["id"] == "different_authentikey")
        .unwrap();
    for case in cases {
        let Some(id) = case["id"].as_str() else {
            continue;
        };
        if case["pki_response_hex"].is_null() || id == "risk_confirmation_declined" {
            continue;
        }
        let session = session(InitializationPinKind::Existing);
        let mut steps = prefix("setup_unseeded");
        steps.push(Step::empty(0x42));
        let mut pki = bytes(&case["pki_response_hex"]);
        let mut auth = bytes(&case["authentikey_response_hex"]);
        if id == "different_handshake_key" {
            // Both responses agree with the independently signed alternate
            // identity; the pinned handshake remains signed by the original.
            let key = PublicKey::from_slice(&bytes(&case["handshake_key_hex"])).unwrap();
            pki = key.serialize_uncompressed().to_vec();
            auth = bytes(&alternate["authentikey_response_hex"]);
        }
        let valid_pki =
            pki.len() == 65 && pki.first() == Some(&4) && PublicKey::from_slice(&pki).is_ok();
        steps.push(Step::ok(0x98, pki));
        if valid_pki {
            steps.push(Step::ok(0xAD, auth));
        }
        let card = Arc::new(ScriptCard::new(steps));
        assert_eq!(
            session.connect_with_random(card.clone(), &mut FixtureRandom),
            Ok(InitializationProgress::AwaitingIdentity)
        );
        let result = session.verify_identity();
        if case["expect"] == "accept" {
            assert_eq!(
                result,
                Ok(InitializationProgress::AwaitingRiskConfirmation),
                "{id}"
            );
            assert_eq!(
                session.confirm_risk(false),
                Err(InitializationError::RiskDeclined)
            );
        } else {
            assert!(result.is_err(), "{id}");
        }
        assert_eq!(
            session.progress(),
            Ok(InitializationProgress::Ended),
            "{id}"
        );
        assert_eq!(
            session.termination(),
            InitializationTermination::SeedNotSent,
            "{id}"
        );
        assert!(session.write_and_verify().is_err(), "{id}");
        let commands = card.commands();
        assert!(
            !commands.iter().any(|c| matches!(c[1], 0x6C | 0x93 | 0x9A)),
            "{id}"
        );
        card.assert_finished();
    }
}

#[test]
fn initialization_identity_rejects_bad_pki_lengths_prefix_and_curve_point() {
    let valid = bytes(&json("init")["identity"]["cases"][0]["pki_response_hex"]);
    let mut extended = valid.clone();
    extended.push(0);
    let mut compressed = valid.clone();
    compressed[0] = 0x02;
    let mut off_curve = vec![0; 65];
    off_curve[0] = 0x04;
    for bad in [
        vec![],
        valid[..64].to_vec(),
        extended,
        compressed,
        off_curve,
    ] {
        let session = session(InitializationPinKind::Existing);
        let mut steps = prefix("setup_unseeded");
        steps.push(Step::empty(0x42));
        steps.push(Step::ok(0x98, bad));
        let card = Arc::new(ScriptCard::new(steps));
        session
            .connect_with_random(card.clone(), &mut FixtureRandom)
            .unwrap();
        assert!(session.verify_identity().is_err());
        assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
        assert!(!card.commands().iter().any(|c| matches!(c[1], 0xAD | 0x6C)));
        card.assert_finished();
    }
}

#[test]
fn initialization_identity_unexpected_status_ends_without_seed_write() {
    for ins in [0x98, 0xAD] {
        for sw in [0x9C06, 0x9C04, 0x6700, 0x6F00] {
            let session = session(InitializationPinKind::Existing);
            let mut steps = prefix("setup_unseeded");
            steps.push(Step::empty(0x42));
            if ins == 0xAD {
                steps.push(identity_steps().remove(0));
            }
            steps.push(Step::sw(ins, sw));
            let card = Arc::new(ScriptCard::new(steps));
            session
                .connect_with_random(card.clone(), &mut FixtureRandom)
                .unwrap();
            assert!(session.verify_identity().is_err());
            assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
            assert_eq!(
                session.termination(),
                InitializationTermination::SeedNotSent
            );
            assert!(!card.commands().iter().any(|c| c[1] == 0x6C));
            card.assert_finished();
        }
    }
}

#[test]
fn initialization_identity_cancel_discards_late_response_and_rejects_concurrent_actions() {
    for ins in [0x98, 0xAD] {
        let session = session(InitializationPinKind::Existing);
        let entered = Arc::new(Barrier::new(2));
        let release = Arc::new(Barrier::new(2));
        let mut raw = ScriptCard::new(first_steps(false));
        raw.block = Some((ins, entered.clone(), release.clone()));
        let card = Arc::new(raw);
        session
            .connect_with_random(card.clone(), &mut FixtureRandom)
            .unwrap();
        let worker = {
            let session = session.clone();
            std::thread::spawn(move || session.verify_identity())
        };
        entered.wait();
        assert_eq!(session.verify_identity(), Err(InitializationError::Busy));
        assert_eq!(session.confirm_risk(true), Err(InitializationError::Busy));
        assert_eq!(session.write_and_verify(), Err(InitializationError::Busy));
        assert_eq!(session.cancel(), InitializationTermination::SeedNotSent);
        release.wait();
        assert_eq!(worker.join().unwrap(), Err(InitializationError::Ended));
        assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
        assert!(!card.commands().iter().any(|c| c[1] == 0x6C));
        assert_eq!(card.closes.load(Ordering::SeqCst), 1);
    }
}

#[test]
fn initialization_identity_rejects_opposite_y_for_same_x() {
    let session = session(InitializationPinKind::Existing);
    let mut steps = prefix("setup_unseeded");
    steps.push(Step::empty(0x42));
    let mut identity = identity_steps();
    let original = identity[0].response.as_ref().unwrap();
    let key = PublicKey::from_slice(original).unwrap();
    let opposite = key.negate(&bitcoin::secp256k1::Secp256k1::verification_only());
    let opposite = opposite.serialize_uncompressed();
    assert_eq!(&opposite[1..33], &original[1..33]);
    assert_ne!(&opposite[33..], &original[33..]);
    identity[0].response = Ok(opposite.to_vec());
    steps.extend(identity);
    let card = Arc::new(ScriptCard::new(steps));
    session
        .connect_with_random(card.clone(), &mut FixtureRandom)
        .unwrap();
    assert_eq!(
        session.verify_identity(),
        Err(InitializationError::Backend(
            SatochipError::IdentityMismatch
        ))
    );
    assert_eq!(session.progress(), Ok(InitializationProgress::Ended));
    assert!(!card.commands().iter().any(|c| c[1] == 0x6C));
    card.assert_finished();
}

#[test]
fn v016_initialization_external_status_is_recognized() {
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/v0.16/init-vectors.json"
    ))
    .unwrap();
    let card = ScriptCard::new(vec![Step::ok(0xA4, bytes(&vectors["status"]["blank"]))]);
    assert_eq!(
        InitializationSession::inspect_for_profile(&card, crate::CardProfile::V0_16),
        Ok(InitializationCardState::NeedsSetup)
    );
}

#[test]
fn initialization_inspect_auto_reads_the_profile_from_the_response_shape() {
    let v012 = ScriptCard::new(vec![Step::empty(0xA4), Step::ok(0x3C, status("not_setup"))]);
    assert_eq!(
        InitializationSession::inspect_auto(&v012),
        Ok((
            crate::CardProfile::V0_12,
            InitializationCardState::NeedsSetup
        ))
    );
    assert_eq!(v012.commands().len(), 2);
    assert!(!v012.is_connected());

    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/v0.16/init-vectors.json"
    ))
    .unwrap();
    let v016 = ScriptCard::new(vec![Step::ok(0xA4, bytes(&vectors["status"]["blank"]))]);
    assert_eq!(
        InitializationSession::inspect_auto(&v016),
        Ok((
            crate::CardProfile::V0_16,
            InitializationCardState::NeedsSetup
        ))
    );
    assert_eq!(v016.commands().len(), 1);
    assert!(!v016.is_connected());
}

#[test]
fn initialization_inspect_auto_rejects_an_unknown_shape() {
    let card = ScriptCard::new(vec![
        Step::empty(0xA4),
        Step::ok(0x3C, vec![0, 12, 0, 9, 5, 1, 1, 1, 0, 1, 1, 1]),
    ]);
    assert_eq!(
        InitializationSession::inspect_auto(&card),
        Err(InitializationError::Backend(
            SatochipError::UnsupportedApplet
        ))
    );
    assert!(!card.is_connected());
}

#[test]
fn seed_import_to_substituted_satochip_is_rejected_before_pin_or_seed() {
    let wrong_expected: [u8; 33] = bytes(&serde_json::json!(
        "02c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5"
    ))
    .try_into()
    .expect("valid key");

    // 0.12 NeedsSeed card whose handshake Authentikey differs from the locked expected_authentikey.
    let v012_handshake = {
        let v: serde_json::Value = serde_json::from_str(include_str!(
            "../../../../test-vectors/satochip/crypto-vectors.json"
        ))
        .unwrap();
        bytes(&v["handshake"]["response_payload"])
    };
    let substituted_012 = Arc::new(ScriptCard::new(vec![
        Step::empty(0xA4),
        Step::ok(0x3C, status("setup_unseeded")),
        Step::ok(0x81, v012_handshake.clone()),
    ]));
    let session = InitializationSession::new_for_profile_with_expected_identity(
        Box::new(Zeroizing::new([0x42u8; 64])),
        SecretPin::new(b"123456".to_vec()).unwrap(),
        InitializationPinKind::Existing,
        expected(),
        crate::CardProfile::V0_12,
        Some(wrong_expected),
    )
    .expect("valid expected key");
    let err = session
        .connect(substituted_012.clone())
        .expect_err("substituted 0.12 card must be rejected before PIN/seed");
    assert_eq!(
        err,
        InitializationError::Backend(SatochipError::IdentityMismatch)
    );
    assert!(
        substituted_012.commands().iter().all(|cmd| cmd[1] != 0x82),
        "must not send encrypted PIN, SETUP or IMPORT_SEED to substituted card"
    );
    assert!(!substituted_012.is_connected());

    // 0.16 setup inspect + probe without PIN works even before setup.
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/v0.16/init-vectors.json"
    ))
    .unwrap();
    let signer_vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/v0.16/signer-vectors.json"
    ))
    .unwrap();
    let v016_key: [u8; 33] =
        bytes(&signer_vectors["identity"]["authentikey_public_key_compressed"])
            .try_into()
            .unwrap();
    // A different 0.16 card with a PIN but no seed must also fail before authorization.
    assert_ne!(v016_key, wrong_expected);
    let substituted_016 = Arc::new(ScriptCard::new(vec![
        Step::ok(0xA4, bytes(&vectors["status"]["setup_unseeded"])),
        Step::ok(
            0x81,
            bytes(&signer_vectors["channels"]["first_tap"]["response_hex"]),
        ),
    ]));
    let session = InitializationSession::new_for_profile_with_expected_identity(
        Box::new(Zeroizing::new([0x42u8; 64])),
        SecretPin::new(b"123456".to_vec()).unwrap(),
        InitializationPinKind::Existing,
        expected(),
        crate::CardProfile::V0_16,
        Some(wrong_expected),
    )
    .expect("valid expected key");
    assert_eq!(
        session.connect(substituted_016.clone()).unwrap_err(),
        InitializationError::Backend(SatochipError::IdentityMismatch)
    );
    assert_eq!(substituted_016.commands().len(), 2);
    assert!(!substituted_016.is_connected());

    let blank_v016 = ScriptCard::new(vec![
        Step::ok(0xA4, bytes(&vectors["status"]["blank"])),
        Step::ok(
            0x81,
            bytes(&signer_vectors["channels"]["first_tap"]["response_hex"]),
        ),
    ]);
    let (profile, state, probe) = crate::inspect_initialization_card_with_identity(
        &blank_v016,
        None,
        &[(crate::CardProfile::V0_16, v016_key)],
    )
    .expect("0.16 inspect with identity probe succeeds without PIN");
    assert_eq!(profile, crate::CardProfile::V0_16);
    assert_eq!(state, InitializationCardState::NeedsSetup);
    assert_eq!(
        probe,
        crate::InitializationIdentityProbe::Matched {
            authentikey: v016_key
        }
    );
    assert!(blank_v016.commands().iter().all(|cmd| cmd[1] != 0x82));
}
