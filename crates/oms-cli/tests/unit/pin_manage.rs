//! jCardSim pin-change & signing lifecycle checks for Satochip v0.12 and v0.16.
use super::*;
use bitcoin::hashes::{Hash, sha256};
use bitcoin::secp256k1::{Message, PublicKey, Secp256k1};
use oms_signer_api::{
    CancellationToken, SignOutcome, SignProgressListener, SignatureAlgorithm, Signer, SigningItem,
    SigningPlan,
};
use oms_signer_satochip::{ConfirmedCardIdentity, SatochipSigner, SecretPin};
use std::sync::Mutex;

#[derive(Default)]
struct Results(Mutex<Vec<oms_signer_api::ItemResult>>);
impl SignProgressListener for Results {
    fn on_item(&self, item: oms_signer_api::ItemResult) {
        self.0.lock().expect("results lock").push(item);
    }
}

fn init_simulator(
    simulator: &Arc<crate::simulator::Simulator>,
    profile: CardModel,
) -> CardInitAccount {
    let mut console =
        ScriptedConsole::new(&[], &["", "yes", "", "yes"]).with_setup_and_backup(b"123456", true);
    let initialized = run(
        &mut console,
        &mut SimulatorCards(simulator.clone()),
        &Options {
            profile,
            ..signet_options()
        },
    )
    .expect("simulator initializes cleanly");
    assert_matches_vector(&initialized);
    initialized
}

fn assert_pin_unlocks_and_signs(
    simulator: &Arc<crate::simulator::Simulator>,
    profile: CardModel,
    authentikey: &[u8; 33],
    old_pins: &[&[u8]],
    current_pin: &[u8],
    initialized: &CardInitAccount,
) {
    let backend_profile = crate::backend_profile(profile).unwrap();
    let identity =
        ConfirmedCardIdentity::from_trusted_authentikey_for_profile(authentikey, backend_profile)
            .unwrap();

    for old in old_pins {
        let ch = CardChannelAdapter::new(Box::new(simulator.tap().unwrap()));
        let err = SatochipSigner::authorize(
            ch,
            SecretPin::new(old.to_vec()).unwrap(),
            ConfirmedCardIdentity::from_trusted_authentikey_for_profile(
                authentikey,
                backend_profile,
            )
            .unwrap(),
        );
        assert!(err.is_err(), "old PIN must no longer unlock card");
    }

    let ch = CardChannelAdapter::new(Box::new(simulator.tap().unwrap()));
    let signer =
        SatochipSigner::authorize(ch, SecretPin::new(current_pin.to_vec()).unwrap(), identity)
            .expect("new PIN unlocks signer cleanly");

    let account = signer
        .get_account(&"m/84'/1'/0'".parse().unwrap())
        .expect("read BIP84 account");
    let xpub = bitcoin::bip32::Xpub {
        network: bitcoin::NetworkKind::Test,
        depth: 3,
        parent_fingerprint: account.parent_fingerprint.into(),
        child_number: bitcoin::bip32::ChildNumber::from_hardened_idx(0).unwrap(),
        public_key: PublicKey::from_slice(&account.public_key).unwrap(),
        chain_code: account.chain_code.into(),
    };
    assert_eq!(xpub.to_string(), initialized.account_xpub);

    let child_path: oms_signer_api::DerivationPath = "m/84'/1'/0'/0/0".parse().unwrap();
    let child_account = signer.get_account(&child_path).unwrap();
    assert_eq!(
        child_account.public_key.as_slice(),
        initialized.child_0_0_public_key.as_slice()
    );

    let digest = sha256::Hash::hash(b"PigeonSigner PIN-change simulator digest").to_byte_array();
    let plan = SigningPlan::new(vec![SigningItem {
        id: 0,
        path: child_path,
        sighash: digest,
        expected_public_key: child_account.public_key,
        algorithm: SignatureAlgorithm::Ecdsa,
        bip86_output_key: None,
    }])
    .unwrap();
    let results = Results::default();
    assert_eq!(
        signer
            .sign(&plan, &results, &CancellationToken::new())
            .unwrap(),
        SignOutcome::Completed
    );
    let results = results.0.into_inner().unwrap();
    let sig =
        bitcoin::secp256k1::ecdsa::Signature::from_der(&results[0].outcome.as_ref().unwrap().bytes)
            .unwrap();
    Secp256k1::verification_only()
        .verify_ecdsa(
            &Message::from_digest(digest),
            &sig,
            &PublicKey::from_slice(&child_account.public_key).unwrap(),
        )
        .expect("post-PIN-change signature verifies cleanly");
    signer.end_session();
}

