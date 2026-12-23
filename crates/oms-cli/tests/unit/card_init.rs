use super::*;
#[path = "p8.rs"]
mod p8;
#[path = "pin_manage.rs"]
mod pin_manage;
#[path = "single_sig.rs"]
mod single_sig;
use oms_ffi::inspect_initialization_card_for_model;
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};

const ACCOUNT: &str = include_str!("../../../../test-vectors/ian-coleman/m7-account.json");

fn vector() -> serde_json::Value {
    serde_json::from_str(ACCOUNT).expect("A-014 account vector")
}

fn fixture_words() -> Vec<&'static str> {
    let list = Language::English.word_list();
    oms_signer_seed_testing::INTEGRATION_WORD_INDICES
        .iter()
        .map(|index| list[usize::from(*index)])
        .collect()
}

#[derive(Default)]
struct ScriptedConsole {
    hidden: VecDeque<Vec<u8>>,
    lines: VecDeque<String>,
    shown: Vec<String>,
    prompts: Vec<String>,
    /// Set when the risk prompt is answered, for tests that interrupt the write.
    on_risk_answer: Option<Arc<AtomicBool>>,
}

impl ScriptedConsole {
    fn new(hidden: &[&[u8]], lines: &[&str]) -> Self {
        Self {
            hidden: hidden.iter().map(|bytes| bytes.to_vec()).collect(),
            lines: lines.iter().map(|line| format!("{line}\n")).collect(),
            ..Self::default()
        }
    }

    fn with_backup(mut self) -> Self {
        for word in fixture_words().into_iter().rev() {
            self.hidden.push_front(word.as_bytes().to_vec());
        }
        self
    }

    fn with_setup_and_backup(mut self, pin: &[u8], new_pin: bool) -> Self {
        self = self.with_backup();
        if new_pin {
            self.hidden.push_front(pin.to_vec());
        }
        self.hidden.push_front(pin.to_vec());
        self.hidden.push_back(pin.to_vec());
        self
    }
}

impl Console for ScriptedConsole {
    fn hidden(&mut self, prompt: &str, max_len: usize) -> Result<Zeroizing<Vec<u8>>, String> {
        self.prompts.push(prompt.to_owned());
        let mut bytes = self.hidden.pop_front().ok_or("script ended")?;
        bytes.push(b'\n');
        read_hidden_line(&mut bytes.as_slice(), max_len)
    }

    fn line(&mut self, prompt: &str) -> Result<String, String> {
        self.prompts.push(prompt.to_owned());
        if prompt.starts_with("Type yes to write the seed")
            && let Some(flag) = &self.on_risk_answer
        {
            flag.store(true, Ordering::SeqCst);
        }
        self.lines
            .pop_front()
            .ok_or_else(|| "script ended".to_owned())
    }

    fn show(&mut self, text: &str) {
        self.shown.push(text.to_owned());
    }
}

struct NoCard(u32);

impl CardSource for NoCard {
    fn present(&mut self) -> Result<Arc<CardChannelAdapter>, String> {
        self.0 += 1;
        Err("no card".to_owned())
    }
}

struct EmptyCard;

impl CardChannel for EmptyCard {
    fn transmit(&self, _: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        Ok(vec![0x90, 0x00])
    }
    fn is_connected(&self) -> bool {
        true
    }
    fn set_timeout(&self, _: u32) -> Result<(), CardChannelError> {
        Ok(())
    }
    fn close(&self) {}
}

struct EmptyCards;

impl CardSource for EmptyCards {
    fn present(&mut self) -> Result<Arc<CardChannelAdapter>, String> {
        Ok(CardChannelAdapter::new(Box::new(EmptyCard)))
    }
}

fn signet_options() -> Options {
    Options {
        network: AppNetwork::Signet,
        account: 0,
        word_count: 12,
        passphrase: false,
        profile: CardModel::SatochipV0_12,
        generate: false,
    }
}

fn official_backup_console(passphrases: &[&[u8]]) -> (ScriptedConsole, Options, String) {
    let vectors: serde_json::Value =
        serde_json::from_str(include_str!("../../../../test-vectors/bip/bip39.json"))
            .expect("official BIP39 vectors");
    let case = &vectors["positive"][0];
    assert_eq!(case["passphrase"], "TREZOR");
    let root: bitcoin::bip32::Xpriv = case["root_xprv"]
        .as_str()
        .expect("root xprv")
        .parse()
        .expect("official root xprv");
    let fingerprint = root.fingerprint(&bitcoin::secp256k1::Secp256k1::new());
    let mut console = ScriptedConsole::new(passphrases, &[]);
    for word in case["mnemonic"].as_str().expect("words").split(' ').rev() {
        console.hidden.push_front(word.as_bytes().to_vec());
    }
    let options = Options {
        passphrase: true,
        ..signet_options()
    };
    (console, options, fingerprint.to_string())
}

