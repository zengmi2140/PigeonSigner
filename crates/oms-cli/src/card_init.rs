//! `oms-cli card-init`: initialize a Satochip card from an existing backup through
//! the same FFI initialization session the Android shell uses.

use std::io::{self, IsTerminal, Read, Write};
use std::sync::Arc;

use bip39::Language;
use oms_ffi::{
    AppNetwork, CardChannel, CardChannelAdapter, CardChannelError, CardInitAccount,
    CardInitBackupEntry, CardInitCardState, CardInitError, CardInitMaterial, CardInitOutcome,
    CardInitPinKind, CardInitSession, CardInitStep, CardModel, CardRandomAvailability,
    CardSetupSession, PendingCardPin, inspect_initialization_card_for_model,
};
use oms_signer_api::ChannelError;
use zeroize::Zeroizing;

/// docs/02 section 5.1: the same prompt before setup and before seed import.
pub(crate) const RISK_PROMPT: &str = "本 App 不验证卡片来源（不论正品还是自刷），只用于无资金测试\n\
     This app does not verify where the card came from (genuine or self-flashed); use it only for tests without funds.";

const MAX_WORD_BYTES: usize = 16;
const MAX_PIN_BYTES: usize = 16;
const MAX_PASSPHRASE_BYTES: usize = 1024;

pub(crate) struct Options {
    pub network: AppNetwork,
    pub account: u32,
    pub word_count: usize,
    pub passphrase: bool,
    pub profile: CardModel,
    pub generate: bool,
}

pub(crate) trait Console {
    /// Reads one line without echo; the bytes stay in a zeroizing buffer.
    fn hidden(&mut self, prompt: &str, max_len: usize) -> Result<Zeroizing<Vec<u8>>, String>;
    fn line(&mut self, prompt: &str) -> Result<String, String>;
    fn show(&mut self, text: &str);
}

/// Presents the card for one tap.
pub(crate) trait CardSource {
    fn present(&mut self) -> Result<Arc<CardChannelAdapter>, String>;
}

