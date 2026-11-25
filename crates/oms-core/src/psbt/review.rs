//! Transaction safety rules (docs/04 section 3.1): what the user reviews and
//! which inputs the current wallet signs.
//!
//! Ownership and change are proven only by re-deriving keys and scripts from
//! the current wallet's descriptor. A BIP32 claim in the PSBT is a lookup hint:
//! a claim naming the wallet's fingerprint must hold exactly, otherwise the PSBT
//! is lying about the wallet and is refused.

mod multisig;

use std::fmt;

use crate::wallet::AccountType;
use bitcoin::hashes::Hash;
use bitcoin::psbt::{Input, Psbt, PsbtSighashType};
use bitcoin::secp256k1::PublicKey;
use bitcoin::sighash::{EcdsaSighashType, Prevouts, SighashCache, TapSighashType};
use bitcoin::{Address, Amount, Script, TxOut, bip32};

use super::{Location, ReviewPolicy, TransactionRejection, p2wpkh_sighash};
use crate::wallet::{Chain, CurrentWallet, Network};

/// Fee above this percentage of the non-change outputs is warned about (SeedSigner).
const HIGH_FEE_PERCENT: u64 = 25;
/// Fee rate at or above this is warned about (ShieldSigner test suite).
const HIGH_FEE_RATE_SAT_PER_VB: u64 = 120;
/// Change further than this past the highest proven input index is warned about.
const CHANGE_INDEX_LOOKAHEAD: u32 = 100;

/// Witness weight of a signed P2WPKH input: item count, 72-byte signature, 33-byte key.
const P2WPKH_WITNESS_WU: u64 = 1 + 1 + 72 + 1 + 33;
/// Witness weight of a key-path P2TR spend.
const P2TR_WITNESS_WU: u64 = 1 + 1 + 64;
/// scriptSig of a P2PKH spend, counted at 4 WU per byte.
const P2PKH_SCRIPT_SIG_WU: u64 = (1 + 72 + 1 + 33) * 4;
/// scriptSig of a P2SH-P2WPKH spend.
const P2SH_P2WPKH_SCRIPT_SIG_WU: u64 = 23 * 4;

/// Script type of an output, as shown next to its address.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum OutputKind {
    P2pkh,
    P2sh,
    P2wpkh,
    P2wsh,
    P2tr,
    /// Zero-value data carrier; shown byte for byte.
    OpReturn,
}

impl OutputKind {
    fn of(script: &Script) -> Option<Self> {
        if script.is_p2pkh() {
            Some(Self::P2pkh)
        } else if script.is_p2sh() {
            Some(Self::P2sh)
        } else if script.is_p2wpkh() {
            Some(Self::P2wpkh)
        } else if script.is_p2wsh() {
            Some(Self::P2wsh)
        } else if script.is_p2tr() {
            Some(Self::P2tr)
        } else if script.is_op_return() {
            Some(Self::OpReturn)
        } else {
            None
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            Self::P2pkh => "P2PKH",
            Self::P2sh => "P2SH",
            Self::P2wpkh => "P2WPKH",
            Self::P2wsh => "P2WSH",
            Self::P2tr => "P2TR",
            Self::OpReturn => "OP_RETURN",
        }
    }
}

/// Where a payment goes.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Destination {
    /// Full address string, re-derived from the output script.
    Address(String),
    /// Bytes after the `OP_RETURN` opcode.
    Data(Vec<u8>),
}

/// An output that cannot be proven to be change.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Payment {
    pub output: u32,
    pub destination: Destination,
    pub kind: OutputKind,
    pub amount_sat: u64,
    /// Receive-chain index when the output is proven to pay the current wallet.
    pub own_receive_index: Option<u32>,
    /// Untrusted PSBT hint; never evidence of wallet ownership or change.
    pub suspected_change: bool,
}

/// An output proven by the descriptor to pay the wallet's change chain.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Change {
    pub output: u32,
    pub index: u32,
    pub address: String,
    pub amount_sat: u64,
}

/// Something the user should know before confirming. Signing is still allowed.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Warning {
    UnverifiedInputAmounts,
    ForeignInputs(u32),
    HighFee,
    HighFeeRate,
    ChangeIndexFar { output: u32, index: u32 },
}

impl Warning {
    /// Stable identifier, used by test vectors (`test-vectors/psbt/README.md`).
    pub fn code(&self) -> &'static str {
        match self {
            Self::UnverifiedInputAmounts => "unverified_input_amounts",
            Self::ForeignInputs(_) => "foreign_inputs",
            Self::HighFee => "high_fee",
            Self::HighFeeRate => "high_fee_rate",
            Self::ChangeIndexFar { .. } => "change_index_far",
        }
    }
}

