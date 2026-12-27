//! The current wallet: trust root for ownership, change and address checks (docs/04 section 3.3).
//!
//! The local account comes from the backend. A multisig wallet additionally
//! needs a separately confirmed public policy.

pub(crate) mod crypto_output;
pub(crate) mod multisig;

use std::fmt;
use std::str::FromStr;

use bitcoin::bip32::{ChainCode, ChildNumber as Bip32Child, Fingerprint, Xpub};
use bitcoin::secp256k1::{PublicKey, Secp256k1};
use bitcoin::{Address, NetworkKind};
use miniscript::ForEachKey;
use miniscript::descriptor::{Descriptor, DescriptorPublicKey};
use oms_signer_api::{AccountInfo, ChildNumber, DerivationPath, ScriptType, Signer, SignerError};

/// Supported single-signature account policies. Network and account complete the identity.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default)]
pub enum AccountType {
    P2pkh,
    P2shP2wpkh,
    #[default]
    P2wpkh,
    P2tr,
    P2shMultisig,
    P2shP2wsh,
    P2wsh,
}
impl AccountType {
    pub fn is_multisig(self) -> bool {
        matches!(self, Self::P2shMultisig | Self::P2shP2wsh | Self::P2wsh)
    }

    pub fn purpose(self) -> u32 {
        match self {
            Self::P2pkh => 44,
            Self::P2shP2wpkh => 49,
            Self::P2wpkh => 84,
            Self::P2tr => 86,
            Self::P2shMultisig => 45,
            Self::P2shP2wsh | Self::P2wsh => 48,
        }
    }
    pub fn script_type(self) -> ScriptType {
        match self {
            Self::P2pkh => ScriptType::P2pkh,
            Self::P2shP2wpkh => ScriptType::P2shP2wpkh,
            Self::P2wpkh => ScriptType::P2wpkh,
            Self::P2tr => ScriptType::P2tr,
            // Multisig uses the same backend capability for raw ECDSA digests.
            Self::P2shMultisig | Self::P2shP2wsh | Self::P2wsh => ScriptType::P2wpkh,
        }
    }
}
pub fn account_path(
    kind: AccountType,
    network: Network,
    account: u32,
) -> Result<DerivationPath, WalletError> {
    let hardened = |index| ChildNumber::hardened(index).map_err(|_| WalletError::AccountOutOfRange);
    let mut path = vec![hardened(kind.purpose())?];
    if kind == AccountType::P2shMultisig {
        if account != 0 {
            return Err(WalletError::AccountOutOfRange);
        }
    } else {
        path.extend([hardened(network.coin_type())?, hardened(account)?]);
        match kind {
            AccountType::P2shP2wsh => path.push(hardened(1)?),
            AccountType::P2wsh => path.push(hardened(2)?),
            _ => {}
        }
    }
    DerivationPath::new(path).map_err(|_| WalletError::AccountOutOfRange)
}

/// Networks a wallet can be on. The app offers `Bitcoin` and `Signet`;
/// `Regtest` exists only for `oms-cli` and tests (docs/zh-CN/protocols/qr-codes.md external formats).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Network {
    Bitcoin,
    Signet,
    Regtest,
}

impl Network {
    /// BIP44 coin type: 0 for mainnet, 1 for every test network.
    pub fn coin_type(self) -> u32 {
        match self {
            Self::Bitcoin => 0,
            Self::Signet | Self::Regtest => 1,
        }
    }

    pub fn to_bitcoin(self) -> bitcoin::Network {
        match self {
            Self::Bitcoin => bitcoin::Network::Bitcoin,
            Self::Signet => bitcoin::Network::Signet,
            Self::Regtest => bitcoin::Network::Regtest,
        }
    }

    fn kind(self) -> NetworkKind {
        NetworkKind::from(self.to_bitcoin())
    }
}

/// Receive (`/0/*`) or change (`/1/*`) chain of the account descriptor.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Chain {
    Receive,
    Change,
}

