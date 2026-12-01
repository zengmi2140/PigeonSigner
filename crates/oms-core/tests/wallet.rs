//! Current wallet rules of docs/04 section 3.3, positive and negative.

use bitcoin::base58;
use oms_core::{
    ADDRESS_LOOKUP_LIMIT, AddressCheck, AddressLookup, Chain, CurrentWallet, Network, WalletError,
    read_master_fingerprint,
};
use oms_signer_api::{
    AccountInfo, CancellationToken, Capabilities, DerivationPath, SignOutcome,
    SignProgressListener, Signer, SignerError, SigningPlan,
};
use oms_signer_seed_testing::{Faults, TestSeedSigner};
use serde_json::Value;

const BIP84: &str = include_str!("../../../test-vectors/bip/bip84.json");
const XPUB_VERSION: [u8; 4] = [0x04, 0x88, 0xb2, 0x1e];

fn bip84() -> Value {
    serde_json::from_str(BIP84).expect("valid JSON")
}

fn wallet(signer: &dyn Signer, network: Network, account: u32) -> CurrentWallet {
    let fingerprint = read_master_fingerprint(signer).expect("fingerprint");
    CurrentWallet::establish(signer, fingerprint, network, account).expect("wallet")
}

#[test]
fn establishes_bip84_wallet_matching_the_official_vector() {
    let vector = bip84();
    let signer = TestSeedSigner::new();
    let wallet = wallet(&signer, Network::Bitcoin, 0);
    assert_eq!(wallet.master_fingerprint(), [0x73, 0xc5, 0xda, 0x0a]);
    assert_eq!(wallet.account_path().to_string(), "m/84h/0h/0h");

    let mut raw =
        base58::decode_check(vector["account_zpub"].as_str().expect("zpub")).expect("b58");
    raw[..4].copy_from_slice(&XPUB_VERSION);
    let xpub = base58::encode_check(&raw);
    let text = wallet.descriptor().unwrap().to_string();
    assert!(
        text.starts_with(&format!("wpkh([73c5da0a/84'/0'/0']{xpub}/<0;1>/*)#")),
        "{text}"
    );

    let addresses = vector["addresses"].as_array().expect("addresses");
    for (entry, (chain, index)) in
        addresses
            .iter()
            .zip([(Chain::Receive, 0), (Chain::Receive, 1), (Chain::Change, 0)])
    {
        assert_eq!(
            wallet.address(chain, index).expect("address").to_string(),
            entry["address"].as_str().expect("address")
        );
        let key: String = wallet
            .public_key(chain, index)
            .expect("key")
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect();
        assert_eq!(key, entry["pubkey_hex"].as_str().expect("pubkey"));
        assert_eq!(
            wallet.key_path(chain, index).expect("path").to_string(),
            entry["path"].as_str().expect("path")
        );
    }
}

#[test]
fn test_networks_use_coin_type_one_and_test_addresses() {
    let signer = TestSeedSigner::new();
    let wallet = wallet(&signer, Network::Signet, 0);
    assert_eq!(wallet.account_path().to_string(), "m/84h/1h/0h");
    assert!(wallet.descriptor().unwrap().to_string().contains("]tpub"));
    let address = wallet
        .address(Chain::Receive, 0)
        .expect("address")
        .to_string();
    assert!(address.starts_with("tb1q"), "{address}");
    let regtest = wallet
        .change_account(&signer, Network::Regtest, 0)
        .expect("regtest");
    assert!(
        regtest
            .address(Chain::Receive, 0)
            .expect("address")
            .to_string()
            .starts_with("bcrt1q")
    );
}

#[test]
fn unconfirmed_fingerprint_is_refused() {
    let signer = TestSeedSigner::new();
    let mut fingerprint = read_master_fingerprint(&signer).expect("fingerprint");
    fingerprint[0] ^= 1;
    assert_eq!(
        CurrentWallet::establish(&signer, fingerprint, Network::Signet, 0),
        Err(WalletError::FingerprintMismatch)
    );
}

