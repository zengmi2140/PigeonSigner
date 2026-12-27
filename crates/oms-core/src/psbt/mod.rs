//! PSBT v0 decoding, signature hashes and serialization (docs/zh-CN/04-interfaces.md PSBT verification and docs/zh-CN/protocols/qr-codes.md).
//!
//! PSBTs arrive as bytes, either binary or base64 text; the core never touches
//! files. Everything decoded here is untrusted until the review rules accept it.

use std::fmt;

use bitcoin::base64::Engine;
use bitcoin::base64::engine::general_purpose::STANDARD as BASE64;
use bitcoin::hashes::Hash as _;
use bitcoin::psbt::{Error as PsbtError, Psbt, raw};
use bitcoin::sighash::{EcdsaSighashType, SighashCache};
use bitcoin::{Amount, Script, Transaction};

pub(crate) mod review;
#[cfg(test)]
mod tests;

pub(crate) use review::OwnedInput;
pub use review::{
    Change, Destination, OutputKind, Payment, PsbtWalletMatch, TransactionReview, Warning,
    format_btc, format_sats,
};

use crate::wallet::{CurrentWallet, Network};

/// Policy flags governing transaction review.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct ReviewPolicy {
    pub allow_unverified_multisig: bool,
    pub require_non_witness_utxo: bool,
}

/// Decodes and structurally validates a PSBT v0 without binding to a specific wallet.
pub fn decode_psbt_bytes(data: &[u8]) -> Result<(), TransactionRejection> {
    let psbt = decode(data)?;
    if psbt.unsigned_tx.input.is_empty() {
        return Err(TransactionRejection::NoInputs);
    }
    if psbt.unsigned_tx.output.is_empty() {
        return Err(TransactionRejection::NoOutputs);
    }
    Ok(())
}

fn path_network_hint(path: &bitcoin::bip32::DerivationPath) -> Option<Network> {
    let slice = path.as_ref();
    if slice.len() >= 2
        && matches!(
            slice[0],
            bitcoin::bip32::ChildNumber::Hardened {
                index: 44 | 48 | 49 | 84 | 86
            }
        )
    {
        return match slice[1] {
            bitcoin::bip32::ChildNumber::Hardened { index: 0 } => Some(Network::Bitcoin),
            bitcoin::bip32::ChildNumber::Hardened { index: 1 } => Some(Network::Signet),
            _ => None,
        };
    }
    None
}

/// Best-effort network classification from explicit PSBT global xpub or BIP32
/// derivation metadata, used solely to provide cross-network UX hints.
pub fn detect_psbt_network_hint(data: &[u8]) -> Option<Network> {
    let psbt = decode(data).ok()?;
    let (mut saw_main, mut saw_test) = (false, false);
    let mut record = |network: Option<Network>| match network {
        Some(Network::Bitcoin) => saw_main = true,
        Some(Network::Signet) => saw_test = true,
        _ => {}
    };
    for xkey in psbt.xpub.keys() {
        record(match xkey.network {
            bitcoin::NetworkKind::Main => Some(Network::Bitcoin),
            bitcoin::NetworkKind::Test => Some(Network::Signet),
        });
    }
    for input in &psbt.inputs {
        for (_, path) in input.bip32_derivation.values() {
            record(path_network_hint(path));
        }
        for (_, (_, path)) in input.tap_key_origins.values() {
            record(path_network_hint(path));
        }
    }
    for output in &psbt.outputs {
        for (_, path) in output.bip32_derivation.values() {
            record(path_network_hint(path));
        }
        for (_, (_, path)) in output.tap_key_origins.values() {
            record(path_network_hint(path));
        }
    }
    match (saw_main, saw_test) {
        (true, false) => Some(Network::Bitcoin),
        (false, true) => Some(Network::Signet),
        _ => None,
    }
}

/// Checks whether a PSBT v0 has any input proven by `wallet`'s descriptor.
pub fn match_psbt_wallet(
    wallet: &CurrentWallet,
    data: &[u8],
) -> Result<PsbtWalletMatch, TransactionRejection> {
    review::match_wallet(&decode(data)?, wallet)
}

