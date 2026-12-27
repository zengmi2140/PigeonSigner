//! A-107 external fixtures plus transport scripts for the A-106 lifecycle contract.
use super::*;
use aes::cipher::{BlockModeDecrypt, BlockModeEncrypt, KeyIvInit, block_padding::Pkcs7};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::collections::VecDeque;
use std::sync::{Barrier, atomic::AtomicUsize};

fn vectors() -> Value {
    serde_json::from_str(include_str!(
        "../../../test-vectors/satochip/v0.16/init-vectors.json"
    ))
    .unwrap()
}
fn signer() -> Value {
    serde_json::from_str(include_str!(
        "../../../test-vectors/satochip/v0.16/signer-vectors.json"
    ))
    .unwrap()
}
fn hex(value: &Value) -> Vec<u8> {
    let s = value.as_str().unwrap();
    (0..s.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap())
        .collect()
}
fn response(value: &Value) -> Result<Vec<u8>, ChannelError> {
    let mut bytes = hex(value);
    bytes.extend([0x90, 0]);
    Ok(bytes)
}
fn key() -> Vec<u8> {
    hex(&signer()["channels"]["first_tap"]["session_aes_key_test_only"])
}
fn inner(command: &[u8]) -> Vec<u8> {
    if command[1] != 0x82 {
        return command.to_vec();
    }
    let data = &command[5..];
    let n = u16::from_be_bytes(data[16..18].try_into().unwrap()) as usize;
    let mut bytes = data[18..18 + n].to_vec();
    cbc::Decryptor::<aes::Aes128>::new_from_slices(&key(), &data[..16])
        .unwrap()
        .decrypt_padded::<Pkcs7>(&mut bytes)
        .unwrap()
        .to_vec()
}
// The transport stub re-envelopes externally fixed plaintext at retry counters.
// It never calls product crypto or generates an expected card contribution.
fn envelope(bytes: &[u8], counter: u32) -> Result<Vec<u8>, ChannelError> {
    let mut iv = [0u8; 16];
    iv[12..].copy_from_slice(&counter.to_be_bytes());
    let mut padded = vec![0; bytes.len() + 16];
    padded[..bytes.len()].copy_from_slice(bytes);
    let encrypted = cbc::Encryptor::<aes::Aes128>::new_from_slices(&key(), &iv)
        .unwrap()
        .encrypt_padded::<Pkcs7>(&mut padded, bytes.len())
        .unwrap();
    let mut response = iv.to_vec();
    response.extend_from_slice(&(encrypted.len() as u16).to_be_bytes());
    response.extend_from_slice(encrypted);
    response.extend([0x90, 0]);
    Ok(response)
}
fn random() -> crate::tests::FixedRandom {
    let mut scalar =
        Sha256::digest("PigeonSigner/test-vector/satochip-v0.16/key/first-tap-client-ephemeral")
            .to_vec();
    for byte in scalar.iter_mut().rev() {
        let (value, carry) = byte.overflowing_add(1);
        *byte = value;
        if !carry {
            break;
        }
    }
    let iv = hex(&vectors()["first_stage"]["setup_request_counter_1"])[5..17].to_vec();
    crate::tests::FixedRandom::new(vec![scalar, (0..48).collect(), iv.clone(), iv])
}
fn retry_random() -> crate::tests::FixedRandom {
    let mut rng = random();
    // Reuse the public ephemeral scalar, but skip setup-only RNG requests.
    let mut scalar = vec![0; 32];
    rng.fill_bytes(&mut scalar).unwrap();
    crate::tests::FixedRandom::new(vec![scalar, vec![0; 12]])
}
struct Card {
    replies: Mutex<VecDeque<Result<Vec<u8>, ChannelError>>>,
    commands: Mutex<Vec<Vec<u8>>>,
    closes: AtomicUsize,
    block: Option<(usize, Arc<Barrier>, Arc<Barrier>)>,
}
impl Card {
    fn new(replies: Vec<Result<Vec<u8>, ChannelError>>) -> Arc<Self> {
        Arc::new(Self {
            replies: Mutex::new(replies.into()),
            commands: Mutex::new(vec![]),
            closes: AtomicUsize::new(0),
            block: None,
        })
    }
    fn commands(&self) -> Vec<Vec<u8>> {
        lock(&self.commands)
            .iter()
            .map(|bytes| inner(bytes))
            .collect()
    }
    fn finished(&self) {
        assert!(lock(&self.replies).is_empty());
        assert_eq!(self.closes.load(Ordering::SeqCst), 1);
    }
}
impl CardChannel for Card {
    fn transmit(&self, command: &[u8]) -> Result<Vec<u8>, ChannelError> {
        let count = {
            let mut commands = lock(&self.commands);
            commands.push(command.to_vec());
            commands.len()
        };
        if let Some((index, entered, release)) = &self.block
            && *index == count
        {
            entered.wait();
            release.wait();
        }
        lock(&self.replies).pop_front().expect("unexpected command")
    }
    fn is_connected(&self) -> bool {
        self.closes.load(Ordering::SeqCst) == 0
    }
    fn set_timeout(&self, _: Duration) -> Result<(), ChannelError> {
        Ok(())
    }
    fn close(&self) {
        self.closes.fetch_add(1, Ordering::SeqCst);
    }
}
fn session() -> Arc<InitializationSession> {
    let s = Arc::new(InitializationSession::new_setup_for_profile(
        SecretPin::new(b"1234".to_vec()).unwrap(),
        InitializationPinKind::New,
        CardProfile::V0_16,
    ));
    s.confirm_setup_risk(true).unwrap();
    s
}
fn first(policy: &str, result: Option<Result<Vec<u8>, ChannelError>>) -> Arc<Card> {
    let v = vectors();
    let f = &v["first_stage"];
    let mut replies = vec![
        response(&v["status"][policy]),
        response(&signer()["channels"]["first_tap"]["response_hex"]),
        Ok(vec![0x90, 0]),
        Ok(vec![0x90, 0]),
        response(&f["export_authentikey_response_counter_6"]),
        response(&f["export_pki_pubkey_response_counter_8"]),
    ];
    if let Some(result) = result {
        replies.push(result);
    }
    Card::new(replies)
}
fn connect(s: &InitializationSession, c: &Arc<Card>) {
    assert_eq!(
        s.connect_with_random(c.clone(), &mut random()),
        Ok(InitializationProgress::AwaitingIdentity)
    );
    assert!(s.take_card_random().is_err());
}