impl Chain {
    fn index(self) -> u32 {
        match self {
            Self::Receive => 0,
            Self::Change => 1,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum WalletError {
    #[error("backend error: {0}")]
    Backend(#[from] SignerError),
    #[error("backend master fingerprint differs from the confirmed fingerprint")]
    FingerprintMismatch,
    #[error("backend account differs from the current wallet")]
    BackendAccountMismatch,
    #[error("backend returned account data for a different path")]
    AccountPathMismatch,
    #[error("backend returned an invalid public key")]
    InvalidPublicKey,
    #[error("invalid public wallet account")]
    InvalidPublicAccount,
    #[error("account number must be below 2^31")]
    AccountOutOfRange,
    #[error("address index must be below 2^31")]
    IndexOutOfRange,
    #[error("text is not a Bitcoin address")]
    InvalidAddress,
    #[error("confirm the multisig wallet configuration first")]
    PolicyRequired,
    #[error("invalid or unsupported multisig wallet configuration")]
    InvalidPolicy,
    #[error("multisig policy does not contain exactly one matching local account")]
    LocalAccountMissing,
    #[error("descriptor could not be built: {0}")]
    Descriptor(String),
}

/// Master fingerprint shown to the user for confirmation before a wallet is built.
pub fn read_master_fingerprint(signer: &dyn Signer) -> Result<[u8; 4], WalletError> {
    let root = DerivationPath::new(Vec::new()).map_err(|_| SignerError::InvalidPath)?;
    let account = read_account(signer, &root)?;
    Ok(account.master_fingerprint)
}

/// Returns `m/84h/<coin>h/<account>h`.
pub fn bip84_account_path(network: Network, account: u32) -> Result<DerivationPath, WalletError> {
    let hardened = |index| ChildNumber::hardened(index).map_err(|_| WalletError::AccountOutOfRange);
    DerivationPath::new(vec![
        hardened(84)?,
        hardened(network.coin_type())?,
        hardened(account)?,
    ])
    .map_err(|_| WalletError::AccountOutOfRange)
}

fn read_account(signer: &dyn Signer, path: &DerivationPath) -> Result<AccountInfo, WalletError> {
    let account = signer.get_account(path)?;
    if &account.path != path {
        return Err(WalletError::AccountPathMismatch);
    }
    PublicKey::from_slice(&account.public_key).map_err(|_| WalletError::InvalidPublicKey)?;
    Ok(account)
}

/// Result of comparing a scanned address with the current wallet.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AddressCheck {
    Match,
    /// `expected` is the address the descriptor derives, shown in full.
    Mismatch {
        expected: String,
    },
}

/// Indexes searched on each chain by [`CurrentWallet::find_address`].
pub const ADDRESS_LOOKUP_LIMIT: u32 = 200;

/// Result of looking a scanned address up in the current account.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AddressLookup {
    Found {
        chain: Chain,
        index: u32,
    },
    /// Not on either chain within the lookup range; ownership is not disproved.
    NotFound,
}

/// The public wallet policy used to review a transaction and verify a backend.
#[derive(Clone, PartialEq, Eq)]
pub struct CurrentWallet {
    network: Network,
    account_type: AccountType,
    account_number: u32,
    account: AccountInfo,
    descriptor: Option<Descriptor<DescriptorPublicKey>>,
}

/// Public single-signature account transport data, from the confirmed backend only.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AccountExport {
    pub account_type: AccountType,
    pub depth: u8,
    pub origin: String,
    pub xpub: String,
    pub fingerprint: [u8; 4],
    pub parent_fingerprint: [u8; 4],
    pub public_key: [u8; 33],
    pub chain_code: [u8; 32],
    pub coin_type: u32,
    pub account: u32,
    pub text: String,
}

impl CurrentWallet {
    /// Restores a previously confirmed public account. A pending P2WSH account
    /// has no wallet descriptor and cannot derive wallet addresses. Restoring an
    /// account does not establish backend trust; authorization still calls `verify_backend`.
    pub fn from_public_account(
        network: Network,
        account_type: AccountType,
        path: &str,
        master_fingerprint: &str,
        xpub: &str,
        multisig_descriptor: Option<&str>,
    ) -> Result<Self, WalletError> {
        let invalid = WalletError::InvalidPublicAccount;
        if path.len() > 48
            || xpub.len() != 111
            || master_fingerprint.len() != 8
            || !master_fingerprint
                .bytes()
                .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_lowercase())
        {
            return Err(invalid);
        }
        if matches!(
            account_type,
            AccountType::P2shMultisig | AccountType::P2shP2wsh
        ) {
            return Err(WalletError::InvalidPolicy);
        }
        let path: DerivationPath = path.parse().map_err(|_| invalid.clone())?;
        let children = path.children();
        let Some(ChildNumber::Hardened(account_number)) = children.get(2).copied() else {
            return Err(invalid);
        };
        let extended = Xpub::from_str(xpub).map_err(|_| invalid.clone())?;
        if path != account_path(account_type, network, account_number)?
            || usize::from(extended.depth) != children.len()
            || children.last().map(|child| child.to_u32()) != Some(u32::from(extended.child_number))
            || extended.network != network.kind()
            || extended.to_string() != xpub
        {
            return Err(invalid);
        }
        let fingerprint = Fingerprint::from_str(master_fingerprint).map_err(|_| invalid)?;
        let account = AccountInfo {
            master_fingerprint: fingerprint.to_bytes(),
            path,
            parent_fingerprint: extended.parent_fingerprint.to_bytes(),
            chain_code: extended.chain_code.to_bytes(),
            public_key: extended.public_key.serialize(),
        };
        let descriptor = if account_type.is_multisig() {
            None
        } else {
            Some(build_descriptor(&account, network, account_type)?)
        };
        let mut wallet = Self {
            network,
            account_type,
            account_number,
            account,
            descriptor,
        };
        match (account_type.is_multisig(), multisig_descriptor) {
            (true, Some(text)) if text.starts_with("wsh(") && !text.contains(['\r', '\n']) => {
                wallet.confirm_multisig(text)?;
            }
            (_, None) => {}
            _ => return Err(WalletError::InvalidPolicy),
        }
        Ok(wallet)
    }