pub(crate) fn run(
    console: &mut dyn Console,
    cards: &mut dyn CardSource,
    options: &Options,
) -> Result<CardInitAccount, String> {
    console.line("Insert the card to set up, then press Enter")?;
    let state = inspect_initialization_card_for_model(cards.present()?, options.profile)
        .map_err(|error| format!("{}; no seed was sent", describe(&error)))?;
    let (pin, confirmation, kind) = match state {
        CardInitCardState::Seeded => {
            return Err("the card already contains a seed; nothing was written. Use card mode to export its account and compare it with your backup".to_owned());
        }
        CardInitCardState::NeedsSetup => {
            console.show(
                "The card is not set up. Choose a new PIN of 4-16 digits. No PUK is kept: a forgotten or blocked PIN cannot be recovered.",
            );
            let pin = read_pin(console, "New PIN (input hidden): ", options.profile)?;
            let confirmation =
                read_pin(console, "Repeat new PIN (input hidden): ", options.profile)?;
            (pin, Some(confirmation), CardInitPinKind::New)
        }
        CardInitCardState::NeedsSeed => {
            console.show(
                "The card is set up but holds no seed. Enter the PIN this card already uses.",
            );
            (
                read_pin(console, "Card PIN (input hidden): ", options.profile)?,
                None,
                CardInitPinKind::Existing,
            )
        }
    };
    let setup = CardSetupSession::new_for_model(pin, confirmation, kind, options.profile)
        .map_err(|error| format!("{}; no seed was sent", describe(&error)))?;
    console.show(RISK_PROMPT);
    let answer = console.line("Type yes to set up or verify this card: ")?;
    setup
        .confirm_risk(is_yes(&answer))
        .map_err(|error| describe(&error))?;
    let setup_result = (|| {
        let step = setup
            .connect(cards.present()?)
            .map_err(|error| describe(&error))?;
        if step != CardInitStep::AwaitingIdentity {
            return Err("unexpected setup step".to_owned());
        }
        let step = setup.verify_identity().map_err(|error| describe(&error))?;
        if !matches!(
            step,
            CardInitStep::Completed | CardInitStep::AwaitingRiskConfirmation
        ) {
            return Err("unexpected setup completion step".to_owned());
        }
        Ok(())
    })();
    if let Err(error) = setup_result {
        let sent = setup.setup_sent();
        setup.cancel();
        return Err(if sent {
            format!(
                "{error}; SETUP was sent and may have modified the card; no seed was sent; diagnose externally"
            )
        } else {
            format!("{error}; no seed was sent")
        });
    }
    console
        .show("Card PIN is set and identity checked; no seed was sent. Prepare the backup next.");
    if options.generate {
        choose_entropy(console, cards, &setup, options.profile)?;
    } else {
        setup
            .finish_setup_for_import()
            .map_err(|error| describe(&error))?;
    }
    let material = if options.generate {
        generate_backup(console, options, &setup)?
    } else {
        enter_backup(console, options)?
    };
    let account = material.account();
    console.show(&format!(
        "Backup account: master fingerprint {}, path {}, {}",
        hex::encode(&account.master_fingerprint),
        account.path,
        account.account_xpub
    ));
    console.line("Insert a set-up card to write the seed, then press Enter")?;
    match inspect_initialization_card_for_model(cards.present()?, options.profile)
        .map_err(|error| describe(&error))?
    {
        CardInitCardState::NeedsSeed => {}
        CardInitCardState::NeedsSetup => {
            return Err("the card is not set up; no seed was sent".to_owned());
        }
        CardInitCardState::Seeded => {
            return Err("the card already contains a seed; nothing was written".to_owned());
        }
    }
    if !setup.has_session_pin() {
        setup
            .set_card_random_retry_pin(read_pin(
                console,
                "Card PIN (input hidden): ",
                options.profile,
            )?)
            .map_err(|error| describe(&error))?;
    }
    let session = material
        .begin_with_setup(setup.clone())
        .map_err(|error| format!("{}; no seed was sent", describe(&error)))?;
    match drive(console, cards, &session) {
        Ok(()) => Ok(session.account()),
        Err(error) => Err(format!("{error}. {}", outcome_text(session.cancel()))),
    }
}

fn choose_entropy(
    console: &mut dyn Console,
    cards: &mut dyn CardSource,
    setup: &CardSetupSession,
    model: CardModel,
) -> Result<(), String> {
    if setup.progress() == Ok(CardInitStep::Completed) {
        console.line("Present the same card, then press Enter to fetch fresh randomness")?;
        setup
            .fetch_card_random(cards.present()?)
            .map_err(|error| describe(&error))?;
    }
    let mut retry_pin_supplied = false;
    loop {
        let availability = setup
            .card_random_availability()
            .map_err(|error| describe(&error))?;
        if availability == CardRandomAvailability::Collected {
            console.show("Entropy source: phone + card. Card randomness quality is not verified.");
            return Ok(());
        }
        console.show(match availability {
            CardRandomAvailability::Disabled => {
                "The card reports randomness disabled; external tools may enable it."
            }
            CardRandomAvailability::Blocked => {
                "The card reports randomness blocked; factory reset is required to restore it."
            }
            CardRandomAvailability::Unavailable => {
                "Card randomness is unavailable; the reason is unspecified."
            }
            CardRandomAvailability::Failed => {
                "Fetching card randomness failed. You may retry with the same card."
            }
            _ => return Err("unexpected card randomness state".to_owned()),
        });
        let answer = console.line(if availability == CardRandomAvailability::Failed {
            "Type phone to confirm phone-only 24-word generation, retry to fetch again, or cancel: "
        } else {
            "Type phone to confirm phone-only 24-word generation, or cancel: "
        })?;
        if answer.trim() == "phone" {
            setup
                .confirm_phone_only(true)
                .map_err(|error| describe(&error))?;
            console.show("Entropy source: phone only.");
            return Ok(());
        }
        if answer.trim() != "retry" || availability != CardRandomAvailability::Failed {
            return Err("cancelled; no seed was sent".to_owned());
        }
        // Only transport failures retain the backend's session PIN.
        if setup
            .card_random_failure()
            .map_err(|error| describe(&error))?
            != Some(CardInitError::CardChannelFailed)
            && !retry_pin_supplied
        {
            setup
                .set_card_random_retry_pin(read_pin(console, "Card PIN (input hidden): ", model)?)
                .map_err(|error| describe(&error))?;
            retry_pin_supplied = true;
        }
        let answer = console
            .line("Present the same card, then press Enter to fetch randomness or type cancel: ")?;
        if answer.trim() == "cancel" {
            return Err("cancelled; no seed was sent".to_owned());
        }
        let channel = match cards.present() {
            Ok(channel) => channel,
            Err(error) => {
                console.show(&format!(
                    "Card connection failed ({error}); no PIN was sent. Retry or cancel."
                ));
                continue;
            }
        };
        let result = setup.retry_card_random(channel);
        retry_pin_supplied = false;
        if let Err(error) = result
            && setup.progress() != Ok(CardInitStep::AwaitingRiskConfirmation)
        {
            return Err(describe(&error));
        }
    }
}

