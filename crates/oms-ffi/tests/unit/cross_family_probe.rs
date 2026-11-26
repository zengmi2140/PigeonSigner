use crate::{
    CardChannel, CardChannelAdapter, CardChannelError, CardInitCardState, CardModel, CardReadiness,
    CrossFamilyCardProbe, SatochipIdentityStatus, SatochipRegistration, SessionError,
    identify_card_for_management,
};
use std::collections::VecDeque;
use std::sync::{Arc, Mutex};

#[derive(Default)]
struct Traffic {
    commands: Vec<Vec<u8>>,
    closes: u32,
}

struct ScriptedChannel {
    traffic: Arc<Mutex<Traffic>>,
    replies: Mutex<VecDeque<Vec<u8>>>,
}

impl CardChannel for ScriptedChannel {
    fn transmit(&self, apdu: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        self.traffic.lock().unwrap().commands.push(apdu);
        self.replies
            .lock()
            .unwrap()
            .pop_front()
            .ok_or(CardChannelError::Timeout)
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

fn channel(replies: Vec<Vec<u8>>) -> (Arc<CardChannelAdapter>, Arc<Mutex<Traffic>>) {
    let traffic = Arc::new(Mutex::new(Traffic::default()));
    (
        CardChannelAdapter::new(Box::new(ScriptedChannel {
            traffic: traffic.clone(),
            replies: Mutex::new(replies.into()),
        })),
        traffic,
    )
}

fn unhex(value: &str) -> Vec<u8> {
    assert!(value.len().is_multiple_of(2));
    (0..value.len())
        .step_by(2)
        .map(|index| u8::from_str_radix(&value[index..index + 2], 16).expect("hex"))
        .collect()
}

fn with_sw(mut data: Vec<u8>, sw: u16) -> Vec<u8> {
    data.extend_from_slice(&sw.to_be_bytes());
    data
}

fn status_012_seeded() -> Vec<u8> {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/signer-vectors.json"
    ))
    .expect("0.12 vectors");
    unhex(
        values["status"]["response_data_supported_profile"]
            .as_str()
            .expect("0.12 status"),
    )
}

fn status_012_blank() -> Vec<u8> {
    let mut bytes = status_012_seeded();
    bytes[9] = 0; // seeded = 0
    bytes[10] = 0; // setup = 0
    bytes
}

fn status_016_seeded() -> Vec<u8> {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/v0.16/signer-vectors.json"
    ))
    .expect("0.16 vectors");
    unhex(values["status_supported"].as_str().expect("0.16 status"))
}

fn status_016_blank() -> Vec<u8> {
    let mut bytes = status_016_seeded();
    bytes[4..8].fill(0);
    bytes[9] = 0; // seeded = 0
    bytes[10] = 0; // setup = 0
    bytes
}

fn v016_handshake_vector() -> (Vec<u8>, Vec<u8>) {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/v0.16/signer-vectors.json"
    ))
    .expect("0.16 vectors");
    (
        unhex(
            values["channels"]["first_tap"]["response_hex"]
                .as_str()
                .expect("handshake response"),
        ),
        unhex(
            values["channels"]["first_tap"]["authentikey_public_key_compressed"]
                .as_str()
                .expect("authentikey"),
        ),
    )
}

fn keycard_select_vector(name: &str) -> Vec<u8> {
    let values: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/keycard/select-vectors.json"
    ))
    .expect("keycard vectors");
    unhex(
        values["responses"][name]["response"]
            .as_str()
            .expect("response"),
    )
}

fn keycard_ident_response(select: &[u8]) -> Vec<u8> {
    let mut response = select[select.len() - 2 - 98..select.len() - 2].to_vec();
    response.extend_from_slice(&[0x90, 0x00]);
    response
}

