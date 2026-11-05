//! Opt-in P8 account/signature judges. Physical writes require explicit consent.
use super::*;
use bitcoin::hashes::{Hash, sha256};
use bitcoin::secp256k1::{Message, PublicKey, Secp256k1, ecdsa};
use oms_signer_api::{
    CancellationToken, ItemResult, SignOutcome, SignProgressListener, SignatureAlgorithm, Signer,
    SigningItem, SigningPlan,
};
use oms_signer_satochip::{SatochipSigner, SecretPin};
use std::process::{Command, Stdio};
use std::sync::Mutex;

#[derive(Default)]
struct Results(Mutex<Vec<ItemResult>>);
impl SignProgressListener for Results {
    fn on_item(&self, item: ItemResult) {
        self.0.lock().expect("results lock").push(item);
    }
}

fn judge(
    cards: &mut dyn CardSource,
    profile: CardProfile,
    cleanup_identity: &mut Option<[u8; 33]>,
) -> Result<(), Box<dyn std::error::Error>> {
    let mut console =
        ScriptedConsole::new(&[], &["", "yes", "", "yes"]).with_setup_and_backup(b"123456", true);
    let options = Options {
        profile,
        ..signet_options()
    };
    let initialized = run(&mut console, cards, &options)?;
    assert_matches_vector(&initialized);
    let backend_profile = match profile {
        CardProfile::V0_12 => oms_signer_satochip::CardProfile::V0_12,
        CardProfile::V0_16 => oms_signer_satochip::CardProfile::V0_16,
    };
    let (signer, identity) = SatochipSigner::authorize_first_use_for_profile(
        cards.present()?,
        SecretPin::new(b"123456".to_vec())?,
        backend_profile,
    )?;
    *cleanup_identity = Some(identity.authentikey());
    println!(
        "PUBLIC_ACCOUNT fingerprint={} xpub={} authentikey={}",
        hex::encode(&initialized.master_fingerprint),
        initialized.account_xpub,
        hex::encode(identity.authentikey())
    );
    let digest = sha256::Hash::hash(b"Open Mobile Signer stage 4 shared digest").to_byte_array();
    let mut records = Vec::new();
    let mut items = Vec::new();
    for (id, path) in ["m/84'/1'/0'/0/0", "m/84'/1'/0'/0/1", "m/84'/1'/0'/1/2"]
        .iter()
        .enumerate()
    {
        let path = path.parse()?;
        let account = signer.get_account(&path)?;
        if id == 0 {
            assert_eq!(
                hex::encode(account.public_key),
                vector()["coleman_result"]["child_0_0_public_key"]
            );
        }
        records.push(serde_json::json!({"path": path.to_string(), "public_key": hex::encode(account.public_key), "chain_code": hex::encode(account.chain_code)}));
        items.push(SigningItem {
            id: id as u32,
            path,
            sighash: digest,
            expected_public_key: account.public_key,
            algorithm: SignatureAlgorithm::Ecdsa,
            bip86_output_key: None,
        });
    }
    let results = Results::default();
    assert_eq!(
        signer.sign(
            &SigningPlan::new(items)?,
            &results,
            &CancellationToken::new()
        )?,
        SignOutcome::Completed
    );
    let results = results.0.into_inner().map_err(|_| "results lock")?;
    assert_eq!(results.len(), 3);
    for item in results {
        let signature = item.outcome?;
        records[item.id as usize]["signature"] = hex::encode(signature.bytes).into();
    }
    signer.end_session();
    drop(signer);
    let python = std::env::var("OMS_REFERENCE_PYTHON").unwrap_or_else(|_| "python3".into());
    let script =
        std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../ci/satochip-reference.py");
    let version = if profile == CardProfile::V0_16 {
        "0.16"
    } else {
        "0.12"
    };
    let mut verifier = Command::new(&python)
        .arg(&script)
        .args(["--profile", version, "--verify-signatures"])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()?;
    verifier
        .stdin
        .take()
        .ok_or("verifier stdin")?
        .write_all(&serde_json::to_vec(&records)?)?;
    let output = verifier.wait_with_output()?;
    assert!(
        output.status.success(),
        "independent Rust-signature judge failed"
    );
    println!("{}", std::str::from_utf8(&output.stdout)?);
    println!(
        "PUBLIC_RUST_SIGNATURES {}",
        serde_json::to_string(&records)?
    );
    // The simulator comparison uses the same pinned Python client as the real card,
    // but only the physical run below invokes its PC/SC account/signature judge.
    if std::env::var("OMS_P8_PHYSICAL_CARD").as_deref() == Ok("initialize-public-fixture-and-reset")
    {
        let mut reference = Command::new(python)
            .arg(script)
            .args([
                "--profile",
                version,
                &hex::encode(identity.authentikey()),
                &hex::encode(&initialized.master_fingerprint),
                &initialized.account_xpub,
            ])
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()?;
        reference
            .stdin
            .take()
            .ok_or("reference stdin")?
            .write_all(b"123456\n")?;
        let output = reference.wait_with_output()?;
        assert!(
            output.status.success(),
            "pysatochip card judge failed; no PIN retry"
        );
        let text = std::str::from_utf8(&output.stdout)?;
        assert!(text.starts_with("REFERENCE_ACCOUNT_AND_SIGNATURE_PASS\n"));
        let lines: Vec<_> = text.lines().skip(1).collect();
        assert_eq!(lines.len(), 3);
        for (line, record) in lines.iter().zip(&records) {
            let fields: Vec<_> = line.split_whitespace().collect();
            assert_eq!(fields.len(), 4);
            assert_eq!(
                fields[0].parse::<oms_signer_api::DerivationPath>()?,
                record["path"]
                    .as_str()
                    .ok_or("path")?
                    .parse::<oms_signer_api::DerivationPath>()?
            );
            assert_eq!(
                fields[1],
                record["public_key"].as_str().ok_or("public key")?
            );
            assert_eq!(
                fields[2],
                record["chain_code"].as_str().ok_or("chain code")?
            );
            let mut sig = ecdsa::Signature::from_der(&hex::decode(fields[3])?)?;
            sig.normalize_s();
            Secp256k1::verification_only().verify_ecdsa(
                &Message::from_digest(digest),
                &sig,
                &PublicKey::from_slice(&hex::decode(fields[1])?)?,
            )?;
        }
        println!("{text}");
    }
    Ok(())
}

