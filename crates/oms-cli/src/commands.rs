use clap::ArgMatches;
use oms_core::{
    Chain, CurrentWallet, Destination, Flow, FlowState, Network, TransactionReview, format_btc,
    to_base64,
};
use oms_signer_api::{CancellationToken, DerivationPath, InterruptReason};
use oms_signer_seed_testing::Faults;

use crate::backend::{
    CliSigner, backend_config, backend_master_fingerprint, confirmed_master_fingerprint,
    reopen_for_resume,
};
use crate::cli_args::{
    card_profile, generation_word_count, parse_account_number, parse_account_type, parse_network,
    parse_typed_account,
};
use crate::terminal::{resolve_reader, wait_for_card_reauthorization};
use crate::{card_init, card_reset, simulator};

const RECEIVE_COUNT: u32 = 3;
const CHANGE_COUNT: u32 = 1;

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

pub(crate) fn account(args: &ArgMatches) -> Result<(), String> {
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

pub(crate) fn sign(args: &ArgMatches) -> Result<(), String> {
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

pub(crate) fn card_reset_command(args: &ArgMatches) -> Result<(), String> {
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

pub(crate) fn satochip_identify_command(args: &ArgMatches) -> Result<(), String> {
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

pub(crate) fn card_init_command(args: &ArgMatches) -> Result<(), String> {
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
