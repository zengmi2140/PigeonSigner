use bitcoin::consensus::encode::deserialize_hex;
use bitcoin::secp256k1::{Message, PublicKey, Secp256k1, ecdsa};
use bitcoin::{Amount, ScriptBuf, Transaction};
use serde_json::Value;

use super::*;

const BIP174: &str = include_str!("../../../../test-vectors/psbt/bip174.json");
const BIP143: &str = include_str!("../../../../test-vectors/psbt/bip143.json");

/// BIP174 lists these partial signatures in signing order; rust-bitcoin writes
/// keys in sorted order. BIP174 leaves key order unspecified, so only these
/// cases differ byte-wise and they still decode to the same PSBT.
const REORDERED_ROLES: [&str; 1] = ["role-6"];

fn json(text: &str) -> Value {
    serde_json::from_str(text).expect("vector JSON")
}

fn bytes(case: &Value) -> Vec<u8> {
    hex::decode(case["psbt_hex"].as_str().expect("psbt_hex")).expect("hex")
}

fn cases<'a>(vectors: &'a Value, group: &str) -> &'a Vec<Value> {
    vectors[group].as_array().expect("case list")
}

#[test]
fn bip174_invalid_psbts_are_refused() {
    let vectors = json(BIP174);
    let invalid = cases(&vectors, "invalid");
    assert_eq!(invalid.len(), 20);
    for case in invalid {
        let data = bytes(case);
        assert!(decode(&data).is_err(), "{}", case["description"]);
        assert!(
            decode(to_base64(&data).as_bytes()).is_err(),
            "base64 {}",
            case["description"]
        );
    }
}

#[test]
fn bip174_valid_psbts_decode_from_binary_and_base64() {
    let vectors = json(BIP174);
    let valid = cases(&vectors, "valid");
    assert_eq!(valid.len(), 10);
    for case in valid {
        let data = bytes(case);
        let binary = decode(&data).unwrap_or_else(|e| panic!("{}: {e}", case["description"]));
        let text = format!("  {}\n", to_base64(&data));
        let from_text = decode(text.as_bytes()).expect("base64");
        assert_eq!(binary, from_text, "{}", case["description"]);
    }
}

#[test]
fn bip174_role_outputs_round_trip() {
    let vectors = json(BIP174);
    let roles = cases(&vectors, "roles");
    assert_eq!(roles.len(), 13);
    let mut reordered = Vec::new();
    for case in roles {
        let data = bytes(case);
        let psbt = decode(&data).unwrap_or_else(|e| panic!("{}: {e}", case["id"]));
        let encoded = encode(&psbt);
        assert_eq!(decode(&encoded).as_ref(), Ok(&psbt), "{}", case["id"]);
        if encoded != data {
            reordered.push(case["id"].as_str().expect("id").to_owned());
        }
    }
    assert_eq!(reordered, REORDERED_ROLES);
}

#[test]
fn trailing_bytes_and_garbage_are_refused() {
    let vectors = json(BIP174);
    let mut data = bytes(&cases(&vectors, "valid")[0]);
    assert!(decode(&data).is_ok());
    data.push(0);
    assert!(matches!(
        decode(&data),
        Err(TransactionRejection::Malformed(_))
    ));
    assert!(matches!(
        decode(b"not a psbt"),
        Err(TransactionRejection::Malformed(_))
    ));
    assert!(matches!(
        decode(b""),
        Err(TransactionRejection::Malformed(_))
    ));
}

#[test]
fn oversized_input_is_refused_before_decoding() {
    let data = vec![b'A'; MAX_PSBT_BYTES / 3 * 4 + 1025];
    assert_eq!(decode(&data), Err(TransactionRejection::TooLarge));
    let mut binary = MAGIC.to_vec();
    binary.resize(MAX_PSBT_BYTES + 1, 0);
    assert_eq!(decode(&binary), Err(TransactionRejection::TooLarge));
}

#[test]
fn bip143_native_p2wpkh_sighash_and_signature() {
    let vectors = json(BIP143);
    let case = &vectors["native_p2wpkh"];
    let text = |key: &str| case[key].as_str().expect(key).to_owned();
    let tx: Transaction = deserialize_hex(&text("unsigned_tx_hex")).expect("tx");
    let script = ScriptBuf::from_hex(&text("script_pubkey_hex")).expect("script");
    let amount = Amount::from_sat(case["amount_sat"].as_u64().expect("amount"));
    let index = usize::try_from(case["input_index"].as_u64().expect("index")).expect("index");

    let mut cache = SighashCache::new(&tx);
    let sighash = p2wpkh_sighash(&mut cache, index, &script, amount).expect("sighash");
    assert_eq!(hex::encode(sighash), text("sighash_hex"));

    let mut signature = hex::decode(text("signature_hex")).expect("hex");
    assert_eq!(signature.pop(), Some(0x01), "SIGHASH_ALL byte");
    let signature = ecdsa::Signature::from_der(&signature).expect("DER");
    let key =
        PublicKey::from_slice(&hex::decode(text("public_key_hex")).expect("hex")).expect("key");
    Secp256k1::verification_only()
        .verify_ecdsa(&Message::from_digest(sighash), &signature, &key)
        .expect("BIP143 signature verifies");

    let mut other = sighash;
    other[0] ^= 1;
    assert!(
        Secp256k1::verification_only()
            .verify_ecdsa(&Message::from_digest(other), &signature, &key)
            .is_err()
    );
    assert_eq!(p2wpkh_sighash(&mut cache, 5, &script, amount), None);
}

#[test]
fn bip341_official_key_path_sighashes() {
    use bitcoin::sighash::{Prevouts, TapSighashType};
    let vectors: serde_json::Value =
        serde_json::from_str(include_str!("../../../../test-vectors/psbt/bip341.json")).unwrap();
    for case in vectors["keyPathSpending"].as_array().unwrap() {
        let tx: Transaction =
            deserialize_hex(case["given"]["rawUnsignedTx"].as_str().unwrap()).unwrap();
        let prevouts: Vec<bitcoin::TxOut> = case["given"]["utxosSpent"]
            .as_array()
            .unwrap()
            .iter()
            .map(|u| bitcoin::TxOut {
                value: Amount::from_sat(u["amountSats"].as_u64().unwrap()),
                script_pubkey: ScriptBuf::from_hex(u["scriptPubKey"].as_str().unwrap()).unwrap(),
            })
            .collect();
        let mut cache = SighashCache::new(&tx);
        let mut checked = 0;
        for entry in case["inputSpending"].as_array().unwrap() {
            let hash_type = entry["given"]["hashType"].as_u64().unwrap() as u8;
            if hash_type > 1 {
                continue;
            }
            let digest = cache
                .taproot_key_spend_signature_hash(
                    entry["given"]["txinIndex"].as_u64().unwrap() as usize,
                    &Prevouts::All(&prevouts),
                    TapSighashType::from_consensus_u8(hash_type).unwrap(),
                )
                .unwrap();
            assert_eq!(
                digest.to_string(),
                entry["intermediary"]["sigHash"].as_str().unwrap()
            );
            checked += 1;
        }
        assert!(checked >= 2);
    }
}