impl fmt::Display for Warning {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::UnverifiedInputAmounts => write!(
                f,
                "交易包含未附带完整前序交易的输入，手续费与输入金额未经过密码学核验；切勿应观察钱包要求对同一交易重复签名"
            ),
            Self::ForeignInputs(count) => {
                write!(f, "有 {count} 个输入不属于当前钱包，本机不会为它们签名")
            }
            Self::HighFee => write!(f, "手续费超过对外付款总额的 {HIGH_FEE_PERCENT}%"),
            Self::HighFeeRate => {
                write!(f, "手续费率不低于 {HIGH_FEE_RATE_SAT_PER_VB} sat/vB")
            }
            Self::ChangeIndexFar { output, index } => write!(
                f,
                "{}的找零索引 {index} 过远，钱包软件可能找不到这笔找零",
                Location::Output(*output)
            ),
        }
    }
}

/// One input the current wallet signs.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct OwnedInput {
    pub input: u32,
    pub chain: Chain,
    pub index: u32,
    pub sighash: [u8; 32],
    pub tap_sighash: Option<TapSighashType>,
}

/// The review data of a PSBT that passed every rule. Built only by [`review`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TransactionReview {
    network: Network,
    input_count: u32,
    output_count: u32,
    lock_time: u32,
    input_sat: u64,
    fee_sat: u64,
    vsize: u64,
    payments: Vec<Payment>,
    change: Vec<Change>,
    warnings: Vec<Warning>,
    owned: Vec<OwnedInput>,
    multisig_threshold: Option<u32>,
    threshold_met_after_signing: u32,
    fee_verified: bool,
    input_values_sat: Vec<u64>,
}

impl TransactionReview {
    pub fn network(&self) -> Network {
        self.network
    }

    pub fn input_count(&self) -> u32 {
        self.input_count
    }

    pub fn output_count(&self) -> u32 {
        self.output_count
    }

    /// Consensus `nLockTime`; shown only when non-zero.
    pub fn lock_time(&self) -> u32 {
        self.lock_time
    }

    pub fn input_sat(&self) -> u64 {
        self.input_sat
    }

    pub fn fee_sat(&self) -> u64 {
        self.fee_sat
    }

    /// Estimated virtual size once every input is signed.
    pub fn vsize(&self) -> u64 {
        self.vsize
    }

    /// Fee rate in sat/vB, rounded down to one decimal (tenths).
    pub fn fee_rate_tenths(&self) -> u64 {
        self.fee_sat.saturating_mul(10) / self.vsize.max(1)
    }

    /// Display the already computed fee rate without platform floating point.
    pub fn fee_rate(&self) -> String {
        let tenths = self.fee_rate_tenths();
        format!("{}.{:01}", tenths / 10, tenths % 10)
    }

    pub fn payments(&self) -> &[Payment] {
        &self.payments
    }

    pub fn change(&self) -> &[Change] {
        &self.change
    }

    pub fn warnings(&self) -> &[Warning] {
        &self.warnings
    }

    /// Input indices this wallet signs, ascending.
    pub fn signed_inputs(&self) -> Vec<u32> {
        self.owned.iter().map(|owned| owned.input).collect()
    }

    pub fn multisig_threshold(&self) -> Option<u32> {
        self.multisig_threshold
    }

    /// Number of inputs whose threshold is verified or will be met by this plan.
    pub fn threshold_met_after_signing(&self) -> u32 {
        self.threshold_met_after_signing
    }

    /// Whether every input amount in the transaction is cryptographically verified.
    pub fn fee_verified(&self) -> bool {
        self.fee_verified
    }

    /// Total satoshis sent to all non-change payment outputs.
    pub fn total_payment_sat(&self) -> u64 {
        self.payments
            .iter()
            .fold(0u64, |acc, payment| acc.saturating_add(payment.amount_sat))
    }

    /// Total non-change payment formatted as BTC with 8 decimals.
    pub fn total_payment_btc(&self) -> String {
        format_btc(self.total_payment_sat())
    }

    /// Total non-change payment formatted with thousands separators.
    pub fn total_payment_sat_formatted(&self) -> String {
        format_sats(self.total_payment_sat())
    }

    /// Verified total spend (`total_payment_sat + fee_sat`); `None` when fee is unverified.
    pub fn total_spend_sat(&self) -> Option<u64> {
        if self.fee_verified {
            self.total_payment_sat().checked_add(self.fee_sat)
        } else {
            None
        }
    }

    /// Verified total spend formatted as BTC with 8 decimals; `None` when fee is unverified.
    pub fn total_spend_btc(&self) -> Option<String> {
        self.total_spend_sat().map(format_btc)
    }

    /// Verified total spend formatted with thousands separators; `None` when fee is unverified.
    pub fn total_spend_sat_formatted(&self) -> Option<String> {
        self.total_spend_sat().map(format_sats)
    }

    /// Fee formatted with thousands separators.
    pub fn fee_sat_formatted(&self) -> String {
        format_sats(self.fee_sat)
    }

