use crate::initialization::InitializationCard;
use crate::{
    AppNetwork, CardChannel, CardChannelAdapter, CardChannelError, CardInitBackupEntry,
    CardInitCardState, CardInitError, CardInitGeneration, CardInitInspection, CardInitMaterial,
    CardInitOutcome, CardInitPinKind, CardInitStep, CardModel, CardSetupSession, ImportStep,
    PassphraseInput, PendingCardPin, inspect_initialization_card_auto,
    inspect_initialization_card_for_model,
};
use oms_signer_api::CardChannel as SignerCardChannel;
use oms_signer_satochip::{
    ExpectedCardAccount, InitializationError, InitializationPinKind, InitializationProgress,
    InitializationTermination, SatochipError, SecretPin,
};
use std::collections::VecDeque;
use std::sync::{
    Arc, Mutex,
    atomic::{AtomicBool, AtomicU64, Ordering},
};
use zeroize::Zeroizing;

const ACCOUNT: &str = include_str!("../../../../test-vectors/ian-coleman/m7-account.json");

fn vector() -> serde_json::Value {
    serde_json::from_str(ACCOUNT).expect("A-014 account vector")
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|byte| format!("{byte:02x}")).collect()
}

fn pin(bytes: &[u8]) -> Arc<PendingCardPin> {
    PendingCardPin::new_for_model(bytes.to_vec(), crate::CardModel::SatochipV0_12)
        .expect("valid test PIN")
}

#[test]
fn setup_session_requires_matching_pin_and_explicit_risk_confirmation() {
    assert!(matches!(
        CardSetupSession::new_for_model(
            pin(b"1234"),
            Some(pin(b"4321")),
            CardInitPinKind::New,
            CardModel::SatochipV0_12,
        ),
        Err(CardInitError::PinMismatch)
    ));
    let session = CardSetupSession::new_for_model(
        pin(b"1234"),
        Some(pin(b"1234")),
        CardInitPinKind::New,
        CardModel::SatochipV0_12,
    )
    .unwrap();
    assert_eq!(format!("{session:?}"), "<redacted>");
    assert_eq!(
        session.confirm_risk(false),
        Err(CardInitError::RiskDeclined)
    );
    assert_eq!(session.progress(), Ok(CardInitStep::Ended));
}

#[derive(Default)]
struct Record {
    seed_nonzero: bool,
    kind: Option<InitializationPinKind>,
    expected: Option<ExpectedCardAccount>,
    connects: u32,
    writes: u32,
    cancels: u32,
    connect_error: Option<InitializationError>,
}

/// Scripted card session that follows the documented step order.
struct FakeCard {
    record: Arc<Mutex<Record>>,
    progress: Mutex<InitializationProgress>,
}

impl FakeCard {
    fn advance(
        &self,
        from: InitializationProgress,
        to: InitializationProgress,
    ) -> Result<InitializationProgress, InitializationError> {
        let mut progress = self.progress.lock().expect("progress");
        if *progress == InitializationProgress::Ended {
            return Err(InitializationError::Ended);
        }
        if *progress != from {
            return Err(InitializationError::NotReady);
        }
        *progress = to;
        Ok(to)
    }
}

impl InitializationCard for FakeCard {
    fn progress(&self) -> Result<InitializationProgress, InitializationError> {
        Ok(*self.progress.lock().expect("progress"))
    }
    fn connect(
        &self,
        channel: Arc<dyn SignerCardChannel>,
    ) -> Result<InitializationProgress, InitializationError> {
        let scripted = {
            let mut record = self.record.lock().expect("record");
            record.connects += 1;
            record.connect_error.take()
        };
        if let Some(error) = scripted {
            *self.progress.lock().expect("progress") = InitializationProgress::Ended;
            return Err(error);
        }
        if !channel.is_connected() {
            return Err(SatochipError::Channel(oms_signer_api::ChannelError::NotConnected).into());
        }
        self.advance(
            InitializationProgress::AwaitingCard,
            InitializationProgress::AwaitingIdentity,
        )
    }
    fn verify_identity(&self) -> Result<InitializationProgress, InitializationError> {
        self.advance(
            InitializationProgress::AwaitingIdentity,
            InitializationProgress::AwaitingRiskConfirmation,
        )
    }
    fn identity_public_key(&self) -> Option<Vec<u8>> {
        None
    }
    fn confirm_risk(&self, accepted: bool) -> Result<(), InitializationError> {
        if !accepted {
            self.advance(
                InitializationProgress::AwaitingRiskConfirmation,
                InitializationProgress::Ended,
            )?;
            return Err(InitializationError::RiskDeclined);
        }
        self.advance(
            InitializationProgress::AwaitingRiskConfirmation,
            InitializationProgress::ReadyToWrite,
        )
        .map(drop)
    }
    fn write_and_verify(&self) -> Result<InitializationProgress, InitializationError> {
        let result = self.advance(
            InitializationProgress::ReadyToWrite,
            InitializationProgress::Completed,
        );
        if result.is_ok() {
            self.record.lock().expect("record").writes += 1;
        }
        result
    }
    fn cancel(&self) -> InitializationTermination {
        self.record.lock().expect("record").cancels += 1;
        *self.progress.lock().expect("progress") = InitializationProgress::Ended;
        self.termination()
    }
    fn termination(&self) -> InitializationTermination {
        if self.record.lock().expect("record").writes > 0 {
            InitializationTermination::ReadbackMatched
        } else {
            InitializationTermination::SeedNotSent
        }
    }
}

