//! Card initialization mnemonic generation and backup entry (docs/zh-CN/protocols/card-interface.md provisioning and entropy).
//!
//! Software signing lives strictly in `oms-signer-seed-testing` for tests and desktop `oms-cli`.
#![forbid(unsafe_code)]

mod entropy;
mod generation;
mod import;
mod secret;
mod worker;

pub use generation::{ExpectedInitializationAccount, GenerationError};
pub use import::{ImportError, ImportStage};
pub use secret::{
    CardInitializationMaterial, ExternalEntropy, GeneratedMnemonic, Passphrase, SeedImport,
    WordIndices,
};

/// Why a mnemonic or passphrase could not be accepted. Messages never contain secret material.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum SeedError {
    #[error("only 12 or 24 words are supported")]
    InvalidWordCount,
    #[error("more than 24 words")]
    TooManyWords,
    #[error("word index must be below 2048")]
    WordIndexOutOfRange,
    #[error("no word has been entered at this position")]
    InvalidPosition,
    #[error("BIP39 checksum does not match")]
    InvalidChecksum,
    #[error("passphrase is not valid UTF-8")]
    PassphraseNotUtf8,
    #[error("internal seed error")]
    Internal,
}

#[cfg(test)]
mod generation_tests;
