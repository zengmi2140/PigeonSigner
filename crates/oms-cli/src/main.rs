//! Desktop verification tool. Development use only; never shipped.
#![forbid(unsafe_code)]

use std::process::ExitCode;

use clap::{Arg, ArgAction, ArgMatches, Command};
use oms_core::{
    Chain, CurrentWallet, Destination, Flow, FlowState, Network, TransactionReview,
    bip84_account_path, format_btc, read_master_fingerprint, to_base64,
};
use oms_signer_api::{CancellationToken, ChildNumber, DerivationPath, InterruptReason, Signer};
use oms_signer_seed_testing::{Faults, INTEGRATION_WORD_INDICES, TestSeedSigner};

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
                )
                .arg(
                    Arg::new("integration-test-seed")
                        .long("integration-test-seed")
                        .action(ArgAction::SetTrue)
                        .conflicts_with("test-seed")
                        .help("Use the public OMS Signet Integration fixture (test coins only)"),
                ),
        )
        .subcommand(
            Command::new("sign")
                .about("Review a PSBT and sign the current wallet's inputs with the test seed")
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
                        .help("Output file for the signatures-only PSBT (base64)"),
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
                        .help("BIP84 account number"),
                )
                .arg(
                    Arg::new("test-seed")
                        .long("test-seed")
                        .action(ArgAction::SetTrue)
                        .help("Use the public BIP39 test mnemonic"),
                )
                .arg(
                    Arg::new("integration-test-seed")
                        .long("integration-test-seed")
                        .action(ArgAction::SetTrue)
                        .conflicts_with("test-seed")
                        .help("Use the public OMS Signet Integration fixture (test coins only)"),
                )
                .arg(
                    Arg::new("fail-at")
                        .long("fail-at")
                        .value_parser(clap::value_parser!(usize))
                        .help("Interrupt the backend before the plan item at this 0-based position"),
                )
                .arg(
                    Arg::new("resume")
                        .long("resume")
                        .action(ArgAction::SetTrue)
                        .requires("fail-at")
                        .help("After the interruption, re-authorize in the same process and sign the rest"),
                ),
        )
}

fn main() -> ExitCode {
    let matches = cli().get_matches();
    let result = match matches.subcommand() {
        Some(("account", args)) => account(args),
        Some(("sign", args)) => sign(args),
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

fn test_signer(args: &ArgMatches) -> Result<TestSeedSigner, String> {
    if args.get_flag("integration-test-seed") {
        TestSeedSigner::from_word_indices(&INTEGRATION_WORD_INDICES, b"").map_err(|e| e.to_string())
    } else if args.get_flag("test-seed") {
        Ok(TestSeedSigner::new())
    } else {
        Err("no backend selected; pass --test-seed or --integration-test-seed".to_owned())
    }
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
    let account_number = parse_account_number(&path, network)?;

    let signer = test_signer(args)?;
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
    let data = std::fs::read(input).map_err(|e| format!("cannot read {input}: {e}"))?;

    let signer = test_signer(args)?;
    let fingerprint = read_master_fingerprint(&signer).map_err(|e| e.to_string())?;
    let wallet = CurrentWallet::establish(&signer, fingerprint, network, account)
        .map_err(|e| e.to_string())?;
    println!(
        "wallet: {} {}",
        hex::encode(wallet.master_fingerprint()),
        wallet.account_path()
    );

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
        signer.set_faults(Faults {
            interrupt_at: Some((position, InterruptReason::Disconnected)),
            ..Faults::default()
        });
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
        flow.authorize(&signer).map_err(|e| e.to_string())?;
        flow.sign(&signer, &cancel).map_err(|e| e.to_string())?;
        println!("resumed in the same session");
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
        let signer = test_signer(args).expect("fixture");
        let fingerprint = read_master_fingerprint(&signer).expect("fingerprint");
        assert_eq!(hex::encode(fingerprint), "64d6b690");
        let wallet =
            CurrentWallet::establish(&signer, fingerprint, Network::Signet, 0).expect("wallet");
        assert!(wallet.descriptor().to_string().contains("tpubDCL36AATZ3E6UuLpWxF9o7cLBewmm5khr6ZTm6g4ci5JjNbYQp5R9Nc1w1tPRbthtUUndBjGmpzYvBMTzdoAqB3emkaKUuGzPKaLnk6Dd1S"));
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
    }

    #[test]
    fn command_line_is_well_formed() {
        cli().debug_assert();
    }
}