fn begin_fake(
    material: &Arc<CardInitMaterial>,
    pin: Arc<PendingCardPin>,
    confirmation: Option<Arc<PendingCardPin>>,
    kind: CardInitPinKind,
) -> (
    Result<Arc<crate::CardInitSession>, CardInitError>,
    Arc<Mutex<Record>>,
) {
    let record = Arc::new(Mutex::new(Record::default()));
    let factory_record = Arc::clone(&record);
    let session = material.begin_using(
        pin,
        confirmation,
        kind,
        &move |seed: Box<Zeroizing<[u8; 64]>>,
               pin: SecretPin,
               kind: InitializationPinKind,
               expected: ExpectedCardAccount| {
            assert_eq!(format!("{pin:?}"), "<redacted>");
            let mut record = factory_record.lock().expect("record");
            record.seed_nonzero = seed.iter().any(|byte| *byte != 0);
            record.kind = Some(kind);
            record.expected = Some(expected);
            Ok(Box::new(FakeCard {
                record: Arc::clone(&factory_record),
                progress: Mutex::new(InitializationProgress::AwaitingCard),
            }) as Box<dyn InitializationCard>)
        },
    );
    (session, record)
}

#[derive(Default)]
struct ProbeState {
    transmits: AtomicU64,
    closed: AtomicBool,
}

struct ProbeChannel(Arc<ProbeState>);

impl CardChannel for ProbeChannel {
    fn transmit(&self, _: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        self.0.transmits.fetch_add(1, Ordering::SeqCst);
        Ok(vec![0x90, 0x00])
    }
    fn is_connected(&self) -> bool {
        !self.0.closed.load(Ordering::SeqCst)
    }
    fn set_timeout(&self, _: u32) -> Result<(), CardChannelError> {
        Ok(())
    }
    fn close(&self) {
        self.0.closed.store(true, Ordering::SeqCst);
    }
}

fn probe() -> (Arc<ProbeState>, Arc<CardChannelAdapter>) {
    let state = Arc::new(ProbeState::default());
    let adapter = CardChannelAdapter::new(Box::new(ProbeChannel(Arc::clone(&state))));
    (state, adapter)
}

fn backup_material() -> Arc<CardInitMaterial> {
    let entry = CardInitBackupEntry::new();
    for index in vector()["input_word_indices"].as_array().expect("indices") {
        entry
            .push_word(index.as_u64().expect("index") as u16)
            .expect("word");
    }
    entry.finish_words().expect("checksum");
    assert!(matches!(entry.step(), Ok(ImportStep::Passphrase)));
    let material = entry
        .choose_empty_passphrase(AppNetwork::Signet, 0)
        .expect("material");
    assert!(matches!(entry.step(), Ok(ImportStep::Ended)));
    assert_eq!(entry.push_word(0), Err(CardInitError::InvalidState));
    material
}

fn reviewed_passphrase(text: &str) -> (Arc<PassphraseInput>, u64) {
    let input = PassphraseInput::new();
    for character in text.chars() {
        input.append_scalar(character as u32).expect("scalar");
    }
    let revision = input.begin_review().expect("review");
    (input, revision)
}

fn assert_wiped(input: &PassphraseInput) {
    let state = input.state.lock().expect("passphrase state");
    assert_eq!(state.length, 0);
    assert!(state.scalars.iter().all(|scalar| *scalar == 0));
}

fn official_passphrase_entry() -> (Arc<CardInitBackupEntry>, String) {
    let vectors: serde_json::Value =
        serde_json::from_str(include_str!("../../../../test-vectors/bip/bip39.json"))
            .expect("official BIP39 vectors");
    let case = &vectors["positive"][0];
    assert_eq!(case["id"], "trezor-english-0");
    let entry = CardInitBackupEntry::new();
    for index in [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3] {
        entry.push_word(index).expect("word");
    }
    entry.finish_words().expect("checksum");
    let passphrase = case["passphrase"].as_str().expect("passphrase").to_owned();
    (entry, passphrase)
}

/// HASH160 prefix of the public key in the official `trezor-english-0` root xprv.
const OFFICIAL_PASSPHRASE_FINGERPRINT: &str = "b4e3f5ed";

#[test]
fn backup_passphrase_mismatch_wipes_both_entries_and_keeps_the_words() {
    let (entry, passphrase) = official_passphrase_entry();
    let typo = passphrase.to_lowercase();
    let (first, first_revision) = reviewed_passphrase(&passphrase);
    let (second, second_revision) = reviewed_passphrase(&typo);
    assert_eq!(
        entry
            .choose_passphrase_input(
                Arc::clone(&first),
                first_revision,
                Arc::clone(&second),
                second_revision,
                AppNetwork::Bitcoin,
                0,
            )
            .err(),
        Some(CardInitError::PassphraseMismatch)
    );
    assert_wiped(&first);
    assert_wiped(&second);
    assert!(matches!(entry.step(), Ok(ImportStep::Passphrase)));
    assert_eq!(entry.word_count(), Ok(12));

    let (first, first_revision) = reviewed_passphrase(&passphrase);
    let (second, second_revision) = reviewed_passphrase(&passphrase);
    let material = entry
        .choose_passphrase_input(
            Arc::clone(&first),
            first_revision,
            Arc::clone(&second),
            second_revision,
            AppNetwork::Bitcoin,
            0,
        )
        .expect("both entries agree");
    assert_eq!(
        hex(&material.account().master_fingerprint),
        OFFICIAL_PASSPHRASE_FINGERPRINT
    );
    assert_wiped(&first);
    assert_wiped(&second);
    assert!(matches!(entry.step(), Ok(ImportStep::Ended)));
}

