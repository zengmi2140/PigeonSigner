//! Run core signing with exclusive local Flow ownership and independent cancellation.
use crate::secret::SessionPin;
use crate::{SessionError, Transaction, WalletSession};
use oms_core::{Flow, FlowError, FlowState, VerifiedProgress, WalletError};
use oms_signer_api::{InterruptReason, SignerError};
use std::sync::{
    Arc,
    atomic::{AtomicU64, Ordering},
};

static NEXT_SESSION: AtomicU64 = AtomicU64::new(1);
pub(crate) fn next_session_id() -> Result<u64, SessionError> {
    NEXT_SESSION
        .try_update(Ordering::SeqCst, Ordering::SeqCst, |n| n.checked_add(1))
        .map_err(|_| SessionError::Internal)
}
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum SignState {
    Review,
    Authorizing,
    Signing,
    Interrupted,
    Export,
    Rejected,
    Closed,
}
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SignProgress {
    pub session_id: u64,
    pub transaction_id: u64,
    pub completed: u32,
    pub total: u32,
}
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SignSnapshot {
    pub state: SignState,
    pub progress: SignProgress,
    pub reason: Option<String>,
}
#[uniffi::export(callback_interface)]
pub trait TransactionObserver: Send + Sync {
    fn on_progress(&self, progress: SignProgress);
}

pub(crate) fn initial_status(flow: &Flow, session: u64, transaction: u64) -> SignSnapshot {
    let (state, reason) = match flow.state() {
        FlowState::Import | FlowState::Review => (SignState::Review, None),
        FlowState::Authorizing => (SignState::Authorizing, None),
        FlowState::Signing => (SignState::Signing, None),
        FlowState::Interrupted(reason) => (SignState::Interrupted, Some(format!("{reason:?}"))),
        FlowState::Export => (SignState::Export, None),
        FlowState::Rejected(reason) => (SignState::Rejected, Some(reason.to_string())),
        FlowState::Closed => (SignState::Closed, None),
    };
    SignSnapshot {
        state,
        reason,
        progress: SignProgress {
            session_id: session,
            transaction_id: transaction,
            completed: flow.verified_signatures().len() as u32,
            total: flow
                .signing_plan()
                .or_else(|| flow.transaction().map(oms_core::ReviewedTransaction::plan))
                .map_or(0, |p| p.items().len() as u32),
        },
    }
}

impl WalletSession {
    pub(crate) fn terminate(&self, expected: Option<u64>) -> Result<(), SessionError> {
        let state = {
            let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(expected) = expected {
                if state.is_none() {
                    return Err(SessionError::SessionEnded);
                }
                if self.revision.load(Ordering::SeqCst) != expected {
                    return Err(SessionError::InvalidState);
                }
            }
            let _ = self
                .revision
                .try_update(Ordering::SeqCst, Ordering::SeqCst, |n| {
                    Some(n.saturating_add(1))
                });
            state.take()
        };
        if let Some(state) = state {
            if let Some(cancel) = state.active {
                cancel.cancel();
            }
            state.backend.end_session(state.running);
        }
        Ok(())
    }
}
struct Running<'a>(&'a Transaction);
impl Drop for Running<'_> {
    fn drop(&mut self) {
        let mut state = self.0.owner.state.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(state) = state.as_mut() {
            state.running = false;
        }
    }
}

#[uniffi::export]
impl Transaction {
    /// Confirms the reviewed transaction and binds its `SigningPlan` prior to backend authorization.
    pub fn confirm(&self, expected_id: u64) -> Result<SignSnapshot, SessionError> {
        let state_guard = self
            .owner
            .state
            .lock()
            .map_err(|_| SessionError::Internal)?;
        let state = state_guard.as_ref().ok_or(SessionError::SessionEnded)?;
        self.verify_revision_and_idle(expected_id, state)?;
        let mut status = self.status.lock().map_err(|_| SessionError::Internal)?;
        if status.state != SignState::Review {
            return Err(SessionError::InvalidState);
        }
        let mut flow_guard = self.flow.lock().map_err(|_| SessionError::Internal)?;
        let flow = flow_guard.as_mut().ok_or(SessionError::Busy)?;
        flow.confirm().map_err(|_| SessionError::InvalidState)?;
        let snapshot = initial_status(flow, self.owner.id, self.revision);
        *status = snapshot.clone();
        Ok(snapshot)
    }