    /// Verified fee as a fixed-point percentage of total spend (for example `"0.06%"`).
    /// Returns `None` when the fee is unverified or total spend is zero.
    pub fn fee_percent(&self) -> Option<String> {
        let total_spend = self.total_spend_sat()?;
        if total_spend == 0 {
            return None;
        }
        let spend = u128::from(total_spend);
        let fee = u128::from(self.fee_sat);
        let hundredths = (fee.saturating_mul(10_000) + spend / 2) / spend;
        Some(format!("{}.{:02}%", hundredths / 100, hundredths % 100))
    }

    pub(crate) fn input_values_sat(&self) -> &[u64] {
        &self.input_values_sat
    }

    pub(crate) fn owned_inputs(&self) -> &[OwnedInput] {
        &self.owned
    }
}

/// Formats satoshis as BTC with 8 decimals, for example `0.00123456`.
pub fn format_btc(sat: u64) -> String {
    format!("{}.{:08}", sat / 100_000_000, sat % 100_000_000)
}

/// Formats satoshis with ASCII thousands separators, for example `5,000,000`.
pub fn format_sats(sat: u64) -> String {
    let digits = sat.to_string();
    let mut out = String::with_capacity(digits.len() + digits.len() / 3);
    for (index, ch) in digits.chars().enumerate() {
        if index > 0 && (digits.len() - index).is_multiple_of(3) {
            out.push(',');
        }
        out.push(ch);
    }
    out
}

/// Outcome of checking whether a PSBT belongs to a public wallet descriptor.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PsbtWalletMatch {
    NotMatched,
    OwnedSignable,
    OwnedNotSignable,
}

/// Matches a decoded PSBT against `wallet` strictly via independent descriptor
/// derivation; claims belonging to other accounts or networks are skipped.
pub(crate) fn match_wallet(
    psbt: &Psbt,
    wallet: &CurrentWallet,
) -> Result<PsbtWalletMatch, TransactionRejection> {
    let tx = &psbt.unsigned_tx;
    if tx.input.is_empty() {
        return Err(TransactionRejection::NoInputs);
    }
    if tx.output.is_empty() {
        return Err(TransactionRejection::NoOutputs);
    }
    let kind = wallet.account_type();
    if kind.is_multisig() && wallet.descriptor().is_none() {
        return Ok(PsbtWalletMatch::NotMatched);
    }

    let prevouts: Vec<TxOut> = (0..psbt.inputs.len())
        .map(|i| spent_output(psbt, i, count(i)?))
        .collect::<Result<_, _>>()?;
    let mut cache = SighashCache::new(tx);
    let mut found_owned = false;
    let mut found_signable = false;

    for (position, (input, spent)) in psbt.inputs.iter().zip(&prevouts).enumerate() {
        let index = count(position)?;
        let location = Location::Input(index);
        if kind.is_multisig() {
            let Ok(Some((chain, key_index, descriptor))) =
                multisig::claimed_policy(wallet, &input.bip32_derivation, location)
            else {
                continue;
            };
            if descriptor.script_pubkey() != spent.script_pubkey {
                continue;
            }
            found_owned = true;
            if input.final_script_sig.is_none() && input.final_script_witness.is_none() {
                let signable = (|| -> Result<bool, TransactionRejection> {
                    let (script, threshold) =
                        multisig::check_input(input, index, &descriptor, kind)?;
                    let sighash = if kind == AccountType::P2shMultisig {
                        cache
                            .legacy_signature_hash(
                                position,
                                &script,
                                EcdsaSighashType::All.to_u32(),
                            )
                            .ok()
                            .map(|hash| hash.to_byte_array())
                    } else {
                        cache
                            .p2wsh_signature_hash(
                                position,
                                &script,
                                spent.value,
                                EcdsaSighashType::All,
                            )
                            .ok()
                            .map(|hash| hash.to_byte_array())
                    }
                    .ok_or(TransactionRejection::Malformed("无法计算签名哈希".into()))?;
                    let local = wallet
                        .public_key(chain, key_index)
                        .map_err(|_| TransactionRejection::ForgedClaim(location))?;
                    let (already_signed, signatures) =
                        multisig::existing_signatures(input, index, &descriptor, sighash, local)?;
                    Ok(!already_signed && signatures < threshold)
                })()
                .unwrap_or(true);
                found_signable |= signable;
            }
        } else {
            let Ok(Some((chain, key_index))) = input_claim(input, wallet, location) else {
                continue;
            };
            if wallet_script(wallet, chain, key_index, location)
                .ok()
                .as_ref()
                != Some(&spent.script_pubkey)
            {
                continue;
            }
            found_owned = true;
            if input.final_script_sig.is_none() && input.final_script_witness.is_none() {
                found_signable = true;
            }
        }
    }

    Ok(if found_signable {
        PsbtWalletMatch::OwnedSignable
    } else if found_owned {
        PsbtWalletMatch::OwnedNotSignable
    } else {
        PsbtWalletMatch::NotMatched
    })
}