#[test]
#[ignore = "requires pinned 0.12 simulator and reference Python; no physical card"]
fn simulator_p8_accounts_and_signatures() {
    assert!(std::env::var_os("OMS_P8_PHYSICAL_CARD").is_none());
    let simulator = simulator();
    judge(
        &mut SimulatorCards(simulator),
        CardProfile::V0_12,
        &mut None,
    )
    .unwrap();
}

#[test]
#[ignore = "requires pinned 0.16 simulator and reference Python; no physical card"]
fn simulator_v016_p8_accounts_and_signatures() {
    assert!(std::env::var_os("OMS_P8_PHYSICAL_CARD").is_none());
    let simulator = modern_simulator();
    judge(
        &mut SimulatorCards(simulator.clone()),
        CardProfile::V0_16,
        &mut None,
    )
    .unwrap();
    let mut console = ScriptedConsole::new(&[], &["", "erase", ""]);
    crate::card_reset::run(&mut console, &mut SimulatorCards(simulator.clone())).unwrap();
    assert_eq!(
        inspect_initialization_card_for_profile(
            CardChannelAdapter::new(Box::new(simulator.tap().unwrap())),
            CardProfile::V0_16
        ),
        Ok(CardInitCardState::NeedsSetup)
    );
}

#[test]
#[ignore = "DESTRUCTIVE: explicit owner consent required to initialize the blank 0.16 ACR39U test card and erase it afterwards"]
fn physical_v016_p8_public_fixture_and_reset() {
    assert_eq!(
        std::env::var("OMS_P8_PHYSICAL_CARD").as_deref(),
        Ok("initialize-public-fixture-and-reset")
    );
    let readers: Vec<_> = oms_pcsc::list_readers()
        .unwrap()
        .into_iter()
        .filter(|r| r.contains("ACR39U"))
        .collect();
    assert_eq!(readers.len(), 1, "exactly one ACR39U required");
    let mut cards = PcscCards {
        reader: readers[0].clone(),
    };
    assert_eq!(
        inspect_initialization_card_for_profile(cards.present().unwrap(), CardProfile::V0_16),
        Ok(CardInitCardState::NeedsSetup),
        "refusing to overwrite a nonblank card"
    );
    let mut cleanup_identity = None;
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        judge(&mut cards, CardProfile::V0_16, &mut cleanup_identity)
    }));
    let cleanup_identity = cleanup_identity.expect("test-card identity unavailable; no automatic erase is safe; inspect the authorized card manually");
    // PC/SC cannot implement the product reset session's required set_timeout.
    // Use the pinned external tool for owner-authorized physical cleanup instead
    // of pretending a timeout was configured or relaxing the product contract.
    let python = std::env::var("OMS_REFERENCE_PYTHON").unwrap_or_else(|_| "python3".into());
    let output = Command::new(python)
        .arg(
            std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../ci/satochip-reference.py"),
        )
        .args([
            "--profile",
            "0.16",
            "--reset-public-test-card",
            &hex::encode(cleanup_identity),
        ])
        .output()
        .expect("external test-card cleanup tool");
    assert!(
        output.status.success(),
        "external cleanup failed; do not resend an unknown reset"
    );
    println!("{}", std::str::from_utf8(&output.stdout).unwrap());
    assert_eq!(
        inspect_initialization_card_for_profile(cards.present().unwrap(), CardProfile::V0_16),
        Ok(CardInitCardState::NeedsSetup)
    );
    println!("PHYSICAL_CARD_RESTORED_BLANK");
    result.expect("P8 judge panicked").expect("P8 judge failed");
}
