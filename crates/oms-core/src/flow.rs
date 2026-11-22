//! Signing flow state machine (docs/04 section 1.1).
//!
//! `Authorizing` and `Signing` hand control to the backend's pages; every other
//! state belongs to the core. Signatures are verified here, one by one, before
//! they count as progress.

use std::collections::{BTreeMap, VecDeque};
use std::sync::Mutex;

use crate::wallet::AccountType;
use bitcoin::key::TapTweak;
use bitcoin::secp256k1::{Message, PublicKey, Secp256k1, ecdsa};
use oms_signer_api::{
    CancellationToken, InterruptReason, ItemFailure, ItemResult, SignOutcome, SignProgressListener,
    Signature, SignatureAlgorithm, Signer, SignerError, SigningItem, SigningPlan,
};

use crate::psbt::{self, OwnedInput, ReviewPolicy, TransactionRejection, TransactionReview};
use crate::wallet::{CurrentWallet, WalletError};

/// Public progress emitted only after core independently verifies a signature.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct VerifiedProgress {
    pub completed: u32,
    pub total: u32,
}

/// Observes progress without access to the plan, signatures or approval policy.
/// Calls are ordered and made without holding the collector lock.
pub trait VerifiedProgressObserver: Send + Sync {
    fn on_progress(&self, progress: VerifiedProgress);
}
impl<F: Fn(VerifiedProgress) + Send + Sync> VerifiedProgressObserver for F {
    fn on_progress(&self, progress: VerifiedProgress) {
        self(progress);
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct RecordedTransaction {
    input_values_sat: Vec<u64>,
    fee_verified: bool,
}

/// In-memory session record of transactions that have produced at least one
/// verified signature, preventing two-pass SegWit v0 fee deception within a session.
#[derive(Debug, Default)]
pub struct SessionTxGuard {
    signed: BTreeMap<bitcoin::Txid, RecordedTransaction>,
}

impl SessionTxGuard {
    pub fn new() -> Self {
        Self::default()
    }

    fn check(
        &self,
        txid: bitcoin::Txid,
        input_values_sat: &[u64],
        fee_verified: bool,
    ) -> Result<(), TransactionRejection> {
        let Some(prior) = self.signed.get(&txid) else {
            return Ok(());
        };
        if prior.input_values_sat != input_values_sat {
            return Err(TransactionRejection::ConflictingUtxoAmounts);
        }
        if !fee_verified || !prior.fee_verified {
            return Err(TransactionRejection::RepeatedUnverifiedTx);
        }
        Ok(())
    }

    /// Records the transaction if the flow verified at least one signature on it.
    pub fn record_flow(&mut self, flow: &Flow) {
        if flow.verified_signatures().is_empty() {
            return;
        }
        let Some(tx) = flow.transaction() else {
            return;
        };
        let txid = tx.psbt.unsigned_tx.compute_txid();
        let fee_verified = tx.review.fee_verified();
        let entry = RecordedTransaction {
            input_values_sat: tx.review.input_values_sat().to_vec(),
            fee_verified,
        };
        match self.signed.get_mut(&txid) {
            Some(prior) => {
                prior.fee_verified &= entry.fee_verified;
            }
            None => {
                self.signed.insert(txid, entry);
            }
        }
    }
}

/// A transaction the user reviews, frozen together with the signing plan
/// generated from that review. Only [`Flow::import`] creates one.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReviewedTransaction {
    psbt: bitcoin::Psbt,
    review: TransactionReview,
    plan: SigningPlan,
}

impl ReviewedTransaction {
    fn from_psbt(
        wallet: &CurrentWallet,
        data: &[u8],
        policy: ReviewPolicy,
    ) -> Result<Self, TransactionRejection> {
        let psbt = psbt::decode(data)?;
        let review = psbt::review::review(&psbt, wallet, policy)?;
        let plan = for_wallet_keys(wallet, review.owned_inputs())
            .map_err(|_| TransactionRejection::NotOwned)?;
        Ok(Self { psbt, review, plan })
    }

    /// Everything the confirmation screen shows (docs/04 section 3.2).
    pub fn review(&self) -> &TransactionReview {
        &self.review
    }

