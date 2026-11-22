use oms_core::{Chain, Network, WalletError};
use oms_signer_seed::{ImportError, SeedError};

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum AccountType {
    P2pkh,
    P2shP2wpkh,
    P2wpkh,
    P2tr,
    P2shMultisig,
    P2shP2wsh,
    P2wsh,
}
impl From<AccountType> for oms_core::AccountType {
    fn from(value: AccountType) -> Self {
        match value {
            AccountType::P2pkh => Self::P2pkh,
            AccountType::P2shP2wpkh => Self::P2shP2wpkh,
            AccountType::P2wpkh => Self::P2wpkh,
            AccountType::P2tr => Self::P2tr,
            AccountType::P2shMultisig => Self::P2shMultisig,
            AccountType::P2shP2wsh => Self::P2shP2wsh,
            AccountType::P2wsh => Self::P2wsh,
        }
    }
}
impl From<oms_core::AccountType> for AccountType {
    fn from(value: oms_core::AccountType) -> Self {
        match value {
            oms_core::AccountType::P2pkh => Self::P2pkh,
            oms_core::AccountType::P2shP2wpkh => Self::P2shP2wpkh,
            oms_core::AccountType::P2wpkh => Self::P2wpkh,
            oms_core::AccountType::P2tr => Self::P2tr,
            oms_core::AccountType::P2shMultisig => Self::P2shMultisig,
            oms_core::AccountType::P2shP2wsh => Self::P2shP2wsh,
            oms_core::AccountType::P2wsh => Self::P2wsh,
        }
    }
}
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum CardModel {
    SatochipV0_12,
    SatochipV0_16,
    Keycard4,
}

/// Rules a shell needs before the first tap of a session. The card's own
/// capabilities still decide what it accepts after that tap.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct CardModelInfo {
    pub pin_min_length: u8,
    pub pin_max_length: u8,
    /// Account types offered before the tap, in display order; the upper bound
    /// of what the card reports once it is authorized.
    pub account_types: Vec<AccountType>,
    /// True when the first tap must send the PIN before a card identity can be
    /// locked, so the first-PIN risk notice has to precede it.
    pub pin_before_identity: bool,
}