fn generate_backup(
    console: &mut dyn Console,
    options: &Options,
    setup: &CardSetupSession,
) -> Result<Arc<CardInitMaterial>, String> {
    let generator = setup
        .generate_mnemonic()
        .map_err(|error| describe(&error))?;
    loop {
        let count = generator.word_count().map_err(|error| describe(&error))?;
        console.show("Write these words on paper. Do not photograph or record this terminal.");
        for position in 0..count {
            console.show(&format!("Word {}:", position + 1));
            let index = generator
                .word_at(position)
                .map_err(|error| describe(&error))?;
            console.show(Language::English.word_list()[usize::from(index)]);
        }
        let answer = console
            .line("Press Enter to verify every word, type regenerate for new words, or cancel: ")?;
        match answer.trim() {
            "regenerate" => {
                generator
                    .regenerate_mixed()
                    .map_err(|error| describe(&error))?;
            }
            "" => break,
            _ => {
                generator.cancel();
                return Err("cancelled; no seed was sent".to_owned());
            }
        }
    }
    for position in 0..generator.word_count().map_err(|error| describe(&error))? {
        let mut word = console.hidden(
            &format!("Reenter word {} (input hidden): ", position + 1),
            MAX_WORD_BYTES,
        )?;
        let index = word_index(&mut word).ok_or("not a BIP39 English word")?;
        generator
            .set_verification_word(position, index)
            .map_err(|error| describe(&error))?;
    }
    generator
        .verify_backup()
        .map_err(|_| "backup verification failed; no seed was sent".to_owned())?;
    if !options.passphrase {
        return generator
            .finish_without_passphrase(options.network, options.account)
            .map_err(|error| describe(&error));
    }
    let Some(((first, first_rev), (second, second_rev))) = read_repeated_passphrase(console)?
    else {
        return generator
            .finish_without_passphrase(options.network, options.account)
            .map_err(|error| describe(&error));
    };
    generator
        .finish_with_passphrase(
            first,
            first_rev,
            second,
            second_rev,
            options.network,
            options.account,
        )
        .map_err(|error| describe(&error))
}

type ReviewedPassphrase = (Arc<oms_ffi::PassphraseInput>, u64);

/// `None` means both entries were left empty. Entries that differ in content are
/// compared by the FFI, which also owns erasing them.
fn read_repeated_passphrase(
    console: &mut dyn Console,
) -> Result<Option<(ReviewedPassphrase, ReviewedPassphrase)>, String> {
    let mut passphrase =
        console.hidden("BIP39 passphrase (input hidden): ", MAX_PASSPHRASE_BYTES)?;
    let mut confirmation = console.hidden(
        "Repeat BIP39 passphrase (input hidden): ",
        MAX_PASSPHRASE_BYTES,
    )?;
    if passphrase.is_empty() && confirmation.is_empty() {
        return Ok(None);
    }
    if passphrase.is_empty() || confirmation.is_empty() {
        return Err(describe(&CardInitError::PassphraseMismatch));
    }
    Ok(Some((
        to_passphrase_input(&mut passphrase)?,
        to_passphrase_input(&mut confirmation)?,
    )))
}