#[test]
fn management_identification_detects_satochip_012_016_keycard_and_unknown_without_pin() {
    // 1. Satochip 0.12 blank (NeedsSetup)
    let (card, traffic) = channel(vec![
        with_sw(Vec::new(), 0x9000),
        with_sw(status_012_blank(), 0x9000),
    ]);
    let info = identify_card_for_management(card).expect("0.12 blank");
    assert_eq!(info.model, CardModel::SatochipV0_12);
    assert_eq!(info.readiness, CardReadiness::Uninitialized);
    assert_eq!(info.satochip_state, Some(CardInitCardState::NeedsSetup));
    assert!(info.keycard_state.is_none());
    assert_eq!(traffic.lock().unwrap().commands.len(), 2);
    assert_eq!(traffic.lock().unwrap().closes, 1);

    // 2. Satochip 0.16 seeded (Ready)
    let (card, traffic) = channel(vec![with_sw(status_016_seeded(), 0x9000)]);
    let info = identify_card_for_management(card).expect("0.16 seeded");
    assert_eq!(info.model, CardModel::SatochipV0_16);
    assert_eq!(info.readiness, CardReadiness::Ready);
    assert_eq!(info.satochip_state, Some(CardInitCardState::Seeded));
    assert_eq!(traffic.lock().unwrap().commands.len(), 1);
    assert_eq!(traffic.lock().unwrap().closes, 1);

    // 3. Keycard 4.0 initialized (Satochip SELECT -> 6A82, then Keycard SELECT + IdentApplet)
    let kc_select = keycard_select_vector("initialized_applet_4_0");
    let kc_ident = keycard_ident_response(&kc_select);
    let (card, traffic) = channel(vec![vec![0x6a, 0x82], kc_select, kc_ident]);
    let info = identify_card_for_management(card).expect("keycard ready");
    assert_eq!(info.model, CardModel::Keycard4);
    assert_eq!(info.readiness, CardReadiness::Ready);
    assert!(info.satochip_state.is_none());
    let state = info.keycard_state.expect("keycard state");
    assert!(state.has_identity && state.pin_set && state.has_wallet && state.factory_reset);
    assert_eq!(traffic.lock().unwrap().commands.len(), 3);
    assert_eq!(traffic.lock().unwrap().closes, 1);

    // 4. Keycard 4.0 uninitialized (has identity, no PIN/wallet)
    let kc_uninit = keycard_select_vector("uninitialized_applet_4_0_1");
    let kc_uninit_ident = keycard_ident_response(&kc_uninit);
    let (card, traffic) = channel(vec![vec![0x6a, 0x82], kc_uninit, kc_uninit_ident]);
    let info = identify_card_for_management(card).expect("keycard uninit");
    assert_eq!(info.model, CardModel::Keycard4);
    assert_eq!(info.readiness, CardReadiness::Uninitialized);
    let state = info.keycard_state.expect("keycard state");
    assert!(state.has_identity && !state.pin_set && !state.has_wallet);
    assert_eq!(traffic.lock().unwrap().closes, 1);

    // 5. Keycard 4.0 no identity (Satochip 6A82 -> Keycard main 6985 -> IdentApplet empty 9000)
    let (card, traffic) = channel(vec![vec![0x6a, 0x82], vec![0x69, 0x85], vec![0x90, 0x00]]);
    let info = identify_card_for_management(card).expect("keycard no identity");
    assert_eq!(info.model, CardModel::Keycard4);
    assert_eq!(info.readiness, CardReadiness::Uninitialized);
    let state = info.keycard_state.expect("keycard state");
    assert!(!state.has_identity && !state.pin_set && !state.has_wallet);
    assert_eq!(traffic.lock().unwrap().commands.len(), 3);
    assert_eq!(traffic.lock().unwrap().closes, 1);

    // 6. Satochip bad protocol version (CardUnsupportedVersion) & NFC disabled (0x9C48)
    let mut wrong_protocol = status_012_seeded();
    wrong_protocol[1] = 0x0b;
    let (card, traffic) = channel(vec![
        with_sw(Vec::new(), 0x9000),
        with_sw(wrong_protocol, 0x9000),
    ]);
    assert_eq!(
        identify_card_for_management(card).unwrap_err(),
        SessionError::CardUnsupportedVersion
    );
    assert_eq!(traffic.lock().unwrap().closes, 1);

    let (card, traffic) = channel(vec![with_sw(Vec::new(), 0x9C48)]);
    assert_eq!(
        identify_card_for_management(card).unwrap_err(),
        SessionError::CardNfcDisabled
    );
    assert_eq!(traffic.lock().unwrap().closes, 1);

    // 7. Unknown card (both applets return 6A82)
    let (card, traffic) = channel(vec![vec![0x6a, 0x82], vec![0x6a, 0x82]]);
    assert_eq!(
        identify_card_for_management(card).unwrap_err(),
        SessionError::CardAppletUnavailable
    );
    assert_eq!(traffic.lock().unwrap().closes, 1);
}