    /// Cancels backend authorization before any signature is verified and returns to `Review`.
    pub fn cancel_authorization(&self, expected_id: u64) -> Result<SignSnapshot, SessionError> {
        let state_guard = self
            .owner
            .state
            .lock()
            .map_err(|_| SessionError::Internal)?;
        let state = state_guard.as_ref().ok_or(SessionError::SessionEnded)?;
        self.verify_revision_and_idle(expected_id, state)?;
        let mut status = self.status.lock().map_err(|_| SessionError::Internal)?;
        if status.state != SignState::Authorizing {
            return Err(SessionError::InvalidState);
        }
        let mut flow_guard = self.flow.lock().map_err(|_| SessionError::Internal)?;
        let flow = flow_guard.as_mut().ok_or(SessionError::Busy)?;
        flow.cancel_authorization()
            .map_err(|_| SessionError::InvalidState)?;
        state.backend.forget_pin();
        let snapshot = initial_status(flow, self.owner.id, self.revision);
        *status = snapshot.clone();
        Ok(snapshot)
    }

    /// Single-tap card signing after `confirm`: ① handshake -> ② single PIN -> ③ capability
    /// check + single `get_account` comparison -> ④ per-item signing + verification.
    pub fn sign_with_card(
        &self,
        expected_id: u64,
        channel: Arc<crate::CardChannelAdapter>,
        pin: Arc<crate::PendingCardPin>,
        observer: Box<dyn TransactionObserver>,
    ) -> Result<SignSnapshot, SessionError> {
        self.run_with_card_using(
            expected_id,
            false,
            channel,
            Some(pin),
            observer,
            crate::card_family::authorize_locked,
        )
    }

    /// Single-tap card resume after `Interrupted`: uses either the supplied PIN or the
    /// transaction-scoped resume PIN retained from an interrupted tap of this exact transaction.
    pub fn resume_with_card(
        &self,
        expected_id: u64,
        channel: Arc<crate::CardChannelAdapter>,
        pin: Option<Arc<crate::PendingCardPin>>,
        observer: Box<dyn TransactionObserver>,
    ) -> Result<SignSnapshot, SessionError> {
        self.run_with_card_using(
            expected_id,
            true,
            channel,
            pin,
            observer,
            crate::card_family::authorize_locked,
        )
    }

    pub fn cancel(&self) -> Result<(), SessionError> {
        self.owner.terminate(Some(self.revision))
    }
    /// Discard a review/export without ending the wallet session.
    pub fn discard_review(&self) -> Result<(), SessionError> {
        let state = self
            .owner
            .state
            .lock()
            .map_err(|_| SessionError::Internal)?;
        let state = state.as_ref().ok_or(SessionError::SessionEnded)?;
        if self.owner.revision.load(Ordering::SeqCst) != self.revision {
            return Err(SessionError::InvalidState);
        }
        if state.running {
            return Err(SessionError::Busy);
        }
        self.cancel.cancel();
        state.backend.forget_pin();
        if let Some(flow) = self
            .flow
            .lock()
            .map_err(|_| SessionError::Internal)?
            .as_mut()
        {
            flow.close();
        }
        Ok(())
    }
    pub fn status(&self) -> Result<SignSnapshot, SessionError> {
        let mut snapshot = self
            .status
            .lock()
            .map_err(|_| SessionError::Internal)?
            .clone();
        if self.cancel.is_cancelled() {
            snapshot.state = SignState::Closed;
            snapshot.reason = None;
        }
        Ok(snapshot)
    }
    pub fn signed_psbt(&self) -> Result<Vec<u8>, SessionError> {
        let state = self
            .owner
            .state
            .lock()
            .map_err(|_| SessionError::Internal)?;
        if state.is_none() {
            return Err(SessionError::SessionEnded);
        }
        if self.cancel.is_cancelled() || self.owner.revision.load(Ordering::SeqCst) != self.revision
        {
            return Err(SessionError::InvalidState);
        }
        let flow = self.flow.lock().map_err(|_| SessionError::Internal)?;
        flow.as_ref()
            .ok_or(SessionError::Busy)?
            .signed_psbt()
            .map_err(|_| SessionError::InvalidState)
    }
}