    /// Builds the wallet for `network` and `account_number` after the user confirmed
    /// `confirmed_fingerprint` (from [`read_master_fingerprint`]).
    pub fn establish(
        signer: &dyn Signer,
        confirmed_fingerprint: [u8; 4],
        network: Network,
        account_number: u32,
    ) -> Result<Self, WalletError> {
        Self::establish_typed(
            signer,
            confirmed_fingerprint,
            network,
            account_number,
            AccountType::P2wpkh,
        )
    }

    pub fn establish_typed(
        signer: &dyn Signer,
        confirmed_fingerprint: [u8; 4],
        network: Network,
        account_number: u32,
        account_type: AccountType,
    ) -> Result<Self, WalletError> {
        Self::read_typed(
            signer,
            network,
            account_number,
            account_type,
            Some(confirmed_fingerprint),
        )
    }

    /// Reads a candidate account before its fingerprint is confirmed by the host.
    pub fn read_typed(
        signer: &dyn Signer,
        network: Network,
        account_number: u32,
        account_type: AccountType,
        confirmed_fingerprint: Option<[u8; 4]>,
    ) -> Result<Self, WalletError> {
        if !signer
            .capabilities()
            .script_types
            .contains(&account_type.script_type())
        {
            return Err(WalletError::Backend(SignerError::Unsupported));
        }
        let path = account_path(account_type, network, account_number)?;
        let account = read_account(signer, &path)?;
        if confirmed_fingerprint.is_some_and(|expected| account.master_fingerprint != expected) {
            return Err(WalletError::FingerprintMismatch);
        }
        let descriptor = if account_type.is_multisig() {
            None
        } else {
            Some(build_descriptor(&account, network, account_type)?)
        };
        Ok(Self {
            network,
            account_type,
            account_number,
            account,
            descriptor,
        })
    }

    /// Changes network or account number by re-reading the same backend. A
    /// different seed or card is refused; that requires ending the session.
    pub fn change_account(
        &self,
        signer: &dyn Signer,
        network: Network,
        account_number: u32,
    ) -> Result<Self, WalletError> {
        Self::establish_typed(
            signer,
            self.account.master_fingerprint,
            network,
            account_number,
            self.account_type,
        )
    }