#[test]
fn change_account_rereads_the_same_backend() {
    let signer = TestSeedSigner::new();
    let first = wallet(&signer, Network::Signet, 0);
    let second = first
        .change_account(&signer, Network::Signet, 1)
        .expect("account 1");
    assert_eq!(second.account_path().to_string(), "m/84h/1h/1h");
    assert_eq!(second.master_fingerprint(), first.master_fingerprint());
    assert_ne!(
        second.address(Chain::Receive, 0),
        first.address(Chain::Receive, 0)
    );
    let mainnet = second
        .change_account(&signer, Network::Bitcoin, 0)
        .expect("mainnet");
    assert_eq!(mainnet.network(), Network::Bitcoin);
    assert_eq!(mainnet.account_number(), 0);
}

#[test]
fn change_account_refuses_a_different_seed() {
    let signer = TestSeedSigner::new();
    let other = TestSeedSigner::with_passphrase(b"another wallet");
    let current = wallet(&signer, Network::Signet, 0);
    assert_eq!(
        current.change_account(&other, Network::Signet, 1),
        Err(WalletError::FingerprintMismatch)
    );
}

#[test]
fn authorization_check_accepts_only_the_same_backend_account() {
    let signer = TestSeedSigner::new();
    let current = wallet(&signer, Network::Signet, 0);
    assert_eq!(current.verify_backend(&signer), Ok(()));

    let other = TestSeedSigner::with_passphrase(b"another wallet");
    assert_eq!(
        current.verify_backend(&other),
        Err(WalletError::BackendAccountMismatch)
    );

    signer.set_faults(Faults {
        account_error: Some(SignerError::Disconnected),
        ..Faults::default()
    });
    assert_eq!(
        current.verify_backend(&signer),
        Err(WalletError::Backend(SignerError::Disconnected))
    );
    signer.end_session();
    assert_eq!(
        current.verify_backend(&signer),
        Err(WalletError::Backend(SignerError::SessionEnded))
    );
}

#[test]
fn out_of_range_numbers_are_refused() {
    let signer = TestSeedSigner::new();
    let fingerprint = read_master_fingerprint(&signer).expect("fingerprint");
    assert_eq!(
        CurrentWallet::establish(&signer, fingerprint, Network::Signet, 1 << 31),
        Err(WalletError::AccountOutOfRange)
    );
    let current = wallet(&signer, Network::Signet, 0);
    assert_eq!(
        current.address(Chain::Receive, 1 << 31),
        Err(WalletError::IndexOutOfRange)
    );
    assert_eq!(
        current.public_key(Chain::Change, 1 << 31),
        Err(WalletError::IndexOutOfRange)
    );
}

/// A backend that returns inconsistent account data.
struct Lying {
    inner: TestSeedSigner,
    wrong_path: bool,
}

impl Signer for Lying {
    fn capabilities(&self) -> Capabilities {
        self.inner.capabilities()
    }

    fn get_account(&self, path: &DerivationPath) -> Result<AccountInfo, SignerError> {
        let mut account = self.inner.get_account(path)?;
        if self.wrong_path {
            account.path = "m/0".parse().expect("path");
        } else {
            account.public_key = [0; 33];
        }
        Ok(account)
    }

    fn sign(
        &self,
        plan: &SigningPlan,
        listener: &dyn SignProgressListener,
        cancel: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        self.inner.sign(plan, listener, cancel)
    }
}

#[test]
fn inconsistent_backend_account_data_is_refused() {
    let honest = TestSeedSigner::new();
    let fingerprint = read_master_fingerprint(&honest).expect("fingerprint");
    let wrong_path = Lying {
        inner: TestSeedSigner::new(),
        wrong_path: true,
    };
    assert_eq!(
        CurrentWallet::establish(&wrong_path, fingerprint, Network::Signet, 0),
        Err(WalletError::AccountPathMismatch)
    );
    let bad_key = Lying {
        inner: TestSeedSigner::new(),
        wrong_path: false,
    };
    assert_eq!(
        CurrentWallet::establish(&bad_key, fingerprint, Network::Signet, 0),
        Err(WalletError::InvalidPublicKey)
    );
    let current = wallet(&honest, Network::Signet, 0);
    assert_eq!(
        current.verify_backend(&bad_key),
        Err(WalletError::InvalidPublicKey)
    );
}