/// Decodes `data` and checks it against `wallet` (docs/04 section 3.1).
pub fn review_psbt(
    wallet: &CurrentWallet,
    data: &[u8],
) -> Result<TransactionReview, TransactionRejection> {
    review_psbt_with_policy(wallet, data, ReviewPolicy::default())
}

/// Decodes `data` and checks it against `wallet` under `policy`.
pub fn review_psbt_with_policy(
    wallet: &CurrentWallet,
    data: &[u8],
    policy: ReviewPolicy,
) -> Result<TransactionReview, TransactionRejection> {
    review::review(&decode(data)?, wallet, policy)
}
/// Largest binary PSBT accepted. Previous transactions of many inputs can be
/// large, but a phone-sized review has to stop somewhere.
pub(crate) const MAX_PSBT_BYTES: usize = 4 * 1024 * 1024;
/// Largest number of inputs or outputs accepted.
pub(crate) const MAX_ENTRIES: usize = 1000;

const MAGIC: &[u8] = b"psbt\xff";

/// PSBTv2 (BIP370) key types that must not appear in a v0 PSBT.
const V2_GLOBAL_TYPES: [u8; 5] = [0x02, 0x03, 0x04, 0x05, 0x06];
const V2_INPUT_TYPES: [u8; 5] = [0x0e, 0x0f, 0x10, 0x11, 0x12];
const V2_OUTPUT_TYPES: [u8; 2] = [0x03, 0x04];

/// Where in the transaction a problem was found. Indices are 0-based; messages count from 1.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Location {
    Input(u32),
    Output(u32),
}

impl fmt::Display for Location {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Input(index) => write!(f, "第 {} 个输入", u64::from(*index) + 1),
            Self::Output(index) => write!(f, "第 {} 个输出", u64::from(*index) + 1),
        }
    }
}

/// Why a PSBT was refused before review. Messages are shown to the user verbatim
/// (docs/04 section 3.2).
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum TransactionRejection {
    #[error("无法解析 PSBT：{0}")]
    Malformed(String),
    #[error("只支持 PSBT v0")]
    UnsupportedVersion,
    #[error("PSBT v0 中出现了 v2 专用字段")]
    V2FieldInV0,
    #[error("PSBT 超出大小或输入、输出数量上限")]
    TooLarge,
    #[error("交易没有输入")]
    NoInputs,
    #[error("交易没有输出")]
    NoOutputs,
    #[error("{}缺少前序输出信息，无法核对金额", Location::Input(*.input))]
    MissingUtxo { input: u32 },
    #[error("{}缺少完整前序交易，严格手续费核验模式下无法验证多输入隔离见证交易金额", Location::Input(*.input))]
    MissingFullPreviousTx { input: u32 },
    #[error("{}的前序交易与引用的输出不一致", Location::Input(*.input))]
    UtxoMismatch { input: u32 },
    #[error("同一交易在本会话中前后声明的输入金额不一致，疑似篡改，已拒绝签名")]
    ConflictingUtxoAmounts,
    #[error(
        "本会话已签署过同一笔未核验输入金额的交易，禁止重复签名以防手续费欺骗；如确需重新操作，请结束并重开会话"
    )]
    RepeatedUnverifiedTx,
    #[error("金额超出比特币总量上限")]
    AmountOutOfRange,
    #[error("输出总额大于输入总额")]
    NegativeFee,
    #[error("{}要求的签名类型不受支持（ECDSA 仅 ALL，Taproot 仅 DEFAULT/ALL）", Location::Input(*.input))]
    UnsupportedSighash { input: u32 },
    #[error("{0}声称属于当前钱包，但派生路径不在当前钱包账户的收款链或找零链上")]
    PathOutsideWallet(Location),
    #[error("{0}声称属于当前钱包，但与当前钱包描述符派生的结果不一致")]
    ForgedClaim(Location),
    #[error("{0}为当前钱包声明了多个派生路径")]
    DuplicateClaim(Location),
    #[error("{}带有当前账户类型不应有的脚本", Location::Input(*.input))]
    UnexpectedScript { input: u32 },
    #[error("{}已经最终化", Location::Input(*.input))]
    AlreadyFinalized { input: u32 },
    #[error("{}向 OP_RETURN 发送了金额", Location::Output(*.output))]
    NonzeroOpReturn { output: u32 },
    #[error("{}的锁定脚本无法以地址展示", Location::Output(*.output))]
    UndisplayableOutput { output: u32 },
    #[error("请先确认多签钱包配置")]
    PolicyRequired,
    #[error("本机没有需要新增的部分签名")]
    NoSignableInputs,
    #[error("{}含有无效或不属于当前策略的部分签名", Location::Input(*.input))]
    InvalidPartialSignature { input: u32 },
    #[error("这笔交易不属于当前钱包")]
    NotOwned,
}

