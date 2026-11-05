use miniscript::{Descriptor, descriptor::DefiniteDescriptorKey};

use super::*;
use crate::wallet::multisig::policy_parts;

type Derivations = std::collections::BTreeMap<PublicKey, bip32::KeySource>;

pub(super) fn suspected_change(
    wallet: &CurrentWallet,
    output: &bitcoin::psbt::Output,
    script: &Script,
) -> bool {
    use miniscript::{Miniscript, Segwitv0, Terminal};
    let Some((Chain::Change, index)) = claim(&output.bip32_derivation, wallet, Location::Output(0))
        .ok()
        .flatten()
    else {
        return false;
    };
    let Some(witness) = output.witness_script.as_deref() else {
        return false;
    };
    let Ok(local) = wallet.public_key(Chain::Change, index) else {
        return false;
    };
    let Ok(parsed) = Miniscript::<bitcoin::PublicKey, Segwitv0>::parse(witness) else {
        return false;
    };
    let Terminal::Multi(multi) = parsed.as_inner() else {
        return false;
    };
    witness.to_p2wsh().as_script() == script
        && parsed.encode().as_script() == witness
        && multi
            .data()
            .iter()
            .any(|key| key.inner.serialize() == local)
}

pub(super) fn claimed_policy(
    wallet: &CurrentWallet,
    derivation: &Derivations,
    location: Location,
) -> Result<Option<(Chain, u32, Descriptor<DefiniteDescriptorKey>)>, TransactionRejection> {
    let forged = || TransactionRejection::ForgedClaim(location);
    let (_, _, keys) = wallet
        .descriptor()
        .and_then(policy_parts)
        .ok_or(TransactionRejection::PolicyRequired)?;
    let account_len = wallet.account_path().children().len();
    let mut candidate = None;
    for (fingerprint, path) in derivation.values() {
        if !keys
            .iter()
            .any(|key| key.master_fingerprint() == *fingerprint)
        {
            continue;
        }
        let path = path.as_ref();
        let pair = match path.get(account_len..) {
            Some([branch, index]) => match (u32::from(*branch), u32::from(*index)) {
                (0, index) => (Chain::Receive, index),
                (1, index) => (Chain::Change, index),
                _ => return Err(forged()),
            },
            _ => return Err(forged()),
        };
        if candidate
            .replace(pair)
            .is_some_and(|previous| previous != pair)
        {
            return Err(forged());
        }
    }
    let Some((chain, index)) = candidate else {
        return Ok(None);
    };
    let descriptor = wallet
        .single(chain)
        .and_then(|desc| {
            desc.at_derivation_index(index)
                .map_err(|_| crate::WalletError::IndexOutOfRange)
        })
        .map_err(|_| forged())?;
    let (_, _, keys) = policy_parts(&descriptor).ok_or_else(forged)?;
    let secp = bitcoin::secp256k1::Secp256k1::verification_only();
    let expected: Derivations = keys
        .iter()
        .map(|key| {
            let public_key = key.derive_public_key(&secp).map_err(|_| forged())?;
            let path = key.full_derivation_path().ok_or_else(forged)?;
            Ok((public_key.inner, (key.master_fingerprint(), path)))
        })
        .collect::<Result<_, _>>()?;
    if expected.len() != keys.len()
        || derivation
            .iter()
            .any(|(key, source)| expected.get(key) != Some(source))
    {
        return Err(forged());
    }
    Ok(Some((chain, index, descriptor)))
}

pub(super) fn scripts(
    descriptor: &Descriptor<DefiniteDescriptorKey>,
    kind: AccountType,
) -> Option<(Option<bitcoin::ScriptBuf>, Option<bitcoin::ScriptBuf>)> {
    let script = descriptor.explicit_script().ok()?;
    Some(match kind {
        AccountType::P2shMultisig => (Some(script), None),
        AccountType::P2shP2wsh => (Some(script.to_p2wsh()), Some(script)),
        AccountType::P2wsh => (None, Some(script)),
        _ => return None,
    })
}

