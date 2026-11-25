//! Public review views; safety decisions and all amounts come from core.
use crate::{AppNetwork, SessionError, Transaction, WalletSession};
use oms_core::{Destination, Flow, FlowState, Rejection, ReviewPolicy, TransactionReview};
use std::sync::{Arc, Mutex, atomic::Ordering};

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum PaymentDestination {
    Address { address: String },
    Data { bytes: Vec<u8> },
}
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PaymentView {
    pub output: u32,
    pub destination: PaymentDestination,
    pub kind: String,
    pub amount_sat: u64,
    pub amount_btc: String,
    pub amount_sat_formatted: String,
    pub own_receive_index: Option<u32>,
    pub suspected_change: bool,
}
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ChangeView {
    pub output: u32,
    pub index: u32,
    pub address: String,
    pub amount_sat: u64,
    pub amount_btc: String,
    pub amount_sat_formatted: String,
}
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct WarningView {
    pub code: String,
    pub message: String,
}
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ReviewSnapshot {
    pub session_id: u64,
    pub transaction_id: u64,
    pub network: AppNetwork,
    pub input_count: u32,
    pub output_count: u32,
    pub lock_time: u32,
    pub input_sat: u64,
    pub fee_sat: u64,
    pub fee_sat_formatted: String,
    pub total_payment_sat: u64,
    pub total_payment_btc: String,
    pub total_payment_sat_formatted: String,
    pub total_spend_sat: Option<u64>,
    pub total_spend_btc: Option<String>,
    pub total_spend_sat_formatted: Option<String>,
    pub fee_percent: Option<String>,
    pub vsize: u64,
    pub fee_rate_tenths: u64,
    pub fee_rate: String,
    pub fee_verified: bool,
    pub signed_inputs: Vec<u32>,
    pub multisig_threshold: Option<u32>,
    pub threshold_met_after_signing: u32,
    pub payments: Vec<PaymentView>,
    pub change: Vec<ChangeView>,
    pub warnings: Vec<WarningView>,
}

pub(crate) fn snapshot(
    review: &TransactionReview,
    revision: u64,
    session_id: u64,
) -> Result<ReviewSnapshot, SessionError> {
    let network = match review.network() {
        oms_core::Network::Bitcoin => AppNetwork::Bitcoin,
        oms_core::Network::Signet => AppNetwork::Signet,
        oms_core::Network::Regtest => return Err(SessionError::InvalidAccount),
    };
    Ok(ReviewSnapshot {
        session_id,
        transaction_id: revision,
        network,
        input_count: review.input_count(),
        output_count: review.output_count(),
        lock_time: review.lock_time(),
        input_sat: review.input_sat(),
        fee_sat: review.fee_sat(),
        fee_sat_formatted: review.fee_sat_formatted(),
        total_payment_sat: review.total_payment_sat(),
        total_payment_btc: review.total_payment_btc(),
        total_payment_sat_formatted: review.total_payment_sat_formatted(),
        total_spend_sat: review.total_spend_sat(),
        total_spend_btc: review.total_spend_btc(),
        total_spend_sat_formatted: review.total_spend_sat_formatted(),
        fee_percent: review.fee_percent(),
        vsize: review.vsize(),
        fee_rate_tenths: review.fee_rate_tenths(),
        fee_rate: review.fee_rate(),
        fee_verified: review.fee_verified(),
        signed_inputs: review.signed_inputs(),
        multisig_threshold: review.multisig_threshold(),
        threshold_met_after_signing: review.threshold_met_after_signing(),
        payments: review
            .payments()
            .iter()
            .map(|p| PaymentView {
                output: p.output,
                destination: match &p.destination {
                    Destination::Address(address) => PaymentDestination::Address {
                        address: address.clone(),
                    },
                    Destination::Data(bytes) => PaymentDestination::Data {
                        bytes: bytes.clone(),
                    },
                },
                kind: p.kind.label().into(),
                amount_sat: p.amount_sat,
                amount_btc: oms_core::format_btc(p.amount_sat),
                amount_sat_formatted: oms_core::format_sats(p.amount_sat),
                own_receive_index: p.own_receive_index,
                suspected_change: p.suspected_change,
            })
            .collect(),
        change: review
            .change()
            .iter()
            .map(|c| ChangeView {
                output: c.output,
                index: c.index,
                address: c.address.clone(),
                amount_sat: c.amount_sat,
                amount_btc: oms_core::format_btc(c.amount_sat),
                amount_sat_formatted: oms_core::format_sats(c.amount_sat),
            })
            .collect(),
        warnings: review
            .warnings()
            .iter()
            .map(|w| WarningView {
                code: w.code().into(),
                message: w.to_string(),
            })
            .collect(),
    })
}

