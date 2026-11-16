//! Desktop verification tool. Development use only; never shipped.
#![forbid(unsafe_code)]

mod card_init;
mod card_reset;
mod keycard_account;
mod keycard_probe;
mod simulator;

use std::io::{self, IsTerminal, Read, Write};
use std::process::{Child, ChildStdin, Command as ProcessCommand, ExitCode, Stdio};
use std::sync::Arc;

use clap::{Arg, ArgAction, ArgMatches, Command};
use oms_core::{
    AccountType, Chain, CurrentWallet, Destination, Flow, FlowState, Network, TransactionReview,
    account_path, bip84_account_path, format_btc, read_master_fingerprint, to_base64,
};
use oms_pcsc::{PcscChannel, list_readers};
use oms_signer_api::{
    AccountInfo, CancellationToken, Capabilities, CardChannel, ChildNumber, DerivationPath,
    InterruptReason, SignOutcome, SignProgressListener, Signer, SignerError, SigningPlan,
};
use oms_signer_keycard::{CardTrust, KeycardSigner, TrustAnchors};
use oms_signer_satochip::{ConfirmedCardIdentity, SatochipSigner, SecretPin};
use oms_signer_seed_testing::{Faults, INTEGRATION_WORD_INDICES, TestSeedSigner};
use zeroize::Zeroizing;

const RECEIVE_COUNT: u32 = 3;
const CHANGE_COUNT: u32 = 1;

fn cli() -> Command {
    Command::new("oms-cli")
        .about("Pigeon Signer desktop verification tool (test wallets only)")
        .subcommand_required(true)
        .subcommand(add_backend_arguments(
            Command::new("account")
                .about("Export the local account and show addresses for a confirmed wallet")
                .arg(policy_arg())
                .arg(
                    Arg::new("network")
                        .long("network")
                        .value_parser(["bitcoin", "signet", "regtest"])
                        .default_value("signet"),
                )
                .arg(
                    Arg::new("path")
                        .long("path")
                        .required(true)
                        .help("Single-signature account path, for example m/84h/1h/0h"),
                ),
        ))
        .subcommand(add_backend_arguments(
            Command::new("sign")
                .arg(Arg::new("type").long("type").value_parser(["p2pkh", "p2sh-p2wpkh", "p2wpkh", "p2tr", "p2sh-multisig", "p2sh-p2wsh", "p2wsh"]).default_value("p2wpkh"))
                .arg(policy_arg())
                .about("Review a PSBT and sign the current wallet's inputs")
                .arg(
                    Arg::new("psbt")
                        .long("psbt")
                        .required(true)
                        .help("Input PSBT file, binary or base64"),
                )
                .arg(
                    Arg::new("out")
                        .long("out")
                        .required(true)
                        .help("Output PSBT file (base64)"),
                )
                .arg(
                    Arg::new("network")
                        .long("network")
                        .value_parser(["bitcoin", "signet", "regtest"])
                        .default_value("signet"),
                )
                .arg(
                    Arg::new("account")
                        .long("account")
                        .value_parser(clap::value_parser!(u32))
                        .default_value("0")
                        .help("Account number"),
                )
                .arg(
                    Arg::new("fail-at")
                        .long("fail-at")
                        .value_parser(clap::value_parser!(usize))
                        .conflicts_with("card")
                        .help(
                            "Interrupt the backend before the plan item at this 0-based position",
                        ),
                )
                .arg(
                    Arg::new("resume")
                        .long("resume")
                        .action(ArgAction::SetTrue)
                        .help("After interruption, re-authorize in this process and sign the rest"),
                ),
        ))
        .subcommand(keycard_probe::command())
        .subcommand(keycard_account::command())
        .subcommand(
            Command::new("card-reset")
                .about("Permanently reset a 0.16 test card after explicit backup confirmation; no PIN")
                .arg(Arg::new("reader").long("reader").conflicts_with("simulator"))
                .arg(Arg::new("simulator").long("simulator").action(ArgAction::SetTrue))
        )
        .subcommand(
            Command::new("satochip-identify")
                .about("Read-only Satochip protocol identification (SELECT + GET STATUS); sends no PIN")
                .arg(Arg::new("reader").long("reader").conflicts_with("simulator"))
                .arg(
                    Arg::new("simulator")
                        .long("simulator")
                        .value_parser(["0.12", "0.16"])
                        .conflicts_with("reader")
                        .help("Start the opt-in jCardSim applet for this profile (development only)"),
                ),
        )
        .subcommand(
            Command::new("card-init")
                .arg(card_profile_arg())
                .arg(Arg::new("generate").long("generate").action(ArgAction::SetTrue).help("Generate and verify a new backup; 0.16 always uses 24 words"))
                .about(
                    "Initialize a Satochip card (test wallets only); secret input is hidden",
                )
                .arg(
                    Arg::new("network")
                        .long("network")
                        .value_parser(["bitcoin", "signet"])
                        .default_value("signet"),
                )
                .arg(
                    Arg::new("path")
                        .long("path")
                        .required(true)
                        .help("BIP84 account path, for example m/84h/1h/0h"),
                )
                .arg(
                    Arg::new("words")
                        .long("words")
                        .value_parser(["12", "24"])
                        .default_value("12")
                        .help("Backup import count or 0.12 generation count; omit for 0.16 --generate"),
                )
                .arg(
                    Arg::new("passphrase")
                        .long("passphrase")
                        .action(ArgAction::SetTrue)
                        .help("Prompt for the backup's BIP39 passphrase (hidden input)"),
                )
                .arg(
                    Arg::new("reader")
                        .long("reader")
                        .conflicts_with("simulator")
                        .help("Exact PC/SC reader name; auto-selects a unique reader when omitted"),
                )
                .arg(
                    Arg::new("simulator")
                        .long("simulator")
                        .action(ArgAction::SetTrue)
                        .help(
                            "Use the opt-in jCardSim Satochip simulator from OMS_SATOCHIP_SIM_CLASSPATH (development only)",
                        ),
                ),
        )
}