impl Transaction {
    fn verify_revision_and_idle(
        &self,
        expected: u64,
        state: &crate::secret::WalletState,
    ) -> Result<(), SessionError> {
        if expected != self.revision
            || self.owner.revision.load(Ordering::SeqCst) != self.revision
            || self.cancel.is_cancelled()
        {
            return Err(SessionError::InvalidState);
        }
        if state.running {
            return Err(SessionError::Busy);
        }
        Ok(())
    }

    fn mark_signing_status(&self, flow: &Flow) {
        *self.status.lock().unwrap_or_else(|e| e.into_inner()) = SignSnapshot {
            state: SignState::Signing,
            progress: SignProgress {
                session_id: self.owner.id,
                transaction_id: self.revision,
                completed: flow.verified_signatures().len() as u32,
                total: flow
                    .signing_plan()
                    .or_else(|| flow.transaction().map(oms_core::ReviewedTransaction::plan))
                    .map_or(0, |p| p.items().len() as u32),
            },
            reason: None,
        };
    }

    fn report_progress(
        &self,
        active: bool,
        observer: &dyn TransactionObserver,
        p: VerifiedProgress,
    ) {
        if !active
            || self.cancel.is_cancelled()
            || self.owner.revision.load(Ordering::SeqCst) != self.revision
        {
            return;
        }
        let event = SignProgress {
            session_id: self.owner.id,
            transaction_id: self.revision,
            completed: p.completed,
            total: p.total,
        };
        self.status
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .progress = event.clone();
        observer.on_progress(event);
    }

    fn record_verified_tx(&self, flow: &Flow) {
        if !flow.verified_signatures().is_empty()
            && let Ok(mut guard) = self.owner.state.lock()
            && let Some(state) = guard.as_mut()
        {
            state.tx_guard.record_flow(flow);
        }
    }

    fn is_card_tap_current(
        &self,
        state: &crate::secret::WalletState,
        backend: &Arc<crate::backend::CardBackend>,
        generation: u64,
    ) -> bool {
        state.running
            && self.owner.revision.load(Ordering::SeqCst) == self.revision
            && !self.cancel.is_cancelled()
            && Arc::ptr_eq(&state.backend, backend)
            && backend.is_generation_current(generation)
    }

