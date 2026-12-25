//! Manual tests for the dedicated Satochip test card.
//!
//! These tests are ignored by default because they access a physical card.
//! The initial Authentikey bootstrap is a one-time, owner-authorized exception
//! for this test card; it is not an independent identity verification or a
//! product fallback. Subsequent tests require the locally recorded key. The
//! session first-use test exercises the Android product flow and compares its
//! bound identity with that recorded key.

use std::error::Error;
use std::fs::{self, OpenOptions};
use std::io::{Read, Write};
use std::path::PathBuf;
use std::process::{Command, Stdio};
use std::str::FromStr;
use std::sync::Mutex;

use bitcoin::hashes::{Hash, sha256};
use bitcoin::secp256k1::{Message, PublicKey, Secp256k1, ecdsa};
use oms_pcsc::{PcscChannel, list_readers};
use oms_signer_api::{
    CancellationToken, CardChannel, DerivationPath, ItemResult, SignOutcome, SignProgressListener,
    Signature, SignatureAlgorithm, Signer, SigningItem, SigningPlan,
};
use oms_signer_satochip::{ConfirmedCardIdentity, SatochipSigner, SecretPin};
use zeroize::Zeroizing;

const LOCAL_CARD_FILE: &str = "../../docs/local/stage4-test-card.md";
const BOOTSTRAP_ATTEMPT_LABEL: &str = "Authentikey bootstrap attempt";
const AUTHENTIKEY_LABEL: &str = "测试卡 Authentikey（仅本地测试，负责人授权首次引导）";
const MASTER_FINGERPRINT_LABEL: &str = "Sparrow 主密钥指纹";
const ACCOUNT_XPUB_LABEL: &str = "Sparrow BIP84 account tpub";

