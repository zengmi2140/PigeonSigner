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
    Change, Destination, Location, OutputKind, Payment, ReviewPolicy, TransactionRejection,
    TransactionReview, Warning, format_btc, review_psbt, review_psbt_with_policy, to_base64,
};
pub use qr::{
    DecodedPayload, MultiPartFormat, PartProgress, PolicyScanEvent, PolicyScanner, PsbtScanner,
    QrCodec, QrCodecError, QrFrameSink, QrLimits, QrScanner, ScanError, ScanEvent,
};
pub use wallet::multisig::{ImportedMultisig, PolicyCosigner, inspect_multisig};
pub use wallet::{
    ADDRESS_LOOKUP_LIMIT, AccountExport, AccountType, AddressCheck, AddressLookup, Chain,
    CurrentWallet, Network, WalletError, account_path, bip84_account_path, read_master_fingerprint,
};
