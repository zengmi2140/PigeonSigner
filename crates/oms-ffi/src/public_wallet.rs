//! Restores an already confirmed public account without opening a signing session.

use std::fmt::Write;
use std::sync::Arc;

use oms_core::{
    AddressLookup, CurrentWallet, Flow, FlowState, PsbtWalletMatch, Rejection, ReviewPolicy,
};

use crate::{
    AccountExportView, AccountType, AddressChain, AddressMatch, AppNetwork, ReviewSnapshot,
    SessionError, WalletSession,
};

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PublicWalletAccount {
    pub network: AppNetwork,
    pub account_type: AccountType,
    pub derivation_path: String,
    pub master_fingerprint: String,
    pub account_xpub: String,
    pub multisig_descriptor: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum PsbtMatchKind {
    NotMatched,
    OwnedSignable,
    OwnedNotSignable,
}

#[derive(uniffi::Record)]
pub struct PolicyCosignerView {
    pub path: String,
    pub fingerprint: String,
    pub xpub: String,
}

#[derive(uniffi::Record)]
pub struct ImportedMultisigView {
    pub descriptor: String,
    pub threshold: u32,
    pub account_number: u32,
    pub cosigners: Vec<PolicyCosignerView>,
    pub first_address: String,
}

#[derive(uniffi::Record)]
pub struct AutoImportedMultisigView {
    pub network: AppNetwork,
    pub policy: ImportedMultisigView,
}

fn to_multisig_view(policy: oms_core::ImportedMultisig) -> ImportedMultisigView {
    ImportedMultisigView {
        descriptor: policy.descriptor,
        threshold: policy.threshold,
        account_number: policy.account_number,
        cosigners: policy
            .cosigners
            .into_iter()
            .map(|key| PolicyCosignerView {
                path: key.path,
                fingerprint: key.fingerprint,
                xpub: key.xpub,
            })
            .collect(),
        first_address: policy.first_address,
    }
}

#[uniffi::export]
pub fn inspect_multisig(
    network: AppNetwork,
    text: String,
    ur_output: Vec<u8>,
) -> Result<ImportedMultisigView, SessionError> {
    let policy = oms_core::inspect_multisig(network.into(), &text, &ur_output)?;
    Ok(to_multisig_view(policy))
}

#[uniffi::export]
pub fn inspect_multisig_auto(
    text: String,
    ur_output: Vec<u8>,
) -> Result<AutoImportedMultisigView, SessionError> {
    let (network, policy) = oms_core::inspect_multisig_any_network(&text, &ur_output)?;
    let network = match network {
        oms_core::Network::Bitcoin => AppNetwork::Bitcoin,
        oms_core::Network::Signet => AppNetwork::Signet,
        oms_core::Network::Regtest => return Err(SessionError::InvalidAccount),
    };
    Ok(AutoImportedMultisigView {
        network,
        policy: to_multisig_view(policy),
    })
}

#[uniffi::export]
pub fn validate_psbt_bytes(psbt: Vec<u8>) -> Result<(), SessionError> {
    oms_core::decode_psbt_bytes(&psbt).map_err(|reason| SessionError::ReviewRejected {
        code: reason.code().into(),
        reason: reason.to_string(),
    })
}

fn hint_network_to_app(network: Option<oms_core::Network>) -> Option<AppNetwork> {
    match network {
        Some(oms_core::Network::Bitcoin) => Some(AppNetwork::Bitcoin),
        Some(oms_core::Network::Signet) => Some(AppNetwork::Signet),
        Some(oms_core::Network::Regtest) | None => None,
    }
}

#[uniffi::export]
pub fn detect_qr_text_network_hint(text: String) -> Option<AppNetwork> {
    hint_network_to_app(oms_core::detect_qr_text_network_hint(&text))
}

#[uniffi::export]
pub fn detect_psbt_network_hint(psbt: Vec<u8>) -> Option<AppNetwork> {
    hint_network_to_app(oms_core::detect_psbt_network_hint(&psbt))
}

#[derive(uniffi::Object)]
pub struct PublicWallet(CurrentWallet);

pub(crate) fn restore_current(
    account: &PublicWalletAccount,
) -> Result<CurrentWallet, SessionError> {
    CurrentWallet::from_public_account(
        account.network.into(),
        account.account_type.into(),
        &account.derivation_path,
        &account.master_fingerprint,
        &account.account_xpub,
        account.multisig_descriptor.as_deref(),
    )
    .map_err(|_| SessionError::InvalidAccount)
}

pub(crate) fn find_address(
    wallet: &CurrentWallet,
    scanned: &str,
) -> Result<Option<AddressMatch>, SessionError> {
    Ok(match wallet.find_address(scanned)? {
        AddressLookup::Found { chain, index } => Some(AddressMatch {
            chain: chain.into(),
            index,
            path: wallet.key_path(chain, index)?.to_string(),
            address: wallet.address(chain, index)?.to_string(),
        }),
        AddressLookup::NotFound => None,
    })
}

#[uniffi::export]
impl PublicWallet {
    #[uniffi::constructor]
    pub fn restore(account: PublicWalletAccount) -> Result<Arc<Self>, SessionError> {
        let wallet = restore_current(&account)?;
        Ok(Arc::new(Self(wallet)))
    }

    pub fn address(&self, chain: AddressChain, index: u32) -> Result<String, SessionError> {
        Ok(self.0.address(chain.into(), index)?.to_string())
    }

    pub fn export_account(&self) -> Result<AccountExportView, SessionError> {
        Ok(self.0.export_account()?.into())
    }

    pub fn find_address(&self, scanned: String) -> Result<Option<AddressMatch>, SessionError> {
        find_address(&self.0, &scanned)
    }

    pub fn match_psbt(&self, psbt: Vec<u8>) -> Result<PsbtMatchKind, SessionError> {
        match oms_core::match_psbt_wallet(&self.0, &psbt) {
            Ok(PsbtWalletMatch::NotMatched) => Ok(PsbtMatchKind::NotMatched),
            Ok(PsbtWalletMatch::OwnedSignable) => Ok(PsbtMatchKind::OwnedSignable),
            Ok(PsbtWalletMatch::OwnedNotSignable) => Ok(PsbtMatchKind::OwnedNotSignable),
            Err(reason) => Err(SessionError::ReviewRejected {
                code: reason.code().into(),
                reason: reason.to_string(),
            }),
        }
    }

    /// Returns display data only. Zero IDs cannot authorize a signing session.
    pub fn review(
        &self,
        psbt: Vec<u8>,
        require_non_witness_utxo: bool,
    ) -> Result<ReviewSnapshot, SessionError> {
        let mut flow = Flow::new(self.0.clone());
        flow.import_with_policy(
            &psbt,
            ReviewPolicy {
                allow_unverified_multisig: false,
                require_non_witness_utxo,
            },
            None,
        )
        .map_err(|_| SessionError::Internal)?;
        match (flow.transaction(), flow.state()) {
            (Some(transaction), _) => crate::review::snapshot(transaction.review(), 0, 0),
            (_, FlowState::Rejected(Rejection::Transaction(reason))) => {
                Err(SessionError::ReviewRejected {
                    code: reason.code().into(),
                    reason: reason.to_string(),
                })
            }
            _ => Err(SessionError::InvalidState),
        }
    }
}

#[uniffi::export]
impl WalletSession {
    /// Exports only the confirmed backend account and confirmed policy. The
    /// host must obtain explicit confirmation before creating a profile.
    pub fn confirmed_profile_account(&self) -> Result<PublicWalletAccount, SessionError> {
        let guard = self.state.lock().map_err(|_| SessionError::Internal)?;
        let state = guard.as_ref().ok_or(SessionError::SessionEnded)?;
        if state.running {
            return Err(SessionError::Busy);
        }
        let wallet = &state.wallet;
        let export = wallet.export_account()?;
        let mut master_fingerprint = String::with_capacity(8);
        for byte in export.fingerprint {
            write!(master_fingerprint, "{byte:02X}").map_err(|_| SessionError::Internal)?;
        }
        let account = PublicWalletAccount {
            network: match wallet.network() {
                oms_core::Network::Bitcoin => AppNetwork::Bitcoin,
                oms_core::Network::Signet => AppNetwork::Signet,
                oms_core::Network::Regtest => return Err(SessionError::InvalidAccount),
            },
            account_type: export.account_type.into(),
            derivation_path: export.origin,
            master_fingerprint,
            account_xpub: export.xpub,
            multisig_descriptor: if wallet.account_type().is_multisig() {
                wallet.descriptor().map(ToString::to_string)
            } else {
                None
            },
        };
        PublicWallet::restore(account.clone())?;
        Ok(account)
    }
}