#[test]
fn backup_passphrase_is_asked_twice_and_matches_the_official_vector() {
    let (mut console, options, expected) = official_backup_console(&[b"TREZOR", b"TREZOR"]);
    let material = enter_backup(&mut console, &options).expect("both entries agree");
    assert_eq!(hex::encode(material.account().master_fingerprint), expected);
    assert!(console.hidden.is_empty());
    assert_eq!(
        console.prompts[12..],
        [
            "BIP39 passphrase (input hidden): ",
            "Repeat BIP39 passphrase (input hidden): "
        ]
    );
}

#[test]
fn differing_backup_passphrases_are_refused_without_naming_a_wallet() {
    for entries in [
        [b"TREZOR".as_slice(), b"TREZ0R".as_slice()],
        [b"TREZOR".as_slice(), b"".as_slice()],
        [b"".as_slice(), b"TREZOR".as_slice()],
    ] {
        let (mut console, options, _) = official_backup_console(&entries);
        let error = enter_backup(&mut console, &options).expect_err("entries differ");
        assert_eq!(error, "the two passphrase entries differ");
        assert!(console.hidden.is_empty());
        assert!(console.shown.is_empty());
    }
}

#[test]
fn two_empty_backup_passphrases_choose_the_wallet_without_one() {
    let (mut console, options, with_passphrase) = official_backup_console(&[b"", b""]);
    let material = enter_backup(&mut console, &options).expect("no passphrase");
    let fingerprint = hex::encode(material.account().master_fingerprint);
    // BIP84 fixture for the same words without a passphrase.
    assert_eq!(fingerprint, "73c5da0a");
    assert_ne!(fingerprint, with_passphrase);
}

#[test]
fn only_an_explicit_yes_confirms_the_risk_prompt() {
    assert!(is_yes("yes\n"));
    assert!(is_yes("  yes  "));
    for answer in ["", "\n", "y", "YES", "yes please", "no"] {
        assert!(!is_yes(answer), "{answer:?}");
    }
    assert!(RISK_PROMPT.starts_with("本 App 不验证卡片来源（不论正品还是自刷），只用于无资金测试"));
}

#[test]
fn words_are_looked_up_in_place() {
    let mut word = Zeroizing::new(b" Zoo \r".to_vec());
    assert_eq!(word_index(&mut word), Some(2047));
    let mut word = Zeroizing::new(b"about".to_vec());
    assert_eq!(word_index(&mut word), Some(3));
    let mut word = Zeroizing::new(b"bitcoinz".to_vec());
    assert_eq!(word_index(&mut word), None);
    let mut word = Zeroizing::new(vec![0xff, 0xfe]);
    assert_eq!(word_index(&mut word), None);
}

#[test]
fn hidden_lines_are_bounded() {
    assert_eq!(
        read_hidden_line(&mut &b"1234\r\n"[..], 16)
            .expect("line")
            .as_slice(),
        b"1234"
    );
    assert!(read_hidden_line(&mut &b"12345678901234567\n"[..], 16).is_err());
    assert!(read_hidden_line(&mut &b"1234"[..], 16).is_err());
}

#[test]
fn invalid_backups_stop_before_seed_injection_and_card_is_checked_first() {
    let mut console = ScriptedConsole::new(&[], &[]);
    for _ in 0..12 {
        console.hidden.push_back(b"abandon".to_vec());
    }
    let error = enter_backup(&mut console, &signet_options()).expect_err("bad checksum");
    assert!(error.contains("checksum"), "{error}");

    let mut console = ScriptedConsole::new(&[b"notaword"], &[""]).with_backup();
    console.hidden.rotate_right(1);
    let account = enter_backup(&mut console, &signet_options())
        .expect("backup after correction")
        .account();
    assert!(
        console
            .shown
            .iter()
            .any(|line| line.contains("not a BIP39 English word")),
        "an unknown word is asked again without echoing it"
    );
    assert_eq!(hex::encode(account.master_fingerprint), "64d6b690");
    let mut console = ScriptedConsole::new(&[], &[""]);
    let mut cards = NoCard(0);
    assert_eq!(
        run(&mut console, &mut cards, &signet_options()).expect_err("no card"),
        "no card"
    );
    assert_eq!(cards.0, 1);
    assert!(
        !console
            .prompts
            .iter()
            .any(|prompt| prompt.starts_with("Word "))
    );
}

#[test]
fn a_card_that_fails_identification_gets_no_pin_or_seed() {
    let mut console = ScriptedConsole::new(&[], &[""]).with_backup();
    let error = run(&mut console, &mut EmptyCards, &signet_options()).expect_err("bad card");
    assert!(error.contains("no seed was sent"), "{error}");
    assert!(
        !console.prompts.iter().any(|prompt| prompt.contains("PIN")),
        "no PIN is requested before the card is identified"
    );
}

// The remaining tests drive the jCardSim-hosted SatochipApplet (task 7.7).
// Opt-in: run ci/satochip-sim/build.sh, export OMS_SATOCHIP_SIM_CLASSPATH and
// pass --ignored. Simulator results are not real-card evidence.

fn simulator() -> Arc<crate::simulator::Simulator> {
    crate::simulator::Simulator::from_environment().expect("simulator; see ci/satochip-sim")
}