    pub fn plan(&self) -> &SigningPlan {
        &self.plan
    }
}

/// Builds a plan whose paths and expected keys come from `wallet`'s descriptor,
/// never from the PSBT. Item ids are input indices.
fn for_wallet_keys(wallet: &CurrentWallet, owned: &[OwnedInput]) -> Result<SigningPlan, FlowError> {
    let mut items = Vec::with_capacity(owned.len());
    for input in owned {
        items.push(SigningItem {
            id: input.input,
            path: wallet.key_path(input.chain, input.index)?,
            sighash: input.sighash,
            expected_public_key: wallet.public_key(input.chain, input.index)?,
            algorithm: if wallet.account_type() == AccountType::P2tr {
                SignatureAlgorithm::Schnorr
            } else {
                SignatureAlgorithm::Ecdsa
            },
            bip86_output_key: if wallet.account_type() == AccountType::P2tr {
                Some(
                    PublicKey::from_slice(&wallet.public_key(input.chain, input.index)?)
                        .map_err(|_| FlowError::InvalidPlan)?
                        .x_only_public_key()
                        .0
                        .tap_tweak(&Secp256k1::verification_only(), None)
                        .0
                        .to_x_only_public_key()
                        .serialize(),
                )
            } else {
                None
            },
        });
    }
    SigningPlan::new(items).map_err(|_| FlowError::InvalidPlan)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum FlowState {
    Import,
    Review,
    /// Backend control: seed mode checks the account; cards ask for PIN and tap.
    Authorizing,
    /// Backend control: results arrive one by one.
    Signing,
    /// The backend stopped part-way; only unfinished items are signed after re-authorization.
    Interrupted(InterruptReason),
    Export,
    Rejected(Rejection),
    Closed,
}

impl FlowState {
    /// Whether the shell should show the backend's own pages.
    pub fn backend_has_control(&self) -> bool {
        matches!(self, Self::Authorizing | Self::Signing)
    }
}

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum Rejection {
    #[error("transaction rejected: {0}")]
    InvalidTransaction(String),
    #[error("{0}")]
    Transaction(TransactionRejection),
    #[error("backend refused item {id}: {failure}")]
    BackendRefused { id: u32, failure: ItemFailure },
    #[error("signature for item {id} does not verify against the expected public key")]
    InvalidSignature { id: u32 },
    #[error("backend reported completion without signing every item")]
    MissingSignatures,
    #[error("backend error: {0}")]
    Backend(SignerError),
}

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum FlowError {
    #[error("action not allowed in state {0:?}")]
    InvalidTransition(FlowState),
    #[error("signing plan is empty or too large")]
    InvalidPlan,
    #[error(transparent)]
    Wallet(#[from] WalletError),
    #[error("signed PSBT could not be assembled")]
    Export,
}

/// One signing flow, bound to the wallet and reviewed transaction it started with.
#[derive(Debug)]
pub struct Flow {
    wallet: CurrentWallet,
    state: FlowState,
    transaction: Option<ReviewedTransaction>,
    confirmed_plan: Option<SigningPlan>,
    verified: BTreeMap<u32, Signature>,
    discarded: usize,
}

impl Flow {
    pub fn new(wallet: CurrentWallet) -> Self {
        Self {
            wallet,
            state: FlowState::Import,
            transaction: None,
            confirmed_plan: None,
            verified: BTreeMap::new(),
            discarded: 0,
        }
    }

    pub fn state(&self) -> &FlowState {
        &self.state
    }

    pub fn wallet(&self) -> &CurrentWallet {
        &self.wallet
    }

    pub fn transaction(&self) -> Option<&ReviewedTransaction> {
        self.transaction.as_ref()
    }

    /// Signing plan locked upon review confirmation while authorization or signing is active.
    pub fn signing_plan(&self) -> Option<&SigningPlan> {
        if matches!(
            self.state,
            FlowState::Authorizing | FlowState::Signing | FlowState::Interrupted(_)
        ) {
            self.confirmed_plan.as_ref()
        } else {
            None
        }
    }

    /// Signatures that passed verification, keyed by item id; DER, low-S.
    pub fn verified_signatures(&self) -> &BTreeMap<u32, Signature> {
        &self.verified
    }

    /// Results dropped because they were late, unknown, repeated or arrived after cancellation.
    pub fn discarded_results(&self) -> usize {
        self.discarded
    }

    /// Decodes and reviews a PSBT against this flow's wallet. A refused PSBT
    /// moves the flow to `Rejected` with the reason; it is not an error.
    pub fn import(&mut self, psbt: &[u8]) -> Result<(), FlowError> {
        self.import_with_policy(psbt, ReviewPolicy::default(), None)
    }

    /// The caller must obtain explicit acknowledgement for this transaction.
    pub fn import_unverified_multisig(&mut self, psbt: &[u8]) -> Result<(), FlowError> {
        self.import_with_policy(
            psbt,
            ReviewPolicy {
                allow_unverified_multisig: true,
                require_non_witness_utxo: false,
            },
            None,
        )
    }

    /// Decodes and reviews a PSBT under `policy` and an optional session tx guard.
    pub fn import_with_policy(
        &mut self,
        psbt: &[u8],
        policy: ReviewPolicy,
        guard: Option<&SessionTxGuard>,
    ) -> Result<(), FlowError> {
        self.require(&FlowState::Import)?;
        match ReviewedTransaction::from_psbt(&self.wallet, psbt, policy).and_then(|transaction| {
            if let Some(guard) = guard {
                guard.check(
                    transaction.psbt.unsigned_tx.compute_txid(),
                    transaction.review.input_values_sat(),
                    transaction.review.fee_verified(),
                )?;
            }
            Ok(transaction)
        }) {
            Ok(transaction) => {
                self.transaction = Some(transaction);
                self.state = FlowState::Review;
            }
            Err(rejection) => self.state = FlowState::Rejected(Rejection::Transaction(rejection)),
        }
        Ok(())
    }

    pub fn reject_import(&mut self, reason: String) -> Result<(), FlowError> {
        self.require(&FlowState::Import)?;
        self.state = FlowState::Rejected(Rejection::InvalidTransaction(reason));
        Ok(())
    }

    /// The user confirmed the review; the signing plan is bound and control passes to the backend.
    pub fn confirm(&mut self) -> Result<(), FlowError> {
        self.require(&FlowState::Review)?;
        let plan = self
            .transaction
            .as_ref()
            .ok_or_else(|| FlowError::InvalidTransition(self.state.clone()))?
            .plan
            .clone();
        self.confirmed_plan = Some(plan);
        self.state = FlowState::Authorizing;
        Ok(())
    }

    /// Returns to `Review` before any verified signature is recorded.
    pub fn cancel_authorization(&mut self) -> Result<(), FlowError> {
        self.require(&FlowState::Authorizing)?;
        if !self.verified.is_empty() {
            return Err(FlowError::InvalidTransition(self.state.clone()));
        }
        self.confirmed_plan = None;
        self.state = FlowState::Review;
        Ok(())
    }

    /// Checks that `signer` still holds the current wallet. On mismatch the flow
    /// stays in `Authorizing` and nothing is signed.
    pub fn authorize(&mut self, signer: &dyn Signer) -> Result<(), FlowError> {
        self.require(&FlowState::Authorizing)?;
        self.wallet.verify_backend(signer)?;
        self.state = FlowState::Signing;
        Ok(())
    }

    /// Asks `signer` for every unfinished item and verifies each result as it arrives.
    pub fn sign(
        &mut self,
        signer: &dyn Signer,
        cancel: &CancellationToken,
    ) -> Result<(), FlowError> {
        self.sign_observed(signer, cancel, None)
    }

    pub fn sign_with_progress(
        &mut self,
        signer: &dyn Signer,
        cancel: &CancellationToken,
        observer: &dyn VerifiedProgressObserver,
    ) -> Result<(), FlowError> {
        self.sign_observed(signer, cancel, Some(observer))
    }

    fn sign_observed(
        &mut self,
        signer: &dyn Signer,
        cancel: &CancellationToken,
        observer: Option<&dyn VerifiedProgressObserver>,
    ) -> Result<(), FlowError> {
        self.require(&FlowState::Signing)?;
        let confirmed = self
            .confirmed_plan
            .as_ref()
            .ok_or_else(|| FlowError::InvalidTransition(self.state.clone()))?;
        let pending: Vec<SigningItem> = confirmed
            .items()
            .iter()
            .filter(|item| !self.verified.contains_key(&item.id))
            .cloned()
            .collect();
        let total = confirmed.items().len();
        let Ok(plan) = SigningPlan::new(pending) else {
            self.confirmed_plan = None;
            self.state = FlowState::Export;
            return Ok(());
        };
        let collector = Collector::new(&plan, cancel, observer, self.verified.len(), total);
        let outcome = signer.sign(&plan, &collector, cancel);
        let collected = collector.finish();
        self.discarded += collected.discarded;
        if cancel.is_cancelled() {
            self.discarded += collected.verified.len();
            self.confirmed_plan = None;
            self.state = FlowState::Closed;
            return Ok(());
        }
        self.verified.extend(collected.verified);
        self.state = match (collected.rejection, outcome) {
            (Some(rejection), _) => FlowState::Rejected(rejection),
            (None, Ok(SignOutcome::Completed)) if self.all_signed() => FlowState::Export,
            (None, Ok(SignOutcome::Completed)) => FlowState::Rejected(Rejection::MissingSignatures),
            (None, Ok(SignOutcome::Interrupted(reason))) => FlowState::Interrupted(reason),
            (None, Ok(SignOutcome::Cancelled) | Err(SignerError::SessionEnded)) => {
                FlowState::Closed
            }
            (None, Err(SignerError::AuthorizationRequired)) => {
                FlowState::Interrupted(InterruptReason::AuthorizationRequired)
            }
            (None, Err(SignerError::Disconnected)) => {
                FlowState::Interrupted(InterruptReason::Disconnected)
            }
            (None, Err(SignerError::Timeout)) => FlowState::Interrupted(InterruptReason::Timeout),
            (None, Err(error)) => FlowState::Rejected(Rejection::Backend(error)),
        };
        if !matches!(
            self.state,
            FlowState::Authorizing | FlowState::Signing | FlowState::Interrupted(_)
        ) {
            self.confirmed_plan = None;
        }
        Ok(())
    }

    /// The signed PSBT to hand back to the desktop wallet: the unsigned
    /// transaction plus every verified signature, nothing else. Only in `Export`.
    pub fn signed_psbt(&self) -> Result<Vec<u8>, FlowError> {
        self.require(&FlowState::Export)?;
        let transaction = self
            .transaction
            .as_ref()
            .ok_or_else(|| FlowError::InvalidTransition(self.state.clone()))?;
        let mut output = if self.wallet.account_type().is_multisig() {
            transaction.psbt.clone()
        } else {
            bitcoin::Psbt::from_unsigned_tx(transaction.psbt.unsigned_tx.clone())
                .map_err(|_| FlowError::Export)?
        };
        for item in transaction.plan.items() {
            let signature = self.verified.get(&item.id).ok_or(FlowError::Export)?;
            let slot = output
                .inputs
                .get_mut(item.id as usize)
                .ok_or(FlowError::Export)?;
            match signature.algorithm {
                SignatureAlgorithm::Ecdsa => {
                    slot.partial_sigs.insert(
                        bitcoin::PublicKey::from_slice(&item.expected_public_key)
                            .map_err(|_| FlowError::Export)?,
                        bitcoin::ecdsa::Signature {
                            signature: ecdsa::Signature::from_der(&signature.bytes)
                                .map_err(|_| FlowError::Export)?,
                            sighash_type: bitcoin::sighash::EcdsaSighashType::All,
                        },
                    );
                }
                SignatureAlgorithm::Schnorr => {
                    let owned = transaction
                        .review
                        .owned_inputs()
                        .iter()
                        .find(|i| i.input == item.id)
                        .ok_or(FlowError::Export)?;
                    slot.tap_key_sig = Some(bitcoin::taproot::Signature {
                        signature: bitcoin::secp256k1::schnorr::Signature::from_slice(
                            &signature.bytes,
                        )
                        .map_err(|_| FlowError::Export)?,
                        sighash_type: owned.tap_sighash.ok_or(FlowError::Export)?,
                    });
                }
            }
        }
        Ok(psbt::encode(&output))
    }

    /// Interrupted → Authorizing; the next `sign` only covers unfinished items.
    pub fn resume(&mut self) -> Result<(), FlowError> {
        if !matches!(self.state, FlowState::Interrupted(_)) {
            return Err(FlowError::InvalidTransition(self.state.clone()));
        }
        self.state = FlowState::Authorizing;
        Ok(())
    }

    /// Cancel, export done or rejection acknowledged; valid from any state.
    pub fn close(&mut self) {
        self.confirmed_plan = None;
        self.state = FlowState::Closed;
    }

    fn all_signed(&self) -> bool {
        self.transaction.as_ref().is_some_and(|tx| {
            tx.plan
                .items()
                .iter()
                .all(|item| self.verified.contains_key(&item.id))
        })
    }

    fn require(&self, expected: &FlowState) -> Result<(), FlowError> {
        if &self.state == expected {
            Ok(())
        } else {
            Err(FlowError::InvalidTransition(self.state.clone()))
        }
    }
}

#[derive(Default)]
struct Collected {
    queued: VecDeque<VerifiedProgress>,
    notifying: bool,
    verified: BTreeMap<u32, Signature>,
    rejection: Option<Rejection>,
    discarded: usize,
}

/// Verifies results as the backend delivers them, possibly from another thread.
struct Collector<'a> {
    pending: BTreeMap<u32, &'a SigningItem>,
    cancel: &'a CancellationToken,
    state: Mutex<Collected>,
    observer: Option<&'a dyn VerifiedProgressObserver>,
    completed_before: usize,
    total: usize,
}

impl<'a> Collector<'a> {
    fn new(
        plan: &'a SigningPlan,
        cancel: &'a CancellationToken,
        observer: Option<&'a dyn VerifiedProgressObserver>,
        completed_before: usize,
        total: usize,
    ) -> Self {
        Self {
            pending: plan.items().iter().map(|item| (item.id, item)).collect(),
            cancel,
            state: Mutex::new(Collected::default()),
            observer,
            completed_before,
            total,
        }
    }

    // One caller drains the queue; concurrent and reentrant deliveries only enqueue.
    fn notify(&self) {
        let Some(observer) = self.observer else {
            return;
        };
        loop {
            let event = {
                let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
                match state.queued.pop_front() {
                    Some(event) => event,
                    None => {
                        state.notifying = false;
                        return;
                    }
                }
            };
            if !self.cancel.is_cancelled() {
                observer.on_progress(event);
            }
        }
    }

    fn finish(self) -> Collected {
        match self.state.into_inner() {
            Ok(collected) => collected,
            Err(poisoned) => poisoned.into_inner(),
        }
    }
}

impl SignProgressListener for Collector<'_> {
    fn on_item(&self, result: ItemResult) {
        let mut state = match self.state.lock() {
            Ok(state) => state,
            Err(poisoned) => poisoned.into_inner(),
        };
        let item = self.pending.get(&result.id);
        let late_or_unknown = self.cancel.is_cancelled()
            || state.rejection.is_some()
            || state.verified.contains_key(&result.id);
        let Some(item) = item.filter(|_| !late_or_unknown) else {
            state.discarded += 1;
            return;
        };
        match result.outcome {
            Ok(signature) => match verify(item, &signature) {
                Some(normalized) => {
                    state.verified.insert(item.id, normalized);
                    if self.observer.is_some() {
                        let completed = (self.completed_before + state.verified.len()) as u32;
                        state.queued.push_back(VerifiedProgress {
                            completed,
                            total: self.total as u32,
                        });
                    }
                }
                None => state.rejection = Some(Rejection::InvalidSignature { id: item.id }),
            },
            Err(failure) => {
                state.rejection = Some(Rejection::BackendRefused {
                    id: item.id,
                    failure,
                });
            }
        }
        let notify = !state.notifying && !state.queued.is_empty();
        if notify {
            state.notifying = true;
        }
        drop(state);
        if notify {
            self.notify();
        }
    }
}

/// Returns the low-S DER signature if it verifies against the plan's expected key.
fn verify(item: &SigningItem, signature: &Signature) -> Option<Signature> {
    if signature.algorithm != item.algorithm {
        return None;
    }
    if item.algorithm == SignatureAlgorithm::Schnorr {
        let key = bitcoin::secp256k1::XOnlyPublicKey::from_slice(&item.bip86_output_key?).ok()?;
        let parsed = bitcoin::secp256k1::schnorr::Signature::from_slice(&signature.bytes).ok()?;
        Secp256k1::verification_only()
            .verify_schnorr(&parsed, &Message::from_digest(item.sighash), &key)
            .ok()?;
        return Some(signature.clone());
    }
    if item.bip86_output_key.is_some() {
        return None;
    }
    let mut parsed = ecdsa::Signature::from_der(&signature.bytes).ok()?;
    parsed.normalize_s();
    let key = PublicKey::from_slice(&item.expected_public_key).ok()?;
    Secp256k1::verification_only()
        .verify_ecdsa(&Message::from_digest(item.sighash), &parsed, &key)
        .ok()?;
    Some(Signature {
        algorithm: SignatureAlgorithm::Ecdsa,
        bytes: parsed.serialize_der().to_vec(),
    })
}

#[cfg(test)]
mod tests {
    use bitcoin::sighash::SighashCache;