fn to_passphrase_input(bytes: &mut Zeroizing<Vec<u8>>) -> Result<ReviewedPassphrase, String> {
    let text = std::str::from_utf8(bytes.as_slice())
        .map_err(|_| "passphrase is not valid UTF-8".to_owned())?;
    let input = oms_ffi::PassphraseInput::new();
    for ch in text.chars() {
        input
            .append_scalar(ch as u32)
            .map_err(|_| "invalid passphrase scalar".to_owned())?;
    }
    bytes.clear();
    let rev = input
        .begin_review()
        .map_err(|_| "passphrase must not be empty".to_owned())?;
    Ok((input, rev))
}

fn enter_backup(
    console: &mut dyn Console,
    options: &Options,
) -> Result<Arc<CardInitMaterial>, String> {
    if !matches!(options.word_count, 12 | 24) {
        return Err("--words must be 12 or 24".to_owned());
    }
    let entry = CardInitBackupEntry::new();
    let mut position = 1;
    while position <= options.word_count {
        let mut word = console.hidden(
            &format!("Word {position} of {} (input hidden): ", options.word_count),
            MAX_WORD_BYTES,
        )?;
        match word_index(&mut word) {
            Some(index) => {
                entry.push_word(index).map_err(|error| describe(&error))?;
                position += 1;
            }
            None => console.show(&format!(
                "That is not a BIP39 English word; enter word {position} again."
            )),
        }
    }
    entry
        .finish_words()
        .map_err(|error| format!("backup words rejected: {}", describe(&error)))?;
    if !options.passphrase {
        return entry
            .choose_empty_passphrase(options.network, options.account)
            .map_err(|error| describe(&error));
    }
    let Some(((first, first_rev), (second, second_rev))) = read_repeated_passphrase(console)?
    else {
        return entry
            .choose_empty_passphrase(options.network, options.account)
            .map_err(|error| describe(&error));
    };
    entry
        .choose_passphrase_input(
            first,
            first_rev,
            second,
            second_rev,
            options.network,
            options.account,
        )
        .map_err(|error| describe(&error))
}

/// Lowercases in place so the typed word never leaves its zeroizing buffer.
pub(crate) fn word_index(word: &mut Zeroizing<Vec<u8>>) -> Option<u16> {
    word.make_ascii_lowercase();
    let text = std::str::from_utf8(word.as_slice()).ok()?.trim();
    Language::English.find_word(text)
}

fn read_pin(
    console: &mut dyn Console,
    prompt: &str,
    model: CardModel,
) -> Result<Arc<PendingCardPin>, String> {
    let mut bytes = console.hidden(prompt, MAX_PIN_BYTES)?;
    PendingCardPin::new_for_model(std::mem::take(&mut *bytes), model)
        .map_err(|_| "PIN must contain between 4 and 16 ASCII digits".to_owned())
}

pub(crate) fn is_yes(answer: &str) -> bool {
    answer.trim() == "yes"
}