fn prepared() -> Arc<InitializationSession> {
    let s = session();
    let c = first("blank", None);
    connect(&s, &c);
    assert_eq!(s.verify_identity(), Ok(InitializationProgress::Completed));
    c.finished();
    s
}

#[test]
fn confirmed_import_erases_seed_before_a_dropped_readback() {
    let v = vectors();
    let setup = prepared();
    let readback: Value = serde_json::from_str(include_str!(
        "../../../test-vectors/satochip/m7-readback.json"
    ))
    .unwrap();
    let expected = ExpectedCardAccount {
        path: "m/84h/1h/0h".parse().unwrap(),
        account_xpub: readback["account_tpub"]
            .as_str()
            .unwrap()
            .parse::<Xpub>()
            .unwrap()
            .encode(),
        child_0_0_public_key: hex(&readback["child_0_0_public_key"]).try_into().unwrap(),
    };
    let write = setup
        .begin_write(
            Box::new(Zeroizing::new(
                hex(&readback["seed_hex"]).try_into().unwrap(),
            )),
            expected,
        )
        .unwrap();
    let card = Card::new(vec![
        response(&v["status"]["setup_unseeded"]),
        response(&signer()["channels"]["first_tap"]["response_hex"]),
        Ok(vec![0x90, 0]),
        envelope(&hex(&v["import_seed"]["response_plaintext"]), 4),
        Err(ChannelError::Timeout),
    ]);
    write
        .connect_with_random(card.clone(), &mut retry_random())
        .unwrap();
    write.confirm_risk(true).unwrap();
    assert_eq!(
        write.write_and_verify(),
        Err(InitializationError::Backend(SatochipError::Channel(
            ChannelError::Timeout
        )))
    );
    card.finished();
    assert_eq!(write.progress(), Ok(InitializationProgress::AwaitingCard));
    assert!(lock(&write.secrets).as_ref().unwrap().seed.is_none());

    let seeded = retry_card("seeded_reject", Err(ChannelError::Timeout));
    write
        .connect_with_random(seeded.clone(), &mut retry_random())
        .unwrap();
    assert_eq!(
        write.write_and_verify(),
        Err(InitializationError::Backend(SatochipError::Channel(
            ChannelError::Timeout
        )))
    );
    assert_eq!(seeded.commands().last().unwrap()[1], 0x6D);
    seeded.finished();

    let empty = Card::new(vec![
        response(&v["status"]["setup_unseeded"]),
        response(&signer()["channels"]["first_tap"]["response_hex"]),
        Ok(vec![0x90, 0]),
    ]);
    write
        .connect_with_random(empty.clone(), &mut retry_random())
        .unwrap();
    assert_eq!(
        write.write_and_verify(),
        Err(InitializationError::ReadbackMismatch)
    );
    assert!(!empty.commands().iter().any(|c| c[1] == 0x6C));
    empty.finished();
}