fn card_profile_arg() -> Arg {
    Arg::new("card-profile")
        .long("card-profile")
        .value_parser(["0.12", "0.16"])
        .default_value("0.12")
        .help("Expected Satochip protocol (0.12 / applet 0.5 or 0.16 / applet 0.1)")
}

/// The desktop card path talks to the Satochip backend directly, so it maps the
/// card model itself; the product assembly keeps that mapping in its card family.
fn backend_profile(model: oms_ffi::CardModel) -> Result<oms_signer_satochip::CardProfile, String> {
    match model {
        oms_ffi::CardModel::SatochipV0_12 => Ok(oms_signer_satochip::CardProfile::V0_12),
        oms_ffi::CardModel::SatochipV0_16 => Ok(oms_signer_satochip::CardProfile::V0_16),
        oms_ffi::CardModel::Keycard4 => Err("expected a Satochip profile".to_owned()),
    }
}

fn card_profile(args: &ArgMatches) -> oms_ffi::CardModel {
    match args.get_one::<String>("card-profile").map(String::as_str) {
        Some("0.16") => oms_ffi::CardModel::SatochipV0_16,
        _ => oms_ffi::CardModel::SatochipV0_12,
    }
}

fn add_backend_arguments(command: Command) -> Command {
    command
        .arg(card_profile_arg())
        .arg(
            Arg::new("test-seed")
                .long("test-seed")
                .action(ArgAction::SetTrue)
                .conflicts_with("card")
                .help("Use the public BIP39 test mnemonic"),
        )
        .arg(
            Arg::new("integration-test-seed")
                .long("integration-test-seed")
                .action(ArgAction::SetTrue)
                .conflicts_with_all(["test-seed", "card"])
                .help("Use the public OMS Signet Integration fixture (test coins only)"),
        )
        .arg(
            Arg::new("card")
                .long("card")
                .action(ArgAction::SetTrue)
                .conflicts_with_all(["test-seed", "integration-test-seed", "keycard"])
                .requires_all(["authentikey", "master-fingerprint"])
                .help("Use the Satochip card; PIN is requested through hidden terminal input"),
        )
        .arg(
            Arg::new("keycard")
                .long("keycard")
                .action(ArgAction::SetTrue)
                .conflicts_with_all(["card", "test-seed", "integration-test-seed"])
                .requires("trusted-card")
                .help("Use a Keycard 4.0; the six-digit PIN is requested through hidden terminal input"),
        )
        .arg(
            Arg::new("trusted-card")
                .long("trusted-card")
                .value_name("COMPRESSED_HEX")
                .action(ArgAction::Append)
                .requires("keycard")
                .help("Identity public key trusted out of band; repeat for several cards"),
        )
        .arg(
            Arg::new("drop-after")
                .long("drop-after")
                .value_name("SIGNATURES")
                .value_parser(clap::value_parser!(usize))
                .requires("keycard")
                .help("Test hook: report a lost card after N signatures to exercise resume"),
        )
        .arg(
            Arg::new("reader")
                .long("reader")
                .help("Exact PC/SC reader name; auto-selects a unique reader when omitted"),
        )
        .arg(
            Arg::new("authentikey")
                .long("authentikey")
                .requires("card")
                .help(
                    "Trusted compressed Authentikey (33-byte SEC1 hex from an independent source)",
                ),
        )
        .arg(
            Arg::new("master-fingerprint")
                .long("master-fingerprint")
                .requires("card")
                .help(
                    "Expected BIP32 master fingerprint (8 hex characters from the trusted wallet)",
                ),
        )
}

fn main() -> ExitCode {
    let matches = cli().get_matches();
    let result = match matches.subcommand() {
        Some(("account", args)) => account(args),
        Some(("sign", args)) => sign(args),
        Some(("card-init", args)) => card_init_command(args),
        Some(("keycard-probe", args)) => keycard_probe::run(args),
        Some(("keycard-account", args)) => keycard_account::run(args),
        Some(("card-reset", args)) => card_reset_command(args),
        Some(("satochip-identify", args)) => satochip_identify_command(args),
        _ => Err("unknown command".to_owned()),
    };
    match result {
        Ok(()) => ExitCode::SUCCESS,
        Err(message) => {
            eprintln!("error: {message}");
            ExitCode::FAILURE
        }
    }
}

fn parse_network(name: &str) -> Result<Network, String> {
    match name {
        "bitcoin" => Ok(Network::Bitcoin),
        "signet" => Ok(Network::Signet),
        "regtest" => Ok(Network::Regtest),
        other => Err(format!("unsupported network {other}")),
    }
}

fn parse_account_type(text: &str) -> Result<AccountType, String> {
    match text {
        "p2pkh" => Ok(AccountType::P2pkh),
        "p2sh-p2wpkh" => Ok(AccountType::P2shP2wpkh),
        "p2wpkh" => Ok(AccountType::P2wpkh),
        "p2tr" => Ok(AccountType::P2tr),
        "p2sh-multisig" => Ok(AccountType::P2shMultisig),
        "p2sh-p2wsh" => Ok(AccountType::P2shP2wsh),
        "p2wsh" => Ok(AccountType::P2wsh),
        _ => Err("unsupported account type".into()),
    }
}
fn parse_typed_account(
    path: &DerivationPath,
    network: Network,
) -> Result<(AccountType, u32), String> {
    use ChildNumber::Hardened as H;
    let (kind, account) = match path.children() {
        [H(45)] => (AccountType::P2shMultisig, 0),
        [H(48), _, H(account), H(1)] => (AccountType::P2shP2wsh, *account),
        [H(48), _, H(account), H(2)] => (AccountType::P2wsh, *account),
        [H(44), _, H(account)] => (AccountType::P2pkh, *account),
        [H(49), _, H(account)] => (AccountType::P2shP2wpkh, *account),
        [H(84), _, H(account)] => (AccountType::P2wpkh, *account),
        [H(86), _, H(account)] => (AccountType::P2tr, *account),
        _ => return Err("unsupported account path".into()),
    };
    if account_path(kind, network, account).map_err(|e| e.to_string())? == *path {
        Ok((kind, account))
    } else {
        Err("account path must match purpose, network and hardened account".into())
    }
}