#[uniffi::export]
pub fn card_model_info(model: CardModel) -> CardModelInfo {
    crate::card_family::model_info(model)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum CardRandomAvailability {
    Collected,
    Disabled,
    Blocked,
    Unavailable,
    Failed,
    NotApplicable,
}

impl From<oms_signer_satochip::CardRandomAvailability> for CardRandomAvailability {
    fn from(value: oms_signer_satochip::CardRandomAvailability) -> Self {
        use oms_signer_satochip::CardRandomAvailability as Backend;
        match value {
            Backend::Collected => Self::Collected,
            Backend::Disabled => Self::Disabled,
            Backend::Blocked => Self::Blocked,
            Backend::Unavailable => Self::Unavailable,
            Backend::Failed => Self::Failed,
            Backend::NotApplicable => Self::NotApplicable,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum AppNetwork {
    Bitcoin,
    Signet,
}
impl From<AppNetwork> for Network {
    fn from(value: AppNetwork) -> Self {
        match value {
            AppNetwork::Bitcoin => Self::Bitcoin,
            AppNetwork::Signet => Self::Signet,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum AddressChain {
    Receive,
    Change,
}
impl From<Chain> for AddressChain {
    fn from(value: Chain) -> Self {
        match value {
            Chain::Receive => Self::Receive,
            Chain::Change => Self::Change,
        }
    }
}
impl From<AddressChain> for Chain {
    fn from(value: AddressChain) -> Self {
        match value {
            AddressChain::Receive => Self::Receive,
            AddressChain::Change => Self::Change,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ImportStep {
    Words,
    Passphrase,
    Fingerprint,
    Ended,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct WalletSnapshot {
    pub account_type: AccountType,
    pub account_types: Vec<AccountType>,
    pub fingerprint: Vec<u8>,
    pub network: AppNetwork,
    pub account: u32,
    pub path: String,
    pub descriptor: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct MultisigPreview {
    pub session_id: u64,
    pub revision: u64,
    pub descriptor: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct AccountExportView {
    pub account_type: AccountType,
    pub purpose: u32,
    pub depth: u8,
    pub origin: String,
    pub xpub: String,
    pub fingerprint: Vec<u8>,
    pub parent_fingerprint: Vec<u8>,
    pub public_key: Vec<u8>,
    pub chain_code: Vec<u8>,
    pub coin_type: u32,
    pub account: u32,
    pub text: String,
}
impl From<oms_core::AccountExport> for AccountExportView {
    fn from(data: oms_core::AccountExport) -> Self {
        Self {
            account_type: data.account_type.into(),
            purpose: data.account_type.purpose(),
            depth: data.depth,
            origin: data.origin,
            xpub: data.xpub,
            fingerprint: data.fingerprint.to_vec(),
            parent_fingerprint: data.parent_fingerprint.to_vec(),
            public_key: data.public_key.to_vec(),
            chain_code: data.chain_code.to_vec(),
            coin_type: data.coin_type,
            account: data.account,
            text: data.text,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct AddressResult {
    pub matches: bool,
    pub expected: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct AddressMatch {
    pub chain: AddressChain,
    pub index: u32,
    pub path: String,
    pub address: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Error)]
pub enum SessionError {
    InvalidState,
    Busy,
    InvalidWordCount,
    WordOutOfRange,
    TooManyWords,
    InvalidPosition,
    InvalidChecksum,
    InvalidPassphrase,
    InvalidFrame,
    MultipleCodes,
    NotSeedQr,
    DecoderFailure,
    FingerprintMismatch,
    WalletAccountMismatch,
    InvalidAccount,
    InvalidAddress,
    InvalidCardIdentity,
    InvalidPin,
    PinMismatch,
    CardAuthorizationRequired,
    CardAuthorizationFailed,
    SessionEnded,
    ReviewRejected { code: String, reason: String },
    Internal,
    CardAppletUnavailable,
    CardUninitialized,
    CardAlreadyInitialized,
    CardWrongPin { remaining: u8 },
    CardUnsupportedVersion,
    CardVersionMismatch,
    CardNfcDisabled,
    CardTwoFactorEnabled,
    CardPinRejected,
    CardPinBlocked,
    CardWrongPuk { remaining: u8 },
    CardPukBlocked,
    CardPinNotBlocked,
    CardSamePin,
    CardPinMatchesDuressDefault,
    CardInvalidPuk,
    CardFirstUseRiskNotConfirmed,
    CardPinChangeOutcomeUnknown,
    CardChannelFailed,
    CardSecurityFailure,
    CardWalletMismatch,
}
impl std::fmt::Display for SessionError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}
impl std::error::Error for SessionError {}

impl From<ImportError> for SessionError {
    fn from(error: ImportError) -> Self {
        match error {
            ImportError::InvalidState => Self::InvalidState,
            ImportError::FingerprintMismatch => Self::FingerprintMismatch,
            ImportError::Backend(_) => Self::Internal,
            ImportError::Seed(error) => match error {
                SeedError::InvalidWordCount => Self::InvalidWordCount,
                SeedError::TooManyWords => Self::TooManyWords,
                SeedError::WordIndexOutOfRange => Self::WordOutOfRange,
                SeedError::InvalidPosition => Self::InvalidPosition,
                SeedError::InvalidChecksum => Self::InvalidChecksum,
                SeedError::PassphraseNotUtf8 => Self::InvalidPassphrase,
                SeedError::InvalidFrame => Self::InvalidFrame,
                SeedError::MultipleCodes => Self::MultipleCodes,
                SeedError::NotASeedQr => Self::NotSeedQr,
                SeedError::DecoderFailure => Self::DecoderFailure,
                SeedError::Internal => Self::Internal,
            },
        }
    }
}
impl From<WalletError> for SessionError {
    fn from(error: WalletError) -> Self {
        match error {
            WalletError::FingerprintMismatch => Self::FingerprintMismatch,
            WalletError::AccountOutOfRange | WalletError::IndexOutOfRange => Self::InvalidAccount,
            WalletError::InvalidAddress => Self::InvalidAddress,
            _ => Self::Internal,
        }
    }
}