#[test]
fn all_external_card_random_results_and_pin_lifetimes() {
    let v = vectors();
    let f = &v["first_stage"];
    for case in v["card_random_results"].as_array().unwrap() {
        let id = case["id"].as_str().unwrap();
        if id == "v012_profile" {
            continue;
        }
        let (status, result) = match id {
            "status_disabled" => ("random_disabled", None),
            "status_blocked" => ("setup_unseeded", None),
            "collected" => (
                "setup_unseeded",
                Some(envelope(
                    &external_plain(&f["get_random_response_counter_10"]),
                    4,
                )),
            ),
            "short_31" => (
                "setup_unseeded",
                Some(envelope(
                    &external_plain(&f["get_random_short_31_response_counter_10"]),
                    4,
                )),
            ),
            "long_33" => (
                "setup_unseeded",
                Some(envelope(
                    &external_plain(&f["get_random_long_33_response_counter_10"]),
                    4,
                )),
            ),
            "bad_padding" => (
                "setup_unseeded",
                Some(response(&f["get_random_bad_padding_response_counter_10"])),
            ),
            "tag_lost" => ("setup_unseeded", Some(Err(ChannelError::Disconnected))),
            "timeout" => ("setup_unseeded", Some(Err(ChannelError::Timeout))),
            _ => {
                let sw = u16::from_str_radix(case["get_random_sw"].as_str().unwrap(), 16).unwrap();
                ("setup_unseeded", Some(Ok(sw.to_be_bytes().to_vec())))
            }
        };
        let c = if let Some(result) = result {
            retry_card(status, result)
        } else {
            Card::new(vec![
                response(
                    &v["status"][if id == "status_blocked" {
                        "random_blocked"
                    } else {
                        status
                    }],
                ),
                response(&signer()["channels"]["first_tap"]["response_hex"]),
                Ok(vec![0x90, 0]),
            ])
        };
        let s = prepared();
        let progress = s
            .fetch_card_random_with_random(c.clone(), &mut retry_random())
            .unwrap();
        assert_eq!(
            format!("{:?}", s.card_random_availability().unwrap()),
            case["expect"].as_str().unwrap(),
            "{id}"
        );
        let communication = matches!(id, "tag_lost" | "timeout");
        let keep = case["expect"] != "Failed" || communication;
        assert_eq!(s.has_session_pin(), keep, "{id}");
        c.finished();
        let ins = c.commands().iter().map(|c| c[1]).collect::<Vec<_>>();
        assert_eq!(
            ins,
            if matches!(id, "status_disabled" | "status_blocked") {
                vec![0xA4, 0x81, 0x42]
            } else {
                vec![0xA4, 0x81, 0x42, 0x30]
            }
        );
        if id == "collected" {
            assert_eq!(progress, InitializationProgress::Completed);
            assert_eq!(
                s.take_card_random().unwrap().into_bytes().as_slice(),
                hex(&f["card_random_plaintext_test_only"])
            );
            assert!(s.take_card_random().is_err());
        } else {
            assert_eq!(progress, InitializationProgress::AwaitingRiskConfirmation);
            assert!(s.take_card_random().is_err());
            assert_eq!(
                s.confirm_phone_only(false),
                Err(InitializationError::RiskDeclined)
            );
            assert_eq!(
                s.confirm_phone_only(true),
                Ok(InitializationProgress::Completed)
            );
            assert_eq!(s.has_session_pin(), keep);
        }
    }
}