impl TransactionRejection {
    /// Stable identifier, used by test vectors (`test-vectors/psbt/README.md`).
    pub fn code(&self) -> &'static str {
        match self {
            Self::Malformed(_) => "malformed",
            Self::UnsupportedVersion => "unsupported_version",
            Self::V2FieldInV0 => "v2_field_in_v0",
            Self::TooLarge => "too_large",
            Self::NoInputs => "no_inputs",
            Self::NoOutputs => "no_outputs",
            Self::MissingUtxo { .. } => "missing_utxo",
            Self::MissingFullPreviousTx { .. } => "missing_full_prevtx",
            Self::UtxoMismatch { .. } => "utxo_mismatch",
            Self::ConflictingUtxoAmounts => "conflicting_utxo_amounts",
            Self::RepeatedUnverifiedTx => "repeated_unverified_tx",
            Self::AmountOutOfRange => "amount_out_of_range",
            Self::NegativeFee => "negative_fee",
            Self::UnsupportedSighash { .. } => "unsupported_sighash",
            Self::PathOutsideWallet(_) => "path_outside_wallet",
            Self::ForgedClaim(_) => "forged_claim",
            Self::DuplicateClaim(_) => "duplicate_claim",
            Self::UnexpectedScript { .. } => "unexpected_script",
            Self::AlreadyFinalized { .. } => "already_finalized",
            Self::NonzeroOpReturn { .. } => "nonzero_op_return",
            Self::UndisplayableOutput { .. } => "undisplayable_output",
            Self::PolicyRequired => "policy_required",
            Self::NoSignableInputs => "no_signable_inputs",
            Self::InvalidPartialSignature { .. } => "invalid_partial_signature",
            Self::NotOwned => "not_owned",
        }
    }

    /// The input or output the rejection refers to, if any.
    pub fn location(&self) -> Option<Location> {
        match self {
            Self::MissingUtxo { input }
            | Self::MissingFullPreviousTx { input }
            | Self::UtxoMismatch { input }
            | Self::UnsupportedSighash { input }
            | Self::UnexpectedScript { input }
            | Self::InvalidPartialSignature { input }
            | Self::AlreadyFinalized { input } => Some(Location::Input(*input)),
            Self::NonzeroOpReturn { output } | Self::UndisplayableOutput { output } => {
                Some(Location::Output(*output))
            }
            Self::PathOutsideWallet(location)
            | Self::ForgedClaim(location)
            | Self::DuplicateClaim(location) => Some(*location),
            _ => None,
        }
    }
}