#[test]
fn backup_passphrase_needs_two_separately_confirmed_entries() {
    let (entry, passphrase) = official_passphrase_entry();

    let (reviewed, revision) = reviewed_passphrase(&passphrase);
    let unreviewed = PassphraseInput::new();
    unreviewed.append_scalar('T' as u32).expect("scalar");
    let unreviewed_revision = unreviewed.revision();
    for (first, first_revision, second, second_revision) in [
        (
            Arc::clone(&unreviewed),
            unreviewed_revision,
            Arc::clone(&reviewed),
            revision,
        ),
        (
            Arc::clone(&reviewed),
            revision,
            Arc::clone(&unreviewed),
            unreviewed_revision,
        ),
    ] {
        assert_eq!(
            entry
                .choose_passphrase_input(
                    first,
                    first_revision,
                    second,
                    second_revision,
                    AppNetwork::Bitcoin,
                    0,
                )
                .err(),
            Some(CardInitError::InvalidState)
        );
        assert_wiped(&reviewed);
        assert!(matches!(entry.step(), Ok(ImportStep::Passphrase)));
    }

    // One handle cannot stand in for both entries.
    let (single, revision) = reviewed_passphrase(&passphrase);
    assert_eq!(
        entry
            .choose_passphrase_input(
                Arc::clone(&single),
                revision,
                Arc::clone(&single),
                revision,
                AppNetwork::Bitcoin,
                0,
            )
            .err(),
        Some(CardInitError::InvalidState)
    );
    assert_wiped(&single);
    assert_eq!(entry.word_count(), Ok(12));

    entry.cancel();
    assert_eq!(entry.word_count(), Ok(0));
    let (first, first_revision) = reviewed_passphrase(&passphrase);
    let (second, second_revision) = reviewed_passphrase(&passphrase);
    assert_eq!(
        entry
            .choose_passphrase_input(
                Arc::clone(&first),
                first_revision,
                Arc::clone(&second),
                second_revision,
                AppNetwork::Bitcoin,
                0,
            )
            .err(),
        Some(CardInitError::InvalidState)
    );
    assert_wiped(&first);
    assert_wiped(&second);
}

#[test]
fn mainnet_backup_account_matches_independent_coleman_readback_vector() {
    let vector: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/m7-readback-mainnet.json"
    ))
    .unwrap();
    let entry = CardInitBackupEntry::new();
    for index in vector["input_word_indices"].as_array().unwrap() {
        entry.push_word(index.as_u64().unwrap() as u16).unwrap();
    }
    entry.finish_words().unwrap();
    let material = entry
        .choose_empty_passphrase(AppNetwork::Bitcoin, 0)
        .unwrap();
    let account = material.account();
    assert_eq!(account.network, AppNetwork::Bitcoin);
    assert_eq!(account.path, vector["account_path"]);
    assert_eq!(account.account_xpub, vector["account_xpub"]);
    assert_eq!(
        hex(&account.master_fingerprint),
        vector["master_fingerprint"]
    );
    assert_eq!(
        hex(&account.child_0_0_public_key),
        vector["child_0_0_public_key"]
    );
}

fn run_to_completion(session: &crate::CardInitSession) {
    let (_, channel) = probe();
    assert_eq!(session.progress(), Ok(CardInitStep::AwaitingCard));
    assert_eq!(session.connect(channel), Ok(CardInitStep::AwaitingIdentity));
    assert_eq!(
        session.verify_identity(),
        Ok(CardInitStep::AwaitingRiskConfirmation)
    );
    assert_eq!(session.confirm_risk(true), Ok(CardInitStep::ReadyToWrite));
    assert_eq!(session.write_and_verify(), Ok(CardInitStep::Completed));
    assert_eq!(session.outcome(), CardInitOutcome::ReadbackMatched);
}

#[test]
fn backup_entry_completes_with_the_external_expected_account() {
    let vector = vector();
    let material = backup_material();
    let account = material.account();
    assert_eq!(account.network, AppNetwork::Signet);
    assert_eq!(account.path, "m/84h/1h/0h");
    assert_eq!(
        hex(&account.master_fingerprint),
        vector["coleman_result"]["master_fingerprint"]
    );
    assert_eq!(
        account.account_xpub,
        vector["coleman_result"]["account_tpub"]
    );
    assert_eq!(
        hex(&account.child_0_0_public_key),
        vector["coleman_result"]["child_0_0_public_key"]
    );

    let (session, record) = begin_fake(&material, pin(b"1234"), None, CardInitPinKind::Existing);
    let session = session.expect("session");
    {
        let record = record.lock().expect("record");
        assert!(record.seed_nonzero, "the seed moved into the card session");
        assert_eq!(record.kind, Some(InitializationPinKind::Existing));
        let expected = record.expected.as_ref().expect("expected account");
        assert_eq!(expected.path.to_string(), "m/84h/1h/0h");
        assert_eq!(
            hex(&expected.child_0_0_public_key),
            vector["coleman_result"]["child_0_0_public_key"]
        );
    }
    assert_eq!(session.account(), account);
    run_to_completion(&session);
    assert_eq!(record.lock().expect("record").writes, 1);
    assert_eq!(
        begin_fake(&material, pin(b"1234"), None, CardInitPinKind::Existing)
            .0
            .err(),
        Some(CardInitError::InvalidState),
        "the seed can move into only one card session"
    );
}