fn failed(result: Result<Vec<u8>, ChannelError>) -> Arc<InitializationSession> {
    let s = prepared();
    let c = retry_card("setup_unseeded", result);
    assert_eq!(
        s.fetch_card_random_with_random(c.clone(), &mut retry_random()),
        Ok(InitializationProgress::AwaitingRiskConfirmation)
    );
    c.finished();
    s
}
fn retry_card(status: &str, last: Result<Vec<u8>, ChannelError>) -> Arc<Card> {
    Card::new(vec![
        response(&vectors()["status"][status]),
        response(&signer()["channels"]["first_tap"]["response_hex"]),
        Ok(vec![0x90, 0]),
        last,
    ])
}
#[test]
fn retries_require_erased_pin_and_never_resend_setup_or_skip_pin() {
    for error in [
        Err(ChannelError::Timeout),
        Err(ChannelError::Transport),
        Ok(vec![0x9C, 0x06]),
    ] {
        let communication = error.is_err();
        let s = failed(error);
        let last = envelope(
            &hex(&vectors()["first_stage"]["card_random_plaintext_test_only"]),
            4,
        );
        let c = retry_card("setup_unseeded", last);
        if !communication {
            assert_eq!(
                s.retry_card_random_with_random(c.clone(), &mut retry_random()),
                Err(InitializationError::NotReady)
            );
            assert!(c.commands().is_empty());
            s.set_card_random_retry_pin(SecretPin::new(b"1234".to_vec()).unwrap())
                .unwrap();
        }
        assert!(
            s.set_card_random_retry_pin(SecretPin::new(b"1234".to_vec()).unwrap())
                .is_err()
        );
        assert_eq!(
            s.retry_card_random_with_random(c.clone(), &mut retry_random()),
            Ok(InitializationProgress::Completed)
        );
        assert_eq!(
            c.commands().iter().map(|c| c[1]).collect::<Vec<_>>(),
            [0xA4, 0x81, 0x42, 0x30]
        );
        assert!(lock(&s.secrets).is_some());
        c.finished();
        assert_eq!(
            s.take_card_random().unwrap().into_bytes().as_slice(),
            hex(&vectors()["first_stage"]["card_random_plaintext_test_only"])
        );
    }
}