fn assert_matches_vector(account: &CardInitAccount) {
    let vector = vector();
    assert_eq!(
        hex::encode(&account.master_fingerprint),
        vector["coleman_result"]["master_fingerprint"]
    );
    assert_eq!(account.path, "m/84h/1h/0h");
    assert_eq!(
        account.account_xpub,
        vector["coleman_result"]["account_tpub"]
    );
    assert_eq!(
        hex::encode(&account.child_0_0_public_key),
        vector["coleman_result"]["child_0_0_public_key"]
    );
}

/// Independent readback through the signing path, not the initialization session.
fn assert_card_exports_vector(simulator: &Arc<crate::simulator::Simulator>, pin: &[u8]) {
    use bitcoin::bip32::Xpub;
    use oms_signer_api::Signer;
    let channel: Arc<dyn oms_signer_api::CardChannel> =
        CardChannelAdapter::new(Box::new(simulator.tap().expect("tap")));
    let (signer, _) = oms_signer_satochip::SatochipSigner::authorize_first_use(
        channel,
        oms_signer_satochip::SecretPin::new(pin.to_vec()).expect("pin"),
    )
    .expect("card authorizes with the new PIN");
    let path: oms_signer_api::DerivationPath = "m/84h/1h/0h".parse().expect("path");
    let account = signer.get_account(&path).expect("card account");
    let expected: Xpub = vector()["coleman_result"]["account_tpub"]
        .as_str()
        .expect("tpub")
        .parse()
        .expect("tpub");
    assert_eq!(hex::encode(account.master_fingerprint), "64d6b690");
    assert_eq!(account.public_key, expected.public_key.serialize());
    assert_eq!(account.chain_code, expected.chain_code.to_bytes());
    assert_eq!(
        account.parent_fingerprint,
        expected.parent_fingerprint.to_bytes()
    );
    signer.end_session();
}

fn inspect(simulator: &Arc<crate::simulator::Simulator>) -> CardInitCardState {
    inspect_initialization_card_for_model(
        CardChannelAdapter::new(Box::new(simulator.tap().expect("tap"))),
        oms_ffi::CardModel::SatochipV0_12,
    )
    .expect("inspect")
}

#[test]
#[ignore = "requires the opt-in jCardSim simulator; never operates on physical cards"]
fn simulator_factory_reset_clears_the_wallet_and_allows_reinitialization() {
    use oms_ffi::{CardResetOutcome, CardResetSession, CardResetStep};
    let simulator = simulator();
    let mut console =
        ScriptedConsole::new(&[], &["", "yes", "", "yes"]).with_setup_and_backup(b"123456", true);
    let account = run(
        &mut console,
        &mut SimulatorCards(simulator.clone()),
        &signet_options(),
    )
    .unwrap();
    let reset = CardResetSession::new_for_model(oms_ffi::CardModel::SatochipV0_12).unwrap();
    let id = vec![1, 2, 3, 4];
    let tap = || CardChannelAdapter::new(Box::new(simulator.tap().unwrap()));
    assert_eq!(
        reset.inspect(tap(), id.clone()).unwrap().step,
        CardResetStep::AwaitingConfirmation
    );
    reset.confirm(true).unwrap();
    for round in 1..=5 {
        let progress = reset.reset_tap(tap(), id.clone()).unwrap();
        assert_eq!(progress.completed_rounds, round);
    }
    assert_eq!(
        reset.verify(tap(), id).unwrap().outcome,
        CardResetOutcome::VerifiedBlank
    );
    assert_eq!(inspect(&simulator), CardInitCardState::NeedsSetup);
    let mut console =
        ScriptedConsole::new(&[], &["", "yes", "", "yes"]).with_setup_and_backup(b"654321", true);
    let restored = run(
        &mut console,
        &mut SimulatorCards(simulator.clone()),
        &signet_options(),
    )
    .unwrap();
    assert_eq!(restored, account);
}

#[test]
#[ignore = "requires the opt-in jCardSim simulator; never operates on physical cards"]
fn simulator_factory_reset_obeys_power_cycles_and_status_interruptions() {
    use oms_ffi::CardChannel;
    let simulator = simulator();
    let reset = vec![0xb0, 0xff, 0, 0];
    let select = vec![
        0, 0xa4, 4, 0, 8, 0x53, 0x61, 0x74, 0x6f, 0x43, 0x68, 0x69, 0x70,
    ];
    let tap = simulator.tap().unwrap();
    assert_eq!(tap.transmit(select.clone()).unwrap(), [0x90, 0]);
    assert_eq!(tap.transmit(reset.clone()).unwrap(), [0xff, 4]);
    assert_eq!(tap.transmit(reset.clone()).unwrap(), [0xff, 0xff]);
    let tap = simulator.tap().unwrap();
    assert_eq!(tap.transmit(select.clone()).unwrap(), [0x90, 0]);
    assert_eq!(tap.transmit(reset.clone()).unwrap(), [0xff, 4]);
    let tap = simulator.tap().unwrap();
    tap.transmit(select.clone()).unwrap();
    tap.transmit(vec![0xb0, 0x3c, 0, 0]).unwrap();
    assert_eq!(tap.transmit(reset.clone()).unwrap(), [0xff, 0xff]);
    for remaining in (0..5).rev() {
        let tap = simulator.tap().unwrap();
        assert_eq!(tap.transmit(select.clone()).unwrap(), [0x90, 0]);
        assert_eq!(tap.transmit(reset.clone()).unwrap(), [0xff, remaining]);
    }
    assert_eq!(inspect(&simulator), CardInitCardState::NeedsSetup);
}