#[test]
fn scanned_receive_addresses_are_compared_with_the_descriptor() {
    let vector = bip84();
    let signer = TestSeedSigner::new();
    let wallet = wallet(&signer, Network::Bitcoin, 0);
    let receive0 = vector["addresses"][0]["address"].as_str().expect("address");
    let receive1 = vector["addresses"][1]["address"].as_str().expect("address");
    let change0 = vector["addresses"][2]["address"].as_str().expect("address");

    for scanned in [
        receive0.to_owned(),
        receive0.to_uppercase(),
        format!("bitcoin:{receive0}?amount=0.001"),
        format!("BITCOIN:{}", receive0.to_uppercase()),
        format!("  {receive0}\n"),
    ] {
        assert_eq!(
            wallet.verify_address(Chain::Receive, 0, &scanned),
            Ok(AddressCheck::Match),
            "{scanned}"
        );
    }
    assert_eq!(
        wallet.verify_address(Chain::Change, 0, change0),
        Ok(AddressCheck::Match)
    );
    let mismatch = AddressCheck::Mismatch {
        expected: receive0.to_owned(),
    };
    assert_eq!(
        wallet.verify_address(Chain::Receive, 0, receive1),
        Ok(mismatch.clone())
    );
    assert_eq!(
        wallet.verify_address(Chain::Receive, 0, change0),
        Ok(mismatch.clone())
    );
    // Same key on a test network: never a match for a mainnet wallet.
    let signet = self::wallet(&signer, Network::Signet, 0);
    let testnet_address = signet
        .address(Chain::Receive, 0)
        .expect("address")
        .to_string();
    assert_eq!(
        wallet.verify_address(Chain::Receive, 0, &testnet_address),
        Ok(mismatch)
    );
    assert_eq!(
        wallet.verify_address(Chain::Receive, 0, "not an address"),
        Err(WalletError::InvalidAddress)
    );
}

#[test]
fn exported_account_and_addresses_match_external_offline_accounts() {
    let fixtures: Value = serde_json::from_str(include_str!(
        "../../../test-vectors/qr/native-accounts.json"
    ))
    .expect("external accounts");
    let signer = TestSeedSigner::new();
    for case in fixtures["cases"].as_array().expect("cases") {
        let network = if case["network"] == "bitcoin" {
            Network::Bitcoin
        } else {
            Network::Signet
        };
        let account = case["account"].as_u64().expect("account") as u32;
        let current = wallet(&signer, network, account);
        let export = current.export_account().expect("export");
        assert_eq!(export.text, case["text_qr"].as_str().expect("text"));
        let raw = base58::decode_check(case["xpub"].as_str().expect("xpub")).expect("base58");
        assert_eq!(export.public_key.as_slice(), &raw[45..78]);
        assert_eq!(export.chain_code.as_slice(), &raw[13..45]);
        assert_eq!(export.parent_fingerprint.as_slice(), &raw[5..9]);
        assert_eq!(export.fingerprint, [0x73, 0xc5, 0xda, 0x0a]);
        assert_eq!(
            (export.coin_type, export.account),
            (network.coin_type(), account)
        );
        for (name, chain) in [("receive", Chain::Receive), ("change", Chain::Change)] {
            for (index, address) in case[name].as_array().expect("addresses").iter().enumerate() {
                assert_eq!(
                    current
                        .address(chain, index as u32)
                        .expect("derived")
                        .to_string(),
                    address.as_str().expect("address")
                );
            }
        }
    }
}

#[test]
fn finds_scanned_addresses_within_the_lookup_range_only() {
    let fixtures: Value =
        serde_json::from_str(include_str!("../../../test-vectors/qr/address-lookup.json"))
            .expect("lookup vectors");
    let signer = TestSeedSigner::new();
    let current = wallet(&signer, Network::Signet, 0);
    assert_eq!(fixtures["range"]["last"], ADDRESS_LOOKUP_LIMIT - 1);
    for case in fixtures["found"].as_array().expect("found") {
        let chain = if case["chain"] == "receive" {
            Chain::Receive
        } else {
            Chain::Change
        };
        let index = case["index"].as_u64().expect("index") as u32;
        let scanned = case["scanned"].as_str().expect("scanned");
        assert_eq!(
            current.find_address(scanned),
            Ok(AddressLookup::Found { chain, index }),
            "{scanned}"
        );
        assert_eq!(
            current.key_path(chain, index).expect("path").to_string(),
            case["path"].as_str().expect("path")
        );
    }
    for case in fixtures["not_found"].as_array().expect("not found") {
        let scanned = case["scanned"].as_str().expect("scanned");
        assert_eq!(
            current.find_address(scanned),
            Ok(AddressLookup::NotFound),
            "{}",
            case["reason"]
        );
    }
    for scanned in fixtures["invalid"].as_array().expect("invalid") {
        assert_eq!(
            current.find_address(scanned.as_str().expect("text")),
            Err(WalletError::InvalidAddress)
        );
    }
}