/// Checks `psbt` against the current wallet and returns what the user reviews.
pub(crate) fn review(
    psbt: &Psbt,
    wallet: &CurrentWallet,
    policy: ReviewPolicy,
) -> Result<TransactionReview, TransactionRejection> {
    let kind = wallet.account_type();
    let unverified = policy.allow_unverified_multisig
        && kind == AccountType::P2wsh
        && wallet.descriptor().is_none();
    let multisig_threshold = if kind.is_multisig() && !unverified {
        let (_, threshold, _) = wallet
            .descriptor()
            .and_then(crate::wallet::multisig::policy_parts)
            .ok_or(TransactionRejection::PolicyRequired)?;
        Some(count(threshold)?)
    } else {
        None
    };
    let tx = &psbt.unsigned_tx;
    if tx.input.is_empty() {
        return Err(TransactionRejection::NoInputs);
    }
    let input_count = count(tx.input.len())?;
    let output_count = count(tx.output.len())?;

    let mut cache = SighashCache::new(tx);
    let mut owned = Vec::new();
    let mut max_owned_index = None;
    let mut foreign = 0;
    let mut threshold_met_after_signing = 0;
    let mut input_sat = Amount::ZERO;
    let mut witness_wu = 0;
    let mut missing_prevtx = Vec::new();
    let prevouts: Vec<TxOut> = (0..psbt.inputs.len())
        .map(|i| spent_output(psbt, i, count(i)?))
        .collect::<Result<_, _>>()?;
    let input_values_sat: Vec<u64> = prevouts.iter().map(|out| out.value.to_sat()).collect();
    for (position, input) in psbt.inputs.iter().enumerate() {
        let index = count(position)?;
        if input.non_witness_utxo.is_none() {
            missing_prevtx.push(index);
        }
        let spent = spent_output(psbt, position, index)?;
        input_sat = add_amount(input_sat, spent.value)?;
        let location = Location::Input(index);
        if unverified {
            let Some((chain, key_index)) = claim(&input.bip32_derivation, wallet, location)? else {
                foreign += 1;
                witness_wu += estimated_satisfaction_wu(&spent.script_pubkey);
                continue;
            };
            let local = wallet
                .public_key(chain, key_index)
                .map_err(|_| TransactionRejection::ForgedClaim(location))?;
            let (script, threshold, keys) =
                multisig::unverified_script(input, index, &spent, local)?;
            let sighash = cache
                .p2wsh_signature_hash(position, script, spent.value, EcdsaSighashType::All)
                .map_err(|_| TransactionRejection::UnexpectedScript { input: index })?
                .to_byte_array();
            let (already_signed, signatures) =
                multisig::verify_signatures(input, index, &keys, sighash, local)?;
            if !already_signed && signatures < threshold {
                owned.push(OwnedInput {
                    input: index,
                    chain,
                    index: key_index,
                    sighash,
                    tap_sighash: None,
                });
            }
            witness_wu += estimated_satisfaction_wu(&spent.script_pubkey);
            max_owned_index =
                Some(max_owned_index.map_or(key_index, |max: u32| max.max(key_index)));
            continue;
        }
        if kind.is_multisig() {
            let Some((chain, key_index, descriptor)) =
                multisig::claimed_policy(wallet, &input.bip32_derivation, location)?
            else {
                foreign += 1;
                witness_wu += estimated_satisfaction_wu(&spent.script_pubkey);
                continue;
            };
            if descriptor.script_pubkey() != spent.script_pubkey {
                return Err(TransactionRejection::ForgedClaim(location));
            }
            let (script, threshold) = multisig::check_input(input, index, &descriptor, kind)?;
            let sighash = if kind == AccountType::P2shMultisig {
                cache
                    .legacy_signature_hash(position, &script, EcdsaSighashType::All.to_u32())
                    .ok()
                    .map(|hash| hash.to_byte_array())
            } else {
                cache
                    .p2wsh_signature_hash(position, &script, spent.value, EcdsaSighashType::All)
                    .ok()
                    .map(|hash| hash.to_byte_array())
            }
            .ok_or(TransactionRejection::Malformed("无法计算签名哈希".into()))?;
            let local = wallet
                .public_key(chain, key_index)
                .map_err(|_| TransactionRejection::ForgedClaim(location))?;
            let (already_signed, signatures) =
                multisig::existing_signatures(input, index, &descriptor, sighash, local)?;
            let sign = !already_signed && signatures < threshold;
            if sign {
                owned.push(OwnedInput {
                    input: index,
                    chain,
                    index: key_index,
                    sighash,
                    tap_sighash: None,
                });
            }
            threshold_met_after_signing += u32::from(signatures + usize::from(sign) >= threshold);
            witness_wu += descriptor
                .max_weight_to_satisfy()
                .map_err(|_| TransactionRejection::UnexpectedScript { input: index })?
                .to_wu();
            max_owned_index =
                Some(max_owned_index.map_or(key_index, |max: u32| max.max(key_index)));
            continue;
        }
        match input_claim(input, wallet, location)? {
            Some((chain, key_index)) => {
                max_owned_index =
                    Some(max_owned_index.map_or(key_index, |max: u32| max.max(key_index)));
                check_owned_input(input, index, wallet)?;
                if wallet_script(wallet, chain, key_index, location)? != spent.script_pubkey {
                    return Err(TransactionRejection::ForgedClaim(location));
                }
                let tap_sighash = if wallet.account_type() == AccountType::P2tr {
                    Some(
                        input
                            .sighash_type
                            .map(|s| s.taproot_hash_ty())
                            .transpose()
                            .map_err(|_| TransactionRejection::UnsupportedSighash { input: index })?
                            .unwrap_or(TapSighashType::Default),
                    )
                } else {
                    None
                };
                let sighash = match wallet.account_type() {
                    AccountType::P2pkh => cache
                        .legacy_signature_hash(
                            position,
                            &spent.script_pubkey,
                            EcdsaSighashType::All.to_u32(),
                        )
                        .ok()
                        .map(|h| h.to_byte_array()),
                    AccountType::P2shP2wpkh => p2wpkh_sighash(
                        &mut cache,
                        position,
                        input
                            .redeem_script
                            .as_ref()
                            .ok_or(TransactionRejection::UnexpectedScript { input: index })?,
                        spent.value,
                    ),
                    AccountType::P2wpkh => {
                        p2wpkh_sighash(&mut cache, position, &spent.script_pubkey, spent.value)
                    }
                    AccountType::P2tr => cache
                        .taproot_key_spend_signature_hash(
                            position,
                            &Prevouts::All(&prevouts),
                            tap_sighash
                                .ok_or(TransactionRejection::UnsupportedSighash { input: index })?,
                        )
                        .ok()
                        .map(|h| h.to_byte_array()),
                    _ => None,
                }
                .ok_or(TransactionRejection::Malformed("无法计算签名哈希".into()))?;
                owned.push(OwnedInput {
                    input: index,
                    chain,
                    index: key_index,
                    sighash,
                    tap_sighash,
                });
                witness_wu += estimated_satisfaction_wu(&spent.script_pubkey);
                if tap_sighash == Some(TapSighashType::All) {
                    witness_wu += 1;
                }
            }
            None => {
                foreign += 1;
                witness_wu += estimated_satisfaction_wu(&spent.script_pubkey);
            }
        }
    }

    if tx.output.is_empty() {
        return Err(TransactionRejection::NoOutputs);
    }
    let network = wallet.network();
    let mut output_sat = Amount::ZERO;
    let mut payments = Vec::new();
    let mut change = Vec::new();
    for (position, (txout, output)) in tx.output.iter().zip(&psbt.outputs).enumerate() {
        let index = count(position)?;
        if txout.value > Amount::MAX_MONEY {
            return Err(TransactionRejection::AmountOutOfRange);
        }
        output_sat = add_amount(output_sat, txout.value)?;
        let script = &txout.script_pubkey;
        let kind = OutputKind::of(script)
            .ok_or(TransactionRejection::UndisplayableOutput { output: index })?;
        if kind == OutputKind::OpReturn {
            if txout.value != Amount::ZERO {
                return Err(TransactionRejection::NonzeroOpReturn { output: index });
            }
            payments.push(Payment {
                output: index,
                destination: Destination::Data(script.as_bytes()[1..].to_vec()),
                kind,
                amount_sat: 0,
                own_receive_index: None,
                suspected_change: false,
            });
            continue;
        }
        let address = Address::from_script(script, network.to_bitcoin())
            .map_err(|_| TransactionRejection::UndisplayableOutput { output: index })?
            .to_string();
        let location = Location::Output(index);
        let proven = if unverified {
            None
        } else if wallet.account_type().is_multisig() {
            let policy = multisig::claimed_policy(wallet, &output.bip32_derivation, location)?;
            if let Some((chain, key_index, descriptor)) = policy {
                let (redeem, witness) = multisig::scripts(&descriptor, wallet.account_type())
                    .ok_or(TransactionRejection::ForgedClaim(location))?;
                if output
                    .redeem_script
                    .as_ref()
                    .is_some_and(|script| Some(script) != redeem.as_ref())
                    || output
                        .witness_script
                        .as_ref()
                        .is_some_and(|script| Some(script) != witness.as_ref())
                {
                    return Err(TransactionRejection::ForgedClaim(location));
                }
                Some((chain, key_index))
            } else {
                None
            }
        } else if wallet.account_type() == AccountType::P2tr {
            if output.tap_tree.is_some() {
                None
            } else {
                tap_claim(&output.tap_key_origins, wallet, location)?
            }
        } else {
            claim(&output.bip32_derivation, wallet, location)?
        };
        if let Some((chain, key_index)) = proven
            && wallet_script(wallet, chain, key_index, location)? != *script
        {
            return Err(TransactionRejection::ForgedClaim(location));
        }
        match proven {
            Some((Chain::Change, key_index)) => change.push(Change {
                output: index,
                index: key_index,
                address,
                amount_sat: txout.value.to_sat(),
            }),
            other => payments.push(Payment {
                output: index,
                destination: Destination::Address(address),
                kind,
                amount_sat: txout.value.to_sat(),
                own_receive_index: other.map(|(_, key_index)| key_index),
                suspected_change: unverified && multisig::suspected_change(wallet, output, script),
            }),
        }
    }

    let Some(max_owned_index) = max_owned_index else {
        return Err(TransactionRejection::NotOwned);
    };
    if owned.is_empty() {
        return Err(TransactionRejection::NoSignableInputs);
    }
    let taproot_committed = wallet.account_type() == AccountType::P2tr
        && owned.iter().all(|item| {
            matches!(
                item.tap_sighash,
                Some(TapSighashType::Default | TapSighashType::All)
            )
        });
    let unverified_amounts = !taproot_committed
        && match missing_prevtx.as_slice() {
            [] => false,
            [sole] => !(owned.len() == 1 && owned[0].input == *sole),
            _ => true,
        };
    if unverified_amounts && policy.require_non_witness_utxo {
        let input = missing_prevtx
            .iter()
            .copied()
            .find(|idx| !owned.iter().any(|item| item.input == *idx))
            .unwrap_or(missing_prevtx[0]);
        return Err(TransactionRejection::MissingFullPreviousTx { input });
    }
    let fee = input_sat
        .checked_sub(output_sat)
        .ok_or(TransactionRejection::NegativeFee)?
        .to_sat();
    let vsize = estimated_vsize(tx.weight().to_wu(), witness_wu, &prevouts);

    let mut warnings = Vec::new();
    if unverified_amounts {
        warnings.push(Warning::UnverifiedInputAmounts);
    }
    if foreign > 0 {
        warnings.push(Warning::ForeignInputs(foreign));
    }
    let non_change: u64 = payments.iter().map(|payment| payment.amount_sat).sum();
    if is_high_fee(fee, non_change) {
        warnings.push(Warning::HighFee);
    }
    if u128::from(fee) >= u128::from(vsize) * u128::from(HIGH_FEE_RATE_SAT_PER_VB) {
        warnings.push(Warning::HighFeeRate);
    }
    let horizon = max_owned_index.saturating_add(CHANGE_INDEX_LOOKAHEAD);
    warnings.extend(
        change
            .iter()
            .filter(|change| change.index > horizon)
            .map(|change| Warning::ChangeIndexFar {
                output: change.output,
                index: change.index,
            }),
    );

    Ok(TransactionReview {
        network,
        input_count,
        output_count,
        lock_time: tx.lock_time.to_consensus_u32(),
        input_sat: input_sat.to_sat(),
        fee_sat: fee,
        vsize,
        payments,
        change,
        warnings,
        owned,
        multisig_threshold,
        threshold_met_after_signing,
        fee_verified: !unverified_amounts,
        input_values_sat,
    })
}