#[test]
fn generated_entry_requires_full_reentry_and_a_confirmed_new_pin() {
    let generation = CardInitGeneration::new_from_setup(None).expect("generation");
    assert_eq!(generation.word_count(), Ok(24));
    assert_eq!(
        generation
            .finish_without_passphrase(AppNetwork::Signet, 0)
            .err(),
        Some(CardInitError::BackupNotVerified)
    );
    let words: Vec<u16> = (0..24)
        .map(|position| generation.word_at(position).expect("word"))
        .collect();
    assert_eq!(generation.word_at(24), Err(CardInitError::InvalidPosition));
    for (position, word) in words.iter().enumerate() {
        let entered = if position == 4 {
            (word + 1) % 2048
        } else {
            *word
        };
        generation
            .set_verification_word(position as u32, entered)
            .expect("reentry");
    }
    assert_eq!(
        generation.verify_backup(),
        Err(CardInitError::BackupMismatch)
    );
    assert_eq!(
        generation.set_verification_word(4, words[4]),
        Err(CardInitError::BackupOutOfOrder)
    );
    assert_eq!(
        generation.verify_backup(),
        Err(CardInitError::BackupIncomplete)
    );
    for (position, word) in words.iter().enumerate() {
        generation
            .set_verification_word(position as u32, *word)
            .expect("reentry");
    }
    generation.verify_backup().expect("verified");
    generation.reset_verification().expect("restart reentry");
    assert_eq!(
        generation
            .finish_without_passphrase(AppNetwork::Signet, 0)
            .err(),
        Some(CardInitError::BackupNotVerified)
    );
    assert_eq!(
        generation.verify_backup(),
        Err(CardInitError::BackupIncomplete)
    );
    for (position, word) in words.iter().enumerate() {
        generation
            .set_verification_word(position as u32, *word)
            .expect("reentry");
    }
    generation.verify_backup().expect("verified again");
    let first = crate::PassphraseInput::new();
    first.append_scalar('a' as u32).unwrap();
    let first_rev = first.begin_review().unwrap();
    let second = crate::PassphraseInput::new();
    second.append_scalar('b' as u32).unwrap();
    let second_rev = second.begin_review().unwrap();
    assert_eq!(
        generation
            .finish_with_passphrase(first, first_rev, second, second_rev, AppNetwork::Signet, 0)
            .err(),
        Some(CardInitError::PassphraseMismatch)
    );
    let material = generation
        .finish_without_passphrase(AppNetwork::Signet, 0)
        .expect("material");
    assert_eq!(generation.word_at(0), Err(CardInitError::Ended));
    assert_eq!(material.account().path, "m/84h/1h/0h");
    assert!(material.account().account_xpub.starts_with("tpub"));

    let contract: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/m7-two-stage.json"
    ))
    .unwrap();
    let expected = contract["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|case| case["id"] == "seed_with_new_pin")
        .unwrap();
    let error = Arc::clone(&material)
        .begin(pin(b"1234"), Some(pin(b"1234")), CardInitPinKind::New)
        .unwrap_err();
    assert_eq!(format!("{error:?}"), expected["expected_error"]);

    let (mismatch, _) = begin_fake(
        &material,
        pin(b"1234"),
        Some(pin(b"4321")),
        CardInitPinKind::New,
    );
    assert_eq!(mismatch.err(), Some(CardInitError::PinMismatch));
    let (missing, _) = begin_fake(&material, pin(b"1234"), None, CardInitPinKind::New);
    assert_eq!(missing.err(), Some(CardInitError::PinMismatch));
    let consumed = pin(b"1234");
    consumed.cancel();
    assert_eq!(
        begin_fake(&material, consumed, None, CardInitPinKind::Existing)
            .0
            .err(),
        Some(CardInitError::InvalidPin)
    );

    let (session, record) = begin_fake(
        &material,
        pin(b"1234"),
        Some(pin(b"1234")),
        CardInitPinKind::New,
    );
    let session = session.expect("material survives PIN entry mistakes");
    assert_eq!(
        record.lock().expect("record").kind,
        Some(InitializationPinKind::New)
    );
    run_to_completion(&session);
}

