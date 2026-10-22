//! PSBTs for the test seed's current wallet, built the way a desktop wallet
//! would: P2WPKH inputs with `witness_utxo` and BIP32 claims, one external payment.

#![allow(dead_code)]

use std::collections::BTreeMap;
use std::str::FromStr;

use bitcoin::bip32::{DerivationPath, Fingerprint};
use bitcoin::hashes::Hash;
use bitcoin::psbt::{Input, Output, Psbt};
use bitcoin::secp256k1::PublicKey;
use bitcoin::transaction::Version;
use bitcoin::{
    Amount, OutPoint, ScriptBuf, Sequence, Transaction, TxIn, TxOut, Txid, WPubkeyHash, Witness,
    absolute,
};
use oms_core::{Chain, CurrentWallet, Network, read_master_fingerprint};
use oms_signer_api::Signer;

pub const INPUT_SAT: u64 = 100_000;
pub const FEE_SAT: u64 = 1_000;

pub fn current_wallet(signer: &dyn Signer) -> CurrentWallet {
    let fingerprint = read_master_fingerprint(signer).expect("fingerprint");
    CurrentWallet::establish(signer, fingerprint, Network::Signet, 0).expect("wallet")
}

/// Chain of the key spent by input `i`: receive and change alternate.
pub fn chain_of(i: u32) -> Chain {
    if i.is_multiple_of(2) {
        Chain::Receive
    } else {
        Chain::Change
    }
}

fn chain_number(chain: Chain) -> u32 {
    match chain {
        Chain::Receive => 0,
        Chain::Change => 1,
    }
}

/// The BIP32 claim a desktop wallet writes for `chain`/`index`.
pub fn claim(
    wallet: &CurrentWallet,
    chain: Chain,
    index: u32,
) -> BTreeMap<PublicKey, (Fingerprint, DerivationPath)> {
    let key = PublicKey::from_slice(&wallet.public_key(chain, index).expect("key")).expect("key");
    let path = DerivationPath::from_str(&format!(
        "{}/{}/{index}",
        wallet.account_path(),
        chain_number(chain)
    ))
    .expect("path");
    let fingerprint = Fingerprint::from(wallet.master_fingerprint());
    BTreeMap::from([(key, (fingerprint, path))])
}

/// `count` wallet inputs of [`INPUT_SAT`] each, one external payment, fee [`FEE_SAT`].
pub fn wallet_psbt(wallet: &CurrentWallet, count: u32) -> Psbt {
    let inputs: Vec<TxIn> = (0..count)
        .map(|i| TxIn {
            previous_output: OutPoint {
                txid: Txid::hash(&i.to_le_bytes()),
                vout: i,
            },
            script_sig: ScriptBuf::new(),
            sequence: Sequence::ENABLE_RBF_NO_LOCKTIME,
            witness: Witness::new(),
        })
        .collect();
    let payment = Amount::from_sat(INPUT_SAT * u64::from(count) - FEE_SAT);
    let external = ScriptBuf::new_p2wpkh(&WPubkeyHash::hash(b"someone else"));
    let tx = Transaction {
        version: Version::TWO,
        lock_time: absolute::LockTime::ZERO,
        input: inputs,
        output: vec![TxOut {
            value: payment,
            script_pubkey: external,
        }],
    };
    let mut psbt = Psbt::from_unsigned_tx(tx).expect("unsigned");
    for (i, input) in (0..count).zip(psbt.inputs.iter_mut()) {
        let chain = chain_of(i);
        *input = Input {
            witness_utxo: Some(TxOut {
                value: Amount::from_sat(INPUT_SAT),
                script_pubkey: wallet.address(chain, i).expect("address").script_pubkey(),
            }),
            bip32_derivation: claim(wallet, chain, i),
            ..Input::default()
        };
    }
    psbt.outputs = vec![Output::default()];
    psbt
}

pub fn wallet_psbt_bytes(wallet: &CurrentWallet, count: u32) -> Vec<u8> {
    wallet_psbt(wallet, count).serialize()
}