    pub(crate) fn run_with_card_using<F>(
        &self,
        expected: u64,
        resume: bool,
        channel: Arc<crate::CardChannelAdapter>,
        entered_pin: Option<Arc<crate::PendingCardPin>>,
        observer: Box<dyn TransactionObserver>,
        authorize_fn: F,
    ) -> Result<SignSnapshot, SessionError>
    where
        F: FnOnce(
            &crate::card_family::CardIdentity,
            Arc<crate::CardChannelAdapter>,
            &SessionPin,
        ) -> Result<Arc<crate::backend::CardAuthorization>, SessionError>,
    {
        let expected_state = if resume {
            SignState::Interrupted
        } else {
            SignState::Authorizing
        };

        enum PinSource {
            User(Arc<SessionPin>),
            Stored(Arc<SessionPin>),
        }
        impl PinSource {
            fn arc(&self) -> Arc<SessionPin> {
                match self {
                    Self::User(pin) | Self::Stored(pin) => Arc::clone(pin),
                }
            }
            fn entered_by_user(&self) -> bool {
                matches!(self, Self::User(_))
            }
        }

        // Preflight checks never disturb an already retained transaction resume PIN.
        let (backend, generation, previous, pin_source, wallet_account_type) = {
            let mut guard = self
                .owner
                .state
                .lock()
                .map_err(|_| SessionError::Internal)?;
            let setup = (|| {
                let state = guard.as_mut().ok_or(SessionError::SessionEnded)?;
                self.verify_revision_and_idle(expected, state)?;
                let backend = Arc::clone(&state.backend);
                let status_state = self
                    .status
                    .lock()
                    .map_err(|_| SessionError::Internal)?
                    .state;
                if status_state != expected_state {
                    return Err(SessionError::InvalidState);
                }
                let pin_source = if let Some(pending) = entered_pin {
                    PinSource::User(Arc::new(pending.take()?))
                } else if resume {
                    PinSource::Stored(backend.session_pin_for_transaction(self.revision)?)
                } else {
                    return Err(SessionError::CardAuthorizationRequired);
                };
                let (generation, previous) = backend.begin_authorization()?;
                backend
                    .track_pending_channel(generation, Arc::clone(&channel))
                    .map_err(|_| SessionError::InvalidState)?;
                state.running = true;
                let account_type = crate::AccountType::from(state.wallet.account_type());
                Ok((backend, generation, previous, pin_source, account_type))
            })();
            match setup {
                Ok(values) => values,
                Err(error) => {
                    drop(guard);
                    oms_signer_api::CardChannel::close(channel.as_ref());
                    return Err(error);
                }
            }
        };

        let _running = Running(self);
        previous.close(true);
        let pin = pin_source.arc();
        let pin_from_user = pin_source.entered_by_user();

        // Step ① (zero-PIN handshake & locked card identity) + Step ② (single VERIFY_PIN).
        let authorization = match authorize_fn(&backend.identity, Arc::clone(&channel), &pin) {
            Ok(authorization) => authorization,
            Err(error) => {
                oms_signer_api::CardChannel::close(channel.as_ref());
                let guard = self.owner.state.lock().unwrap_or_else(|e| e.into_inner());
                if let Some(state) = guard.as_ref()
                    && self.is_card_tap_current(state, &backend, generation)
                    && (!resume || pin_from_user || !crate::session::session_pin_survives(&error))
                {
                    backend.forget_pin();
                }
                return Err(error);
            }
        };

        // Install tap authorization & lease so cancellation or end_session can abort in-flight I/O.
        let install_result = {
            let guard = self
                .owner
                .state
                .lock()
                .map_err(|_| SessionError::Internal)?;
            let valid = guard
                .as_ref()
                .is_some_and(|state| self.is_card_tap_current(state, &backend, generation));
            if !valid {
                Err(SessionError::InvalidState)
            } else {
                backend
                    .install_authorization(generation, Arc::clone(&authorization))
                    .map_err(|_| SessionError::InvalidState)
            }
        };
        if let Err(error) = install_result {
            authorization.close(true);
            backend.forget_pin();
            return Err(error);
        }
        let lease = match backend.lease() {
            Ok(lease) => lease,
            Err(error) => {
                self.owner.close_card_authorization_after_operation();
                backend.forget_pin();
                return Err(error);
            }
        };

        let mut flow = self
            .flow
            .lock()
            .map_err(|_| SessionError::Internal)?
            .take()
            .ok_or(SessionError::Busy)?;

        // Step ③: live capability check + single get_account comparison, then Step ④: signing.
        let supported_types = crate::session::account_types(lease.signer.as_ref());
        let mut interruption = None;
        let mut refusal = None;
        let result = if !supported_types.contains(&wallet_account_type) {
            refusal = Some("当前卡片不支持所选账户类型，已拒绝签名。".to_owned());
            Err(SessionError::InvalidAccount)
        } else {
            let auth_result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                if resume && matches!(flow.state(), FlowState::Interrupted(_)) {
                    flow.resume()?;
                }
                flow.authorize(lease.signer.as_ref())
            }));
            match auth_result {
                Ok(Ok(())) => {
                    self.mark_signing_status(&flow);
                    let progress = |p: VerifiedProgress| {
                        self.report_progress(lease.is_current(), observer.as_ref(), p);
                    };
                    let sign_result =
                        std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                            flow.sign_with_progress(lease.signer.as_ref(), &self.cancel, &progress)
                        }));
                    match sign_result {
                        Ok(inner) => inner.map_err(|_| SessionError::Internal),
                        Err(_) => {
                            self.owner.end_session();
                            Err(SessionError::Internal)
                        }
                    }
                }
                Ok(Err(FlowError::Wallet(error)))
                    if matches!(flow.state(), FlowState::Authorizing) =>
                {
                    match error {
                        WalletError::Backend(SignerError::Disconnected) => {
                            interruption = Some(InterruptReason::Disconnected);
                            Ok(())
                        }
                        WalletError::Backend(SignerError::Timeout) => {
                            interruption = Some(InterruptReason::Timeout);
                            Ok(())
                        }
                        other => {
                            let mapped = crate::backend::map_card_wallet_error(other);
                            refusal = Some(mapped.to_string());
                            Err(mapped)
                        }
                    }
                }
                Ok(Err(_)) => Err(SessionError::Internal),
                Err(_) => {
                    self.owner.end_session();
                    Err(SessionError::Internal)
                }
            }
        };

        // Normal teardown must win the generation change. An earlier revocation can
        // synthesize Disconnected, but it cannot grant a resume PIN.
        let tap_settled = backend.begin_authorization().is_ok_and(|(next, revoked)| {
            revoked.close(true);
            next.checked_sub(1) == Some(generation)
        });
        self.record_verified_tx(&flow);
        let flow_interruption = match flow.state() {
            FlowState::Interrupted(reason) => Some(*reason),
            _ => None,
        };
        let post_pin_authorization_required =
            flow_interruption == Some(InterruptReason::AuthorizationRequired);
        let retainable_interruption = interruption.or(flow_interruption);
        if post_pin_authorization_required {
            refusal = Some("卡片授权已失效，本次签名已停止。".to_owned());
        }

        // Serialize final PIN retention with session termination/account replacement.
        // If termination wins this lock, the tap cannot put a resume PIN back afterward;
        // if this tap wins, termination waits and then erases the PIN itself.
        let owner_state = self.owner.state.lock().unwrap_or_else(|e| e.into_inner());
        let transaction_current = owner_state.as_ref().is_some_and(|state| {
            state.running
                && self.owner.revision.load(Ordering::SeqCst) == self.revision
                && !self.cancel.is_cancelled()
                && Arc::ptr_eq(&state.backend, &backend)
        });
        let closed = !transaction_current;
        // Authorization loss after PIN verification ends this card transaction. Keep
        // the generic core interruption contract intact, but do not offer this tap
        // for another authorization attempt through the card-specific FFI.
        if closed || result.is_err() || post_pin_authorization_required {
            flow.close();
        }
        let mut snapshot = initial_status(&flow, self.owner.id, self.revision);
        if !closed {
            if let Some(reason) = interruption {
                // Keep flow in Authorizing so resume repeats the Step ③ account recheck.
                snapshot.state = SignState::Interrupted;
                snapshot.reason = Some(format!("{reason:?}"));
            } else if let Some(reason) = refusal {
                snapshot.state = SignState::Rejected;
                snapshot.reason = Some(reason);
            }
        }
        // Only typed transport interruptions after Step ② retain a tx-scoped PIN.
        // This includes Disconnected/Timeout from the Step ③ account recheck above.
        let retain_pin = !closed
            && result.is_ok()
            && snapshot.state == SignState::Interrupted
            && matches!(
                retainable_interruption,
                Some(InterruptReason::Disconnected | InterruptReason::Timeout)
            )
            && tap_settled
            && backend.identity.retains_pin();
        if retain_pin {
            backend.remember_pin_for_transaction(Arc::clone(&pin), self.revision);
        } else {
            backend.forget_pin();
        }
        *self.flow.lock().unwrap_or_else(|e| e.into_inner()) = Some(flow);
        *self.status.lock().unwrap_or_else(|e| e.into_inner()) = snapshot.clone();
        drop(owner_state);
        result.map(|()| snapshot)
    }
}
