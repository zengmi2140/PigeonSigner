//! Read-only Keycard account probe: authorize, verify the PIN once, print the account.
//!
//! The PIN is read from an interactive terminal with echo off, copied into a zeroizing
//! card PIN and never printed. This command is the desktop evidence entry for
//! `docs/development/测试与验收.md` section 10; it sends no write command.

use std::io::{self, IsTerminal, Read, Write};
use std::str::FromStr;
use std::sync::Arc;

use bitcoin::Network;
use bitcoin::bip32::Xpub;
use bitcoin::hashes::{Hash, hash160};
use bitcoin::secp256k1::PublicKey;
use clap::{Arg, ArgAction, ArgMatches, Command};
use oms_pcsc::PcscChannel;
use oms_signer_api::{ChildNumber, DerivationPath};
use oms_signer_keycard::{
    CARD_PIN_LEN, COMPRESSED_PUBLIC_KEY_LEN, CardIssuer, CardPin, CardTrust, TrustAnchors,
    authorize,
};
use zeroize::Zeroizing;

use super::{TerminalEchoGuard, resolve_reader};

pub(super) fn command() -> Command {
    Command::new("keycard-account")
        .about("Read a Keycard 4.0 public account after an explicit PIN; no write command")
        .arg(
            Arg::new("reader")
                .long("reader")
                .help("Exact PC/SC reader name"),
        )
        .arg(
            Arg::new("path")
                .long("path")
                .value_name("m/84h/1h/0h")
                .default_value("m/84h/1h/0h")
                .help("Account derivation path; the master path has no chain code on applet 4.0"),
        )
        .arg(
            Arg::new("trusted-card")
                .long("trusted-card")
                .value_name("COMPRESSED_HEX")
                .action(ArgAction::Append)
                .help("Identity public key trusted out of band; repeat for several cards"),
        )
        .arg(
            Arg::new("production-ca")
                .long("production-ca")
                .value_name("COMPRESSED_HEX")
                .action(ArgAction::Append)
                .help("Production CA candidate for classification only"),
        )
        .arg(
            Arg::new("network")
                .long("network")
                .value_name("NETWORK")
                .default_value("testnet")
                .help("Network for the printed xpub prefix: mainnet, testnet, signet or regtest"),
        )
}

pub(super) fn run(args: &ArgMatches) -> Result<(), String> {
    let path = DerivationPath::from_str(args.get_one::<String>("path").expect("default path"))
        .map_err(|_| "path must look like m/84h/1h/0h".to_owned())?;
    let network = match args.get_one::<String>("network").map(String::as_str) {
        Some("mainnet") => Network::Bitcoin,
        Some("testnet") => Network::Testnet,
        Some("signet") => Network::Signet,
        Some("regtest") => Network::Regtest,
        _ => return Err("network must be mainnet, testnet, signet or regtest".to_owned()),
    };

    let mut production = Vec::new();
    for value in args
        .get_many::<String>("production-ca")
        .into_iter()
        .flatten()
    {
        production.push(compressed_key(value)?);
    }
    let mut trusted = Vec::new();
    for value in args
        .get_many::<String>("trusted-card")
        .into_iter()
        .flatten()
    {
        trusted.push(compressed_key(value)?);
    }
    // The test anchor is pinned and known; production candidates are added explicitly.
    let anchors = TrustAnchors::new(production, vec![oms_signer_keycard::TEST_CA_ANCHOR]);

    let reader = resolve_reader(args.get_one::<String>("reader").map(String::as_str))?;
    let channel =
        Arc::new(PcscChannel::connect(&reader).map_err(|error| format!("PC/SC connect: {error}"))?);
    println!("reader: {reader}");

    let trust = CardTrust::new(&anchors, &trusted);
    let mut session = authorize(channel, &trust).map_err(|error| format!("authorize: {error}"))?;
    let identity = session.identification().identity();
    println!(
        "declared issuer: {}",
        match identity.issuer() {
            CardIssuer::Production => "production CA candidate",
            CardIssuer::Test => "test CA",
            CardIssuer::Other => "other issuer",
        }
    );
    println!(
        "identity public key: {}",
        hex::encode(identity.identity_public_key())
    );

    let pin = prompt_card_pin()?;
    session
        .verify_pin(&pin)
        .map_err(|error| format!("PIN: {error}"))?;
    drop(pin);

    let account = session
        .read_account(&path)
        .map_err(|error| format!("account: {error}"))?;

    let children = path.children();
    let child_number = match children.last() {
        Some(ChildNumber::Hardened(index)) => {
            bitcoin::bip32::ChildNumber::from_hardened_idx(*index)
        }
        Some(ChildNumber::Normal(index)) => bitcoin::bip32::ChildNumber::from_normal_idx(*index),
        None => bitcoin::bip32::ChildNumber::from_normal_idx(0),
    }
    .map_err(|_| "the path has an invalid child index".to_owned())?;
    let xpub = Xpub {
        network: network.into(),
        depth: children.len() as u8,
        parent_fingerprint: bitcoin::bip32::Fingerprint::from(account.parent_fingerprint),
        child_number,
        public_key: PublicKey::from_slice(&account.public_key)
            .map_err(|_| "the card returned an invalid account public key".to_owned())?,
        chain_code: bitcoin::bip32::ChainCode::from(account.chain_code),
    };
    let hash = hash160::Hash::hash(&account.public_key);
    println!("path: {path}");
    println!(
        "master fingerprint: {}",
        hex::encode(account.master_fingerprint)
    );
    println!(
        "parent fingerprint: {}",
        hex::encode(account.parent_fingerprint)
    );
    println!("chain code: {}", hex::encode(account.chain_code));
    println!("account public key: {}", hex::encode(account.public_key));
    println!("account hash160: {hash}");
    println!("account xpub: {xpub}");
    Ok(())
}