fn count(value: usize) -> Result<u32, TransactionRejection> {
    u32::try_from(value).map_err(|_| TransactionRejection::TooLarge)
}

fn add_amount(total: Amount, value: Amount) -> Result<Amount, TransactionRejection> {
    total
        .checked_add(value)
        .filter(|sum| *sum <= Amount::MAX_MONEY)
        .ok_or(TransactionRejection::AmountOutOfRange)
}

/// The previous output an input spends. `witness_utxo` is preferred; a
/// `non_witness_utxo`, when present, must hash to the referenced txid and agree
/// with `witness_utxo`.
fn spent_output(psbt: &Psbt, position: usize, index: u32) -> Result<TxOut, TransactionRejection> {
    let input = &psbt.inputs[position];
    let outpoint = psbt.unsigned_tx.input[position].previous_output;
    let from_previous = match &input.non_witness_utxo {
        Some(previous) => {
            if previous.compute_txid() != outpoint.txid {
                return Err(TransactionRejection::UtxoMismatch { input: index });
            }
            let referenced = usize::try_from(outpoint.vout)
                .ok()
                .and_then(|vout| previous.output.get(vout))
                .ok_or(TransactionRejection::UtxoMismatch { input: index })?;
            Some(referenced.clone())
        }
        None => None,
    };
    let spent = match (&input.witness_utxo, from_previous) {
        (Some(witness), Some(previous)) if *witness != previous => {
            return Err(TransactionRejection::UtxoMismatch { input: index });
        }
        (Some(witness), _) => witness.clone(),
        (None, Some(previous)) => previous,
        (None, None) => return Err(TransactionRejection::MissingUtxo { input: index }),
    };
    if spent.value > Amount::MAX_MONEY {
        return Err(TransactionRejection::AmountOutOfRange);
    }
    Ok(spent)
}