#[test]
fn declining_or_skipping_the_risk_prompt_never_writes_the_seed() {
    let material = backup_material();
    let (session, record) = begin_fake(&material, pin(b"1234"), None, CardInitPinKind::Existing);
    let session = session.expect("session");
    let (_, channel) = probe();
    session.connect(channel).expect("tap");
    assert_eq!(session.write_and_verify(), Err(CardInitError::NotReady));
    session.verify_identity().expect("identity");
    assert_eq!(
        session.write_and_verify(),
        Err(CardInitError::NotReady),
        "an unanswered risk prompt does not allow writing"
    );
    assert_eq!(
        session.confirm_risk(false),
        Err(CardInitError::RiskDeclined)
    );
    assert_eq!(session.progress(), Ok(CardInitStep::Ended));
    assert_eq!(session.write_and_verify(), Err(CardInitError::Ended));
    assert_eq!(session.outcome(), CardInitOutcome::SeedNotSent);
    assert_eq!(record.lock().expect("record").writes, 0);
    drop(session);
    assert_eq!(record.lock().expect("record").cancels, 1, "drop cancels");
}

#[test]
fn existing_pin_rejects_a_confirmation_and_failed_taps_close_the_channel() {
    let material = backup_material();
    assert_eq!(
        begin_fake(
            &material,
            pin(b"1234"),
            Some(pin(b"1234")),
            CardInitPinKind::Existing,
        )
        .0
        .err(),
        Some(CardInitError::InvalidState)
    );
    let (session, _) = begin_fake(&material, pin(b"1234"), None, CardInitPinKind::Existing);
    let session = session.expect("session");
    let (state, channel) = probe();
    SignerCardChannel::close(channel.as_ref());
    assert_eq!(
        session.connect(Arc::clone(&channel)),
        Err(CardInitError::CardChannelFailed)
    );
    assert!(state.closed.load(Ordering::SeqCst));
    assert_eq!(session.cancel(), CardInitOutcome::SeedNotSent);
}

fn seed_retained(material: &CardInitMaterial) -> bool {
    material.seed.lock().expect("material").is_some()
}

#[test]
fn public_pin_entries_consume_rejected_handles_without_consuming_material() {
    for model in [
        crate::CardModel::SatochipV0_12,
        crate::CardModel::SatochipV0_16,
    ] {
        let material = backup_material();
        let new_pin = pin(b"1234");
        let confirmation = pin(b"1234");
        assert_eq!(
            material
                .clone()
                .begin_for_model(
                    new_pin.clone(),
                    Some(confirmation.clone()),
                    CardInitPinKind::New,
                    model
                )
                .unwrap_err(),
            CardInitError::CardStateChanged
        );
        assert!(new_pin.pin.lock().unwrap().is_none());
        assert!(confirmation.pin.lock().unwrap().is_none());
        assert!(seed_retained(&material));

        let existing = pin(b"1234");
        let unexpected_confirmation = pin(b"1234");
        assert_eq!(
            material
                .clone()
                .begin_for_model(
                    existing.clone(),
                    Some(unexpected_confirmation.clone()),
                    CardInitPinKind::Existing,
                    model
                )
                .unwrap_err(),
            CardInitError::InvalidState
        );
        assert!(existing.pin.lock().unwrap().is_none());
        assert!(unexpected_confirmation.pin.lock().unwrap().is_none());
        assert!(seed_retained(&material));
        let valid = pin(b"1234");
        let session = material
            .clone()
            .begin_for_model(valid.clone(), None, CardInitPinKind::Existing, model)
            .expect("material remains available for a valid PIN");
        assert!(valid.pin.lock().unwrap().is_none());
        assert!(seed_retained(&material));
        drop(session);
        assert!(!seed_retained(&material));
    }
}

#[test]
fn setup_entry_rejects_invalid_pin_combinations_and_consumes_handles() {
    for (kind, confirmation, expected) in [
        (CardInitPinKind::New, None, CardInitError::PinMismatch),
        (
            CardInitPinKind::New,
            Some(b"4321".as_slice()),
            CardInitError::PinMismatch,
        ),
        (
            CardInitPinKind::Existing,
            Some(b"1234".as_slice()),
            CardInitError::InvalidState,
        ),
    ] {
        let entered = pin(b"1234");
        let confirmed = confirmation.map(pin);
        assert_eq!(
            CardSetupSession::new_for_model(
                entered.clone(),
                confirmed.clone(),
                kind,
                CardModel::SatochipV0_12,
            )
            .unwrap_err(),
            expected
        );
        assert!(entered.pin.lock().unwrap().is_none());
        if let Some(confirmed) = confirmed {
            assert!(confirmed.pin.lock().unwrap().is_none());
        }
    }
    let consumed = pin(b"1234");
    consumed.cancel();
    assert_eq!(
        CardSetupSession::new_for_model(
            consumed,
            None,
            CardInitPinKind::Existing,
            CardModel::SatochipV0_12,
        )
        .unwrap_err(),
        CardInitError::InvalidPin
    );
    let entered = pin(b"1234");
    let consumed_confirmation = pin(b"1234");
    consumed_confirmation.cancel();
    assert_eq!(
        CardSetupSession::new_for_model(
            entered.clone(),
            Some(consumed_confirmation),
            CardInitPinKind::New,
            CardModel::SatochipV0_12,
        )
        .unwrap_err(),
        CardInitError::InvalidPin
    );
    assert!(entered.pin.lock().unwrap().is_none());
}