pub(super) fn check_input(
    input: &Input,
    index: u32,
    descriptor: &Descriptor<DefiniteDescriptorKey>,
    kind: AccountType,
) -> Result<(bitcoin::ScriptBuf, usize), TransactionRejection> {
    check_fields(input, index)?;
    let unexpected = || TransactionRejection::UnexpectedScript { input: index };
    if kind == AccountType::P2shMultisig && input.non_witness_utxo.is_none() {
        return Err(TransactionRejection::MissingUtxo { input: index });
    }
    let (redeem, witness) = scripts(descriptor, kind).ok_or_else(unexpected)?;
    if input.redeem_script != redeem || input.witness_script != witness {
        return Err(unexpected());
    }
    let (_, threshold, _) = policy_parts(descriptor).ok_or_else(unexpected)?;
    Ok((witness.or(redeem).ok_or_else(unexpected)?, threshold))
}

fn check_fields(input: &Input, index: u32) -> Result<(), TransactionRejection> {
    let unexpected = || TransactionRejection::UnexpectedScript { input: index };
    if input.final_script_sig.is_some() || input.final_script_witness.is_some() {
        return Err(TransactionRejection::AlreadyFinalized { input: index });
    }
    if input.tap_internal_key.is_some()
        || input.tap_merkle_root.is_some()
        || !input.tap_scripts.is_empty()
        || !input.tap_key_origins.is_empty()
        || input.tap_key_sig.is_some()
        || !input.tap_script_sigs.is_empty()
    {
        return Err(unexpected());
    }
    if input
        .sighash_type
        .is_some_and(|s| s != PsbtSighashType::from(EcdsaSighashType::All))
    {
        return Err(TransactionRejection::UnsupportedSighash { input: index });
    }
    Ok(())
}

pub(super) fn unverified_script<'a>(
    input: &'a Input,
    index: u32,
    spent: &TxOut,
    local: [u8; 33],
) -> Result<(&'a Script, usize, Vec<bitcoin::PublicKey>), TransactionRejection> {
    use miniscript::{Miniscript, Segwitv0, Terminal};
    check_fields(input, index)?;
    let unexpected = || TransactionRejection::UnexpectedScript { input: index };
    let script = input.witness_script.as_deref().ok_or_else(unexpected)?;
    if input.redeem_script.is_some() || script.to_p2wsh() != spent.script_pubkey {
        return Err(unexpected());
    }
    let parsed =
        Miniscript::<bitcoin::PublicKey, Segwitv0>::parse(script).map_err(|_| unexpected())?;
    let Terminal::Multi(multi) = parsed.as_inner() else {
        return Err(unexpected());
    };
    let keys = multi.data();
    if !(2..=5).contains(&keys.len())
        || !keys
            .windows(2)
            .all(|pair| pair[0].inner.serialize() < pair[1].inner.serialize())
        || !keys.iter().any(|key| key.inner.serialize() == local)
        || parsed.encode().as_script() != script
    {
        return Err(unexpected());
    }
    Ok((script, multi.k(), keys.to_vec()))
}

pub(super) fn existing_signatures(
    input: &Input,
    index: u32,
    descriptor: &Descriptor<DefiniteDescriptorKey>,
    digest: [u8; 32],
    local: [u8; 33],
) -> Result<(bool, usize), TransactionRejection> {
    let invalid = || TransactionRejection::InvalidPartialSignature { input: index };
    let (_, _, keys) = policy_parts(descriptor).ok_or_else(invalid)?;
    let secp = bitcoin::secp256k1::Secp256k1::verification_only();
    let keys = keys
        .iter()
        .map(|key| key.derive_public_key(&secp))
        .collect::<Result<Vec<_>, _>>()
        .map_err(|_| invalid())?;
    verify_signatures(input, index, &keys, digest, local)
}

pub(super) fn verify_signatures(
    input: &Input,
    index: u32,
    keys: &[bitcoin::PublicKey],
    digest: [u8; 32],
    local: [u8; 33],
) -> Result<(bool, usize), TransactionRejection> {
    let invalid = || TransactionRejection::InvalidPartialSignature { input: index };
    let secp = bitcoin::secp256k1::Secp256k1::verification_only();
    let message = bitcoin::secp256k1::Message::from_digest(digest);
    let mut local_signed = false;
    for (key, sig) in &input.partial_sigs {
        let mut normalized = sig.signature;
        normalized.normalize_s();
        if !keys.contains(key)
            || sig.sighash_type != EcdsaSighashType::All
            || normalized != sig.signature
            || secp
                .verify_ecdsa(&message, &sig.signature, &key.inner)
                .is_err()
        {
            return Err(invalid());
        }
        local_signed |= key.inner.serialize() == local;
    }
    Ok((local_signed, input.partial_sigs.len()))
}
