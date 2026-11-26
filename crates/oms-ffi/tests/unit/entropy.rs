use crate::*;

#[test]
fn generation_mode_is_fixed_for_the_entire_ffi_lifetime() {
    let legacy = CardInitGeneration::new(12).unwrap();
    let word = legacy.word_at(0).unwrap();
    assert_eq!(legacy.regenerate_mixed(), Err(CardInitError::InvalidState));
    assert_eq!(legacy.word_at(0), Ok(word));
    let modern = CardInitGeneration::new_mixed(None).unwrap();
    assert_eq!(modern.word_count(), Ok(24));
    let word = modern.word_at(0).unwrap();
    for count in [12, 24] {
        assert_eq!(modern.regenerate(count), Err(CardInitError::InvalidState));
        assert_eq!(modern.word_at(0), Ok(word));
    }
    modern.regenerate_mixed().unwrap();
    assert_eq!(modern.word_count(), Ok(24));
}

use crate::secret::{EntropyState, GenerationMode};
use oms_signer_seed::{ExternalEntropy, GeneratedMnemonic, GenerationError};
use std::sync::{Arc, Barrier, atomic::Ordering};
use zeroize::Zeroizing;

fn entropy() -> Arc<CardEntropyHandle> {
    let vector: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/bip/card-entropy-mix.json"
    ))
    .unwrap();
    let hex = vector["cases"][0]["card_hex"].as_str().unwrap();
    let mut bytes = Zeroizing::new([0; 32]);
    for (i, byte) in bytes.iter_mut().enumerate() {
        *byte = u8::from_str_radix(&hex[2 * i..2 * i + 2], 16).unwrap();
    }
    CardEntropyHandle::new(ExternalEntropy::new(bytes))
}

fn assert_cleared(generator: &CardInitGeneration) {
    let state = generator.generation.lock().unwrap();
    assert!(state.card.is_none());
    assert!(state.mnemonic.is_none());
    assert!(generator.ended.load(Ordering::SeqCst));
}

#[test]
fn entropy_is_consumed_once_and_discard_never_silently_falls_back() {
    let handle = entropy();
    assert_eq!(format!("{handle:?}"), "<redacted>");
    assert_eq!(format!("{:?}", *handle.state.lock().unwrap()), "<redacted>");
    let generator = CardInitGeneration::new_mixed(Some(handle.clone())).unwrap();
    assert!(matches!(
        *handle.state.lock().unwrap(),
        EntropyState::Consumed(_)
    ));
    assert_eq!(
        format!("{:?}", *generator.generation.lock().unwrap()),
        "<redacted>"
    );
    assert!(matches!(generator.mode, GenerationMode::Mixed));
    assert_eq!(generator.word_count(), Ok(24));
    assert!(generator.generation.lock().unwrap().card.is_none());
    assert!(matches!(
        CardInitGeneration::new_mixed(Some(handle.clone())),
        Err(CardInitError::InvalidState)
    ));
    let word = generator.word_at(0).unwrap();
    for count in [12, 24] {
        assert_eq!(
            generator.regenerate(count),
            Err(CardInitError::InvalidState)
        );
        assert_eq!(generator.word_at(0), Ok(word));
    }
    handle.discard();
    assert_eq!(
        generator.regenerate_mixed(),
        Err(CardInitError::InvalidState)
    );
    assert_eq!(generator.word_at(0), Ok(word));
    handle.end_session();
    assert_cleared(&generator);
    assert_eq!(generator.word_at(0), Err(CardInitError::Ended));
    let discarded = entropy();
    discarded.discard();
    discarded.discard();
    assert!(matches!(
        CardInitGeneration::new_mixed(Some(discarded)),
        Err(CardInitError::InvalidState)
    ));
}

#[test]
fn discard_and_two_consumers_are_serialized() {
    for _ in 0..16 {
        let handle = entropy();
        let start = Arc::new(Barrier::new(4));
        let consumers: Vec<_> = (0..2)
            .map(|_| {
                let (handle, start) = (handle.clone(), start.clone());
                std::thread::spawn(move || {
                    start.wait();
                    CardInitGeneration::new_mixed(Some(handle))
                })
            })
            .collect();
        let discarded = handle.clone();
        let ready = start.clone();
        let discard = std::thread::spawn(move || {
            ready.wait();
            discarded.discard();
        });
        start.wait();
        let mut winners = 0;
        for consumer in consumers {
            match consumer.join().unwrap() {
                Ok(generator) => {
                    winners += 1;
                    generator.cancel();
                    assert_cleared(&generator);
                }
                Err(error) => assert_eq!(error, CardInitError::InvalidState),
            }
        }
        discard.join().unwrap();
        assert!(winners <= 1);
        assert!(!matches!(
            *handle.state.lock().unwrap(),
            EntropyState::Available(_)
        ));
    }
}