    use super::*;

    const LOW_S: &[u8] =
        include_bytes!("../../../test-vectors/psbt/signature-behavior/original-low-s.psbt");
    const HIGH_S: &[u8] =
        include_bytes!("../../../test-vectors/psbt/signature-behavior/equivalent-high-s.psbt");
    const CORRUPTED: &[u8] =
        include_bytes!("../../../test-vectors/psbt/signature-behavior/one-byte-corrupted.psbt");

    /// The only partial signature of input 0 and the item it answers.
    fn item_and_signature(file: &[u8]) -> (SigningItem, bitcoin::psbt::Psbt, Vec<u8>) {
        let decoded = psbt::decode(file).expect("stage 0.5 file decodes");
        let utxo = decoded.inputs[0]
            .witness_utxo
            .clone()
            .expect("witness_utxo");
        let (key, signature) = decoded.inputs[0]
            .partial_sigs
            .iter()
            .next()
            .map(|(key, signature)| (*key, *signature))
            .expect("partial signature");
        let mut cache = SighashCache::new(&decoded.unsigned_tx);
        let sighash =
            psbt::p2wpkh_sighash(&mut cache, 0, &utxo.script_pubkey, utxo.value).expect("sighash");
        let item = SigningItem {
            id: 0,
            path: oms_signer_api::DerivationPath::new(Vec::new()).expect("path"),
            sighash,
            expected_public_key: key.inner.serialize(),
            algorithm: SignatureAlgorithm::Ecdsa,
            bip86_output_key: None,
        };
        let der = signature.signature.serialize_der().to_vec();
        (item, decoded, der)
    }