#[test]
fn retry_rejects_changed_profile_identity_and_setup_before_pin() {
    for kind in ["profile", "identity", "blank"] {
        let s = failed(Err(ChannelError::Disconnected));
        let c = match kind {
            "profile" => Card::new(vec![
                Ok(vec![0x90, 0]),
                Ok(vec![0, 12, 0, 5, 5, 1, 1, 1, 0, 0, 1, 1, 0x90, 0]),
            ]),
            "blank" => Card::new(vec![response(&vectors()["status"]["blank"])]),
            _ => {
                let facts: Value = serde_json::from_str(include_str!(
                    "../../../test-vectors/satochip/v0.16/protocol-facts.json"
                ))
                .unwrap();
                let foreign = facts["init_secure_channel"]["cases"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .find(|c| c["id"] == "foreign_authentikey_valid_shape")
                    .unwrap();
                Card::new(vec![
                    response(&vectors()["status"]["setup_unseeded"]),
                    response(&foreign["response_hex"]),
                ])
            }
        };
        assert!(
            s.retry_card_random_with_random(c.clone(), &mut retry_random())
                .is_err()
        );
        assert_eq!(s.progress(), Ok(InitializationProgress::Ended));
        assert!(
            !c.commands()
                .iter()
                .any(|c| matches!(c[1], 0x42 | 0x2A | 0x30))
        );
        assert!(lock(&s.secrets).is_none());
        c.finished();
    }
}

#[test]
fn retry_disconnect_before_random_keeps_waiting_but_wrong_pin_ends() {
    for transport in [ChannelError::Timeout, ChannelError::Transport] {
        for wrong_pin in [false, true] {
            let s = failed(Err(ChannelError::Timeout));
            let mut replies = vec![response(&vectors()["status"]["setup_unseeded"])];
            if wrong_pin {
                replies.extend([
                    response(&signer()["channels"]["first_tap"]["response_hex"]),
                    Ok(vec![0x63, 0xC4]),
                ]);
            } else {
                replies.push(Err(transport));
            }
            let c = Card::new(replies);
            assert!(
                s.retry_card_random_with_random(c.clone(), &mut retry_random())
                    .is_err()
            );
            c.finished();
            assert_eq!(
                s.progress().unwrap(),
                if wrong_pin {
                    InitializationProgress::Ended
                } else {
                    InitializationProgress::AwaitingRiskConfirmation
                }
            );
            assert_eq!(lock(&s.secrets).is_some(), !wrong_pin);
        }
    }
}

#[test]
fn import_and_cancel_discard_collected_or_pending_random() {
    for collected in [false, true] {
        for cancel in [false, true] {
            let s = prepared();
            let c = retry_card(
                "setup_unseeded",
                if collected {
                    envelope(&[7; 32], 4)
                } else {
                    Err(ChannelError::Timeout)
                },
            );
            s.fetch_card_random_with_random(c.clone(), &mut retry_random())
                .unwrap();
            if cancel {
                s.cancel();
            } else {
                s.finish_setup_for_import().unwrap();
            }
            assert_eq!(s.has_session_pin(), !cancel);
            assert!(lock(&s.card_random).is_none());
            assert!(s.take_card_random().is_err());
            c.finished();
        }
    }
}

#[test]
fn canceled_random_response_cannot_publish_or_revive_session() {
    for retry in [false, true] {
        let s = if retry {
            failed(Err(ChannelError::Timeout))
        } else {
            prepared()
        };
        let mut c = retry_card("setup_unseeded", envelope(&[7; 32], 4));
        let entered = Arc::new(Barrier::new(2));
        let release = Arc::new(Barrier::new(2));
        Arc::get_mut(&mut c).unwrap().block = Some((4, entered.clone(), release.clone()));
        let worker = {
            let s = s.clone();
            let c = c.clone();
            std::thread::spawn(move || {
                if retry {
                    s.retry_card_random_with_random(c, &mut retry_random())
                } else {
                    s.fetch_card_random_with_random(c, &mut retry_random())
                }
            })
        };
        entered.wait();
        assert_eq!(s.verify_identity(), Err(InitializationError::Busy));
        s.cancel();
        assert!(!s.has_session_pin());
        release.wait();
        assert_eq!(worker.join().unwrap(), Err(InitializationError::Ended));
        assert!(s.take_card_random().is_err());
        assert!(lock(&s.card_random).is_none());
        c.finished();
    }
}

fn external_plain(value: &Value) -> Vec<u8> {
    let bytes = hex(value);
    let mut encrypted = bytes[18..].to_vec();
    cbc::Decryptor::<aes::Aes128>::new_from_slices(&key(), &bytes[..16])
        .unwrap()
        .decrypt_padded::<Pkcs7>(&mut encrypted)
        .unwrap()
        .to_vec()
}

#[test]
fn existing_pin_skips_setup_and_rejects_foreign_pki_before_random() {
    for foreign in [false, true] {
        let s = InitializationSession::new_setup_for_profile(
            SecretPin::new(b"1234".to_vec()).unwrap(),
            InitializationPinKind::Existing,
            CardProfile::V0_16,
        );
        s.confirm_setup_risk(true).unwrap();
        let v = vectors();
        let f = &v["first_stage"];
        let replies = vec![
            response(&v["status"]["setup_unseeded"]),
            response(&signer()["channels"]["first_tap"]["response_hex"]),
            Ok(vec![0x90, 0]),
            envelope(
                &external_plain(&f["export_authentikey_response_counter_6"]),
                4,
            ),
            envelope(
                &external_plain(
                    &f[if foreign {
                        "foreign_export_pki_pubkey_response_counter_8"
                    } else {
                        "export_pki_pubkey_response_counter_8"
                    }],
                ),
                6,
            ),
        ];
        let c = Card::new(replies);
        assert_eq!(
            s.connect_with_random(c.clone(), &mut retry_random()),
            Ok(InitializationProgress::AwaitingIdentity)
        );
        if foreign {
            assert_eq!(
                s.verify_identity(),
                Err(InitializationError::Backend(
                    SatochipError::IdentityMismatch
                ))
            );
            assert_eq!(s.progress(), Ok(InitializationProgress::Ended));
        } else {
            assert_eq!(s.verify_identity(), Ok(InitializationProgress::Completed));
            assert!(s.take_card_random().is_err());
        }
        assert!(!s.setup_sent());
        let commands = c.commands();
        assert!(!commands.iter().any(|c| c[1] == 0x2A));
        assert_eq!(commands.iter().filter(|c| c[1] == 0x42).count(), 1);
        assert_eq!(s.has_session_pin(), !foreign);
        c.finished();
    }
}

#[test]
fn setup_unknown_cannot_use_random_retry_and_first_profile_mismatch_sends_no_pin() {
    let s = session();
    let c = Card::new(vec![
        response(&vectors()["status"]["blank"]),
        response(&signer()["channels"]["first_tap"]["response_hex"]),
        Err(ChannelError::Disconnected),
    ]);
    assert!(s.connect_with_random(c.clone(), &mut random()).is_err());
    assert!(s.setup_sent());
    c.finished();
    assert_eq!(
        s.retry_card_random(Card::new(vec![])),
        Err(InitializationError::NotReady)
    );
    let again = Card::new(vec![response(&vectors()["status"]["blank"])]);
    assert_eq!(
        s.connect_with_random(again.clone(), &mut random()),
        Err(InitializationError::PartialSetup)
    );
    again.finished();
    let s = session();
    let wrong = Card::new(vec![
        Ok(vec![0x90, 0]),
        Ok(vec![0, 12, 0, 5, 5, 1, 1, 1, 0, 0, 1, 1, 0x90, 0]),
    ]);
    assert_eq!(
        s.connect_with_random(wrong.clone(), &mut random()),
        Err(InitializationError::Backend(SatochipError::ProfileMismatch))
    );
    assert!(!wrong.commands().iter().any(|c| matches!(c[1], 0x42 | 0x2A)));
    wrong.finished();
}

#[test]
fn random_transfer_uses_the_same_atomic_order_as_cancel() {
    for transfer_first in [false, true] {
        let s = prepared();
        let c = retry_card("setup_unseeded", envelope(&[7; 32], 4));
        s.fetch_card_random_with_random(c.clone(), &mut retry_random())
            .unwrap();
        if transfer_first {
            s.take_card_random().unwrap();
        }
        s.cancel();
        assert!(s.take_card_random().is_err());
        assert_eq!(s.lifecycle.has(RANDOM_TAKEN), transfer_first);
        assert!(lock(&s.card_random).is_none());
        c.finished();
    }
}

#[test]
fn setup_retains_authorization_and_each_generation_fetches_on_a_new_tap() {
    let s = session();
    let setup = first("blank", None);
    connect(&s, &setup);
    assert_eq!(s.verify_identity(), Ok(InitializationProgress::Completed));
    setup.finished();
    assert!(lock(&s.secrets).is_some());
    assert!(s.take_card_random().is_err());
    assert!(!setup.commands().iter().any(|c| c[1] == 0x30));
    for byte in [7, 9] {
        let c = retry_card("setup_unseeded", envelope(&[byte; 32], 4));
        assert_eq!(
            s.fetch_card_random_with_random(c.clone(), &mut retry_random()),
            Ok(InitializationProgress::Completed)
        );
        assert_eq!(
            s.take_card_random().unwrap().into_bytes().as_slice(),
            &[byte; 32]
        );
        assert!(s.take_card_random().is_err());
        assert!(lock(&s.secrets).is_some());
        assert_eq!(
            c.commands().iter().map(|c| c[1]).collect::<Vec<_>>(),
            [0xA4, 0x81, 0x42, 0x30]
        );
        c.finished();
    }
    s.cancel();
    assert!(lock(&s.secrets).is_none());
}

fn write_expectation() -> ExpectedCardAccount {
    let v: Value = serde_json::from_str(include_str!(
        "../../../test-vectors/satochip/m7-readback.json"
    ))
    .unwrap();
    let account: Xpub = v["account_tpub"].as_str().unwrap().parse().unwrap();
    let zero = bitcoin::bip32::ChildNumber::Normal { index: 0 };
    let child = account
        .derive_pub(
            &bitcoin::secp256k1::Secp256k1::verification_only(),
            &[zero, zero],
        )
        .unwrap();
    ExpectedCardAccount {
        path: "m/84h/1h/0h".parse().unwrap(),
        account_xpub: account.encode(),
        child_0_0_public_key: child.public_key.serialize(),
    }
}

#[test]
fn write_authorization_moves_once_and_setup_cancel_revokes_the_successor() {
    let setup = prepared();
    let write = setup
        .begin_write(Box::new(Zeroizing::new([0; 64])), write_expectation())
        .unwrap();
    assert!(!setup.has_session_pin());
    assert!(write.has_session_pin());
    assert!(!write.lock_state().unwrap().risk_confirmed);
    assert_eq!(write.write_and_verify(), Err(InitializationError::NotReady));
    assert!(
        setup
            .begin_write(Box::new(Zeroizing::new([0; 64])), write_expectation())
            .is_err()
    );
    assert_eq!(
        setup.lock_state().unwrap().identity,
        write.lock_state().unwrap().identity
    );
    // Revoke the parent before its deferred child cleanup can run.
    setup.lifecycle.end();
    assert!(!write.lifecycle.mark(PIN_SENT));
    setup.cancel();
    assert!(!write.has_session_pin());
    assert!(lock(&write.secrets).is_none());
    assert_eq!(write.progress(), Ok(InitializationProgress::Ended));
}

#[test]
fn cancellation_racing_authorization_transfer_leaves_no_live_write_session() {
    for _ in 0..32 {
        let setup = prepared();
        let ready = Arc::new(Barrier::new(2));
        let worker = {
            let setup = setup.clone();
            let ready = ready.clone();
            std::thread::spawn(move || {
                ready.wait();
                setup.begin_write(Box::new(Zeroizing::new([0; 64])), write_expectation())
            })
        };
        ready.wait();
        setup.cancel();
        if let Ok(write) = worker.join().unwrap() {
            assert!(!write.has_session_pin());
            assert!(lock(&write.secrets).is_none());
        }
        assert!(!setup.has_session_pin());
    }
}

#[test]
fn satochip_v016_get_random_iv_bitflip_and_fail_closed_boundaries() {
    let f = &vectors()["first_stage"];
    let valid_random_apdu =
        envelope(&external_plain(&f["get_random_response_counter_10"]), 4).unwrap();

    // 1. Clean baseline
    let baseline_session = prepared();
    let baseline_card = retry_card("setup_unseeded", Ok(valid_random_apdu.clone()));
    assert_eq!(
        baseline_session
            .fetch_card_random_with_random(baseline_card.clone(), &mut retry_random())
            .unwrap(),
        InitializationProgress::Completed
    );
    let baseline_bytes = baseline_session.take_card_random().unwrap().into_bytes();

    // 2. Flipping IV[0] passes counter/PKCS#7 decryption and silently flips byte 0
    //    of CardRandom because 0x30 has no MAC or embedded signature. Security against
    //    this relies on SHA-256 mixing with phone CSPRNG (docs/zh-CN/protocols/card-interface.md entropy mixing).
    let mut flipped_iv_apdu = valid_random_apdu.clone();
    flipped_iv_apdu[0] ^= 1;
    let flipped_session = prepared();
    let flipped_card = retry_card("setup_unseeded", Ok(flipped_iv_apdu));
    assert_eq!(
        flipped_session
            .fetch_card_random_with_random(flipped_card.clone(), &mut retry_random())
            .unwrap(),
        InitializationProgress::Completed
    );
    let flipped_bytes = flipped_session.take_card_random().unwrap().into_bytes();
    assert_eq!(flipped_bytes[0], baseline_bytes[0] ^ 1);
    assert_eq!(&flipped_bytes[1..], &baseline_bytes[1..]);

    // 3. Ciphertext padding corruption or IV[15] counter mismatch fails closed, collapses
    //    identically to InvalidResponse, does not auto-retry, and immediately erases PIN.
    let mut wrong_counter_apdu = valid_random_apdu.clone();
    wrong_counter_apdu[15] ^= 1;
    let mut bad_padding_apdu = valid_random_apdu;
    let last_ct = bad_padding_apdu.len() - 3;
    bad_padding_apdu[last_ct] ^= 1;

    for bad_apdu in [wrong_counter_apdu, bad_padding_apdu] {
        let s = prepared();
        let c = retry_card("setup_unseeded", Ok(bad_apdu));
        assert_eq!(
            s.fetch_card_random_with_random(c.clone(), &mut retry_random())
                .unwrap(),
            InitializationProgress::AwaitingRiskConfirmation
        );
        assert_eq!(
            s.card_random_availability().unwrap(),
            CardRandomAvailability::Failed
        );
        assert_eq!(
            s.card_random_failure().unwrap(),
            Some(InitializationError::Backend(SatochipError::InvalidResponse))
        );
        assert!(
            !s.has_session_pin(),
            "non-comm failure must erase cached PIN"
        );
        assert!(s.take_card_random().is_err());
        c.finished();
        assert_eq!(
            c.commands().len(),
            4,
            "no automatic retry after decryption/counter error"
        );
    }
}