#[test]
fn session_cancel_racing_with_consumption_cleans_the_current_owner() {
    for _ in 0..16 {
        let handle = entropy();
        let start = Arc::new(Barrier::new(2));
        let (other, ready) = (handle.clone(), start.clone());
        let worker = std::thread::spawn(move || {
            ready.wait();
            CardInitGeneration::new_mixed(Some(other))
        });
        start.wait();
        handle.end_session();
        match worker.join().unwrap() {
            Ok(generator) => assert_cleared(&generator),
            Err(error) => assert!(matches!(
                error,
                CardInitError::InvalidState | CardInitError::Ended
            )),
        }
        assert!(matches!(*handle.state.lock().unwrap(), EntropyState::Ended));
    }
}

#[test]
fn cancellation_during_generation_discards_late_words_and_card_entropy() {
    let handle = entropy();
    let generator = CardInitGeneration::new_mixed(Some(handle.clone())).unwrap();
    let ready = Arc::new(Barrier::new(2));
    let release = Arc::new(Barrier::new(2));
    let (working, entered, released) = (generator.clone(), ready.clone(), release.clone());
    let worker = std::thread::spawn(move || {
        working.generate_using(|_| {
            entered.wait();
            released.wait();
            GeneratedMnemonic::generate(24)
        })
    });
    ready.wait();
    let cancelled = generator.clone();
    let cancel = std::thread::spawn(move || cancelled.cancel());
    while !generator.ended.load(Ordering::SeqCst) {
        std::thread::yield_now();
    }
    release.wait();
    assert_eq!(worker.join().unwrap(), Err(CardInitError::Ended));
    cancel.join().unwrap();
    assert_cleared(&generator);
    assert!(matches!(
        CardInitGeneration::new_mixed(Some(handle)),
        Err(CardInitError::InvalidState)
    ));
}

#[test]
fn generation_failure_and_finish_clean_secrets_with_multiple_live_arcs() {
    let handle = entropy();
    let generator = CardInitGeneration::new_mixed(Some(handle.clone())).unwrap();
    let alias = generator.clone();
    assert_eq!(
        generator.generate_using(|_| Err(GenerationError::RandomUnavailable)),
        Err(CardInitError::RandomUnavailable)
    );
    assert_cleared(&alias);
    assert_eq!(alias.regenerate_mixed(), Err(CardInitError::Ended));
    let handle = entropy();
    let generator = CardInitGeneration::new_mixed(Some(handle.clone())).unwrap();
    for position in 0..24 {
        generator
            .set_verification_word(position, generator.word_at(position).unwrap())
            .unwrap();
    }
    generator.verify_backup().unwrap();
    let alias = generator.clone();
    let material = generator
        .finish_without_passphrase(AppNetwork::Signet, 0)
        .unwrap();
    assert_cleared(&alias);
    assert!(matches!(
        *handle.state.lock().unwrap(),
        EntropyState::Consumed(_)
    ));
    material.cancel();
}

#[test]
fn cancelling_after_derivation_does_not_publish_initialization_material() {
    let generator = CardInitGeneration::new_mixed(Some(entropy())).unwrap();
    for position in 0..24 {
        generator
            .set_verification_word(position, generator.word_at(position).unwrap())
            .unwrap();
    }
    generator.verify_backup().unwrap();
    let ready = Arc::new(Barrier::new(2));
    let release = Arc::new(Barrier::new(2));
    let (working, entered, released) = (generator.clone(), ready.clone(), release.clone());
    let worker = std::thread::spawn(move || {
        working.finish_using(AppNetwork::Signet, 0, |mnemonic| {
            let material = mnemonic.finish(
                oms_signer_seed::Passphrase::from_bytes(vec![]),
                oms_signer_seed::Passphrase::from_bytes(vec![]),
                oms_core::Network::Signet.to_bitcoin(),
                &oms_core::bip84_account_path(oms_core::Network::Signet, 0).unwrap(),
            )?;
            entered.wait();
            released.wait();
            Ok(material)
        })
    });
    ready.wait();
    let cancelled = generator.clone();
    let cancel = std::thread::spawn(move || cancelled.cancel());
    while !generator.ended.load(Ordering::SeqCst) {
        std::thread::yield_now();
    }
    release.wait();
    assert!(matches!(worker.join().unwrap(), Err(CardInitError::Ended)));
    cancel.join().unwrap();
    assert_cleared(&generator);
}