    /// Checks before every authorization and resume that the backend still holds this wallet.
    pub fn verify_backend(&self, signer: &dyn Signer) -> Result<(), WalletError> {
        let account = read_account(signer, &self.account.path)?;
        if account != self.account {
            return Err(WalletError::BackendAccountMismatch);
        }
        Ok(())
    }

    pub fn account_type(&self) -> AccountType {
        self.account_type
    }

    pub fn network(&self) -> Network {
        self.network
    }

    pub fn account_number(&self) -> u32 {
        self.account_number
    }

    pub fn master_fingerprint(&self) -> [u8; 4] {
        self.account.master_fingerprint
    }

    pub fn account_path(&self) -> &DerivationPath {
        &self.account.path
    }

    pub fn descriptor(&self) -> Option<&Descriptor<DescriptorPublicKey>> {
        self.descriptor.as_ref()
    }

    pub fn export_account(&self) -> Result<AccountExport, WalletError> {
        let xpub = account_xpub(&self.account, self.network)?;
        let path = self.account.path.to_string();
        let origin = path.strip_prefix('m').unwrap_or(&path);
        Ok(AccountExport {
            account_type: self.account_type,
            depth: xpub.depth,
            origin: path.clone(),
            xpub: xpub.to_string(),
            fingerprint: self.account.master_fingerprint,
            parent_fingerprint: self.account.parent_fingerprint,
            public_key: self.account.public_key,
            chain_code: self.account.chain_code,
            coin_type: self.network.coin_type(),
            account: self.account_number,
            text: format!(
                "[{}{origin}]{xpub}",
                Fingerprint::from(self.account.master_fingerprint)
            ),
        })
    }

    /// Full path of the key at `chain`/`index`.
    pub fn key_path(&self, chain: Chain, index: u32) -> Result<DerivationPath, WalletError> {
        let index = ChildNumber::normal(index).map_err(|_| WalletError::IndexOutOfRange)?;
        self.account
            .path
            .child(ChildNumber::Normal(chain.index()))
            .and_then(|path| path.child(index))
            .map_err(|_| WalletError::IndexOutOfRange)
    }

    /// Compressed public key at `chain`/`index`, derived from the descriptor alone.
    pub fn public_key(&self, chain: Chain, index: u32) -> Result<[u8; 33], WalletError> {
        let xpub = account_xpub(&self.account, self.network)?;
        if index >= (1 << 31) {
            return Err(WalletError::IndexOutOfRange);
        }
        let key = xpub
            .derive_pub(
                &Secp256k1::verification_only(),
                &[Bip32Child::from(chain.index()), Bip32Child::from(index)],
            )
            .map_err(|e| WalletError::Descriptor(e.to_string()))?;
        Ok(key.public_key.serialize())
    }

    /// Address at `chain`/`index`, derived from the descriptor alone.
    pub fn address(&self, chain: Chain, index: u32) -> Result<Address, WalletError> {
        self.single(chain)?
            .at_derivation_index(index)
            .map_err(|_| WalletError::IndexOutOfRange)?
            .address(self.network.to_bitcoin())
            .map_err(|e| WalletError::Descriptor(e.to_string()))
    }

    /// Compares an address scanned from the desktop wallet with the address the
    /// descriptor derives at `chain`/`index`. Accepts a bare address or a
    /// `bitcoin:` URI; an address of another network never matches.
    pub fn verify_address(
        &self,
        chain: Chain,
        index: u32,
        scanned: &str,
    ) -> Result<AddressCheck, WalletError> {
        let expected = self.address(chain, index)?;
        let matches = parse_scanned(scanned)?
            .require_network(self.network.to_bitcoin())
            .is_ok_and(|address| address == expected);
        Ok(if matches {
            AddressCheck::Match
        } else {
            AddressCheck::Mismatch {
                expected: expected.to_string(),
            }
        })
    }