#[test]
#[ignore = "requires the pinned external pysatochip runtime and the dedicated test card"]
fn satochip_pysatochip_independent_judge() -> Result<(), Box<dyn Error>> {
    let document = Zeroizing::new(fs::read(local_card_file())?);
    let pin = read_local_pin(&document)?;
    let mut child = Command::new("python3")
        .arg(PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../ci/satochip-reference.py"))
        .args([
            text_value(&document, AUTHENTIKEY_LABEL)?,
            text_value(&document, MASTER_FINGERPRINT_LABEL)?,
            text_value(&document, ACCOUNT_XPUB_LABEL)?,
        ])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()?;
    let mut input = child.stdin.take().ok_or("missing reference-tool input")?;
    input.write_all(&pin)?;
    input.write_all(b"\n")?;
    drop(input);
    let result = child.wait_with_output()?;
    if !result.status.success()
        || !result
            .stdout
            .starts_with(b"REFERENCE_ACCOUNT_AND_SIGNATURE_PASS\n")
    {
        return Err(
            "pysatochip independent account/signature judge failed; output withheld".into(),
        );
    }
    let authentikey = parse_hex_value::<33>(&document, AUTHENTIKEY_LABEL)?;
    let signer = SatochipSigner::authorize(
        std::sync::Arc::new(PcscChannel::connect(&dedicated_reader()?)?),
        SecretPin::new(pin.to_vec())?,
        ConfirmedCardIdentity::from_trusted_authentikey(&authentikey)?,
    )?;
    let public_output = std::str::from_utf8(&result.stdout)?;
    let lines: Vec<_> = public_output.lines().skip(1).collect();
    if lines.len() != 3 {
        return Err("reference did not return all three derivation cases".into());
    }
    let digest = sha256::Hash::hash(b"Open Mobile Signer stage 4 shared digest").to_byte_array();
    for line in lines {
        let fields: Vec<_> = line.split_whitespace().collect();
        if fields.len() != 4 {
            return Err("invalid reference result".into());
        }
        let account = signer.get_account(&fields[0].parse()?)?;
        if hex::encode(account.public_key) != fields[1]
            || hex::encode(account.chain_code) != fields[2]
        {
            return Err("Rust and reference derived keys differ".into());
        }
        let mut signature = ecdsa::Signature::from_der(&hex::decode(fields[3])?)?;
        signature.normalize_s();
        Secp256k1::verification_only().verify_ecdsa(
            &Message::from_digest(digest),
            &signature,
            &PublicKey::from_slice(&account.public_key)?,
        )?;
    }
    println!(
        "Pinned pysatochip matched Sparrow fingerprint/account and verified the same digest signature"
    );
    Ok(())
}

#[test]
#[ignore = "manual CLI account leg of ci/satochip-regtest-e2e.py; requires the test card"]
fn satochip_cli_account_for_regtest() -> Result<(), Box<dyn Error>> {
    let (_, account_type) = regtest_options()?;
    let path = if account_type == "p2tr" {
        "m/86h/1h/0h"
    } else {
        "m/84h/1h/0h"
    };
    run_card_cli(&["account", "--network", "regtest", "--path", path])
}

#[test]
#[ignore = "manual CLI signing leg of ci/satochip-regtest-e2e.py; requires the test card"]
fn satochip_cli_sign_for_regtest() -> Result<(), Box<dyn Error>> {
    let input = std::env::var("OMS_CARD_PSBT")?;
    let output = std::env::var("OMS_CARD_SIGNED_PSBT")?;
    let (_, account_type) = regtest_options()?;
    run_card_cli(&[
        "sign",
        "--type",
        &account_type,
        "--network",
        "regtest",
        "--psbt",
        &input,
        "--out",
        &output,
    ])
}

// macOS script supplies the PTY required by the production CLI. PIN bytes stay
// in Rust-owned zeroizing buffers and are sent only after echo is disabled.
fn run_card_cli(arguments: &[&str]) -> Result<(), Box<dyn Error>> {
    let (profile, _) = regtest_options()?;
    let path = match std::env::var_os("OMS_CARD_FILE") {
        Some(path) => PathBuf::from(path),
        None if profile == "0.12" => local_card_file(),
        None => return Err("0.16 requires an independent OMS_CARD_FILE".into()),
    };
    if profile == "0.16" && same_file(&path, &local_card_file())? {
        return Err("0.16 cannot use the legacy 0.12 card file".into());
    }
    verify_regtest_file(&path)?;
    let document = Zeroizing::new(fs::read(&path)?);
    verify_regtest_file(&path)?;
    let pin = read_local_pin(&document)?;
    let key = text_value(&document, AUTHENTIKEY_LABEL)?;
    let fingerprint = text_value(&document, MASTER_FINGERPRINT_LABEL)?;
    let mut child = Command::new("/usr/bin/script")
        .args(["-q", "/dev/null", env!("CARGO_BIN_EXE_oms-cli")])
        .args(arguments)
        .args([
            "--card",
            "--card-profile",
            &profile,
            "--authentikey",
            key,
            "--master-fingerprint",
            fingerprint,
        ])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()?;
    let mut input = child.stdin.take().ok_or("missing PTY input")?;
    let mut output = child.stdout.take().ok_or("missing PTY output")?;
    let mut captured = Zeroizing::new(Vec::new());
    let mut sent = false;
    let mut byte = Zeroizing::new([0u8; 1]);
    while output.read(&mut byte[..])? != 0 {
        captured.push(byte[0]);
        if captured.len() > 1_048_576 {
            let _ = child.kill();
            let _ = child.wait();
            return Err("CLI output exceeded test limit".into());
        }
        if !sent && captured.ends_with(b"PIN (input hidden): ") {
            input.write_all(&pin)?;
            input.write_all(b"\n")?;
            input.flush()?;
            sent = true;
        }
    }
    drop(input);
    let status = child.wait()?;
    if captured
        .windows(pin.len())
        .any(|part| part == pin.as_slice())
    {
        return Err("CLI PTY echoed secret bytes; output withheld".into());
    }
    if !status.success() || !sent || !captured.windows(7).any(|part| part == b"network") {
        return Err("CLI card operation failed; output withheld".into());
    }
    let log = std::env::var("OMS_CARD_CLI_OUTPUT")?;
    fs::write(log, &captured)?;
    Ok(())
}

fn same_file(path: &std::path::Path, legacy: &std::path::Path) -> Result<bool, Box<dyn Error>> {
    let selected = fs::canonicalize(path)?;
    let Ok(legacy) = fs::canonicalize(legacy) else {
        return Ok(false);
    };
    if selected == legacy {
        return Ok(true);
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        let left = fs::metadata(selected)?;
        let right = fs::metadata(legacy)?;
        return Ok(left.dev() == right.dev() && left.ino() == right.ino());
    }
    #[cfg(not(unix))]
    Ok(false)
}

fn verify_regtest_file(path: &std::path::Path) -> Result<(), Box<dyn Error>> {
    let size: u64 = std::env::var("OMS_CARD_FILE_SIZE")?.parse()?;
    let mtime: u128 = std::env::var("OMS_CARD_FILE_MTIME_NS")?.parse()?;
    let metadata = fs::metadata(path)?;
    let modified = metadata
        .modified()?
        .duration_since(std::time::UNIX_EPOCH)?
        .as_nanos();
    if metadata.len() != size || modified != mtime {
        return Err("test card file changed during regtest".into());
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        let device: u64 = std::env::var("OMS_CARD_FILE_DEVICE")?.parse()?;
        let inode: u64 = std::env::var("OMS_CARD_FILE_INODE")?.parse()?;
        if metadata.dev() != device || metadata.ino() != inode {
            return Err("test card file changed during regtest".into());
        }
    }
    Ok(())
}

fn regtest_options() -> Result<(String, String), Box<dyn Error>> {
    let profile = std::env::var("OMS_CARD_PROFILE").unwrap_or_else(|_| "0.12".into());
    let account = std::env::var("OMS_CARD_ACCOUNT_TYPE").unwrap_or_else(|_| "p2wpkh".into());
    match (profile.as_str(), account.as_str()) {
        ("0.12", "p2wpkh") | ("0.16", "p2wpkh" | "p2tr") => Ok((profile, account)),
        _ => Err("invalid regtest card profile or account type".into()),
    }
}

#[test]
#[ignore = "one-time PIN bootstrap; requires the dedicated test card and explicit owner authorization"]
fn bootstrap_test_card_authentikey_once() -> Result<(), Box<dyn Error>> {
    let path = local_card_file();
    let document = Zeroizing::new(fs::read(&path)?);
    if markdown_value(&document, BOOTSTRAP_ATTEMPT_LABEL).is_ok()
        || markdown_value(&document, AUTHENTIKEY_LABEL).is_ok()
    {
        return Err(
            "a prior bootstrap attempt is recorded; refusing another unverified PIN".into(),
        );
    }

    let mut pin = read_local_pin(&document)?;
    {
        let mut file = OpenOptions::new().append(true).open(&path)?;
        writeln!(file, "\n- {BOOTSTRAP_ATTEMPT_LABEL}：`in progress`")?;
        file.sync_all()?;
    }
    let reader = dedicated_reader()?;
    let channel = PcscChannel::connect(&reader)?;
    let identity =
        SatochipSigner::bootstrap_identity(&channel, SecretPin::new(std::mem::take(&mut *pin))?);
    channel.close();
    let identity = identity?;

    let authentikey = hex::encode(identity.authentikey());
    let mut file = OpenOptions::new().append(true).open(&path)?;
    writeln!(file, "\n- {AUTHENTIKEY_LABEL}：`{authentikey}`")?;
    file.sync_all()?;
    println!("one-time test-card identity bootstrap recorded locally; key value redacted");
    Ok(())
}

#[test]
#[ignore = "requires the dedicated initialized Satochip test card in the ACR39U reader"]
fn satochip_fresh_channels_account_and_digest_signature() -> Result<(), Box<dyn Error>> {
    let path = local_card_file();
    let document = Zeroizing::new(fs::read(&path)?);
    let pin = read_local_pin(&document)?;
    let authentikey = parse_hex_value::<33>(&document, AUTHENTIKEY_LABEL)?;
    let expected_fingerprint = parse_hex_value::<4>(&document, MASTER_FINGERPRINT_LABEL)?;
    let expected_xpub = text_value(&document, ACCOUNT_XPUB_LABEL)?;
    let trusted_identity = ConfirmedCardIdentity::from_trusted_authentikey(&authentikey)?;
    let master_path: DerivationPath = "m".parse()?;
    let account_path: DerivationPath = "m/84h/1h/0h".parse()?;
    let signing_path: DerivationPath = "m/84h/1h/0h/0/0".parse()?;
    let digest = sha256::Hash::hash(b"Open Mobile Signer stage 4 shared digest").to_byte_array();

    for _ in 0..3 {
        let channel = PcscChannel::connect(&dedicated_reader()?)?;
        let signer = SatochipSigner::authorize(
            std::sync::Arc::new(channel),
            SecretPin::new(pin.to_vec())?,
            ConfirmedCardIdentity::from_trusted_authentikey(&authentikey)?,
        )?;
        let master = signer.get_account(&master_path)?;
        if master.master_fingerprint != expected_fingerprint {
            return Err("card BIP32 master fingerprint does not match Sparrow".into());
        }
        let account = signer.get_account(&account_path)?;
        let sparrow_xpub = bitcoin::bip32::Xpub::from_str(expected_xpub)?;
        if account.public_key != sparrow_xpub.public_key.serialize()
            || account.chain_code != sparrow_xpub.chain_code.to_bytes()
        {
            return Err("card account key does not match Sparrow tpub".into());
        }
        drop(signer);
    }

    let channel = PcscChannel::connect(&dedicated_reader()?)?;
    let signer = SatochipSigner::authorize(
        std::sync::Arc::new(channel),
        SecretPin::new(pin.to_vec())?,
        trusted_identity,
    )?;
    let key_account = signer.get_account(&signing_path)?;
    let public_key = PublicKey::from_slice(&key_account.public_key)?;
    let item = SigningItem {
        id: 0,
        path: signing_path,
        sighash: digest,
        expected_public_key: public_key.serialize(),
        algorithm: SignatureAlgorithm::Ecdsa,
        bip86_output_key: None,
    };
    let plan = SigningPlan::new(vec![item])?;
    let listener = Results::default();
    let outcome = signer.sign(&plan, &listener, &CancellationToken::new())?;
    if outcome != SignOutcome::Completed {
        return Err("card did not complete the shared-digest signing request".into());
    }
    let result = listener.take_one()?;
    let signature = result.outcome?;
    verify_signature(digest, &signature, &public_key)?;
    drop(signer);

    println!("3 fresh Rust secure channels matched Sparrow account data");
    println!("Rust Satochip signature verified for the shared public digest");
    Ok(())
}

#[test]
#[ignore = "session first-use flow; requires the dedicated test card and sends one PIN before identity binding"]
fn satochip_session_first_use_binds_identity_on_one_tap() -> Result<(), Box<dyn Error>> {
    let document = Zeroizing::new(fs::read(local_card_file())?);
    let pin = read_local_pin(&document)?;
    let recorded_authentikey = parse_hex_value::<33>(&document, AUTHENTIKEY_LABEL)?;
    let expected_fingerprint = parse_hex_value::<4>(&document, MASTER_FINGERPRINT_LABEL)?;
    let expected_xpub = bitcoin::bip32::Xpub::from_str(text_value(&document, ACCOUNT_XPUB_LABEL)?)?;
    let account_path: DerivationPath = "m/84h/1h/0h".parse()?;

    let (signer, identity) = SatochipSigner::authorize_first_use(
        std::sync::Arc::new(PcscChannel::connect(&dedicated_reader()?)?),
        SecretPin::new(pin.to_vec())?,
    )?;
    if identity.authentikey() != recorded_authentikey {
        return Err("first-use identity differs from the recorded test-card Authentikey".into());
    }
    let account = signer.get_account(&account_path)?;
    if account.master_fingerprint != expected_fingerprint
        || account.public_key != expected_xpub.public_key.serialize()
        || account.chain_code != expected_xpub.chain_code.to_bytes()
    {
        return Err("first-use account does not match Sparrow".into());
    }
    drop(signer);

    let locked = SatochipSigner::authorize(
        std::sync::Arc::new(PcscChannel::connect(&dedicated_reader()?)?),
        SecretPin::new(pin.to_vec())?,
        identity,
    )?;
    if locked.get_account(&account_path)?.public_key != account.public_key {
        return Err("locked-identity channel returned a different account".into());
    }
    drop(locked);

    println!("first-use tap bound the recorded Authentikey and read the Sparrow account");
    println!("a second channel verified the locked identity before its PIN");
    Ok(())
}

#[derive(Default)]
struct Results(Mutex<Vec<ItemResult>>);

impl Results {
    fn take_one(&self) -> Result<ItemResult, Box<dyn Error>> {
        let mut results = self.0.lock().map_err(|_| "sign result lock poisoned")?;
        if results.len() != 1 {
            return Err("card returned an unexpected number of signature results".into());
        }
        Ok(results.remove(0))
    }
}

impl SignProgressListener for Results {
    fn on_item(&self, result: ItemResult) {
        if let Ok(mut results) = self.0.lock() {
            results.push(result);
        }
    }
}

fn verify_signature(
    digest: [u8; 32],
    signature: &Signature,
    public_key: &PublicKey,
) -> Result<(), Box<dyn Error>> {
    if signature.algorithm != SignatureAlgorithm::Ecdsa {
        return Err("card returned an unexpected signature algorithm".into());
    }
    let signature = ecdsa::Signature::from_der(&signature.bytes)?;
    Secp256k1::verification_only().verify_ecdsa(
        &Message::from_digest(digest),
        &signature,
        public_key,
    )?;
    Ok(())
}

fn dedicated_reader() -> Result<String, Box<dyn Error>> {
    let matches: Vec<String> = list_readers()?
        .into_iter()
        .filter(|reader| reader.contains("ACR39U"))
        .collect();
    match matches.as_slice() {
        [reader] => Ok(reader.clone()),
        [] => Err("ACR39U reader is not present".into()),
        _ => Err("multiple ACR39U readers are present".into()),
    }
}

fn local_card_file() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join(LOCAL_CARD_FILE)
}