#[test]
fn signing_probe_detects_blank_satochip_and_no_identity_keycard_without_pin() {
    // Blank Satochip 0.12 (NeedsSetup) -> Uninitialized, never sends PIN or handshake
    let (card, traffic) = channel(vec![
        with_sw(Vec::new(), 0x9000),
        with_sw(status_012_blank(), 0x9000),
    ]);
    let probe =
        CrossFamilyCardProbe::probe_for_signing(card, vec![], vec![]).expect("blank 0.12 probe");
    assert_eq!(probe.model(), CardModel::SatochipV0_12);
    assert_eq!(probe.readiness(), CardReadiness::Uninitialized);
    assert_eq!(
        probe.satochip_init_state(),
        Some(CardInitCardState::NeedsSetup)
    );
    assert!(probe.take_satochip_probe().is_none());
    assert!(probe.take_keycard_probe().is_none());
    let sent = traffic.lock().unwrap();
    assert_eq!(sent.commands.len(), 2);
    assert!(sent.commands.iter().all(|apdu| apdu[1] != 0x42));
    assert_eq!(sent.closes, 1);
    drop(sent);

    // Blank Satochip 0.16 (NeedsSetup) -> Uninitialized, 1 APDU, zero PIN
    let (card, traffic) = channel(vec![with_sw(status_016_blank(), 0x9000)]);
    let probe =
        CrossFamilyCardProbe::probe_for_signing(card, vec![], vec![]).expect("blank 0.16 probe");
    assert_eq!(probe.model(), CardModel::SatochipV0_16);
    assert_eq!(probe.readiness(), CardReadiness::Uninitialized);
    assert_eq!(
        probe.satochip_init_state(),
        Some(CardInitCardState::NeedsSetup)
    );
    assert_eq!(traffic.lock().unwrap().commands.len(), 1);
    assert_eq!(traffic.lock().unwrap().closes, 1);

    // Blank Keycard 4.0 (no identity) -> Uninitialized, zero PIN
    let (card, traffic) = channel(vec![
        vec![0x6a, 0x82], // SELECT Satochip -> not found
        vec![0x69, 0x85], // SELECT Keycard main -> no identity
        vec![0x69, 0x85], // identify_presence SELECT Keycard main
        vec![0x90, 0x00], // identify_presence SELECT IdentApplet -> empty
    ]);
    let probe =
        CrossFamilyCardProbe::probe_for_signing(card, vec![], vec![]).expect("blank keycard probe");
    assert_eq!(probe.model(), CardModel::Keycard4);
    assert_eq!(probe.readiness(), CardReadiness::Uninitialized);
    let kc = probe.keycard_state().expect("keycard state");
    assert!(!kc.has_identity);
    assert!(probe.take_keycard_probe().is_none());
    let sent = traffic.lock().unwrap();
    assert!(sent.commands.iter().all(|apdu| apdu[1] == 0xA4));
    assert_eq!(sent.closes, 1);
}

#[test]
fn signing_probe_matches_registered_and_unregistered_satochip_016_without_pin() {
    let (handshake, authentikey) = v016_handshake_vector();

    // Unregistered 0.16 -> Ready + UnregisteredV0_16 handle
    let (card, traffic) = channel(vec![
        with_sw(status_016_seeded(), 0x9000),
        with_sw(handshake.clone(), 0x9000),
    ]);
    let probe =
        CrossFamilyCardProbe::probe_for_signing(card, vec![], vec![]).expect("0.16 unregistered");
    assert_eq!(probe.model(), CardModel::SatochipV0_16);
    assert_eq!(probe.readiness(), CardReadiness::Ready);
    let sato = probe.take_satochip_probe().expect("satochip probe");
    assert_eq!(sato.status(), SatochipIdentityStatus::UnregisteredV0_16);
    assert_eq!(
        sato.identity_public_key().as_deref(),
        Some(authentikey.as_slice())
    );
    assert!(sato.can_confirm_unknown_risk());
    assert!(probe.take_satochip_probe().is_none());
    let sent = traffic.lock().unwrap();
    assert_eq!(sent.commands.len(), 2);
    assert_eq!(sent.commands[0][1], 0xA4);
    assert_eq!(sent.commands[1][1], 0x81);
    assert_eq!(sent.closes, 1);
    drop(sent);

    // Registered 0.16 -> Ready + Registered handle
    let (card, traffic) = channel(vec![
        with_sw(status_016_seeded(), 0x9000),
        with_sw(handshake, 0x9000),
    ]);
    let probe = CrossFamilyCardProbe::probe_for_signing(
        card,
        vec![SatochipRegistration {
            model: CardModel::SatochipV0_16,
            identity_public_key: authentikey.clone(),
        }],
        vec![],
    )
    .expect("0.16 registered");
    assert_eq!(probe.model(), CardModel::SatochipV0_16);
    assert_eq!(probe.readiness(), CardReadiness::Ready);
    let sato = probe.take_satochip_probe().expect("satochip probe");
    assert_eq!(sato.status(), SatochipIdentityStatus::Registered);
    assert!(sato.confirm().is_ok());
    assert_eq!(traffic.lock().unwrap().closes, 1);
}