#[test]
fn cancelled_or_unready_setup_rejects_write_before_card_commands() {
    for cancelled in [false, true] {
        let setup = CardSetupSession::new_for_model(
            pin(b"1234"),
            None,
            CardInitPinKind::Existing,
            crate::CardModel::SatochipV0_16,
        )
        .unwrap();
        if cancelled {
            setup.cancel();
        }
        let material = backup_material();
        let result = material.clone().begin_with_setup(setup.clone());
        assert_eq!(
            result.unwrap_err(),
            if cancelled {
                CardInitError::Ended
            } else {
                CardInitError::NotReady
            }
        );
        assert!(!setup.setup_sent());
        assert_eq!(seed_retained(&material), cancelled);
    }
}

#[test]
fn setup_weak_child_is_revoked_on_cancel_or_drop_without_extending_child_lifetime() {
    for drop_setup in [false, true] {
        let setup = CardSetupSession::new_for_model(
            pin(b"1234"),
            None,
            CardInitPinKind::Existing,
            CardModel::SatochipV0_12,
        )
        .unwrap();
        let material = backup_material();
        let (child, record) = begin_fake(&material, pin(b"1234"), None, CardInitPinKind::Existing);
        let child = child.unwrap();
        setup.entropy.lock().unwrap().write_session = Some(Arc::downgrade(&child));
        if drop_setup {
            drop(setup);
        } else {
            setup.cancel();
        }
        assert_eq!(child.progress(), Ok(CardInitStep::Ended));
        assert!(!seed_retained(&material));
        assert_eq!(record.lock().unwrap().cancels, 1);
    }
    let setup = CardSetupSession::new_for_model(
        pin(b"1234"),
        None,
        CardInitPinKind::Existing,
        CardModel::SatochipV0_12,
    )
    .unwrap();
    let (child, _) = begin_fake(
        &backup_material(),
        pin(b"1234"),
        None,
        CardInitPinKind::Existing,
    );
    let child = child.unwrap();
    let weak = Arc::downgrade(&child);
    setup.entropy.lock().unwrap().write_session = Some(weak.clone());
    drop(child);
    assert!(
        weak.upgrade().is_none(),
        "setup must not keep its child alive"
    );
    setup.cancel();
}

#[test]
fn material_survives_only_first_taps_that_allow_choosing_the_pin_again() {
    let material = backup_material();
    for (error, kept) in [
        (InitializationError::CardStateChanged, true),
        (InitializationError::WrongPin { remaining: 4 }, true),
        (InitializationError::WrongPin { remaining: 0 }, false),
        (InitializationError::PartialSetup, false),
    ] {
        assert!(
            seed_retained(&material),
            "material available before {error:?}"
        );
        let (session, record) =
            begin_fake(&material, pin(b"1234"), None, CardInitPinKind::Existing);
        let session = session.expect("session");
        record.lock().expect("record").connect_error = Some(error.clone());
        let (_, channel) = probe();
        assert_eq!(
            session.connect(channel),
            Err(CardInitError::from(error.clone()))
        );
        assert_eq!(seed_retained(&material), kept, "after {error:?}");
        if !kept {
            assert_eq!(
                begin_fake(&material, pin(b"1234"), None, CardInitPinKind::Existing)
                    .0
                    .err(),
                Some(CardInitError::InvalidState)
            );
            break;
        }
    }

    let material = backup_material();
    let (session, _) = begin_fake(&material, pin(b"1234"), None, CardInitPinKind::Existing);
    let session = session.expect("session");
    let (_, lost) = probe();
    SignerCardChannel::close(lost.as_ref());
    assert_eq!(session.connect(lost), Err(CardInitError::CardChannelFailed));
    assert!(
        seed_retained(&material),
        "a lost first tap keeps the same session"
    );
    let (_, channel) = probe();
    assert_eq!(session.connect(channel), Ok(CardInitStep::AwaitingIdentity));
    assert!(
        !seed_retained(&material),
        "an accepted PIN releases the retained copy"
    );

    let material = backup_material();
    let (session, _) = begin_fake(&material, pin(b"1234"), None, CardInitPinKind::Existing);
    assert_eq!(
        session.expect("session").cancel(),
        CardInitOutcome::SeedNotSent
    );
    assert!(!seed_retained(&material), "cancel erases the retained copy");

    let material = backup_material();
    let (session, _) = begin_fake(&material, pin(b"1234"), None, CardInitPinKind::Existing);
    drop(session);
    assert!(
        !seed_retained(&material),
        "dropping the session erases the retained copy"
    );
}

#[test]
fn production_session_rejects_a_bad_card_before_any_pin_and_closes_it() {
    let (state, channel) = probe();
    assert_eq!(
        inspect_initialization_card_for_model(channel, CardModel::SatochipV0_12),
        Err(CardInitError::CardSecurityFailure),
        "an empty GET_STATUS response is rejected"
    );
    assert_eq!(state.transmits.load(Ordering::SeqCst), 2);
    assert!(state.closed.load(Ordering::SeqCst));

    let material = backup_material();
    let session = material
        .begin(pin(b"1234"), None, CardInitPinKind::Existing)
        .expect("production session");
    assert_eq!(session.progress(), Ok(CardInitStep::AwaitingCard));
    let (state, channel) = probe();
    assert_eq!(
        session.connect(channel),
        Err(CardInitError::CardSecurityFailure)
    );
    assert_eq!(state.transmits.load(Ordering::SeqCst), 2, "no PIN sent");
    assert!(state.closed.load(Ordering::SeqCst));
    assert_eq!(session.progress(), Ok(CardInitStep::Ended));
    assert_eq!(session.outcome(), CardInitOutcome::SeedNotSent);
}