fn drive(
    console: &mut dyn Console,
    cards: &mut dyn CardSource,
    session: &CardInitSession,
) -> Result<(), String> {
    let mut step = session
        .connect(cards.present()?)
        .map_err(|error| describe(&error))?;
    if step == CardInitStep::AwaitingIdentity {
        step = session
            .verify_identity()
            .map_err(|error| describe(&error))?;
    }
    if !matches!(
        step,
        CardInitStep::AwaitingRiskConfirmation | CardInitStep::ReadyToWrite
    ) {
        return Err(format!("unexpected initialization step {step:?}"));
    }
    console.show(RISK_PROMPT);
    let answer = console.line("Type yes to write the seed to this card: ")?;
    if step == CardInitStep::AwaitingRiskConfirmation {
        session
            .confirm_risk(is_yes(&answer))
            .map_err(|error| describe(&error))?;
    } else if !is_yes(&answer) {
        return Err("risk confirmation declined".to_owned());
    }
    loop {
        match session.write_and_verify() {
            Ok(CardInitStep::Completed) => return Ok(()),
            Ok(step) => return Err(format!("unexpected initialization step {step:?}")),
            Err(CardInitError::CardChannelFailed)
                if session.progress() == Ok(CardInitStep::AwaitingCard) =>
            {
                let answer = console.line(
                    "Card connection lost. Present the same card and press Enter to retry, or type cancel: ",
                )?;
                if answer.trim() == "cancel" {
                    return Err("cancelled".to_owned());
                }
                let step = session
                    .connect(cards.present()?)
                    .map_err(|error| describe(&error))?;
                if step != CardInitStep::ReadyToWrite {
                    return Err(format!("unexpected initialization step {step:?}"));
                }
            }
            Err(error) => return Err(describe(&error)),
        }
    }
}

fn outcome_text(outcome: CardInitOutcome) -> &'static str {
    match outcome {
        CardInitOutcome::SeedNotSent => "No seed was sent to the card.",
        CardInitOutcome::ResultUnknownKeepBackup => {
            "The seed may have been written; the result is unknown. Keep your backup."
        }
        CardInitOutcome::ReadbackMatched => "The card read back the expected account.",
    }
}

pub(crate) fn describe(error: &CardInitError) -> String {
    match error {
        CardInitError::InvalidChecksum => "BIP39 checksum does not match".to_owned(),
        CardInitError::InvalidPassphrase => "passphrase is not valid UTF-8".to_owned(),
        CardInitError::PassphraseMismatch => "the two passphrase entries differ".to_owned(),
        CardInitError::PinMismatch => "the two PIN entries differ".to_owned(),
        CardInitError::AlreadySeeded => "the card already contains a seed".to_owned(),
        CardInitError::PartialSetup => {
            "SETUP may be partially written; stop and diagnose with external tools".to_owned()
        }
        CardInitError::CardStateChanged => {
            "the card state changed; identify the card and enter the matching PIN again".to_owned()
        }
        CardInitError::ReadbackMismatch => {
            "the card read back a different account; do not use this card".to_owned()
        }
        CardInitError::WrongPin { remaining } => {
            format!("the card rejected the PIN; {remaining} attempt(s) remain")
        }
        CardInitError::CardPinBlocked => "the card PIN is blocked".to_owned(),
        CardInitError::RiskDeclined => "risk prompt not confirmed".to_owned(),
        CardInitError::InvalidCardIdentity => {
            "card identity check failed; the card was not trusted".to_owned()
        }
        CardInitError::CardChannelFailed => "card connection failed".to_owned(),
        CardInitError::CardUnsupportedVersion => {
            "unsupported card (requires Satochip protocol 0.12 / applet 0.5 or 0.16 / applet 0.1 with secure channel)"
                .to_owned()
        }
        CardInitError::CardVersionMismatch => "card version differs from --card-profile; no PIN was sent".to_owned(),
        CardInitError::CardNfcDisabled => "card NFC is unavailable; use a reader and external tools".to_owned(),
        CardInitError::CardTwoFactorEnabled => "the card has 2FA enabled".to_owned(),
        CardInitError::CardAppletUnavailable => "no Satochip applet on the card".to_owned(),
        other => format!("card initialization failed ({other:?})"),
    }
}