/// Accepts only `m/84h/<coin>h/<account>h` with the coin type of `network`.
fn parse_account_number(path: &DerivationPath, network: Network) -> Result<u32, String> {
    let account = match path.children() {
        [_, _, ChildNumber::Hardened(account)] => *account,
        _ => {
            return Err(format!(
                "{path} is not a BIP84 account path m/84h/<coin>h/<account>h"
            ));
        }
    };
    let expected = bip84_account_path(network, account).map_err(|e| e.to_string())?;
    if &expected != path {
        return Err(format!(
            "{path} does not match BIP84 for this network; expected {expected}"
        ));
    }
    Ok(account)
}

enum BackendConfig {
    TestSeed {
        integration: bool,
    },
    Card {
        reader: Option<String>,
        authentikey: [u8; 33],
        master_fingerprint: [u8; 4],
        profile: oms_ffi::CardModel,
    },
    Keycard {
        reader: Option<String>,
        trusted: Vec<[u8; 33]>,
        drop_after: Option<usize>,
    },
}

impl BackendConfig {
    fn is_card(&self) -> bool {
        matches!(self, Self::Card { .. } | Self::Keycard { .. })
    }

    /// Only Satochip sessions need the card taken out and put back; a Keycard
    /// re-handshake starts on the reader that is still connected.
    fn needs_card_reinsertion(&self) -> bool {
        matches!(self, Self::Card { .. })
    }

    fn expected_master_fingerprint(&self) -> Option<[u8; 4]> {
        match self {
            Self::TestSeed { .. } => None,
            Self::Card {
                master_fingerprint, ..
            } => Some(*master_fingerprint),
            Self::Keycard { .. } => None,
        }
    }

    fn open(&self) -> Result<CliSigner, String> {
        self.open_locked(None)
    }

    /// `locked` is the identity a resumed session must present again; other backends
    /// keep their own identity checks.
    fn open_locked(&self, locked: Option<[u8; 33]>) -> Result<CliSigner, String> {
        match self {
            Self::TestSeed { integration: true } => {
                let signer = TestSeedSigner::from_word_indices(&INTEGRATION_WORD_INDICES, b"")
                    .map_err(|_| "cannot initialize public integration test signer".to_owned())?;
                Ok(CliSigner::TestSeed(signer))
            }
            Self::TestSeed { integration: false } => Ok(CliSigner::TestSeed(TestSeedSigner::new())),
            Self::Card {
                reader,
                authentikey,
                profile,
                ..
            } => {
                let profile = backend_profile(*profile)?;
                let reader_name = resolve_reader(reader.as_deref())?;
                let channel: Arc<dyn CardChannel> = Arc::new(
                    PcscChannel::connect(&reader_name)
                        .map_err(|error| format!("cannot connect to PC/SC reader: {error}"))?,
                );
                let pin = prompt_pin()?;
                let identity = ConfirmedCardIdentity::from_trusted_authentikey_for_profile(
                    authentikey,
                    profile,
                )
                .map_err(|error| format!("invalid trusted Authentikey: {error}"))?;
                let signer = SatochipSigner::authorize(channel, pin, identity)
                    .map_err(|error| format!("Satochip authorization failed: {error}"))?;
                Ok(CliSigner::Card(signer))
            }
            Self::Keycard {
                reader,
                trusted,
                drop_after,
            } => {
                let reader_name = resolve_reader(reader.as_deref())?;
                let card = PcscChannel::connect(&reader_name)
                    .map_err(|error| format!("cannot connect to PC/SC reader: {error}"))?;
                let channel: Arc<dyn CardChannel> = Arc::new(card);
                let anchors = TrustAnchors::test_cards_only();
                let trust = CardTrust::new(&anchors, trusted);
                let authorized =
                    oms_signer_keycard::authorize_locked(channel, &trust, locked.as_ref())
                        .map_err(|error| format!("Keycard authorization failed: {error}"))?;
                let pin = keycard_account::prompt_card_pin()?;
                let signer = KeycardSigner::unlock(authorized, &pin)
                    .map_err(|error| format!("Keycard authorization failed: {error}"))?;
                // The hook simulates one interruption; a resumed session is clean.
                match (drop_after, locked.is_some()) {
                    (Some(signatures), false) => Ok(CliSigner::KeycardDropping {
                        inner: signer,
                        remaining: std::sync::atomic::AtomicUsize::new(*signatures),
                    }),
                    _ => Ok(CliSigner::Keycard(signer)),
                }
            }
        }
    }
}

enum CliSigner {
    TestSeed(TestSeedSigner),
    Card(SatochipSigner),
    Keycard(KeycardSigner),
    /// Test hook: delivers at most `remaining` signatures, then reports a lost card.
    KeycardDropping {
        inner: KeycardSigner,
        remaining: std::sync::atomic::AtomicUsize,
    },
}

impl CliSigner {
    /// The card identity this backend locked, for a resumed session.
    fn identity_public_key(&self) -> Option<[u8; 33]> {
        match self {
            Self::Keycard(signer) => Some(*signer.identity_public_key()),
            Self::KeycardDropping { inner, .. } => Some(*inner.identity_public_key()),
            _ => None,
        }
    }
}

impl Signer for CliSigner {
    fn capabilities(&self) -> Capabilities {
        match self {
            Self::TestSeed(signer) => signer.capabilities(),
            Self::Card(signer) => signer.capabilities(),
            Self::Keycard(signer) => signer.capabilities(),
            Self::KeycardDropping { inner, .. } => inner.capabilities(),
        }
    }

    fn get_account(&self, path: &DerivationPath) -> Result<AccountInfo, SignerError> {
        match self {
            Self::TestSeed(signer) => signer.get_account(path),
            Self::Card(signer) => signer.get_account(path),
            Self::Keycard(signer) => signer.get_account(path),
            Self::KeycardDropping { inner, .. } => inner.get_account(path),
        }
    }