#[test]
fn initialization_handles_are_redacted_and_cancel_erases() {
    let generation = CardInitGeneration::new_from_setup(None).expect("generation");
    assert_eq!(format!("{generation:?}"), "<redacted>");
    generation.cancel();
    assert_eq!(generation.word_at(0), Err(CardInitError::Ended));

    let entry = CardInitBackupEntry::new();
    assert_eq!(format!("{entry:?}"), "<redacted>");
    entry.push_word(1).expect("word");
    entry.cancel();
    assert_eq!(entry.word_count(), Ok(0));
    assert!(matches!(entry.step(), Ok(ImportStep::Ended)));

    let material = backup_material();
    assert_eq!(format!("{material:?}"), "<redacted>");
    material.cancel();
    assert!(material.seed.lock().expect("material").is_none());
    assert_eq!(
        material
            .begin(pin(b"1234"), None, CardInitPinKind::Existing)
            .err(),
        Some(CardInitError::InvalidState)
    );

    let material = backup_material();
    let (session, _) = begin_fake(&material, pin(b"1234"), None, CardInitPinKind::Existing);
    assert_eq!(format!("{:?}", session.expect("session")), "<redacted>");
}

#[test]
fn entries_reject_invalid_counts_accounts_and_checksums() {
    let invalid_entry = CardInitBackupEntry::new();
    assert_eq!(
        invalid_entry.begin_words(18),
        Err(CardInitError::InvalidWordCount)
    );
    let entry = CardInitBackupEntry::new();
    for _ in 0..12 {
        entry.push_word(0).expect("word");
    }
    assert_eq!(entry.finish_words(), Err(CardInitError::InvalidChecksum));
    let entry = CardInitBackupEntry::new();
    for index in vector()["input_word_indices"].as_array().expect("indices") {
        entry
            .push_word(index.as_u64().expect("index") as u16)
            .expect("word");
    }
    entry.finish_words().expect("checksum");
    assert_eq!(
        entry
            .choose_empty_passphrase(AppNetwork::Signet, 1 << 31)
            .err(),
        Some(CardInitError::InvalidAccount)
    );
    assert!(
        matches!(entry.step(), Ok(ImportStep::Ended)),
        "a rejected account still ends the entry"
    );
}

#[test]
fn initialization_failures_keep_specific_categories() {
    for (error, expected) in [
        (
            InitializationError::WrongPin { remaining: 2 },
            CardInitError::WrongPin { remaining: 2 },
        ),
        (
            InitializationError::AlreadySeeded,
            CardInitError::AlreadySeeded,
        ),
        (
            InitializationError::PartialSetup,
            CardInitError::PartialSetup,
        ),
        (
            InitializationError::CardStateChanged,
            CardInitError::CardStateChanged,
        ),
        (
            InitializationError::ReadbackMismatch,
            CardInitError::ReadbackMismatch,
        ),
        (
            InitializationError::RiskDeclined,
            CardInitError::RiskDeclined,
        ),
        (
            InitializationError::InvalidResponse,
            CardInitError::CardSecurityFailure,
        ),
        (
            SatochipError::IdentityMismatch.into(),
            CardInitError::InvalidCardIdentity,
        ),
        (
            SatochipError::TwoFactorEnabled.into(),
            CardInitError::CardTwoFactorEnabled,
        ),
        (
            SatochipError::UnsupportedApplet.into(),
            CardInitError::CardUnsupportedVersion,
        ),
        (
            SatochipError::Channel(oms_signer_api::ChannelError::Timeout).into(),
            CardInitError::CardChannelFailed,
        ),
        (
            SatochipError::CardRejected(0x9c17).into(),
            CardInitError::CardSecurityFailure,
        ),
    ] {
        assert_eq!(CardInitError::from(error), expected);
    }
}

#[test]
fn backup_entry_supports_word_count_switch_and_positional_edits() {
    let entry = CardInitBackupEntry::new();
    assert_eq!(entry.begin_words(18), Err(CardInitError::InvalidWordCount));
    entry.begin_words(24).expect("24 words");
    entry.push_word(9).expect("word");
    entry.resize_word_target(12).expect("keep <= 12 words");
    assert_eq!(entry.word_count(), Ok(1));
    assert_eq!(entry.word_at(0), Ok(9));
    entry.resize_word_target(24).expect("expand to 24 words");
    assert_eq!(entry.word_count(), Ok(1));
    assert_eq!(entry.word_at(0), Ok(9));
    entry.begin_words(12).expect("12 words");
    assert_eq!(entry.word_count(), Ok(0));
    let official: Vec<u16> = vector()["input_word_indices"]
        .as_array()
        .expect("indices")
        .iter()
        .map(|index| index.as_u64().expect("index") as u16)
        .collect();
    let middle = official.len() / 2;
    for (position, &index) in official.iter().enumerate() {
        let typed = if position == middle {
            (index + 1) % 2048
        } else {
            index
        };
        entry.push_word(typed).expect("word");
    }
    assert_eq!(entry.push_word(0), Err(CardInitError::TooManyWords));
    assert_eq!(
        entry.replace_word(official.len() as u32, 0),
        Err(CardInitError::InvalidPosition)
    );
    assert_eq!(
        entry.replace_word(0, 2048),
        Err(CardInitError::WordOutOfRange)
    );
    entry
        .replace_word(middle as u32, official[middle])
        .expect("entered position");
    for (position, &index) in official.iter().enumerate() {
        assert_eq!(entry.word_at(position as u32), Ok(index));
    }
    entry.finish_words().expect("checksum");
    assert_eq!(entry.word_at(0), Err(CardInitError::InvalidState));
}