#[test]
#[ignore = "requires the opt-in jCardSim simulator (ci/satochip-sim/build.sh)"]
fn simulator_initializes_a_blank_card_from_backup_and_reads_back() {
    let simulator = simulator();
    assert_eq!(inspect(&simulator), CardInitCardState::NeedsSetup);
    let mut console =
        ScriptedConsole::new(&[], &["", "yes", "", "yes"]).with_setup_and_backup(b"123456", true);
    let account = run(
        &mut console,
        &mut SimulatorCards(Arc::clone(&simulator)),
        &signet_options(),
    )
    .expect("initialized");
    assert_matches_vector(&account);
    assert!(console.shown.iter().any(|line| line == RISK_PROMPT));
    assert_eq!(inspect(&simulator), CardInitCardState::Seeded);
    assert_card_exports_vector(&simulator, b"123456");

    let mut again = ScriptedConsole::new(&[], &[""]).with_backup();
    let error = run(
        &mut again,
        &mut SimulatorCards(Arc::clone(&simulator)),
        &signet_options(),
    )
    .expect_err("seeded cards are refused");
    assert!(error.contains("already contains a seed"), "{error}");
}

#[test]
#[ignore = "requires the opt-in jCardSim simulator (ci/satochip-sim/build.sh)"]
fn simulator_declined_risk_sends_no_seed_and_existing_pin_path_completes() {
    let simulator = simulator();
    let mut declined =
        ScriptedConsole::new(&[], &["", "yes", "", "no"]).with_setup_and_backup(b"123456", true);
    let error = run(
        &mut declined,
        &mut SimulatorCards(Arc::clone(&simulator)),
        &signet_options(),
    )
    .expect_err("declined");
    assert!(error.contains("No seed was sent"), "{error}");
    assert_eq!(
        inspect(&simulator),
        CardInitCardState::NeedsSeed,
        "SETUP happened, the seed did not"
    );

    let mut wrong = ScriptedConsole::new(&[b"999999"], &["", "yes"]);
    let error = run(
        &mut wrong,
        &mut SimulatorCards(Arc::clone(&simulator)),
        &signet_options(),
    )
    .expect_err("wrong PIN");
    assert!(error.contains("4 attempt(s) remain"), "{error}");
    assert!(error.contains("no seed was sent"), "{error}");

    let mut existing =
        ScriptedConsole::new(&[], &["", "yes", "", "yes"]).with_setup_and_backup(b"123456", false);
    let account = run(
        &mut existing,
        &mut SimulatorCards(Arc::clone(&simulator)),
        &signet_options(),
    )
    .expect("existing PIN path");
    assert_matches_vector(&account);
    assert_card_exports_vector(&simulator, b"123456");
}

/// Forwards the first command after `armed` is set, then loses its response.
struct LossyTap {
    inner: crate::simulator::SimulatorTap,
    armed: Arc<AtomicBool>,
    lost: Arc<AtomicU64>,
    closed: AtomicBool,
}

impl CardChannel for LossyTap {
    fn transmit(&self, apdu: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        if self.closed.load(Ordering::SeqCst) {
            return Err(CardChannelError::NotConnected);
        }
        let response = self.inner.transmit(apdu);
        if self.armed.swap(false, Ordering::SeqCst) {
            self.lost.fetch_add(1, Ordering::SeqCst);
            self.closed.store(true, Ordering::SeqCst);
            return Err(CardChannelError::Disconnected);
        }
        response
    }
    fn is_connected(&self) -> bool {
        !self.closed.load(Ordering::SeqCst) && self.inner.is_connected()
    }
    fn set_timeout(&self, timeout_ms: u32) -> Result<(), CardChannelError> {
        self.inner.set_timeout(timeout_ms)
    }
    fn close(&self) {
        self.closed.store(true, Ordering::SeqCst);
        self.inner.close();
    }
}

struct LossyCards {
    simulator: Arc<crate::simulator::Simulator>,
    armed: Arc<AtomicBool>,
    lost: Arc<AtomicU64>,
}

impl CardSource for LossyCards {
    fn present(&mut self) -> Result<Arc<CardChannelAdapter>, String> {
        Ok(CardChannelAdapter::new(Box::new(LossyTap {
            inner: self.simulator.tap()?,
            armed: Arc::clone(&self.armed),
            lost: Arc::clone(&self.lost),
            closed: AtomicBool::new(false),
        })))
    }
}