    fn sign(
        &self,
        plan: &SigningPlan,
        listener: &dyn SignProgressListener,
        cancel: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        match self {
            Self::TestSeed(signer) => signer.sign(plan, listener, cancel),
            Self::Card(signer) => signer.sign(plan, listener, cancel),
            Self::Keycard(signer) => signer.sign(plan, listener, cancel),
            Self::KeycardDropping { inner, remaining } => {
                for item in plan.items() {
                    if remaining.load(std::sync::atomic::Ordering::SeqCst) == 0 {
                        return Ok(SignOutcome::Interrupted(InterruptReason::Disconnected));
                    }
                    remaining.fetch_sub(1, std::sync::atomic::Ordering::SeqCst);
                    let single =
                        SigningPlan::new(vec![item.clone()]).map_err(|_| SignerError::Internal)?;
                    let outcome = inner.sign(&single, listener, cancel)?;
                    if outcome != SignOutcome::Completed {
                        return Ok(outcome);
                    }
                }
                Ok(SignOutcome::Completed)
            }
        }
    }
}

fn backend_config(args: &ArgMatches) -> Result<BackendConfig, String> {
    if args.get_flag("keycard") {
        let mut trusted = Vec::new();
        for value in args
            .get_many::<String>("trusted-card")
            .into_iter()
            .flatten()
        {
            trusted.push(keycard_account::compressed_key(value)?);
        }
        if trusted.is_empty() {
            return Err("--keycard requires at least one --trusted-card identity key".to_owned());
        }
        let reader = args.get_one::<String>("reader").cloned();
        if reader.as_ref().is_some_and(String::is_empty) {
            return Err("--reader must contain the full PC/SC reader name".to_owned());
        }
        let drop_after = args.get_one::<usize>("drop-after").copied();
        return Ok(BackendConfig::Keycard {
            reader,
            trusted,
            drop_after,
        });
    }

    if args.get_flag("card") {
        let authentikey = parse_hex_array::<33>(
            args.get_one::<String>("authentikey")
                .ok_or("missing --authentikey")?,
            "--authentikey",
        )?;
        ConfirmedCardIdentity::from_trusted_authentikey(&authentikey).map_err(|_| {
            "--authentikey must be a valid compressed secp256k1 public key".to_owned()
        })?;
        let master_fingerprint = parse_hex_array::<4>(
            args.get_one::<String>("master-fingerprint")
                .ok_or("missing --master-fingerprint")?,
            "--master-fingerprint",
        )?;
        let reader = args.get_one::<String>("reader").cloned();
        if reader.as_ref().is_some_and(String::is_empty) {
            return Err("--reader must contain the full PC/SC reader name".to_owned());
        }
        return Ok(BackendConfig::Card {
            reader,
            authentikey,
            master_fingerprint,
            profile: card_profile(args),
        });
    }

    if args.get_flag("integration-test-seed") {
        Ok(BackendConfig::TestSeed { integration: true })
    } else if args.get_flag("test-seed") {
        Ok(BackendConfig::TestSeed { integration: false })
    } else {
        Err("no backend selected; pass a test-seed option or --card".to_owned())
    }
}

fn parse_hex_array<const N: usize>(input: &str, option: &str) -> Result<[u8; N], String> {
    let bytes = hex::decode(input).map_err(|_| {
        format!(
            "{option} must contain exactly {} hexadecimal characters",
            N * 2
        )
    })?;
    bytes.try_into().map_err(|_| {
        format!(
            "{option} must contain exactly {} hexadecimal characters",
            N * 2
        )
    })
}

fn resolve_reader(requested: Option<&str>) -> Result<String, String> {
    let readers = list_readers().map_err(|error| format!("PC/SC reader lookup failed: {error}"))?;
    select_reader_name(&readers, requested)
}

fn select_reader_name(readers: &[String], requested: Option<&str>) -> Result<String, String> {
    if let Some(requested) = requested {
        return readers
            .iter()
            .find(|name| name.as_str() == requested)
            .cloned()
            .ok_or_else(|| "requested PC/SC reader was not found".to_owned());
    }
    if readers.len() == 1 {
        return Ok(readers[0].clone());
    }
    let acr39u: Vec<&String> = readers
        .iter()
        .filter(|name| name.contains("ACR39U"))
        .collect();
    match acr39u.as_slice() {
        [reader] => Ok((*reader).clone()),
        [] if readers.is_empty() => Err("no PC/SC readers were found".to_owned()),
        _ => {
            Err("multiple PC/SC readers found; pass --reader with the full reader name".to_owned())
        }
    }
}

fn read_pin_from_reader<R: Read>(interactive: bool, reader: &mut R) -> Result<SecretPin, String> {
    if !interactive {
        return Err("PIN input requires an interactive terminal".to_owned());
    }
    let mut bytes = Zeroizing::new([0u8; 17]);
    let mut length = 0usize;
    let mut too_long = false;
    loop {
        let mut byte = Zeroizing::new([0u8; 1]);
        let read = reader
            .read(&mut byte[..])
            .map_err(|_| "failed to read PIN input".to_owned())?;
        if read == 0 {
            return Err("PIN input ended before the line was complete".to_owned());
        }
        if byte[0] == b'\n' {
            break;
        }
        if length < bytes.len() {
            bytes[length] = byte[0];
            length += 1;
        } else {
            too_long = true;
        }
    }
    if length > 0 && bytes[length - 1] == b'\r' {
        length -= 1;
    }
    if too_long || !(4..=16).contains(&length) {
        return Err("PIN must contain between 4 and 16 digits".to_owned());
    }
    if bytes[..length].iter().any(|byte| !byte.is_ascii_digit()) {
        return Err("PIN must contain only ASCII digits".to_owned());
    }
    SecretPin::new(bytes[..length].to_vec())
        .map_err(|_| "PIN must contain between 4 and 16 digits".to_owned())
}

struct TerminalEchoGuard {
    child: Child,
    control: Option<ChildStdin>,
}