    #[test]
    fn observer_runs_unlocked_and_allows_reentrant_duplicate_results() {
        let (item, _, signature) = item_and_signature(LOW_S);
        let result = ItemResult {
            id: item.id,
            outcome: Ok(Signature {
                algorithm: SignatureAlgorithm::Ecdsa,
                bytes: signature,
            }),
        };
        let plan = SigningPlan::new(vec![item]).expect("plan");
        let cancel = CancellationToken::new();
        let target = std::sync::OnceLock::<&Collector<'_>>::new();
        let events = Mutex::new(Vec::new());
        let observe = |progress| {
            let collector = target.get().expect("collector installed");
            assert!(
                collector.state.try_lock().is_ok(),
                "callback held collector lock"
            );
            collector.on_item(result.clone());
            events.lock().expect("events").push(progress);
        };
        let collector = Collector::new(&plan, &cancel, Some(&observe), 0, 1);
        assert!(target.set(&collector).is_ok());
        collector.on_item(result.clone());
        collector.on_item(result.clone());
        collector.on_item(ItemResult {
            id: 999,
            ..result.clone()
        });
        assert_eq!(
            *events.lock().expect("events"),
            vec![VerifiedProgress {
                completed: 1,
                total: 1
            }]
        );
        assert_eq!(collector.state.lock().expect("state").discarded, 3);
    }