/// Decodes a binary or base64 PSBT v0 and applies the structural limits.
pub(crate) fn decode(data: &[u8]) -> Result<Psbt, TransactionRejection> {
    let text_limit = MAX_PSBT_BYTES / 3 * 4 + 1024;
    if data.len() > text_limit {
        return Err(TransactionRejection::TooLarge);
    }
    let decoded;
    let bytes = if data.starts_with(MAGIC) {
        data
    } else {
        decoded = BASE64.decode(data.trim_ascii()).map_err(|_| {
            TransactionRejection::Malformed("既不是二进制 PSBT 也不是 base64".into())
        })?;
        decoded.as_slice()
    };
    if bytes.len() > MAX_PSBT_BYTES {
        return Err(TransactionRejection::TooLarge);
    }
    let mut reader = bytes;
    let psbt = Psbt::deserialize_from_reader(&mut reader).map_err(|error| match error {
        PsbtError::Version(_) => TransactionRejection::UnsupportedVersion,
        other => TransactionRejection::Malformed(other.to_string()),
    })?;
    if !reader.is_empty() {
        return Err(TransactionRejection::Malformed(
            "PSBT 结尾有多余数据".into(),
        ));
    }
    reject_v2_fields(&psbt)?;
    if psbt.inputs.len() > MAX_ENTRIES || psbt.outputs.len() > MAX_ENTRIES {
        return Err(TransactionRejection::TooLarge);
    }
    Ok(psbt)
}

/// A v0 PSBT carrying BIP370 fields can show one transaction and sign another,
/// so they are refused rather than ignored. Keys with key data are ordinary
/// unknown keys (BIP174 test vectors use such keys).
fn reject_v2_fields(psbt: &Psbt) -> Result<(), TransactionRejection> {
    let is_v2 =
        |key: &raw::Key, types: &[u8]| key.key.is_empty() && types.contains(&key.type_value);
    let global = psbt.unknown.keys().any(|key| is_v2(key, &V2_GLOBAL_TYPES));
    let inputs = psbt
        .inputs
        .iter()
        .any(|input| input.unknown.keys().any(|key| is_v2(key, &V2_INPUT_TYPES)));
    let outputs = psbt.outputs.iter().any(|output| {
        output
            .unknown
            .keys()
            .any(|key| is_v2(key, &V2_OUTPUT_TYPES))
    });
    if global || inputs || outputs {
        return Err(TransactionRejection::V2FieldInV0);
    }
    Ok(())
}

/// Binary serialization (BIP174).
pub(crate) fn encode(psbt: &Psbt) -> Vec<u8> {
    psbt.serialize()
}

/// Base64 text serialization, as written to `.psbt` text files and QR payloads.
pub fn to_base64(psbt: &[u8]) -> String {
    BASE64.encode(psbt)
}

/// A PSBT carrying only the unsigned transaction and the given signatures,
/// like SeedSigner's `PSBTParser.trim`: the desktop wallet already holds every
/// other field and combines this file with its own copy. Signatures are DER
/// (already low-S); each is written as DER + SIGHASH_ALL under its key.
#[cfg(test)]
pub(crate) fn signatures_only<'a>(
    unsigned: &Transaction,
    signatures: impl IntoIterator<Item = (u32, [u8; 33], &'a [u8])>,
) -> Option<Vec<u8>> {
    let mut psbt = Psbt::from_unsigned_tx(unsigned.clone()).ok()?;
    for (input, key, der) in signatures {
        let slot = psbt.inputs.get_mut(usize::try_from(input).ok()?)?;
        let key = bitcoin::PublicKey::from_slice(&key).ok()?;
        let signature = bitcoin::ecdsa::Signature {
            signature: bitcoin::secp256k1::ecdsa::Signature::from_der(der).ok()?,
            sighash_type: EcdsaSighashType::All,
        };
        slot.partial_sigs.insert(key, signature);
    }
    Some(encode(&psbt))
}

/// BIP143 SIGHASH_ALL digest for a P2WPKH input.
pub(crate) fn p2wpkh_sighash(
    cache: &mut SighashCache<&Transaction>,
    input: usize,
    script_pubkey: &Script,
    value: Amount,
) -> Option<[u8; 32]> {
    cache
        .p2wpkh_signature_hash(input, script_pubkey, value, EcdsaSighashType::All)
        .ok()
        .map(|hash| hash.to_byte_array())
}