impl TerminalEchoGuard {
    fn disable() -> Result<Self, String> {
        const ECHO_HELPER: &str = "trap 'stty echo </dev/tty' EXIT; trap 'exit 130' INT; trap 'exit 143' TERM; trap 'exit 129' HUP; stty -echo </dev/tty || exit 1; printf 'READY\\n'; IFS= read -r done || exit 0";
        let mut child = ProcessCommand::new("/bin/sh")
            .args(["-c", ECHO_HELPER])
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|_| "cannot start terminal echo guard for PIN input".to_owned())?;
        let mut ready = [0u8; 6];
        let ready_result = child
            .stdout
            .as_mut()
            .ok_or_else(|| "cannot start terminal echo guard for PIN input".to_owned())?
            .read_exact(&mut ready);
        if ready_result.is_err() || ready != *b"READY\n" {
            drop(child.stdin.take());
            let _ = child.wait();
            return Err("cannot disable terminal echo for PIN input".to_owned());
        }
        let control = child
            .stdin
            .take()
            .ok_or_else(|| "cannot start terminal echo guard for PIN input".to_owned())?;
        Ok(Self {
            child,
            control: Some(control),
        })
    }

    fn restore(&mut self) -> Result<(), String> {
        let write_succeeded = self
            .control
            .as_mut()
            .is_some_and(|control| control.write_all(b"END\n").is_ok());
        drop(self.control.take());
        let wait_succeeded = self.child.wait().is_ok_and(|status| status.success());
        if write_succeeded && wait_succeeded {
            Ok(())
        } else {
            Err("failed to restore terminal echo after PIN input".to_owned())
        }
    }
}

impl Drop for TerminalEchoGuard {
    fn drop(&mut self) {
        if self.control.take().is_some() {
            let _ = self.child.wait();
        }
    }
}

fn prompt_pin() -> Result<SecretPin, String> {
    if !io::stdin().is_terminal() || !io::stderr().is_terminal() {
        return Err("PIN input requires an interactive terminal".to_owned());
    }
    let mut echo = TerminalEchoGuard::disable()?;
    eprint!("PIN (input hidden): ");
    io::stderr()
        .flush()
        .map_err(|_| "failed to display PIN prompt".to_owned())?;
    let result = read_pin_from_reader(true, &mut io::stdin().lock());
    let restore_result = echo.restore();
    eprintln!();
    restore_result?;
    result
}

fn wait_for_card_reauthorization() -> Result<(), String> {
    if !io::stdin().is_terminal() || !io::stderr().is_terminal() {
        return Err("card reauthorization requires an interactive terminal".to_owned());
    }
    eprint!("Place the same card in the reader, then press Enter to reauthorize: ");
    io::stderr()
        .flush()
        .map_err(|_| "failed to display reauthorization prompt".to_owned())?;
    let mut input = io::stdin().lock();
    loop {
        let mut byte = [0u8; 1];
        let read = input
            .read(&mut byte)
            .map_err(|_| "failed to read reauthorization prompt".to_owned())?;
        if read == 0 {
            return Err("reauthorization input ended before confirmation".to_owned());
        }
        if byte[0] == b'\n' {
            break;
        }
    }
    Ok(())
}

/// Applet 4.0 refuses the master chain code, so a Keycard's master fingerprint comes
/// from the account read itself instead of a master-path account.
fn backend_master_fingerprint(
    backend: &BackendConfig,
    signer: &dyn Signer,
    kind: AccountType,
    network: Network,
    account: u32,
) -> Result<[u8; 4], String> {
    match backend {
        BackendConfig::Keycard { .. } => signer
            .get_account(&account_path(kind, network, account).map_err(|error| error.to_string())?)
            .map_err(|error| error.to_string())
            .map(|info| info.master_fingerprint),
        _ => confirmed_master_fingerprint(backend, signer),
    }
}

/// Releases the previous connection before reconnecting: PC/SC shares the reader
/// exclusively, so the old session must be gone before the card is opened again.
fn reopen_for_resume(backend: &BackendConfig, previous: CliSigner) -> Result<CliSigner, String> {
    let locked = previous.identity_public_key();
    drop(previous);
    backend.open_locked(locked)
}

fn confirmed_master_fingerprint(
    backend: &BackendConfig,
    signer: &dyn Signer,
) -> Result<[u8; 4], String> {
    let actual = read_master_fingerprint(signer).map_err(|error| error.to_string())?;
    if let Some(expected) = backend.expected_master_fingerprint() {
        if actual != expected {
            return Err("card wallet does not match --master-fingerprint".to_owned());
        }
        Ok(expected)
    } else {
        Ok(actual)
    }
}

fn policy_arg() -> Arg {
    Arg::new("confirmed-policy")
        .long("confirmed-policy")
        .help("File containing the public multisig descriptors you have independently confirmed")
}

fn apply_confirmed_policy(args: &ArgMatches, wallet: &mut CurrentWallet) -> Result<(), String> {
    if let Some(path) = args.get_one::<String>("confirmed-policy") {
        use std::io::Read;
        let mut policy = String::new();
        std::fs::File::open(path)
            .and_then(|file| file.take(2049).read_to_string(&mut policy))
            .map_err(|error| format!("cannot read public policy: {error}"))?;
        wallet
            .confirm_multisig(&policy)
            .map_err(|error| error.to_string())?;
    }
    Ok(())
}

fn account(args: &ArgMatches) -> Result<(), String> {
    let network_name = args
        .get_one::<String>("network")
        .ok_or("missing --network")?;
    let network = parse_network(network_name)?;
    let path: DerivationPath = args
        .get_one::<String>("path")
        .ok_or("missing --path")?
        .parse()
        .map_err(|e| format!("invalid --path: {e}"))?;
    let (kind, account_number) = parse_typed_account(&path, network)?;

    let backend = backend_config(args)?;
    let signer = backend.open()?;
    let fingerprint = confirmed_master_fingerprint(&backend, &signer)?;
    let mut wallet =
        CurrentWallet::establish_typed(&signer, fingerprint, network, account_number, kind)
            .map_err(|e| e.to_string())?;

    apply_confirmed_policy(args, &mut wallet)?;
    println!("network: {network_name}");
    println!(
        "master fingerprint: {}",
        hex::encode(wallet.master_fingerprint())
    );
    println!("account path: {}", wallet.account_path());
    if wallet.account_type().is_multisig() {
        println!(
            "cosigner: {}",
            wallet.export_account().map_err(|e| e.to_string())?.text
        );
    }
    let Some(descriptor) = wallet.descriptor() else {
        return Ok(());
    };
    println!("descriptor: {descriptor}");
    for (chain, label, count) in [
        (Chain::Receive, "receive", RECEIVE_COUNT),
        (Chain::Change, "change", CHANGE_COUNT),
    ] {
        for index in 0..count {
            let key_path = wallet.key_path(chain, index).map_err(|e| e.to_string())?;
            let address = wallet.address(chain, index).map_err(|e| e.to_string())?;
            let public_key = wallet.public_key(chain, index).map_err(|e| e.to_string())?;
            println!(
                "{label} {index}: {key_path} {address} {}",
                hex::encode(public_key)
            );
        }
    }
    Ok(())
}