    #[test]
    fn invalid_signature_never_notifies_progress() {
        let (item, _, _) = item_and_signature(LOW_S);
        let (_, _, broken) = item_and_signature(CORRUPTED);
        let plan = SigningPlan::new(vec![item]).expect("plan");
        let cancel = CancellationToken::new();
        let calls = std::sync::atomic::AtomicUsize::new(0);
        let observe = |_| {
            calls.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        };
        let collector = Collector::new(&plan, &cancel, Some(&observe), 0, 1);
        collector.on_item(ItemResult {
            id: 0,
            outcome: Ok(Signature {
                algorithm: SignatureAlgorithm::Ecdsa,
                bytes: broken,
            }),
        });
        assert_eq!(calls.load(std::sync::atomic::Ordering::SeqCst), 0);
        assert!(collector.finish().rejection.is_some());
    }

    #[test]
    fn concurrent_results_emit_ordered_counts() {
        let (item, _, signature) = item_and_signature(LOW_S);
        let mut items = Vec::new();
        for id in 0..3 {
            let mut item = item.clone();
            item.id = id;
            items.push(item);
        }
        let plan = SigningPlan::new(items).expect("plan");
        let cancel = CancellationToken::new();
        let events = Mutex::new(Vec::new());
        let observe = |progress| events.lock().expect("events").push(progress);
        let collector = Collector::new(&plan, &cancel, Some(&observe), 0, 3);
        std::thread::scope(|scope| {
            for id in 0..3 {
                let signature = signature.clone();
                let collector = &collector;
                scope.spawn(move || {
                    collector.on_item(ItemResult {
                        id,
                        outcome: Ok(Signature {
                            algorithm: SignatureAlgorithm::Ecdsa,
                            bytes: signature,
                        }),
                    })
                });
            }
        });
        assert_eq!(
            *events.lock().expect("events"),
            (1..=3)
                .map(|completed| VerifiedProgress {
                    completed,
                    total: 3
                })
                .collect::<Vec<_>>()
        );
    }