#[test]
fn restores_a_public_signet_account_from_the_coleman_vector() {
    use oms_core::AccountType;
    let vector: Value = serde_json::from_str(include_str!(
        "../../../test-vectors/ian-coleman/m7-account.json"
    ))
    .unwrap();
    let oracle = &vector["coleman_result"];
    let path = vector["account_path"].as_str().unwrap();
    let xpub = oracle["account_tpub"].as_str().unwrap();
    let fingerprint = oracle["master_fingerprint"]
        .as_str()
        .unwrap()
        .to_uppercase();
    let loaded = CurrentWallet::from_public_account(
        Network::Signet,
        AccountType::P2wpkh,
        path,
        &fingerprint,
        xpub,
        None,
    )
    .unwrap();
    assert_eq!(loaded.export_account().unwrap().xpub, xpub);
    assert_eq!(
        loaded.address(Chain::Receive, 0).unwrap().to_string(),
        oracle["child_0_0_address"].as_str().unwrap()
    );
    for (network, kind, path, mfp) in [
        (
            Network::Bitcoin,
            AccountType::P2wpkh,
            "m/84h/0h/0h",
            fingerprint.as_str(),
        ),
        (
            Network::Signet,
            AccountType::P2tr,
            path,
            fingerprint.as_str(),
        ),
        (
            Network::Signet,
            AccountType::P2wpkh,
            "m/84h/1h/1h",
            fingerprint.as_str(),
        ),
        (Network::Signet, AccountType::P2wpkh, path, "64d6b690"),
    ] {
        assert!(CurrentWallet::from_public_account(network, kind, path, mfp, xpub, None).is_err());
    }
}

