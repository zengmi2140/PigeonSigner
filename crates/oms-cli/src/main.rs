//! Desktop verification tool. Development use only; never shipped.
#![forbid(unsafe_code)]

mod backend;
mod card_init;
mod card_reset;
mod cli_args;
mod commands;
mod keycard_account;
mod keycard_probe;
mod simulator;
mod terminal;

use std::process::ExitCode;

#[cfg(test)]
pub(crate) use cli_args::{backend_profile, cli, generation_word_count, parse_account_type};
pub(crate) use terminal::{TerminalEchoGuard, resolve_reader};

fn main() -> ExitCode {
    let matches = cli_args::cli().get_matches();
    let result = match matches.subcommand() {
        Some(("account", args)) => commands::account(args),
        Some(("sign", args)) => commands::sign(args),
        Some(("card-init", args)) => commands::card_init_command(args),
        Some(("keycard-probe", args)) => keycard_probe::run(args),
        Some(("keycard-account", args)) => keycard_account::run(args),
        Some(("card-reset", args)) => commands::card_reset_command(args),
        Some(("satochip-identify", args)) => commands::satochip_identify_command(args),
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

#[cfg(test)]
mod tests {
    use oms_core::{CurrentWallet, Network, read_master_fingerprint};
    use oms_signer_api::DerivationPath;

    use crate::backend::backend_config;
    use crate::cli_args::{cli, parse_account_number};
    use crate::terminal::{read_pin_from_reader, select_reader_name};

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