    #[test]
    fn high_s_signature_is_normalized_to_the_original_low_s() {
        let (item, original, low) = item_and_signature(LOW_S);
        let (high_item, _, high) = item_and_signature(HIGH_S);
        assert_eq!(item, high_item, "same key and sighash");
        assert_ne!(low, high, "the file really carries a different encoding");

        let ecdsa = |bytes: &[u8]| Signature {
            algorithm: SignatureAlgorithm::Ecdsa,
            bytes: bytes.to_vec(),
        };
        assert_eq!(verify(&item, &ecdsa(&low)), Some(ecdsa(&low)));
        assert_eq!(verify(&item, &ecdsa(&high)), Some(ecdsa(&low)));
        let (_, _, corrupted) = item_and_signature(CORRUPTED);
        assert_eq!(verify(&item, &ecdsa(&corrupted)), None);

        let exported = psbt::signatures_only(
            &original.unsigned_tx,
            [(0, item.expected_public_key, low.as_slice())],
        )
        .expect("export");
        let exported = psbt::decode(&exported).expect("decodes");
        assert_eq!(exported.unsigned_tx, original.unsigned_tx);
        assert_eq!(
            exported.inputs[0].partial_sigs,
            original.inputs[0].partial_sigs
        );
        let written = exported.inputs[0]
            .partial_sigs
            .values()
            .next()
            .expect("sig");
        assert_eq!(written.to_vec().last(), Some(&0x01), "DER + SIGHASH_ALL");
    }
}

#[cfg(test)]
mod single_sig_verification_tests {
    use super::*;
    #[test]
    fn official_taproot_signature_requires_the_output_key_and_exact_digest() {
        let vectors: serde_json::Value =
            serde_json::from_str(include_str!("../../../test-vectors/psbt/bip341.json")).unwrap();
        let case = &vectors["keyPathSpending"][0]["inputSpending"][0];
        let public = vectors["scriptPubKey"]
            .as_array()
            .unwrap()
            .iter()
            .find(|v| {
                v["given"]["internalPubkey"] == case["intermediary"]["internalPubkey"]
                    && v["given"]["scriptTree"].is_null()
            })
            .unwrap();
        let key = hex::decode(case["intermediary"]["internalPubkey"].as_str().unwrap()).unwrap();
        let mut compressed = [0; 33];
        compressed[0] = 2;
        compressed[1..].copy_from_slice(&key);
        let mut item = SigningItem {
            id: 0,
            path: "m/86h/0h/0h/0/0".parse().unwrap(),
            sighash: hex::decode(case["intermediary"]["sigHash"].as_str().unwrap())
                .unwrap()
                .try_into()
                .unwrap(),
            expected_public_key: compressed,
            algorithm: SignatureAlgorithm::Schnorr,
            bip86_output_key: Some(
                hex::decode(public["intermediary"]["tweakedPubkey"].as_str().unwrap())
                    .unwrap()
                    .try_into()
                    .unwrap(),
            ),
        };
        let signature = Signature {
            algorithm: SignatureAlgorithm::Schnorr,
            bytes: hex::decode(case["expected"]["witness"][0].as_str().unwrap()).unwrap()[..64]
                .to_vec(),
        };
        assert!(verify(&item, &signature).is_some());
        item.sighash[0] ^= 1;
        assert!(verify(&item, &signature).is_none());
        item.sighash[0] ^= 1;
        item.bip86_output_key = Some(key.try_into().unwrap());
        assert!(verify(&item, &signature).is_none());
        item.bip86_output_key = None;
        assert!(verify(&item, &signature).is_none());
    }
}