#[test]
#[ignore = "requires the opt-in jCardSim simulator (ci/satochip-sim/build.sh)"]
fn simulator_lost_import_response_is_resolved_by_readback_after_reconnect() {
    let simulator = simulator();
    let armed = Arc::new(AtomicBool::new(false));
    let lost = Arc::new(AtomicU64::new(0));
    let mut console = ScriptedConsole::new(&[], &["", "yes", "", "yes", ""])
        .with_setup_and_backup(b"123456", true);
    console.on_risk_answer = Some(Arc::clone(&armed));
    let account = run(
        &mut console,
        &mut LossyCards {
            simulator: Arc::clone(&simulator),
            armed,
            lost: Arc::clone(&lost),
        },
        &signet_options(),
    )
    .expect("reconnect resolves the unknown IMPORT result");
    assert_eq!(
        lost.load(Ordering::SeqCst),
        1,
        "the IMPORT response was lost"
    );
    assert!(
        console
            .prompts
            .iter()
            .any(|prompt| prompt.starts_with("Card connection lost")),
        "the user is asked to present the same card"
    );
    assert_matches_vector(&account);
    assert_card_exports_vector(&simulator, b"123456");
}

fn modern_options() -> Options {
    Options {
        profile: CardModel::SatochipV0_16,
        ..signet_options()
    }
}

fn modern_simulator() -> Arc<crate::simulator::Simulator> {
    crate::simulator::Simulator::from_environment_for_profile(CardModel::SatochipV0_16).unwrap()
}

#[test]
#[ignore = "requires the pinned 0.16 simulator classpath; no physical card"]
fn simulator_v016_import_and_single_tap_reset_use_the_ffi() {
    let simulator = modern_simulator();
    let mut console =
        ScriptedConsole::new(&[], &["", "yes", "", "yes"]).with_setup_and_backup(b"123456", true);
    let account = run(
        &mut console,
        &mut SimulatorCards(simulator.clone()),
        &modern_options(),
    )
    .unwrap();
    assert_matches_vector(&account);
    let tap = || CardChannelAdapter::new(Box::new(simulator.tap().unwrap()));
    let probe = oms_ffi::SatochipIdentityProbe::probe_against_registry(
        tap(),
        Some(CardModel::SatochipV0_16),
        vec![],
    )
    .unwrap();
    probe.confirm_unknown_risk().unwrap();
    let authorization = probe
        .authorize(
            tap(),
            PendingCardPin::new_for_model(b"123456".to_vec(), CardModel::SatochipV0_16).unwrap(),
        )
        .unwrap();
    let identity = authorization.identity();
    let wallet = oms_ffi::WalletSession::new_card_candidate(
        authorization,
        AppNetwork::Signet,
        0,
        oms_ffi::AccountType::P2wpkh,
    )
    .unwrap();
    assert_eq!(
        wallet.snapshot().unwrap().fingerprint,
        account.master_fingerprint
    );
    wallet
        .install_card_authorization_with_session_pin(tap())
        .unwrap();
    wallet.close_card_authorization().unwrap();
    let again = identity
        .authorize(
            tap(),
            PendingCardPin::new_for_model(b"123456".to_vec(), CardModel::SatochipV0_16).unwrap(),
        )
        .unwrap();
    let reauthorized = oms_ffi::WalletSession::new_card_candidate(
        again,
        AppNetwork::Signet,
        0,
        oms_ffi::AccountType::P2wpkh,
    )
    .unwrap();
    assert_eq!(
        reauthorized.snapshot().unwrap().fingerprint,
        account.master_fingerprint
    );
    reauthorized.end_session();
    wallet.end_session();
    let reset =
        oms_ffi::CardResetSession::new_for_model(oms_ffi::CardModel::SatochipV0_16).unwrap();
    let tag = vec![1, 2, 3, 4]; // Simulator-only platform tag; never used for a real reader.
    let progress = reset.inspect(tap(), tag.clone()).unwrap();
    assert_eq!(progress.total_steps, 1);
    reset.confirm(true).unwrap();
    let progress = reset.reset_tap(tap(), tag).unwrap();
    assert_eq!(progress.step, oms_ffi::CardResetStep::Completed);
    assert_eq!(progress.completed_rounds, 1);
    assert_eq!(
        inspect_initialization_card_for_model(tap(), CardModel::SatochipV0_16),
        Ok(CardInitCardState::NeedsSetup)
    );
}

struct GeneratedConsole {
    script: ScriptedConsole,
    words: Zeroizing<Vec<u16>>,
}
impl Console for GeneratedConsole {
    fn hidden(&mut self, prompt: &str, max_len: usize) -> Result<Zeroizing<Vec<u8>>, String> {
        if let Some(position) = prompt
            .strip_prefix("Reenter word ")
            .and_then(|s| s.split(' ').next())
            .and_then(|s| s.parse::<usize>().ok())
        {
            return Ok(Zeroizing::new(
                Language::English.word_list()[usize::from(self.words[position - 1])]
                    .as_bytes()
                    .to_vec(),
            ));
        }
        self.script.hidden(prompt, max_len)
    }
    fn line(&mut self, prompt: &str) -> Result<String, String> {
        self.script.line(prompt)
    }
    fn show(&mut self, text: &str) {
        if let Some(index) = Language::English.find_word(text) {
            self.words.push(index);
        } else {
            self.script.show(text);
        }
    }
}