fn read_local_pin(document: &[u8]) -> Result<Zeroizing<Vec<u8>>, Box<dyn Error>> {
    let pin = markdown_value(document, "PIN")?;
    if !(4..=16).contains(&pin.len()) || pin.iter().any(|byte| !byte.is_ascii_digit()) {
        return Err("local PIN must contain 4 to 16 ASCII digits".into());
    }
    Ok(Zeroizing::new(pin.to_vec()))
}

fn parse_hex_value<const N: usize>(
    document: &[u8],
    label: &str,
) -> Result<[u8; N], Box<dyn Error>> {
    let value = text_value(document, label)?;
    let bytes = hex::decode(value)?;
    bytes
        .try_into()
        .map_err(|_| format!("local {label} has an invalid length").into())
}

fn text_value<'a>(document: &'a [u8], label: &str) -> Result<&'a str, Box<dyn Error>> {
    let value = markdown_value(document, label)?;
    Ok(std::str::from_utf8(value)?)
}

fn markdown_value<'a>(document: &'a [u8], label: &str) -> Result<&'a [u8], Box<dyn Error>> {
    let label = label.as_bytes();
    for line in document.split(|byte| *byte == b'\n') {
        let Some(label_start) = line.windows(label.len()).position(|part| part == label) else {
            continue;
        };
        let after_label = label_start + label.len();
        let ascii_colon = line[after_label..]
            .iter()
            .position(|byte| *byte == b':')
            .map(|offset| after_label + offset + 1);
        let fullwidth_colon = line[after_label..]
            .windows(3)
            .position(|bytes| bytes == [0xef, 0xbc, 0x9a])
            .map(|offset| after_label + offset + 3);
        let value_start = match (ascii_colon, fullwidth_colon) {
            (Some(ascii), Some(fullwidth)) => ascii.min(fullwidth),
            (Some(ascii), None) => ascii,
            (None, Some(fullwidth)) => fullwidth,
            (None, None) => continue,
        };
        let rest = &line[value_start..];
        let Some(open_quote) = rest.iter().position(|byte| *byte == b'`') else {
            continue;
        };
        let quoted = &rest[open_quote + 1..];
        let Some(close_quote) = quoted.iter().position(|byte| *byte == b'`') else {
            continue;
        };
        return Ok(&quoted[..close_quote]);
    }
    Err(format!("local test-card field {label:?} is missing").into())
}