fn sign(args: &ArgMatches) -> Result<(), String> {
    let input = args.get_one::<String>("psbt").ok_or("missing --psbt")?;
    let output = args.get_one::<String>("out").ok_or("missing --out")?;
    let network = parse_network(
        args.get_one::<String>("network")
            .ok_or("missing --network")?,
    )?;
    let account = *args.get_one::<u32>("account").ok_or("missing --account")?;
    let fail_at = args.get_one::<usize>("fail-at").copied();
    let resume = args.get_flag("resume");
    if resume && fail_at.is_none() && !args.get_flag("card") && !args.get_flag("keycard") {
        return Err("--resume requires --fail-at, --card or --keycard".to_owned());
    }
    let data = std::fs::read(input).map_err(|e| format!("cannot read {input}: {e}"))?;

    let backend = backend_config(args)?;
    let mut signer = backend.open()?;
    let account_type = parse_account_type(
        args.get_one::<String>("type")
            .map(String::as_str)
            .unwrap_or("p2wpkh"),
    )?;
    let fingerprint =
        backend_master_fingerprint(&backend, &signer, account_type, network, account)?;
    let mut wallet =
        CurrentWallet::establish_typed(&signer, fingerprint, network, account, account_type)
            .map_err(|e| e.to_string())?;
    println!(
        "wallet: {} {}",
        hex::encode(wallet.master_fingerprint()),
        wallet.account_path()
    );

    apply_confirmed_policy(args, &mut wallet)?;
    let mut flow = Flow::new(wallet);
    flow.import(&data).map_err(|e| e.to_string())?;
    if let FlowState::Rejected(rejection) = flow.state() {
        return Err(format!("PSBT rejected: {rejection}"));
    }
    let transaction = flow.transaction().ok_or("no reviewed transaction")?;
    print_review(transaction.review(), network);

    // The user confirms by running the command; the review above is what was confirmed.
    flow.confirm().map_err(|e| e.to_string())?;
    if let Some(position) = fail_at {
        match &signer {
            CliSigner::TestSeed(test_signer) => test_signer.set_faults(Faults {
                interrupt_at: Some((position, InterruptReason::Disconnected)),
                ..Faults::default()
            }),
            CliSigner::Card(_) => return Err("--fail-at cannot be used with --card".to_owned()),
            CliSigner::Keycard(_) | CliSigner::KeycardDropping { .. } => {
                return Err("--fail-at cannot be used with --keycard".to_owned());
            }
        }
    }
    let cancel = CancellationToken::new();
    flow.authorize(&signer).map_err(|e| e.to_string())?;
    flow.sign(&signer, &cancel).map_err(|e| e.to_string())?;
    if let FlowState::Interrupted(reason) = flow.state() {
        println!(
            "interrupted ({reason:?}) after {} verified signature(s)",
            flow.verified_signatures().len()
        );
        if !resume {
            return Err("signing interrupted; nothing written (use --resume)".to_owned());
        }
        flow.resume().map_err(|e| e.to_string())?;
        if backend.is_card() && !matches!(&signer, CliSigner::KeycardDropping { .. }) {
            let locked = signer.identity_public_key();
            drop(signer);
            wait_for_card_reauthorization()?;
            signer = backend.open_locked(locked)?;
        } else {
            if backend.needs_card_reinsertion() {
                wait_for_card_reauthorization()?;
            }
            signer = reopen_for_resume(&backend, signer)?;
        }
        let resumed =
            backend_master_fingerprint(&backend, &signer, account_type, network, account)?;
        if resumed != fingerprint {
            return Err("the re-authorized card reports a different master fingerprint".to_owned());
        }
        flow.authorize(&signer).map_err(|e| e.to_string())?;
        flow.sign(&signer, &cancel).map_err(|e| e.to_string())?;
        if backend.is_card() {
            println!("reauthorized and resumed in the same process");
        } else {
            println!("resumed in the same session");
        }
    }
    match flow.state() {
        FlowState::Export => {}
        FlowState::Rejected(rejection) => return Err(format!("signing rejected: {rejection}")),
        other => return Err(format!("signing did not finish: {other:?}")),
    }
    let signed = flow.signed_psbt().map_err(|e| e.to_string())?;
    let text = format!("{}\n", to_base64(&signed));
    std::fs::write(output, text).map_err(|e| format!("cannot write {output}: {e}"))?;
    println!(
        "signed {} input(s); wrote {output}",
        flow.verified_signatures().len()
    );
    flow.close();
    Ok(())
}

fn card_reset_command(args: &ArgMatches) -> Result<(), String> {
    let mut console = card_init::TerminalConsole::new()?;
    if args.get_flag("simulator") {
        let mut cards = card_init::SimulatorCards(
            simulator::Simulator::from_environment_for_profile(oms_ffi::CardModel::SatochipV0_16)?,
        );
        eprintln!("Using the jCardSim simulator; this is not real-card evidence.");
        card_reset::run(&mut console, &mut cards)
    } else {
        let reader = resolve_reader(args.get_one::<String>("reader").map(String::as_str))?;
        card_reset::run(&mut console, &mut card_init::PcscCards { reader })
    }
}