#[test]
#[ignore = "requires the opt-in jCardSim simulator (ci/satochip-sim/build.sh)"]
fn simulator_v012_generates_24_words_with_card_entropy() {
    let simulator = simulator();
    let mut console = GeneratedConsole {
        script: ScriptedConsole::new(
            &[b"123456", b"123456", b"123456"],
            &["", "yes", "", "", "", "yes"],
        ),
        words: Zeroizing::new(Vec::new()),
    };
    let options = Options {
        generate: true,
        ..signet_options()
    };
    run(&mut console, &mut SimulatorCards(simulator), &options).unwrap();
    assert_eq!(console.words.len(), 24);
    assert!(
        console
            .script
            .shown
            .iter()
            .any(|s| s.starts_with("Entropy source: phone + card"))
    );
}

#[test]
#[ignore = "requires the pinned 0.16 simulator classpath; no physical card"]
fn simulator_v016_generates_24_words_with_card_entropy() {
    let simulator = modern_simulator();
    let mut console = GeneratedConsole {
        script: ScriptedConsole::new(
            &[b"123456", b"123456", b"123456"],
            &["", "yes", "", "", "", "yes"],
        ),
        words: Zeroizing::new(Vec::new()),
    };
    let options = Options {
        generate: true,
        ..modern_options()
    };
    run(&mut console, &mut SimulatorCards(simulator), &options).unwrap();
    assert_eq!(console.words.len(), 24);
    assert!(
        console
            .script
            .shown
            .iter()
            .any(|s| s.starts_with("Entropy source: phone + card"))
    );
}

#[test]
fn version_mismatch_and_nfc_disabled_have_specific_cli_errors() {
    assert!(describe(&CardInitError::CardVersionMismatch).contains("--card-profile"));
    assert!(describe(&CardInitError::CardNfcDisabled).contains("external tools"));
    assert!(describe(&CardInitError::CardUnsupportedVersion).contains("0.16"));
}

// The simulator provides crypto; this byte transport only injects public failure conditions.
struct RandomTap {
    inner: crate::simulator::SimulatorTap,
    wrapped: AtomicU64,
    failure: Option<CardChannelError>,
    policy: Option<u8>,
    pause: Option<(Arc<std::sync::Barrier>, Arc<std::sync::Barrier>)>,
}
impl CardChannel for RandomTap {
    fn transmit(&self, apdu: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        let select = apdu[1] == 0xa4;
        let random = apdu[1] == 0x82 && self.wrapped.fetch_add(1, Ordering::SeqCst) == 1;
        let mut response = self.inner.transmit(apdu)?;
        if select && let Some(policy) = self.policy {
            response[17] = policy;
        }
        if random {
            if let Some((entered, release)) = &self.pause {
                entered.wait();
                release.wait();
            }
            if let Some(error) = self.failure {
                return Err(error);
            }
            if self.pause.is_none() && self.policy.is_none() {
                return Ok(vec![0x9c, 0x4b]);
            }
        }
        Ok(response)
    }
    fn is_connected(&self) -> bool {
        self.inner.is_connected()
    }
    fn set_timeout(&self, timeout: u32) -> Result<(), CardChannelError> {
        self.inner.set_timeout(timeout)
    }
    fn close(&self) {
        self.inner.close();
    }
}

fn setup_v016() -> Arc<CardSetupSession> {
    let pin =
        || PendingCardPin::new_for_model(b"123456".to_vec(), CardModel::SatochipV0_16).unwrap();
    let setup = CardSetupSession::new_for_model(
        pin(),
        Some(pin()),
        CardInitPinKind::New,
        CardModel::SatochipV0_16,
    )
    .unwrap();
    setup.confirm_risk(true).unwrap();
    setup
}

#[test]
#[ignore = "requires the pinned 0.16 simulator classpath; no physical card"]
fn simulator_v016_ffi_random_retry_preserves_pin_only_after_transport_loss() {
    for failure in [Some(CardChannelError::Disconnected), None] {
        let simulator = modern_simulator();
        let setup = setup_v016();
        setup
            .connect(CardChannelAdapter::new(Box::new(simulator.tap().unwrap())))
            .unwrap();
        assert_eq!(setup.verify_identity(), Ok(CardInitStep::Completed));
        let channel = CardChannelAdapter::new(Box::new(RandomTap {
            inner: simulator.tap().unwrap(),
            wrapped: AtomicU64::new(0),
            failure,
            policy: None,
            pause: None,
        }));
        assert_eq!(
            setup.fetch_card_random(channel),
            Ok(CardInitStep::AwaitingRiskConfirmation)
        );
        assert_eq!(
            setup.card_random_availability(),
            Ok(CardRandomAvailability::Failed)
        );
        let tap = || CardChannelAdapter::new(Box::new(simulator.tap().unwrap()));
        if failure.is_none() {
            assert_eq!(setup.retry_card_random(tap()), Err(CardInitError::NotReady));
            setup
                .set_card_random_retry_pin(
                    PendingCardPin::new_for_model(b"123456".to_vec(), CardModel::SatochipV0_16)
                        .unwrap(),
                )
                .unwrap();
        }
        assert_eq!(setup.retry_card_random(tap()), Ok(CardInitStep::Completed));
        assert_eq!(
            setup.card_random_availability(),
            Ok(CardRandomAvailability::Collected)
        );
        let handle = setup.take_card_entropy().unwrap();
        assert!(setup.take_card_entropy().is_err());
        let generator = oms_ffi::CardInitGeneration::new_mixed(handle.clone()).unwrap();
        setup.cancel();
        assert_eq!(generator.word_at(0), Err(CardInitError::Ended));
        assert!(oms_ffi::CardInitGeneration::new_mixed(handle).is_err());
    }
}

