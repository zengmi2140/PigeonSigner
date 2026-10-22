//! Transaction safety policy, current wallet and flow state machines.
//!
//! The core never holds private keys and knows backends only through
//! `oms-signer-api`.
#![forbid(unsafe_code)]

mod flow;
mod qr;
mod wallet;

pub use flow::{Flow, FlowError, FlowState, KeyRequest, Rejection, ReviewedTransaction};
pub use qr::{
    DecodedPayload, MultiPartFormat, PartProgress, QrCodec, QrCodecError, QrFrameSink, QrScanner,
};
pub use wallet::{
    Chain, CurrentWallet, Network, WalletError, bip84_account_path, read_master_fingerprint,
};
