use clap::{Arg, ArgAction, ArgMatches, Command};
use oms_core::{AccountType, Network, account_path, bip84_account_path};
use oms_signer_api::{ChildNumber, DerivationPath};

use crate::{keycard_account, keycard_probe};

pub(crate) fn cli() -> Command {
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
                .arg(
                    Arg::new("type")
                        .long("type")
                        .value_parser([
                            "p2pkh",
                            "p2sh-p2wpkh",
                            "p2wpkh",
                            "p2tr",
                            "p2sh-multisig",
                            "p2sh-p2wsh",
                            "p2wsh",
                        ])
                        .default_value("p2wpkh"),
                )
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
                        .help("Interrupt the backend before the plan item at this 0-based position"),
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
                .arg(
                    Arg::new("simulator")
                        .long("simulator")
                        .action(ArgAction::SetTrue),
                ),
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
                .arg(
                    Arg::new("generate")
                        .long("generate")
                        .action(ArgAction::SetTrue)
                        .help("Generate and verify a new backup; 0.16 always uses 24 words"),
                )
                .about("Initialize a Satochip card (test wallets only); secret input is hidden")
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
                        .help("Use the opt-in jCardSim Satochip simulator from OMS_SATOCHIP_SIM_CLASSPATH (development only)"),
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
pub(crate) fn backend_profile(
    model: oms_ffi::CardModel,
) -> Result<oms_signer_satochip::CardProfile, String> {
    match model {
        oms_ffi::CardModel::SatochipV0_12 => Ok(oms_signer_satochip::CardProfile::V0_12),
        oms_ffi::CardModel::SatochipV0_16 => Ok(oms_signer_satochip::CardProfile::V0_16),
        oms_ffi::CardModel::Keycard4 => Err("expected a Satochip profile".to_owned()),
    }
}

pub(crate) fn card_profile(args: &ArgMatches) -> oms_ffi::CardModel {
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

pub(crate) fn policy_arg() -> Arg {
    Arg::new("confirmed-policy")
        .long("confirmed-policy")
        .help("File containing the public multisig descriptors you have independently confirmed")
}

pub(crate) fn parse_network(name: &str) -> Result<Network, String> {
    match name {
        "bitcoin" => Ok(Network::Bitcoin),
        "signet" => Ok(Network::Signet),
        "regtest" => Ok(Network::Regtest),
        other => Err(format!("unsupported network {other}")),
    }
}

pub(crate) fn parse_account_type(text: &str) -> Result<AccountType, String> {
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

pub(crate) fn parse_typed_account(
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
pub(crate) fn parse_account_number(path: &DerivationPath, network: Network) -> Result<u32, String> {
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

pub(crate) fn parse_hex_array<const N: usize>(
    input: &str,
    option: &str,
) -> Result<[u8; N], String> {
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

pub(crate) fn generation_word_count(args: &ArgMatches) -> Result<usize, String> {
    if args.get_flag("generate")
        && args.value_source("words") == Some(clap::parser::ValueSource::CommandLine)
    {
        return Err("card generation is fixed at 24 words; omit --words".to_owned());
    }
    args.get_one::<String>("words")
        .ok_or("missing --words")?
        .parse()
        .map_err(|_| "--words must be 12 or 24".to_owned())
}