#[test]
#[ignore = "requires the pinned 0.16 simulator classpath; no physical card"]
fn simulator_v016_ffi_fallback_requires_confirmation_and_import_discards_entropy() {
    for policy in [1, 2] {
        let simulator = modern_simulator();
        let setup = setup_v016();
        setup
            .connect(CardChannelAdapter::new(Box::new(simulator.tap().unwrap())))
            .unwrap();
        setup.verify_identity().unwrap();
        setup
            .fetch_card_random(CardChannelAdapter::new(Box::new(RandomTap {
                inner: simulator.tap().unwrap(),
                wrapped: AtomicU64::new(0),
                failure: None,
                policy: Some(policy),
                pause: None,
            })))
            .unwrap();
        assert_eq!(setup.progress(), Ok(CardInitStep::AwaitingRiskConfirmation));
        assert_eq!(
            setup.card_random_availability(),
            Ok(if policy == 1 {
                CardRandomAvailability::Disabled
            } else {
                CardRandomAvailability::Blocked
            })
        );
        assert!(setup.take_card_entropy().is_err());
        assert_eq!(
            setup.confirm_phone_only(false),
            Err(CardInitError::RiskDeclined)
        );
        assert_eq!(setup.progress(), Ok(CardInitStep::AwaitingRiskConfirmation));
        assert_eq!(setup.confirm_phone_only(true), Ok(CardInitStep::Completed));
        assert!(setup.take_card_entropy().is_err());
    }
    let simulator = modern_simulator();
    let setup = setup_v016();
    setup
        .connect(CardChannelAdapter::new(Box::new(simulator.tap().unwrap())))
        .unwrap();
    setup.verify_identity().unwrap();
    setup
        .fetch_card_random(CardChannelAdapter::new(Box::new(simulator.tap().unwrap())))
        .unwrap();
    let handle = setup.take_card_entropy().unwrap();
    setup.finish_setup_for_import().unwrap();
    assert!(oms_ffi::CardInitGeneration::new_mixed(handle).is_err());
}

#[test]
#[ignore = "requires the pinned 0.16 simulator classpath; no physical card"]
fn simulator_v016_ffi_cancel_drops_a_late_random_response() {
    let simulator = modern_simulator();
    let setup = setup_v016();
    let ready = Arc::new(std::sync::Barrier::new(2));
    let release = Arc::new(std::sync::Barrier::new(2));
    setup
        .connect(CardChannelAdapter::new(Box::new(simulator.tap().unwrap())))
        .unwrap();
    setup.verify_identity().unwrap();
    let channel = CardChannelAdapter::new(Box::new(RandomTap {
        inner: simulator.tap().unwrap(),
        wrapped: AtomicU64::new(0),
        failure: None,
        policy: None,
        pause: Some((ready.clone(), release.clone())),
    }));
    let working = setup.clone();
    let worker = std::thread::spawn(move || working.fetch_card_random(channel));
    ready.wait();
    setup.cancel();
    release.wait();
    assert_eq!(worker.join().unwrap(), Err(CardInitError::Ended));
    assert!(matches!(
        setup.take_card_entropy(),
        Err(CardInitError::Ended)
    ));
    assert_eq!(setup.progress(), Ok(CardInitStep::Ended));
}

#[test]
fn cli_generation_word_count_is_explicit_about_the_fixed_mode() {
    for count in ["12", "24"] {
        let matches = crate::cli()
            .try_get_matches_from([
                "oms-cli",
                "card-init",
                "--path",
                "m/84h/1h/0h",
                "--generate",
                "--card-profile",
                "0.16",
                "--words",
                count,
            ])
            .unwrap();
        assert!(
            crate::generation_word_count(matches.subcommand().unwrap().1)
                .unwrap_err()
                .contains("fixed at 24")
        );
    }
    let matches = crate::cli()
        .try_get_matches_from([
            "oms-cli",
            "card-init",
            "--path",
            "m/84h/1h/0h",
            "--generate",
            "--card-profile",
            "0.16",
        ])
        .unwrap();
    assert!(crate::generation_word_count(matches.subcommand().unwrap().1).is_ok());
}

struct ResetCards {
    simulator: Arc<crate::simulator::Simulator>,
    taps: u32,
}
impl CardSource for ResetCards {
    fn present(&mut self) -> Result<Arc<CardChannelAdapter>, String> {
        self.taps += 1;
        if self.taps == 3 {
            return Err("card temporarily absent".to_owned());
        }
        if self.taps == 2 {
            Ok(CardChannelAdapter::new(Box::new(RandomTap {
                inner: self.simulator.tap()?,
                wrapped: AtomicU64::new(1),
                failure: Some(CardChannelError::Disconnected),
                policy: None,
                pause: None,
            })))
        } else {
            Ok(CardChannelAdapter::new(Box::new(self.simulator.tap()?)))
        }
    }
}