#[test]
fn setup_cancel_revokes_transferred_entropy_with_other_references_alive() {
    let pin = PendingCardPin::new_for_model(b"1234".to_vec(), CardModel::SatochipV0_16).unwrap();
    let setup = CardSetupSession::new_for_model(
        pin,
        None,
        CardInitPinKind::Existing,
        CardModel::SatochipV0_16,
    )
    .unwrap();
    let handle = entropy();
    setup.entropy.lock().unwrap().handle = Some(handle.clone());
    assert_eq!(
        format!("{:?}", *setup.entropy.lock().unwrap()),
        "<redacted>"
    );
    let generator = CardInitGeneration::new_mixed(Some(handle.clone())).unwrap();
    setup.cancel();
    assert_cleared(&generator);
    assert!(matches!(*handle.state.lock().unwrap(), EntropyState::Ended));
    assert!(matches!(
        setup.take_card_entropy(),
        Err(CardInitError::Ended)
    ));
}

struct StatusTap {
    replies: std::sync::Mutex<std::collections::VecDeque<Vec<u8>>>,
    commands: Arc<std::sync::atomic::AtomicUsize>,
    closed: Arc<std::sync::atomic::AtomicBool>,
}
impl CardChannel for StatusTap {
    fn transmit(&self, _: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        self.commands.fetch_add(1, Ordering::SeqCst);
        self.replies
            .lock()
            .unwrap()
            .pop_front()
            .ok_or(CardChannelError::Transport)
    }
    fn is_connected(&self) -> bool {
        !self.closed.load(Ordering::SeqCst)
    }
    fn set_timeout(&self, _: u32) -> Result<(), CardChannelError> {
        Ok(())
    }
    fn close(&self) {
        self.closed.store(true, Ordering::SeqCst);
    }
}

#[test]
fn ffi_selected_version_mismatch_is_rejected_before_handshake_or_pin() {
    let data: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/v0.16/protocol-facts.json"
    ))
    .unwrap();
    let hex = data["status"]["cases"][0]["response_hex"].as_str().unwrap();
    let mut selected: Vec<u8> = (0..hex.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap())
        .collect();
    selected.extend([0x90, 0]);
    let channel = || {
        let commands = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let closed = Arc::new(std::sync::atomic::AtomicBool::new(false));
        (
            CardChannelAdapter::new(Box::new(StatusTap {
                replies: std::sync::Mutex::new([selected.clone()].into()),
                commands: commands.clone(),
                closed: closed.clone(),
            })),
            commands,
            closed,
        )
    };
    let (tap, commands, closed) = channel();
    let pin = PendingCardPin::new_for_model(b"1234".to_vec(), CardModel::SatochipV0_12).unwrap();
    assert!(matches!(
        CardTapAuthorization::first_use_for_model(tap, pin, CardModel::SatochipV0_12),
        Err(SessionError::CardVersionMismatch)
    ));
    assert_eq!(commands.load(Ordering::SeqCst), 1);
    assert!(closed.load(Ordering::SeqCst));
    let (tap, commands, closed) = channel();
    let pin = PendingCardPin::new_for_model(b"1234".to_vec(), CardModel::SatochipV0_12).unwrap();
    let setup = CardSetupSession::new_for_model(
        pin,
        None,
        CardInitPinKind::Existing,
        CardModel::SatochipV0_12,
    )
    .unwrap();
    setup.confirm_risk(true).unwrap();
    assert_eq!(setup.connect(tap), Err(CardInitError::CardVersionMismatch));
    assert_eq!(commands.load(Ordering::SeqCst), 1);
    assert!(closed.load(Ordering::SeqCst));
    for error in [
        oms_signer_satochip::SatochipError::ProfileMismatch,
        oms_signer_satochip::SatochipError::NfcDisabled,
    ] {
        assert!(matches!(
            crate::card_family::map_card_error(error),
            SessionError::CardVersionMismatch | SessionError::CardNfcDisabled
        ));
        assert!(matches!(
            CardInitError::from(oms_signer_satochip::InitializationError::Backend(error)),
            CardInitError::CardVersionMismatch | CardInitError::CardNfcDisabled
        ));
    }
}