fn satochip_identify_command(args: &ArgMatches) -> Result<(), String> {
    let mut source: Box<dyn card_init::CardSource> =
        if let Some(simulated) = args.get_one::<String>("simulator") {
            let model = match simulated.as_str() {
                "0.16" => oms_ffi::CardModel::SatochipV0_16,
                _ => oms_ffi::CardModel::SatochipV0_12,
            };
            eprintln!("Using the jCardSim simulator; this is not real-card evidence.");
            Box::new(card_init::SimulatorCards(
                simulator::Simulator::from_environment_for_profile(model)?,
            ))
        } else {
            let reader = resolve_reader(args.get_one::<String>("reader").map(String::as_str))?;
            Box::new(card_init::PcscCards { reader })
        };
    let channel = source.present()?;
    let profile = oms_signer_satochip::identify(channel.as_ref());
    oms_signer_api::CardChannel::close(channel.as_ref());
    match profile.map_err(|error| format!("identification failed: {error}"))? {
        oms_signer_satochip::CardProfile::V0_12 => {
            println!("protocol: 0.12");
            println!("applet: 0.5");
            println!("model: SatochipV0_12");
        }
        oms_signer_satochip::CardProfile::V0_16 => {
            println!("protocol: 0.16");
            println!("applet: 0.1");
            println!("model: SatochipV0_16");
        }
    }
    println!("read-only identification; no PIN, secure channel or write was sent");
    Ok(())
}

fn generation_word_count(args: &ArgMatches) -> Result<usize, String> {
    if args.get_flag("generate")
        && card_profile(args) == oms_ffi::CardModel::SatochipV0_16
        && args.value_source("words") == Some(clap::parser::ValueSource::CommandLine)
    {
        return Err("0.16 generation is fixed at 24 words; omit --words".to_owned());
    }
    args.get_one::<String>("words")
        .ok_or("missing --words")?
        .parse()
        .map_err(|_| "--words must be 12 or 24".to_owned())
}

fn card_init_command(args: &ArgMatches) -> Result<(), String> {
    let network_name = args
        .get_one::<String>("network")
        .ok_or("missing --network")?;
    let (network, app_network) = match network_name.as_str() {
        "bitcoin" => (Network::Bitcoin, oms_ffi::AppNetwork::Bitcoin),
        "signet" => (Network::Signet, oms_ffi::AppNetwork::Signet),
        other => return Err(format!("unsupported network {other}")),
    };
    let path: DerivationPath = args
        .get_one::<String>("path")
        .ok_or("missing --path")?
        .parse()
        .map_err(|e| format!("invalid --path: {e}"))?;
    let account = parse_account_number(&path, network)?;
    let word_count = generation_word_count(args)?;
    let options = card_init::Options {
        network: app_network,
        account,
        word_count,
        passphrase: args.get_flag("passphrase"),
        profile: card_profile(args),
        generate: args.get_flag("generate"),
    };
    let mut console = card_init::TerminalConsole::new()?;
    let result = if args.get_flag("simulator") {
        let mut cards = card_init::SimulatorCards(
            simulator::Simulator::from_environment_for_profile(options.profile)?,
        );
        eprintln!("Using the jCardSim simulator; this is not real-card evidence.");
        card_init::run(&mut console, &mut cards, &options)
    } else {
        let reader = resolve_reader(args.get_one::<String>("reader").map(String::as_str))?;
        card_init::run(&mut console, &mut card_init::PcscCards { reader }, &options)
    }?;
    println!("card initialized: readback matched the backup account");
    println!("network: {network_name}");
    println!(
        "master fingerprint: {}",
        hex::encode(&result.master_fingerprint)
    );
    println!("account path: {}", result.path);
    println!("account xpub: {}", result.account_xpub);
    println!(
        "child 0/0 public key: {}",
        hex::encode(&result.child_0_0_public_key)
    );
    println!("next: export the account in card mode and check its addresses in Sparrow before use");
    Ok(())
}

fn print_review(review: &TransactionReview, network: Network) {
    println!("network: {network:?}");
    println!(
        "inputs: {} (signing {:?}), outputs: {}",
        review.input_count(),
        review.signed_inputs(),
        review.output_count()
    );
    for payment in review.payments() {
        let destination = match &payment.destination {
            Destination::Address(address) => address.clone(),
            Destination::Data(data) => format!("data {}", hex::encode(data)),
        };
        let own = payment
            .own_receive_index
            .map(|index| format!(" (current wallet receive {index})"))
            .unwrap_or_default();
        println!(
            "payment #{}: {} BTC to {} {destination}{own}",
            payment.output,
            format_btc(payment.amount_sat),
            payment.kind.label()
        );
    }
    for change in review.change() {
        println!(
            "change #{}: {} BTC to {} (change {}, verified by the wallet descriptor)",
            change.output,
            format_btc(change.amount_sat),
            change.address,
            change.index
        );
    }
    let rate = review.fee_rate_tenths();
    println!(
        "fee: {} sat, {}.{} sat/vB (estimated {} vB)",
        review.fee_sat(),
        rate / 10,
        rate % 10,
        review.vsize()
    );
    if review.lock_time() != 0 {
        println!("nLockTime: {}", review.lock_time());
    }
    for warning in review.warnings() {
        println!("warning: {warning}");
    }
}
#[cfg(test)]
mod tests {
    use super::*;

    fn path(text: &str) -> DerivationPath {
        text.parse().expect("valid path")
    }

    #[test]
    fn account_path_must_match_network_coin_type() {
        assert_eq!(
            parse_account_number(&path("m/84h/1h/3h"), Network::Signet),
            Ok(3)
        );
        assert_eq!(
            parse_account_number(&path("m/84h/0h/0h"), Network::Bitcoin),
            Ok(0)
        );
        for (text, network) in [
            ("m/84h/0h/0h", Network::Signet),
            ("m/44h/1h/0h", Network::Signet),
            ("m/84h/1h/0", Network::Signet),
            ("m/84h/1h", Network::Signet),
            ("m/84h/1h/0h/0", Network::Signet),
        ] {
            assert!(
                parse_account_number(&path(text), network).is_err(),
                "{text}"
            );
        }
    }

