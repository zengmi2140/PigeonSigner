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
            "status_disabled" => ("blank_random_disabled", None),
            "status_blocked" => ("blank", None),
            "collected" => (
                "blank",
                Some(response(&f["get_random_response_counter_10"])),
            ),
            "short_31" => (
                "blank",
                Some(response(&f["get_random_short_31_response_counter_10"])),
            ),
            "long_33" => (
                "blank",
                Some(response(&f["get_random_long_33_response_counter_10"])),
            ),
            "bad_padding" => (
                "blank",
                Some(response(&f["get_random_bad_padding_response_counter_10"])),
            ),
            "tag_lost" => ("blank", Some(Err(ChannelError::Disconnected))),
            "timeout" => ("blank", Some(Err(ChannelError::Timeout))),
            _ => {
                let sw = u16::from_str_radix(case["get_random_sw"].as_str().unwrap(), 16).unwrap();
                ("blank", Some(Ok(sw.to_be_bytes().to_vec())))
            }
        };
        let c = first(status, result);
        if id == "status_blocked" {
            lock(&c.replies).front_mut().unwrap().as_mut().unwrap()[17] = 2;
        }
        let s = session();
        connect(&s, &c);
        let progress = s.verify_identity().unwrap();
        assert_eq!(
            format!("{:?}", s.card_random_availability().unwrap()),
            case["expect"].as_str().unwrap(),
            "{id}"
        );
        assert_eq!(lock(&s.secrets).is_some(), case["pin"] == "keep", "{id}");
        assert!(s.setup_sent());
        c.finished();
        let commands = c.commands();
        assert_eq!(
            commands.iter().map(|c| c[1]).collect::<Vec<_>>(),
            if result_is_skipped(id) {
                vec![0xA4, 0x81, 0x2A, 0x42, 0xAD, 0x98]
            } else {
                vec![0xA4, 0x81, 0x2A, 0x42, 0xAD, 0x98, 0x30]
            }
        );
        assert_eq!(
            commands[2],
            hex(&v["setup"]["plain_apdu_from_pysatochip_test_only"])
        );
        assert_eq!(commands[3], b"\xB0\x42\x00\x00\x041234");
        if !result_is_skipped(id) {
            assert_eq!(commands[6], [0xB0, 0x30, 0x20, 0]);
        }
        if id == "collected" {
            assert_eq!(progress, InitializationProgress::Completed);
            let bytes = s.take_card_random().unwrap().into_bytes();
            assert_eq!(bytes.as_slice(), hex(&f["card_random_plaintext_test_only"]));
            assert!(s.take_card_random().is_err());
            assert!(s.retry_card_random(Card::new(vec![])).is_err());
        } else {
            assert_eq!(progress, InitializationProgress::AwaitingRiskConfirmation);
            assert!(s.finish_setup().is_err());
            assert!(s.confirm_risk(true).is_err());
            assert_eq!(
                s.confirm_phone_only(false),
                Err(InitializationError::RiskDeclined)
            );
            assert_eq!(s.progress().unwrap(), progress);
            assert_eq!(
                s.confirm_phone_only(true),
                Ok(InitializationProgress::Completed)
            );
            assert!(lock(&s.secrets).is_none());
            assert!(s.retry_card_random(Card::new(vec![])).is_err());
        }
    }
}
fn result_is_skipped(id: &str) -> bool {
    matches!(id, "status_disabled" | "status_blocked")
}

fn failed(result: Result<Vec<u8>, ChannelError>) -> Arc<InitializationSession> {
    let s = session();
    let c = first("blank", Some(result));
    connect(&s, &c);
    assert_eq!(
        s.verify_identity(),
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
        assert!(lock(&s.secrets).is_none());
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
            let s = session();
            let c = first(
                "blank",
                Some(if collected {
                    response(&vectors()["first_stage"]["get_random_response_counter_10"])
                } else {
                    Err(ChannelError::Timeout)
                }),
            );
            connect(&s, &c);
            s.verify_identity().unwrap();
            if cancel {
                s.cancel();
            } else {
                assert_eq!(
                    s.finish_setup_for_import(),
                    Ok(InitializationProgress::Completed)
                );
            }
            assert!(lock(&s.secrets).is_none());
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
            session()
        };
        let mut c = if retry {
            retry_card(
                "setup_unseeded",
                envelope(
                    &hex(&vectors()["first_stage"]["card_random_plaintext_test_only"]),
                    4,
                ),
            )
        } else {
            first(
                "blank",
                Some(response(
                    &vectors()["first_stage"]["get_random_response_counter_10"],
                )),
            )
        };
        let entered = Arc::new(Barrier::new(2));
        let release = Arc::new(Barrier::new(2));
        Arc::get_mut(&mut c).unwrap().block =
            Some((if retry { 4 } else { 7 }, entered.clone(), release.clone()));
        if !retry {
            connect(&s, &c);
        }
        let worker = {
            let s = s.clone();
            let c = c.clone();
            std::thread::spawn(move || {
                if retry {
                    s.retry_card_random_with_random(c, &mut retry_random())
                } else {
                    s.verify_identity()
                }
            })
        };
        entered.wait();
        assert_eq!(s.verify_identity(), Err(InitializationError::Busy));
        s.cancel();
        assert!(lock(&s.secrets).is_none());
        assert!(lock(&s.card_random).is_none());
        release.wait();
        assert_eq!(worker.join().unwrap(), Err(InitializationError::Ended));
        assert_eq!(s.progress(), Ok(InitializationProgress::Ended));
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
        let mut replies = vec![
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
        if !foreign {
            replies.push(envelope(&hex(&f["card_random_plaintext_test_only"]), 8));
        }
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
            assert_eq!(
                s.take_card_random().unwrap().into_bytes().as_slice(),
                hex(&f["card_random_plaintext_test_only"])
            );
        }
        assert!(!s.setup_sent());
        let commands = c.commands();
        assert!(!commands.iter().any(|c| c[1] == 0x2A));
        assert_eq!(commands.iter().filter(|c| c[1] == 0x42).count(), 1);
        assert!(lock(&s.secrets).is_none());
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
    let s = session();
    let c = first(
        "blank",
        Some(response(
            &vectors()["first_stage"]["get_random_response_counter_10"],
        )),
    );
    connect(&s, &c);
    s.verify_identity().unwrap();
    s.take_card_random().unwrap();
    assert!(s.lifecycle.has(RANDOM_TAKEN));
    s.cancel();
    assert!(s.take_card_random().is_err());
    let s = session();
    let c = first(
        "blank",
        Some(response(
            &vectors()["first_stage"]["get_random_response_counter_10"],
        )),
    );
    connect(&s, &c);
    s.verify_identity().unwrap();
    assert!(!s.lifecycle.has(ENDED));
    s.cancel();
    assert!(matches!(
        s.take_card_random(),
        Err(InitializationError::Ended)
    ));
    assert!(!s.lifecycle.has(RANDOM_TAKEN));
    assert!(lock(&s.card_random).is_none());
}