pub(super) fn compressed_key(value: &str) -> Result<[u8; COMPRESSED_PUBLIC_KEY_LEN], String> {
    hex::decode(value)
        .ok()
        .and_then(|bytes| bytes.try_into().ok())
        .filter(|bytes: &[u8; COMPRESSED_PUBLIC_KEY_LEN]| {
            matches!(bytes[0], 2 | 3) && PublicKey::from_slice(bytes).is_ok()
        })
        .ok_or_else(|| "a key must be a compressed secp256k1 public key in hex".to_owned())
}

/// Reads exactly six digits from the terminal with echo off.
pub(super) fn prompt_card_pin() -> Result<CardPin, String> {
    if !io::stdin().is_terminal() || !io::stderr().is_terminal() {
        return Err("the card PIN requires an interactive terminal".to_owned());
    }
    let mut echo = TerminalEchoGuard::disable()?;
    eprint!("card PIN (6 digits, input hidden): ");
    io::stderr()
        .flush()
        .map_err(|_| "failed to display the PIN prompt".to_owned())?;
    let result = read_card_pin(&mut io::stdin().lock());
    let restore = echo.restore();
    eprintln!();
    restore?;
    result
}

fn read_card_pin<R: Read>(reader: &mut R) -> Result<CardPin, String> {
    let mut digits = Zeroizing::new([0u8; CARD_PIN_LEN + 1]);
    let mut length = 0usize;
    let mut too_long = false;
    loop {
        let mut byte = Zeroizing::new([0u8; 1]);
        let read = reader
            .read(&mut byte[..])
            .map_err(|_| "failed to read the PIN".to_owned())?;
        if read == 0 {
            return Err("PIN input ended before the line was complete".to_owned());
        }
        if byte[0] == b'\n' {
            break;
        }
        if length < digits.len() {
            digits[length] = byte[0];
            length += 1;
        } else {
            too_long = true;
        }
    }
    if length > 0 && digits[length - 1] == b'\r' {
        length -= 1;
    }
    if too_long || length != CARD_PIN_LEN {
        return Err(format!(
            "the card PIN must be exactly {CARD_PIN_LEN} digits"
        ));
    }
    CardPin::new(&digits[..length]).map_err(|_| "the card PIN must be six digits".to_owned())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_pin_reader_accepts_only_six_digits() {
        let pin = read_card_pin(&mut std::io::Cursor::new(b"123456\n")).expect("six digits");
        assert_eq!(format!("{pin:?}"), "<redacted>");
        for input in [&b"12345\n"[..], b"1234567\n", b"12345a\n", b"123456"] {
            assert!(
                read_card_pin(&mut std::io::Cursor::new(input)).is_err(),
                "{input:?} must be rejected"
            );
        }
    }

    #[test]
    fn the_path_parser_matches_the_derivation_path_contract() {
        let path = DerivationPath::from_str("m/84h/1h/0h").expect("path");
        assert_eq!(path.children().len(), 3);
        assert!(matches!(path.children()[0], ChildNumber::Hardened(84)));
    }
}