    #[test]
    fn integration_fixture_matches_sparrow_and_is_exclusive() {
        let matches = cli()
            .try_get_matches_from([
                "oms-cli",
                "account",
                "--path",
                "m/84h/1h/0h",
                "--integration-test-seed",
            ])
            .expect("integration fixture option");
        let (_, args) = matches.subcommand().expect("account");
        let backend = backend_config(args).expect("fixture backend");
        let signer = backend.open().expect("fixture signer");
        let fingerprint = read_master_fingerprint(&signer).expect("fingerprint");
        assert_eq!(hex::encode(fingerprint), "64d6b690");
        let wallet =
            CurrentWallet::establish(&signer, fingerprint, Network::Signet, 0).expect("wallet");
        assert!(wallet.descriptor().unwrap().to_string().contains("tpubDCL36AATZ3E6UuLpWxF9o7cLBewmm5khr6ZTm6g4ci5JjNbYQp5R9Nc1w1tPRbthtUUndBjGmpzYvBMTzdoAqB3emkaKUuGzPKaLnk6Dd1S"));
        assert!(
            cli()
                .try_get_matches_from([
                    "oms-cli",
                    "account",
                    "--path",
                    "m/84h/1h/0h",
                    "--test-seed",
                    "--integration-test-seed",
                ])
                .is_err()
        );
        assert!(
            cli()
                .try_get_matches_from([
                    "oms-cli",
                    "account",
                    "--path",
                    "m/84h/1h/0h",
                    "--card",
                    "--authentikey",
                    "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798",
                    "--master-fingerprint",
                    "12345678",
                    "--pin-file",
                    "local.pin",
                ])
                .is_err()
        );
        let malformed_identity = cli()
            .try_get_matches_from([
                "oms-cli",
                "account",
                "--path",
                "m/84h/1h/0h",
                "--card",
                "--authentikey",
                "02",
                "--master-fingerprint",
                "12345678",
            ])
            .expect("argument structure is valid");
        let (_, args) = malformed_identity.subcommand().expect("account");
        assert!(backend_config(args).is_err());
    }

    #[test]
    fn keycard_candidates_cannot_authorize_by_ca() {
        let key = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798";
        assert!(
            cli()
                .try_get_matches_from(["oms-cli", "keycard-account"])
                .is_err()
        );
        assert!(
            cli()
                .try_get_matches_from(["oms-cli", "keycard-account", "--production-ca", key])
                .is_err()
        );
        assert!(
            cli()
                .try_get_matches_from(["oms-cli", "keycard-account", "--trusted-card", key])
                .is_ok()
        );
        assert!(
            cli()
                .try_get_matches_from([
                    "oms-cli",
                    "sign",
                    "--keycard",
                    "--trusted-card",
                    key,
                    "--production-ca",
                    key,
                    "--psbt",
                    "input",
                    "--out",
                    "output"
                ])
                .is_err()
        );
        assert!(
            cli()
                .try_get_matches_from(["oms-cli", "keycard-probe", "--production-ca", key])
                .is_ok()
        );
    }

    #[test]
    fn command_line_is_well_formed() {
        cli().debug_assert();
    }

    #[test]
    fn card_backend_requires_explicit_public_trust_values_and_conflicts_with_test_seeds() {
        let valid = cli()
            .try_get_matches_from([
                "oms-cli",
                "account",
                "--path",
                "m/84h/1h/0h",
                "--card",
                "--authentikey",
                "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798",
                "--master-fingerprint",
                "12345678",
            ])
            .expect("explicit card trust values");
        let (_, args) = valid.subcommand().expect("account subcommand");
        let backend = backend_config(args).expect("valid public card configuration");
        assert!(backend.expected_master_fingerprint().is_some());

        assert!(
            cli()
                .try_get_matches_from([
                    "oms-cli",
                    "account",
                    "--path",
                    "m/84h/1h/0h",
                    "--card",
                    "--test-seed",
                    "--authentikey",
                    "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798",
                    "--master-fingerprint",
                    "12345678",
                ])
                .is_err()
        );
        assert!(
            cli()
                .try_get_matches_from([
                    "oms-cli",
                    "account",
                    "--path",
                    "m/84h/1h/0h",
                    "--card",
                    "--master-fingerprint",
                    "12345678",
                ])
                .is_err()
        );
        assert!(
            cli()
                .try_get_matches_from([
                    "oms-cli",
                    "account",
                    "--path",
                    "m/84h/1h/0h",
                    "--card",
                    "--authentikey",
                    "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798",
                    "--master-fingerprint",
                    "12345678",
                    "--pin",
                    "123456",
                ])
                .is_err()
        );
    }

    #[test]
    fn hidden_pin_reader_accepts_only_bounded_ascii_digits_on_a_tty() {
        let pin = read_pin_from_reader(true, &mut std::io::Cursor::new(b"1234\r\n"))
            .expect("synthetic PIN bytes");
        assert_eq!(format!("{pin:?}"), "<redacted>");

        let max_pin =
            read_pin_from_reader(true, &mut std::io::Cursor::new(b"1234567890123456\r\n"))
                .expect("maximum PIN length");
        assert_eq!(format!("{max_pin:?}"), "<redacted>");

        for input in [
            &b"123\n"[..],
            &b"12345678901234567\n"[..],
            &b"12a4\n"[..],
            &b"1234"[..],
        ] {
            let error = read_pin_from_reader(true, &mut std::io::Cursor::new(input))
                .expect_err("invalid PIN input");
            assert!(!error.contains("123"), "error does not reveal PIN bytes");
        }
        assert_eq!(
            read_pin_from_reader(false, &mut std::io::Cursor::new(b"123456\n"))
                .expect_err("non-interactive input is refused"),
            "PIN input requires an interactive terminal"
        );
    }

    #[test]
    fn reader_selection_is_exact_or_unambiguous() {
        let readers = vec![
            "Generic reader 0".to_owned(),
            "ACS ACR39U ICC Reader 00 00".to_owned(),
        ];
        assert_eq!(
            select_reader_name(&readers, Some("Generic reader 0")),
            Ok("Generic reader 0".to_owned())
        );
        assert_eq!(
            select_reader_name(&readers, None),
            Ok("ACS ACR39U ICC Reader 00 00".to_owned())
        );
        assert!(select_reader_name(&readers, Some("ACR39U")).is_err());
        assert!(select_reader_name(&[], None).is_err());
        assert!(select_reader_name(&["reader A".to_owned(), "reader B".to_owned()], None).is_err());
    }
}