#[test]
#[ignore = "requires pinned 0.12 simulator; no physical card"]
fn simulator_v012_change_pin_and_sign_lifecycle() {
    assert!(std::env::var_os("OMS_P8_PHYSICAL_CARD").is_none());
    let simulator = simulator();
    let initialized = init_simulator(&simulator, CardModel::SatochipV0_12);

    // Stage 1: unregistered 0.12 first-use change PIN ("123456" -> "654321")
    let first_use = oms_ffi::CardCredentialSession::new(vec![], vec![], false).unwrap();
    let probe1 = first_use
        .probe_card(CardChannelAdapter::new(Box::new(simulator.tap().unwrap())))
        .unwrap();
    assert_eq!(probe1.model, CardModel::SatochipV0_12);
    assert!(probe1.initialized);
    assert!(probe1.seeded);
    assert!(!probe1.registered);
    assert!(probe1.requires_first_use_risk_confirmation);
    assert_eq!(
        first_use.step(),
        oms_ffi::CardCredentialStep::ConfirmFirstUseRisk
    );
    assert_eq!(
        first_use.stage_old_pin(b"123456".to_vec()),
        Err(oms_ffi::SessionError::CardFirstUseRiskNotConfirmed)
    );
    first_use.confirm_first_use_risk(true).unwrap();

    // Wrong old PIN fails once cleanly with remaining tries and does not change PIN.
    first_use.stage_old_pin(b"000000".to_vec()).unwrap();
    first_use.stage_new_pin(b"654321".to_vec()).unwrap();
    first_use.confirm_new_pin(b"654321".to_vec()).unwrap();
    assert!(matches!(
        first_use.submit_on_card(CardChannelAdapter::new(Box::new(simulator.tap().unwrap()))),
        Err(oms_ffi::SessionError::CardWrongPin { remaining: 4 })
    ));

    first_use.stage_old_pin(b"123456".to_vec()).unwrap();
    first_use.stage_new_pin(b"654321".to_vec()).unwrap();
    first_use.confirm_new_pin(b"654321".to_vec()).unwrap();
    let res1 = first_use
        .submit_on_card(CardChannelAdapter::new(Box::new(simulator.tap().unwrap())))
        .expect("v0.12 first-use change PIN succeeds");
    let authentikey: [u8; 33] = res1
        .identity_public_key
        .expect("bound key")
        .try_into()
        .unwrap();

    // Stage 2: registered 0.12 locked-identity change PIN ("654321" -> "246810")
    let registered_session = oms_ffi::CardCredentialSession::new(
        vec![oms_ffi::SatochipRegistration {
            model: CardModel::SatochipV0_12,
            identity_public_key: authentikey.to_vec(),
        }],
        vec![],
        false,
    )
    .unwrap();
    let probe2 = registered_session
        .probe_card(CardChannelAdapter::new(Box::new(simulator.tap().unwrap())))
        .unwrap();
    assert!(probe2.registered);
    assert!(!probe2.requires_first_use_risk_confirmation);
    registered_session
        .stage_old_pin(b"654321".to_vec())
        .unwrap();
    registered_session
        .stage_new_pin(b"246810".to_vec())
        .unwrap();
    registered_session
        .confirm_new_pin(b"246810".to_vec())
        .unwrap();
    registered_session
        .submit_on_card(CardChannelAdapter::new(Box::new(simulator.tap().unwrap())))
        .expect("registered v0.12 change PIN succeeds");

    assert_pin_unlocks_and_signs(
        &simulator,
        CardModel::SatochipV0_12,
        &authentikey,
        &[b"123456", b"654321"],
        b"246810",
        &initialized,
    );
}

#[test]
#[ignore = "requires pinned 0.16 simulator; no physical card"]
fn simulator_v016_change_pin_and_sign_lifecycle() {
    assert!(std::env::var_os("OMS_P8_PHYSICAL_CARD").is_none());
    let simulator = modern_simulator();
    let initialized = init_simulator(&simulator, CardModel::SatochipV0_16);

    // Stage 1: unregistered 0.16 locks handshake Authentikey before old PIN ("123456" -> "654321")
    let unreg = oms_ffi::CardCredentialSession::new(vec![], vec![], false).unwrap();
    let probe1 = unreg
        .probe_card(CardChannelAdapter::new(Box::new(simulator.tap().unwrap())))
        .unwrap();
    assert_eq!(probe1.model, CardModel::SatochipV0_16);
    assert!(probe1.initialized);
    assert!(probe1.seeded);
    assert!(!probe1.registered);
    assert!(!probe1.requires_first_use_risk_confirmation);
    let authentikey: [u8; 33] = probe1
        .identity_public_key
        .expect("v0.16 Authentikey recovered without PIN")
        .try_into()
        .unwrap();

    unreg.stage_old_pin(b"000000".to_vec()).unwrap();
    unreg.stage_new_pin(b"654321".to_vec()).unwrap();
    unreg.confirm_new_pin(b"654321".to_vec()).unwrap();
    assert!(matches!(
        unreg.submit_on_card(CardChannelAdapter::new(Box::new(simulator.tap().unwrap()))),
        Err(oms_ffi::SessionError::CardWrongPin { .. })
    ));

    unreg.stage_old_pin(b"123456".to_vec()).unwrap();
    unreg.stage_new_pin(b"654321".to_vec()).unwrap();
    unreg.confirm_new_pin(b"654321".to_vec()).unwrap();
    unreg
        .submit_on_card(CardChannelAdapter::new(Box::new(simulator.tap().unwrap())))
        .expect("unregistered v0.16 change PIN succeeds");

    // Stage 2: registered 0.16 locked-identity change PIN ("654321" -> "246810")
    let reg = oms_ffi::CardCredentialSession::new(
        vec![oms_ffi::SatochipRegistration {
            model: CardModel::SatochipV0_16,
            identity_public_key: authentikey.to_vec(),
        }],
        vec![],
        false,
    )
    .unwrap();
    let probe2 = reg
        .probe_card(CardChannelAdapter::new(Box::new(simulator.tap().unwrap())))
        .unwrap();
    assert!(probe2.registered);
    reg.stage_old_pin(b"654321".to_vec()).unwrap();
    reg.stage_new_pin(b"246810".to_vec()).unwrap();
    reg.confirm_new_pin(b"246810".to_vec()).unwrap();
    reg.submit_on_card(CardChannelAdapter::new(Box::new(simulator.tap().unwrap())))
        .expect("registered v0.16 change PIN succeeds");

    assert_pin_unlocks_and_signs(
        &simulator,
        CardModel::SatochipV0_16,
        &authentikey,
        &[b"123456", b"654321"],
        b"246810",
        &initialized,
    );
}
