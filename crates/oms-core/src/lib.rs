//! Transaction safety policy, current wallet and flow state machines.
//!
//! The core never holds private keys and knows backends only through
//! `oms-signer-api`.
#![forbid(unsafe_code)]

mod flow;
mod psbt;

mod qr;
mod wallet;

pub use flow::{
    Flow, FlowError, FlowState, Rejection, ReviewedTransaction, SessionTxGuard, VerifiedProgress,
    VerifiedProgressObserver,
};
pub use psbt::{
    Change, Destination, Location, OutputKind, Payment, PsbtWalletMatch, ReviewPolicy,
    TransactionRejection, TransactionReview, Warning, decode_psbt_bytes, detect_psbt_network_hint,
    format_btc, format_sats, match_psbt_wallet, review_psbt, review_psbt_with_policy, to_base64,
};
pub use qr::{
    DecodedPayload, MultiPartFormat, PartProgress, PolicyScanEvent, PolicyScanner, PsbtScanner,
    QrCodec, QrCodecError, QrFrameSink, QrLimits, QrScanner, ScanError, ScanEvent,
    UniversalScanEvent, UniversalScanner,
};
pub use wallet::multisig::{
    ImportedMultisig, PolicyCosigner, inspect_multisig, inspect_multisig_any_network,
};
pub use wallet::{
    ADDRESS_LOOKUP_LIMIT, AccountExport, AccountType, AddressCheck, AddressLookup, Chain,
    CurrentWallet, Network, WalletError, account_path, bip84_account_path, detect_address_network,
    detect_qr_text_network_hint, normalize_scanned_address, read_master_fingerprint,
};