    /// Looks a scanned address up on both chains of this account, indexes
    /// `0..ADDRESS_LOOKUP_LIMIT` (docs/zh-CN/04-interfaces.md current wallet address verification). An address of
    /// another network or account is reported as not found, never as owned.
    pub fn find_address(&self, scanned: &str) -> Result<AddressLookup, WalletError> {
        let Ok(address) = parse_scanned(scanned)?.require_network(self.network.to_bitcoin()) else {
            return Ok(AddressLookup::NotFound);
        };
        let script = address.script_pubkey();
        for chain in [Chain::Receive, Chain::Change] {
            let single = self.single(chain)?;
            for index in 0..ADDRESS_LOOKUP_LIMIT {
                let derived = single
                    .at_derivation_index(index)
                    .map_err(|_| WalletError::IndexOutOfRange)?
                    .script_pubkey();
                if derived == script {
                    return Ok(AddressLookup::Found { chain, index });
                }
            }
        }
        Ok(AddressLookup::NotFound)
    }

    pub(crate) fn single(
        &self,
        chain: Chain,
    ) -> Result<Descriptor<DescriptorPublicKey>, WalletError> {
        self.descriptor
            .clone()
            .ok_or(WalletError::PolicyRequired)?
            .into_single_descriptors()
            .map_err(|e| WalletError::Descriptor(e.to_string()))?
            .into_iter()
            .nth(chain.index() as usize)
            .ok_or_else(|| WalletError::Descriptor("missing chain".into()))
    }
}

/// Extracts the canonical address from a bare address or BIP21 URI.
/// Wallet ownership and network checks are performed separately.
pub fn normalize_scanned_address(scanned: &str) -> Result<String, WalletError> {
    // Rendering needs the decoded address prefix, without choosing a wallet network.
    Ok(parse_scanned(scanned)?.assume_checked().to_string())
}

/// Detects whether `scanned` is a valid mainnet or Signet address (or BIP21 URI).
/// Regtest addresses are rejected for app product use (docs/zh-CN/protocols/qr-codes.md external formats).
pub fn detect_address_network(scanned: &str) -> Result<Network, WalletError> {
    let address = parse_scanned(scanned)?;
    if address
        .clone()
        .require_network(Network::Bitcoin.to_bitcoin())
        .is_ok()
    {
        Ok(Network::Bitcoin)
    } else if address
        .require_network(Network::Signet.to_bitcoin())
        .is_ok()
    {
        Ok(Network::Signet)
    } else {
        Err(WalletError::InvalidAddress)
    }
}

/// Best-effort network classification from scanned public QR text (address, BIP21,
/// base64 PSBT, extended key / descriptor, or multisig configuration), used solely
/// for cross-network UX hints.
pub fn detect_qr_text_network_hint(scanned: &str) -> Option<Network> {
    let trimmed = scanned.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.starts_with("cHNidP") {
        return crate::psbt::detect_psbt_network_hint(trimmed.as_bytes());
    }
    if trimmed.len() > multisig::MAX_POLICY_BYTES || !trimmed.is_ascii() {
        return None;
    }
    if let Ok(network) = detect_address_network(trimmed) {
        return Some(network);
    }
    if let Ok((network, _)) = multisig::inspect_multisig_any_network(trimmed, &[]) {
        return Some(network);
    }
    if let Ok(descriptor) = Descriptor::<DescriptorPublicKey>::from_str(trimmed) {
        return descriptor_network_hint(&descriptor);
    }
    extended_key_network_hint(trimmed)
}

fn descriptor_network_hint(descriptor: &Descriptor<DescriptorPublicKey>) -> Option<Network> {
    let mut saw_main = false;
    let mut saw_test = false;
    descriptor.for_each_key(|key| {
        let net = match key {
            DescriptorPublicKey::XPub(xpub) => Some(xpub.xkey.network),
            DescriptorPublicKey::MultiXPub(multi) => Some(multi.xkey.network),
            DescriptorPublicKey::Single(single) => single.origin.as_ref().and_then(|(_, path)| {
                let slice = path.as_ref();
                if slice.len() >= 2
                    && matches!(
                        slice[0],
                        Bip32Child::Hardened {
                            index: 44 | 48 | 49 | 84 | 86
                        }
                    )
                {
                    match slice[1] {
                        Bip32Child::Hardened { index: 0 } => Some(NetworkKind::Main),
                        Bip32Child::Hardened { index: 1 } => Some(NetworkKind::Test),
                        _ => None,
                    }
                } else {
                    None
                }
            }),
        };
        match net {
            Some(NetworkKind::Main) => saw_main = true,
            Some(NetworkKind::Test) => saw_test = true,
            None => {}
        }
        true
    });
    match (saw_main, saw_test) {
        (true, false) => Some(Network::Bitcoin),
        (false, true) => Some(Network::Signet),
        _ => None,
    }
}