#[test]
fn signing_probe_rejects_invalid_registry_keys_before_any_apdu_and_requires_keycard_handshake() {
    // Malformed registry entry fails before transmitting any APDU and closes channel
    let (card, traffic) = channel(vec![]);
    assert_eq!(
        CrossFamilyCardProbe::probe_for_signing(card, vec![], vec![vec![0u8; 32]]).err(),
        Some(SessionError::InvalidCardIdentity)
    );
    let sent = traffic.lock().unwrap();
    assert!(sent.commands.is_empty());
    assert_eq!(sent.closes, 1);
    drop(sent);

    // Keycard with identity must pass v2 handshake (OPEN SECURE CHANNEL 0x10) before returning probe
    let kc_select = keycard_select_vector("initialized_applet_4_0");
    let (card, traffic) = channel(vec![vec![0x6a, 0x82], kc_select]);
    assert_eq!(
        CrossFamilyCardProbe::probe_for_signing(card, vec![], vec![]).err(),
        Some(SessionError::CardChannelFailed)
    );
    let sent = traffic.lock().unwrap();
    assert_eq!(
        sent.commands.iter().map(|c| c[1]).collect::<Vec<_>>(),
        vec![0xA4, 0xA4, 0x10]
    );
    assert_eq!(sent.closes, 1);
    drop(sent);

    // Unknown card (both applets absent) returns CardAppletUnavailable
    let (card, traffic) = channel(vec![vec![0x6a, 0x82], vec![0x6a, 0x82]]);
    assert_eq!(
        CrossFamilyCardProbe::probe_for_signing(card, vec![], vec![]).err(),
        Some(SessionError::CardAppletUnavailable)
    );
    assert_eq!(traffic.lock().unwrap().closes, 1);
}

#[test]
fn enrollment_selects_only_the_requested_applet() {
    let satochip_select = unhex("00a40400085361746f43686970");
    let keycard_select = unhex("00a4040009a0000008040001010100");
    let keycard_ident_select = unhex("00a4040009a0000008040001040100");

    let (card, traffic) = channel(vec![with_sw(status_016_blank(), 0x9000)]);
    let probe = CrossFamilyCardProbe::probe_selected_family(
        card,
        vec![],
        vec![],
        crate::CardFamily::Satochip,
    )
    .expect("selected Satochip");
    assert_eq!(probe.model(), CardModel::SatochipV0_16);
    assert_eq!(probe.readiness(), CardReadiness::Uninitialized);
    assert_eq!(
        traffic.lock().unwrap().commands,
        std::slice::from_ref(&satochip_select)
    );
    assert_eq!(traffic.lock().unwrap().closes, 1);

    let (card, traffic) = channel(vec![unhex("6985"), unhex("6985"), unhex("9000")]);
    let probe = CrossFamilyCardProbe::probe_selected_family(
        card,
        vec![],
        vec![],
        crate::CardFamily::Keycard,
    )
    .expect("selected Keycard");
    assert_eq!(probe.model(), CardModel::Keycard4);
    assert_eq!(probe.readiness(), CardReadiness::Uninitialized);
    assert_eq!(
        traffic.lock().unwrap().commands,
        [
            keycard_select.clone(),
            keycard_select.clone(),
            keycard_ident_select
        ]
    );
    assert_eq!(traffic.lock().unwrap().closes, 1);

    for (family, select) in [
        (crate::CardFamily::Satochip, satochip_select),
        (crate::CardFamily::Keycard, keycard_select),
    ] {
        let (card, traffic) = channel(vec![unhex("6a82")]);
        assert_eq!(
            CrossFamilyCardProbe::probe_selected_family(card, vec![], vec![], family).err(),
            Some(SessionError::CardAppletUnavailable)
        );
        assert_eq!(traffic.lock().unwrap().commands, [select]);
        assert_eq!(traffic.lock().unwrap().closes, 1);
    }
}