#[test]
fn backup_entry_checksum_failure_keeps_words_for_correction() {
    let entry = CardInitBackupEntry::new();
    for _ in 0..12 {
        entry.push_word(0).expect("word");
    }
    assert_eq!(entry.finish_words(), Err(CardInitError::InvalidChecksum));
    assert_eq!(entry.word_count(), Ok(12));
    assert_eq!(entry.word_at(11), Ok(0));
    entry.replace_word(11, 3).expect("replace last word");
    entry.finish_words().expect("corrected checksum passes");
    assert!(matches!(entry.step(), Ok(ImportStep::Passphrase)));

    let cleared = CardInitBackupEntry::new();
    for _ in 0..12 {
        cleared.push_word(0).expect("word");
    }
    assert_eq!(cleared.finish_words(), Err(CardInitError::InvalidChecksum));
    cleared.clear_words().expect("clear");
    assert_eq!(cleared.word_count(), Ok(0));
    assert_eq!(cleared.word_at(0), Err(CardInitError::InvalidPosition));
}

#[derive(Default)]
struct ReplayCalls {
    commands: Vec<Vec<u8>>,
    closes: u32,
}

struct ReplayChannel {
    replies: Mutex<VecDeque<Vec<u8>>>,
    calls: Arc<Mutex<ReplayCalls>>,
}

impl CardChannel for ReplayChannel {
    fn transmit(&self, apdu: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        self.calls.lock().unwrap().commands.push(apdu);
        self.replies
            .lock()
            .unwrap()
            .pop_front()
            .ok_or(CardChannelError::Timeout)
    }

    fn is_connected(&self) -> bool {
        self.calls.lock().unwrap().closes == 0
    }

    fn set_timeout(&self, _: u32) -> Result<(), CardChannelError> {
        Ok(())
    }

    fn close(&self) {
        self.calls.lock().unwrap().closes += 1;
    }
}

fn replay(replies: Vec<Vec<u8>>) -> (Arc<CardChannelAdapter>, Arc<Mutex<ReplayCalls>>) {
    let calls = Arc::new(Mutex::new(ReplayCalls::default()));
    (
        CardChannelAdapter::new(Box::new(ReplayChannel {
            replies: Mutex::new(replies.into()),
            calls: calls.clone(),
        })),
        calls,
    )
}

fn with_status(mut data: Vec<u8>, status_word: u16) -> Vec<u8> {
    data.extend_from_slice(&status_word.to_be_bytes());
    data
}

fn vector_status(values: &serde_json::Value, key: &str) -> Vec<u8> {
    let text = values[key].as_str().expect("status hex");
    text.as_bytes()
        .chunks(2)
        .map(|pair| u8::from_str_radix(std::str::from_utf8(pair).unwrap(), 16).unwrap())
        .collect()
}

#[test]
fn inspect_initialization_card_auto_reports_the_model_and_state() {
    let v012: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/signer-vectors.json"
    ))
    .expect("0.12 vectors");
    let (card, calls) = replay(vec![
        with_status(Vec::new(), 0x9000),
        with_status(
            vector_status(&v012["status"], "response_data_supported_profile"),
            0x9000,
        ),
    ]);
    assert_eq!(
        inspect_initialization_card_auto(card).expect("0.12 inspection"),
        CardInitInspection {
            model: CardModel::SatochipV0_12,
            state: CardInitCardState::Seeded,
        }
    );
    let v012_calls = calls.lock().unwrap();
    assert_eq!(v012_calls.commands.len(), 2, "SELECT then GET STATUS");
    assert_eq!(v012_calls.commands[1][..2], [0xB0, 0x3C]);
    assert_eq!(v012_calls.closes, 1, "inspection closes the channel");
    drop(v012_calls);

    let v016: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/satochip/v0.16/signer-vectors.json"
    ))
    .expect("0.16 vectors");
    let (card, calls) = replay(vec![with_status(
        vector_status(&v016, "status_supported"),
        0x9000,
    )]);
    assert_eq!(
        inspect_initialization_card_auto(card).expect("0.16 inspection"),
        CardInitInspection {
            model: CardModel::SatochipV0_16,
            state: CardInitCardState::Seeded,
        }
    );
    assert_eq!(
        calls.lock().unwrap().commands.len(),
        1,
        "0.16 answers in SELECT"
    );
    assert_eq!(calls.lock().unwrap().closes, 1);

    let (card, calls) = replay(vec![with_status(Vec::new(), 0x6A82)]);
    assert_eq!(
        inspect_initialization_card_auto(card).unwrap_err(),
        CardInitError::CardAppletUnavailable
    );
    assert_eq!(calls.lock().unwrap().closes, 1);
}