fn extended_key_network_hint(text: &str) -> Option<Network> {
    let without_origin = match text.strip_prefix('[') {
        Some(rest) => rest.split_once(']')?.1,
        None => text,
    };
    let candidate = without_origin.split('/').next()?.trim();
    let raw = bitcoin::base58::decode_check(candidate).ok()?;
    if raw.len() != 78 {
        return None;
    }
    let version: [u8; 4] = raw[..4].try_into().ok()?;
    match version {
        // xpub, ypub, zpub, Ypub, Zpub
        [0x04, 0x88, 0xB2, 0x1E]
        | [0x04, 0x9D, 0x7C, 0xB2]
        | [0x04, 0xB2, 0x47, 0x46]
        | [0x02, 0x95, 0xB4, 0x3F]
        | [0x02, 0xAA, 0x7E, 0xD3] => Some(Network::Bitcoin),
        // tpub, upub, vpub, Upub, Vpub
        [0x04, 0x35, 0x87, 0xCF]
        | [0x04, 0x4A, 0x52, 0x62]
        | [0x04, 0x5F, 0x1C, 0xF6]
        | [0x02, 0x42, 0x89, 0xEF]
        | [0x02, 0x57, 0x54, 0x83] => Some(Network::Signet),
        _ => None,
    }
}

/// Accepts a bare address or a `bitcoin:` URI; the network is checked by the caller.
fn parse_scanned(
    scanned: &str,
) -> Result<Address<bitcoin::address::NetworkUnchecked>, WalletError> {
    let text = scanned.trim();
    let text = match text.get(..8) {
        Some(scheme) if scheme.eq_ignore_ascii_case("bitcoin:") => &text[8..],
        _ => text,
    };
    let text = text.split('?').next().unwrap_or_default();
    Address::from_str(text).map_err(|_| WalletError::InvalidAddress)
}

impl fmt::Debug for CurrentWallet {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("CurrentWallet")
            .field("network", &self.network)
            .field("account_number", &self.account_number)
            .field("descriptor", &self.descriptor)
            .finish()
    }
}

fn build_descriptor(
    account: &AccountInfo,
    network: Network,
    kind: AccountType,
) -> Result<Descriptor<DescriptorPublicKey>, WalletError> {
    let xpub = account_xpub(account, network)?;
    let origin_path = account.path.to_string();
    let origin = origin_path.strip_prefix("m").unwrap_or(&origin_path);
    let key = format!(
        "[{}{origin}]{xpub}/<0;1>/*",
        Fingerprint::from(account.master_fingerprint)
    );
    let text = match kind {
        AccountType::P2pkh => format!("pkh({key})"),
        AccountType::P2shP2wpkh => format!("sh(wpkh({key}))"),
        AccountType::P2wpkh => format!("wpkh({key})"),
        AccountType::P2tr => format!("tr({key})"),
        _ => return Err(WalletError::PolicyRequired),
    };
    let descriptor = Descriptor::<DescriptorPublicKey>::from_str(&text)
        .map_err(|e| WalletError::Descriptor(e.to_string()))?;
    Ok(descriptor)
}

fn account_xpub(account: &AccountInfo, network: Network) -> Result<Xpub, WalletError> {
    let children = account.path.children();
    let depth = u8::try_from(children.len()).map_err(|_| WalletError::AccountPathMismatch)?;
    Ok(Xpub {
        network: network.kind(),
        depth,
        parent_fingerprint: Fingerprint::from(account.parent_fingerprint),
        child_number: children
            .last()
            .map_or(Bip32Child::from(0), |c| Bip32Child::from(c.to_u32())),
        public_key: PublicKey::from_slice(&account.public_key)
            .map_err(|_| WalletError::InvalidPublicKey)?,
        chain_code: ChainCode::from(account.chain_code),
    })
}