/// Resolves BIP32 claims naming the current wallet's fingerprint. No claim means
/// "not ours"; a claim must sit exactly at `account/{0,1}/index` and name the key
/// the descriptor derives there.
fn claim(
    derivation: &std::collections::BTreeMap<PublicKey, bip32::KeySource>,
    wallet: &CurrentWallet,
    location: Location,
) -> Result<Option<(Chain, u32)>, TransactionRejection> {
    let fingerprint = bip32::Fingerprint::from(wallet.master_fingerprint());
    let mut ours = derivation
        .iter()
        .filter(|(_, (claimed, _))| *claimed == fingerprint);
    let Some((key, (_, path))) = ours.next() else {
        return Ok(None);
    };
    if ours.next().is_some() {
        return Err(TransactionRejection::DuplicateClaim(location));
    }
    let account: Vec<u32> = wallet
        .account_path()
        .children()
        .iter()
        .map(|child| child.to_u32())
        .collect();
    let claimed: Vec<u32> = path.into_iter().map(|child| u32::from(*child)).collect();
    let (chain, index) = match claimed.strip_prefix(account.as_slice()) {
        Some([0, index]) => (Chain::Receive, *index),
        Some([1, index]) => (Chain::Change, *index),
        _ => return Err(TransactionRejection::PathOutsideWallet(location)),
    };
    let expected = wallet
        .public_key(chain, index)
        .map_err(|_| TransactionRejection::PathOutsideWallet(location))?;
    if key.serialize() != expected {
        return Err(TransactionRejection::ForgedClaim(location));
    }
    Ok(Some((chain, index)))
}