#[test]
fn restores_p2wsh_only_with_the_full_matching_local_account() {
    use oms_core::AccountType;
    let vector: Value = serde_json::from_str(include_str!(
        "../../../test-vectors/psbt/multisig-sparrow.json"
    ))
    .unwrap();
    let case = vector["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|value| value["type"] == "p2wsh")
        .unwrap();
    let descriptor = case["policy"].as_str().unwrap();
    let inspected = oms_core::inspect_multisig(Network::Regtest, descriptor, &[]).unwrap();
    assert_eq!(
        oms_core::inspect_multisig(Network::Regtest, &inspected.descriptor, &[]).unwrap(),
        inspected
    );
    assert_eq!(inspected.cosigners.len(), 3);
    assert_eq!(inspected.account_number, 0);
    assert_eq!(inspected.first_address, case["receive"].as_str().unwrap());
    assert!(
        inspected
            .cosigners
            .iter()
            .all(|key| key.path == "m/48h/1h/0h/2h")
    );
    let body = descriptor
        .split('#')
        .next()
        .unwrap()
        .replace("/<0;1>/*", "/**");
    let bsms = format!(
        "BSMS 1.0\n{body}\nNo path restrictions\n{}",
        inspected.first_address
    );
    assert_eq!(
        oms_core::inspect_multisig(Network::Regtest, &bsms, &[]).unwrap(),
        inspected
    );
    assert!(oms_core::inspect_multisig(Network::Bitcoin, descriptor, &[]).is_err());
    assert!(oms_core::inspect_multisig(Network::Signet, &bsms, &[]).is_err());

    let signer = TestSeedSigner::new();
    let live = CurrentWallet::establish_typed(
        &signer,
        [0x73, 0xc5, 0xda, 0x0a],
        Network::Regtest,
        0,
        AccountType::P2wsh,
    )
    .unwrap();
    let xpub = live.export_account().unwrap().xpub;
    let load = |mfp, key, policy| {
        CurrentWallet::from_public_account(
            Network::Regtest,
            AccountType::P2wsh,
            "m/48h/1h/0h/2h",
            mfp,
            key,
            policy,
        )
    };
    let restored = load("73C5DA0A", &xpub, Some(descriptor)).unwrap();
    assert_eq!(
        restored.address(Chain::Receive, 0).unwrap().to_string(),
        case["receive"].as_str().unwrap()
    );
    assert_eq!(
        restored.address(Chain::Change, 0).unwrap().to_string(),
        case["change"].as_str().unwrap()
    );
    restored.verify_backend(&signer).unwrap();
    let mut pending = load("73C5DA0A", &xpub, None).unwrap();
    assert!(pending.descriptor().is_none());
    assert_eq!(pending.export_account().unwrap().xpub, xpub);
    assert!(pending.address(Chain::Receive, 0).is_err());
    pending.verify_backend(&signer).unwrap();
    pending.confirm_multisig(descriptor).unwrap();
    assert_eq!(pending.descriptor(), restored.descriptor());
    assert!(load("00000000", &xpub, Some(descriptor)).is_err());
    let mut serialized = base58::decode_check(&xpub).unwrap();
    serialized[13] ^= 1; // Chain code; the public key and origin stay the same.
    let changed = base58::encode_check(&serialized);
    assert!(load("73C5DA0A", &changed, Some(descriptor)).is_err());
    assert!(
        CurrentWallet::from_public_account(
            Network::Regtest,
            AccountType::P2wsh,
            "m/48h/1h/0h/2h",
            "73C5DA0A",
            &xpub,
            Some(descriptor.split('#').next().unwrap()),
        )
        .is_err()
    );
}

#[test]
fn detects_address_and_multisig_networks_and_rejects_regtest() {
    assert_eq!(
        oms_core::detect_address_network("bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"),
        Ok(Network::Bitcoin)
    );
    assert_eq!(
        oms_core::detect_address_network(
            "BITCOIN:tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx?amount=1.25"
        ),
        Ok(Network::Signet)
    );
    assert!(
        oms_core::detect_address_network("bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080").is_err()
    );

    let vector: Value = serde_json::from_str(include_str!(
        "../../../test-vectors/psbt/multisig-sparrow.json"
    ))
    .unwrap();
    let case = vector["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|value| value["type"] == "p2wsh")
        .unwrap();
    let descriptor = case["policy"].as_str().unwrap();
    let (network, inspected) = oms_core::inspect_multisig_any_network(descriptor, &[]).unwrap();
    let expected = oms_core::inspect_multisig(Network::Signet, descriptor, &[]).unwrap();
    assert_eq!(network, Network::Signet);
    assert_eq!(inspected, expected);
    assert!(inspected.first_address.starts_with("tb1q"));
}

#[test]
fn detects_qr_text_and_psbt_network_hints_without_guessing_ambiguous_inputs() {
    assert_eq!(
        oms_core::detect_qr_text_network_hint("bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"),
        Some(Network::Bitcoin)
    );
    assert_eq!(
        oms_core::detect_qr_text_network_hint("tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx"),
        Some(Network::Signet)
    );
    assert_eq!(
        oms_core::detect_qr_text_network_hint("bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080"),
        None
    );
    // Mainnet zpub and Signet tpub with origin
    assert_eq!(
        oms_core::detect_qr_text_network_hint(
            "[64d6b690/84h/1h/0h]tpubDCL36AATZ3E6UuLpWxF9o7cLBewmm5khr6ZTm6g4ci5JjNbYQp5R9Nc1w1tPRbthtUUndBjGmpzYvBMTzdoAqB3emkaKUuGzPKaLnk6Dd1S"
        ),
        Some(Network::Signet)
    );
    assert_eq!(
        oms_core::detect_qr_text_network_hint(
            "xpub6BosfCnifzxcFwrSzQiqu2DBVTshkCXacvNsWGYJVVhhawA7d4R5WSWGFNbi8Aw6ZRc1brxMyWMzG3DSSSSoekkudhUd9yLb6qx39T9nMdj"
        ),
        Some(Network::Bitcoin)
    );
    assert_eq!(
        oms_core::detect_qr_text_network_hint("not a bitcoin payload"),
        None
    );

    let vectors: Value =
        serde_json::from_str(include_str!("../../../test-vectors/psbt/seedsigner.json")).unwrap();
    let signet_psbt = vectors["cases"][1]["psbt_base64"]
        .as_str()
        .unwrap()
        .as_bytes();
    assert_eq!(
        oms_core::detect_psbt_network_hint(signet_psbt),
        Some(Network::Signet)
    );
    assert_eq!(oms_core::detect_psbt_network_hint(b"not a psbt"), None);
}
