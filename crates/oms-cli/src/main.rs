//! Desktop verification tool. Development use only; never shipped.
#![forbid(unsafe_code)]

use std::process::ExitCode;

use clap::{Arg, ArgAction, ArgMatches, Command};
use oms_core::{Chain, CurrentWallet, Network, bip84_account_path, read_master_fingerprint};
use oms_signer_api::{ChildNumber, DerivationPath, Signer};
use oms_signer_seed_testing::TestSeedSigner;

const RECEIVE_COUNT: u32 = 3;
const CHANGE_COUNT: u32 = 1;

fn cli() -> Command {
    Command::new("oms-cli")
        .about("Open Mobile Signer desktop verification tool (test wallets only)")
        .subcommand_required(true)
        .subcommand(
            Command::new("account")
                .about("Print the BIP84 account descriptor and its first addresses")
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
                        .help("BIP84 account path, for example m/84h/1h/0h"),
                )
                .arg(
                    Arg::new("test-seed")
                        .long("test-seed")
                        .action(ArgAction::SetTrue)
                        .help("Use the public BIP39 test mnemonic"),
                ),
        )
}

fn main() -> ExitCode {
    let matches = cli().get_matches();
    let result = match matches.subcommand() {
        Some(("account", args)) => account(args),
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

fn account(args: &ArgMatches) -> Result<(), String> {
    if !args.get_flag("test-seed") {
        return Err("no backend selected; pass --test-seed".to_owned());
    }
    let network_name = args
        .get_one::<String>("network")
        .ok_or("missing --network")?;
    let network = parse_network(network_name)?;
    let path: DerivationPath = args
        .get_one::<String>("path")
        .ok_or("missing --path")?
        .parse()
        .map_err(|e| format!("invalid --path: {e}"))?;
    let account_number = parse_account_number(&path, network)?;

    let signer = TestSeedSigner::new();
    let signer: &dyn Signer = &signer;
    // The test mnemonic is public, so its fingerprint is confirmed without a prompt.
    let fingerprint = read_master_fingerprint(signer).map_err(|e| e.to_string())?;
    let wallet = CurrentWallet::establish(signer, fingerprint, network, account_number)
        .map_err(|e| e.to_string())?;

    println!("network: {network_name}");
    println!(
        "master fingerprint: {}",
        hex::encode(wallet.master_fingerprint())
    );
    println!("account path: {}", wallet.account_path());
    println!("descriptor: {}", wallet.descriptor());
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
    fn command_line_is_well_formed() {
        cli().debug_assert();
    }
}