fn tap_claim(
    origins: &std::collections::BTreeMap<
        bitcoin::secp256k1::XOnlyPublicKey,
        (Vec<bitcoin::taproot::TapLeafHash>, bip32::KeySource),
    >,
    wallet: &CurrentWallet,
    location: Location,
) -> Result<Option<(Chain, u32)>, TransactionRejection> {
    let mut mapped = std::collections::BTreeMap::new();
    for (key, (leaves, source)) in origins {
        if source.0 != bip32::Fingerprint::from(wallet.master_fingerprint()) {
            continue;
        }
        if !leaves.is_empty() {
            return Err(TransactionRejection::ForgedClaim(location));
        }
        // claim validates path and key before this hint can establish ownership.
        mapped.insert(
            key.public_key(bitcoin::secp256k1::Parity::Even),
            source.clone(),
        );
    }
    let mut normalized = std::collections::BTreeMap::new();
    for (key, source) in mapped {
        let path = source.1.as_ref();
        let full = if path.len() == 5 {
            let chain = match u32::from(path[3]) {
                0 => Chain::Receive,
                1 => Chain::Change,
                _ => return Err(TransactionRejection::PathOutsideWallet(location)),
            };
            let expected = wallet
                .public_key(chain, u32::from(path[4]))
                .map_err(|_| TransactionRejection::PathOutsideWallet(location))?;
            let full = PublicKey::from_slice(&expected)
                .map_err(|_| TransactionRejection::ForgedClaim(location))?;
            if full.x_only_public_key().0 != key.x_only_public_key().0 {
                return Err(TransactionRejection::ForgedClaim(location));
            }
            full
        } else {
            key
        };
        normalized.insert(full, source);
    }
    claim(&normalized, wallet, location)
}

fn input_claim(
    input: &Input,
    wallet: &CurrentWallet,
    location: Location,
) -> Result<Option<(Chain, u32)>, TransactionRejection> {
    if wallet.account_type() == AccountType::P2tr {
        tap_claim(&input.tap_key_origins, wallet, location)
    } else {
        claim(&input.bip32_derivation, wallet, location)
    }
}

fn wallet_script(
    wallet: &CurrentWallet,
    chain: Chain,
    index: u32,
    location: Location,
) -> Result<bitcoin::ScriptBuf, TransactionRejection> {
    wallet
        .address(chain, index)
        .map(|address| address.script_pubkey())
        .map_err(|_| TransactionRejection::PathOutsideWallet(location))
}