#[test]
#[ignore = "requires the pinned 0.16 simulator classpath; no physical card"]
fn simulator_v016_desktop_reset_confirms_backup_and_checks_unknown_without_resending() {
    let simulator = modern_simulator();
    let mut console =
        ScriptedConsole::new(&[], &["", "yes", "", "yes"]).with_setup_and_backup(b"123456", true);
    run(
        &mut console,
        &mut SimulatorCards(simulator.clone()),
        &modern_options(),
    )
    .unwrap();
    let mut declined = ScriptedConsole::new(&[], &["", "no"]);
    assert!(crate::card_reset::run(&mut declined, &mut SimulatorCards(simulator.clone())).is_err());
    assert_eq!(
        inspect_initialization_card_for_model(
            CardChannelAdapter::new(Box::new(simulator.tap().unwrap())),
            CardModel::SatochipV0_16
        ),
        Ok(CardInitCardState::Seeded)
    );
    let mut console = ScriptedConsole::new(&[], &["", "erase", "", "check", "check"]);
    let mut cards = ResetCards { simulator, taps: 0 };
    crate::card_reset::run(&mut console, &mut cards).unwrap();
    assert_eq!(cards.taps, 4);
    assert!(
        console
            .shown
            .iter()
            .any(|line| line.contains("command will not be resent"))
    );
    assert!(console.hidden.is_empty());
}

#[test]
#[ignore = "requires the pinned 0.16 simulator classpath; no physical card"]
fn simulator_v016_cli_random_retry_survives_a_missing_card_without_reentering_pin() {
    let simulator = modern_simulator();
    let setup = setup_v016();
    setup
        .connect(CardChannelAdapter::new(Box::new(simulator.tap().unwrap())))
        .unwrap();
    setup.verify_identity().unwrap();
    setup
        .fetch_card_random(CardChannelAdapter::new(Box::new(RandomTap {
            inner: simulator.tap().unwrap(),
            wrapped: AtomicU64::new(0),
            failure: None,
            policy: None,
            pause: None,
        })))
        .unwrap();
    let mut console = ScriptedConsole::new(&[b"123456"], &["retry", "", "retry", ""]);
    let mut cards = ResetCards { simulator, taps: 2 };
    choose_entropy(&mut console, &mut cards, &setup, CardModel::SatochipV0_16).unwrap();
    assert_eq!(cards.taps, 4);
    assert!(console.hidden.is_empty());
    assert_eq!(
        console
            .prompts
            .iter()
            .filter(|s| s.contains("Card PIN"))
            .count(),
        1
    );
    let generation = setup.generate_mnemonic().unwrap();
    setup.cancel();
    assert_eq!(generation.word_at(0), Err(CardInitError::Ended));
}

#[test]
#[ignore = "requires the pinned 0.16 simulator classpath; no physical card"]
fn simulator_v016_generation_rounds_require_fresh_entropy_and_clear_old_words() {
    let simulator = modern_simulator();
    let setup = setup_v016();
    let tap = || CardChannelAdapter::new(Box::new(simulator.tap().unwrap()));
    setup.connect(tap()).unwrap();
    setup.verify_identity().unwrap();
    assert!(setup.has_session_pin());
    assert!(setup.generate_mnemonic().is_err());
    for _ in 0..3 {
        assert_eq!(setup.fetch_card_random(tap()), Ok(CardInitStep::Completed));
        let generation = setup.generate_mnemonic().unwrap();
        assert_eq!(generation.word_count(), Ok(24));
        assert!(setup.generate_mnemonic().is_err());
        setup.discard_generation().unwrap();
        assert_eq!(generation.word_at(0), Err(CardInitError::Ended));
        assert!(setup.generate_mnemonic().is_err());
        assert!(setup.has_session_pin());
    }
    let channel = CardChannelAdapter::new(Box::new(RandomTap {
        inner: simulator.tap().unwrap(),
        wrapped: AtomicU64::new(0),
        failure: None,
        policy: Some(1),
        pause: None,
    }));
    setup.fetch_card_random(channel).unwrap();
    assert!(setup.generate_mnemonic().is_err());
    setup.finish_setup_for_import().unwrap();
    assert!(setup.generate_mnemonic().is_err());
    let channel = CardChannelAdapter::new(Box::new(RandomTap {
        inner: simulator.tap().unwrap(),
        wrapped: AtomicU64::new(0),
        failure: None,
        policy: Some(1),
        pause: None,
    }));
    setup.fetch_card_random(channel).unwrap();
    setup.confirm_phone_only(true).unwrap();
    let phone = setup.generate_mnemonic().unwrap();
    setup.cancel();
    assert_eq!(phone.word_at(0), Err(CardInitError::Ended));
    assert!(!setup.has_session_pin());
}