#[uniffi::export]
impl WalletSession {
    pub fn import_transaction(
        self: Arc<Self>,
        bytes: Vec<u8>,
    ) -> Result<Arc<Transaction>, SessionError> {
        self.import_transaction_with_options(
            bytes,
            ReviewPolicy {
                allow_unverified_multisig: false,
                require_non_witness_utxo: false,
            },
        )
    }

    pub fn import_transaction_with_policy(
        self: Arc<Self>,
        bytes: Vec<u8>,
        allow_unverified: bool,
        require_non_witness_utxo: bool,
    ) -> Result<Arc<Transaction>, SessionError> {
        self.import_transaction_with_options(
            bytes,
            ReviewPolicy {
                allow_unverified_multisig: allow_unverified,
                require_non_witness_utxo,
            },
        )
    }
}

impl WalletSession {
    fn import_transaction_with_options(
        self: Arc<Self>,
        bytes: Vec<u8>,
        policy: ReviewPolicy,
    ) -> Result<Arc<Transaction>, SessionError> {
        let mut guard = self.state.lock().map_err(|_| SessionError::Internal)?;
        let state = guard.as_mut().ok_or(SessionError::SessionEnded)?;
        if state.running {
            return Err(SessionError::Busy);
        }
        let revision = self.bump_revision()?;
        if let Some(cancel) = state.active.take() {
            cancel.cancel();
        }
        if let Ok(card) = state.backend.card() {
            card.forget_pin();
        }
        let mut flow = Flow::new(state.wallet.clone());
        flow.import_with_policy(&bytes, policy, Some(&state.tx_guard))
            .map_err(|_| SessionError::Internal)?;
        let cached_review = if let Some(transaction) = flow.transaction() {
            snapshot(transaction.review(), revision, self.id)
        } else if let FlowState::Rejected(Rejection::Transaction(reason)) = flow.state() {
            Err(SessionError::ReviewRejected {
                code: reason.code().into(),
                reason: reason.to_string(),
            })
        } else {
            Err(SessionError::InvalidState)
        };
        let cancel = oms_signer_api::CancellationToken::new();
        state.active = Some(cancel.clone());
        let status = crate::signing::initial_status(&flow, self.id, revision);
        Ok(Arc::new(Transaction {
            owner: self.clone(),
            revision,
            flow: Mutex::new(Some(flow)),
            cached_review,
            cancel,
            status: Mutex::new(status),
        }))
    }
}
impl WalletSession {
    pub(crate) fn bump_revision(&self) -> Result<u64, SessionError> {
        self.revision
            .try_update(Ordering::SeqCst, Ordering::SeqCst, |n| n.checked_add(1))
            .map(|n| n + 1)
            .map_err(|_| SessionError::Internal)
    }
}

#[uniffi::export]
impl Transaction {
    pub fn review(&self) -> Result<ReviewSnapshot, SessionError> {
        let guard = self
            .owner
            .state
            .lock()
            .map_err(|_| SessionError::Internal)?;
        if guard.is_none() {
            return Err(SessionError::SessionEnded);
        }
        if self.owner.revision.load(Ordering::SeqCst) != self.revision {
            return Err(SessionError::InvalidState);
        }
        if self.cancel.is_cancelled() {
            return Err(SessionError::InvalidState);
        }
        self.cached_review.clone()
    }
}