/// Reads one line of at most `max_len` bytes; longer lines are consumed and rejected.
pub(crate) fn read_hidden_line<R: Read>(
    reader: &mut R,
    max_len: usize,
) -> Result<Zeroizing<Vec<u8>>, String> {
    let mut bytes = Zeroizing::new(Vec::with_capacity(max_len + 1));
    let mut too_long = false;
    loop {
        let mut byte = Zeroizing::new([0u8; 1]);
        let read = reader
            .read(&mut byte[..])
            .map_err(|_| "failed to read hidden input".to_owned())?;
        if read == 0 {
            return Err("input ended before the line was complete".to_owned());
        }
        if byte[0] == b'\n' {
            break;
        }
        if bytes.len() <= max_len {
            bytes.push(byte[0]);
        } else {
            too_long = true;
        }
    }
    if bytes.last() == Some(&b'\r') {
        bytes.pop();
    }
    if too_long || bytes.len() > max_len {
        return Err(format!("input is longer than {max_len} bytes"));
    }
    Ok(bytes)
}

pub(crate) struct TerminalConsole;

impl TerminalConsole {
    pub(crate) fn new() -> Result<Self, String> {
        if !io::stdin().is_terminal() || !io::stderr().is_terminal() {
            return Err("card-init requires an interactive terminal".to_owned());
        }
        Ok(Self)
    }
}

impl Console for TerminalConsole {
    fn hidden(&mut self, prompt: &str, max_len: usize) -> Result<Zeroizing<Vec<u8>>, String> {
        let mut echo = super::TerminalEchoGuard::disable()?;
        eprint!("{prompt}");
        io::stderr()
            .flush()
            .map_err(|_| "failed to display prompt".to_owned())?;
        let result = read_hidden_line(&mut io::stdin().lock(), max_len);
        let restore = echo.restore();
        eprintln!();
        restore?;
        result
    }

    fn line(&mut self, prompt: &str) -> Result<String, String> {
        eprint!("{prompt}");
        io::stderr()
            .flush()
            .map_err(|_| "failed to display prompt".to_owned())?;
        let mut line = String::new();
        match io::stdin().read_line(&mut line) {
            Ok(0) => Err("input ended before confirmation".to_owned()),
            Ok(_) => Ok(line),
            Err(_) => Err("failed to read input".to_owned()),
        }
    }

    fn show(&mut self, text: &str) {
        eprintln!("{text}");
    }
}

struct PcscTap(oms_pcsc::PcscChannel);

fn platform_error(error: ChannelError) -> CardChannelError {
    match error {
        ChannelError::NotConnected => CardChannelError::NotConnected,
        ChannelError::Disconnected => CardChannelError::Disconnected,
        ChannelError::Timeout => CardChannelError::Timeout,
        ChannelError::Transport => CardChannelError::Transport,
    }
}

impl CardChannel for PcscTap {
    fn transmit(&self, apdu: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        let apdu = Zeroizing::new(apdu);
        oms_signer_api::CardChannel::transmit(&self.0, &apdu).map_err(platform_error)
    }

    fn is_connected(&self) -> bool {
        oms_signer_api::CardChannel::is_connected(&self.0)
    }

    fn set_timeout(&self, timeout_ms: u32) -> Result<(), CardChannelError> {
        oms_signer_api::CardChannel::set_timeout(
            &self.0,
            std::time::Duration::from_millis(u64::from(timeout_ms)),
        )
        .map_err(platform_error)
    }

    fn close(&self) {
        oms_signer_api::CardChannel::close(&self.0);
    }
}

pub(crate) struct PcscCards {
    pub reader: String,
}

impl CardSource for PcscCards {
    fn present(&mut self) -> Result<Arc<CardChannelAdapter>, String> {
        let channel = oms_pcsc::PcscChannel::connect(&self.reader)
            .map_err(|error| format!("cannot connect to PC/SC reader: {error}"))?;
        Ok(CardChannelAdapter::new(Box::new(PcscTap(channel))))
    }
}

pub(crate) struct SimulatorCards(pub Arc<crate::simulator::Simulator>);

impl CardSource for SimulatorCards {
    fn present(&mut self) -> Result<Arc<CardChannelAdapter>, String> {
        Ok(CardChannelAdapter::new(Box::new(self.0.tap()?)))
    }
}

#[cfg(test)]
#[path = "../tests/unit/card_init.rs"]
mod tests;