/// Fields a wallet-owned P2WPKH input must not carry.
fn check_owned_input(
    input: &Input,
    index: u32,
    wallet: &CurrentWallet,
) -> Result<(), TransactionRejection> {
    if input.final_script_sig.is_some() || input.final_script_witness.is_some() {
        return Err(TransactionRejection::AlreadyFinalized { input: index });
    }
    let unexpected = || TransactionRejection::UnexpectedScript { input: index };
    if input.witness_script.is_some() {
        return Err(unexpected());
    }
    if wallet.account_type() == AccountType::P2tr {
        if input.redeem_script.is_some()
            || input.tap_merkle_root.is_some()
            || !input.tap_scripts.is_empty()
            || !input.tap_script_sigs.is_empty()
            || !input.bip32_derivation.is_empty()
        {
            return Err(unexpected());
        }
        let Some((chain, key_index)) = input_claim(input, wallet, Location::Input(index))? else {
            return Err(unexpected());
        };
        let expected = PublicKey::from_slice(
            &wallet
                .public_key(chain, key_index)
                .map_err(|_| unexpected())?,
        )
        .map_err(|_| unexpected())?
        .x_only_public_key()
        .0;
        if input.tap_internal_key.is_some_and(|key| key != expected) {
            return Err(unexpected());
        }
        if input.sighash_type.is_some_and(|s| {
            s != PsbtSighashType::from(TapSighashType::Default)
                && s != PsbtSighashType::from(TapSighashType::All)
        }) {
            return Err(TransactionRejection::UnsupportedSighash { input: index });
        }
    } else {
        if input.tap_internal_key.is_some()
            || input.tap_merkle_root.is_some()
            || !input.tap_scripts.is_empty()
            || input.tap_key_sig.is_some()
            || !input.tap_script_sigs.is_empty()
        {
            return Err(unexpected());
        }
        if wallet.account_type() == AccountType::P2pkh && input.non_witness_utxo.is_none() {
            return Err(TransactionRejection::MissingUtxo { input: index });
        }
        if wallet.account_type() == AccountType::P2shP2wpkh {
            let Some((chain, key_index)) =
                claim(&input.bip32_derivation, wallet, Location::Input(index))?
            else {
                return Err(unexpected());
            };
            let key = bitcoin::CompressedPublicKey::from_slice(
                &wallet
                    .public_key(chain, key_index)
                    .map_err(|_| unexpected())?,
            )
            .map_err(|_| unexpected())?;
            let expected = bitcoin::ScriptBuf::new_p2wpkh(&key.wpubkey_hash());
            if input.redeem_script.as_ref() != Some(&expected) {
                return Err(unexpected());
            }
        } else if input.redeem_script.is_some() {
            return Err(unexpected());
        }
        if input
            .sighash_type
            .is_some_and(|s| s != PsbtSighashType::from(EcdsaSighashType::All))
        {
            return Err(TransactionRejection::UnsupportedSighash { input: index });
        }
    }
    Ok(())
}

/// Satisfaction weight of an input this wallet does not sign, by script type.
/// Unknown types count as zero, which can only raise the estimated fee rate.
fn estimated_satisfaction_wu(script: &Script) -> u64 {
    if script.is_p2wpkh() {
        P2WPKH_WITNESS_WU
    } else if script.is_p2tr() {
        P2TR_WITNESS_WU
    } else if script.is_p2pkh() {
        P2PKH_SCRIPT_SIG_WU
    } else if script.is_p2sh() {
        P2SH_P2WPKH_SCRIPT_SIG_WU + P2WPKH_WITNESS_WU
    } else {
        0
    }
}

/// Virtual size after signing: the unsigned weight plus each input's
/// satisfaction, plus the segwit marker and flag once any input has a witness.
fn estimated_vsize(base_wu: u64, satisfaction_wu: u64, prevouts: &[TxOut]) -> u64 {
    let witnessed = prevouts
        .iter()
        .any(|out| out.script_pubkey.is_witness_program() || out.script_pubkey.is_p2sh());
    let marker_and_empty = if witnessed {
        2 + prevouts
            .iter()
            .filter(|out| out.script_pubkey.is_p2pkh())
            .count() as u64
    } else {
        0
    };
    (base_wu + satisfaction_wu + marker_and_empty).div_ceil(4)
}

/// SeedSigner `has_high_fee`: strictly above the threshold, never when every output is change.
fn is_high_fee(fee: u64, non_change: u64) -> bool {
    non_change > 0 && u128::from(fee) * 100 > u128::from(non_change) * u128::from(HIGH_FEE_PERCENT)
}

#[cfg(test)]
mod tests {
    use serde_json::Value;

    use super::is_high_fee;

    #[test]
    fn high_fee_threshold_table() {
        let vectors: Value = serde_json::from_str(include_str!(
            "../../../../test-vectors/psbt/seedsigner.json"
        ))
        .expect("vector JSON");
        let cases = vectors["high_fee_threshold"]["cases"]
            .as_array()
            .expect("cases");
        assert_eq!(cases.len(), 6);
        for case in cases {
            let fee = case["fee_sat"].as_u64().expect("fee");
            let non_change = case["non_change_output_sat"].as_u64().expect("total");
            let expected = case["high_fee"].as_bool().expect("bool");
            assert_eq!(is_high_fee(fee, non_change), expected, "{}", case["id"]);
        }
    }
}
