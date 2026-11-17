//! Run core signing with exclusive local Flow ownership and independent cancellation.
use crate::{SessionError, Transaction, WalletSession};
use oms_core::{Flow, FlowError, FlowState, VerifiedProgress, WalletError};
use oms_signer_api::{InterruptReason, SignerError};
use std::sync::atomic::{AtomicU64, Ordering};

static NEXT_SESSION: AtomicU64 = AtomicU64::new(1);
pub(crate) fn next_session_id() -> Result<u64, SessionError> {
    NEXT_SESSION
        .try_update(Ordering::SeqCst, Ordering::SeqCst, |n| n.checked_add(1))
        .map_err(|_| SessionError::Internal)
}
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum SignState {
    Review,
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
        FlowState::Authorizing | FlowState::Signing => (SignState::Signing, None),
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
                .transaction()
                .map_or(0, |t| t.plan().items().len() as u32),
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
    /// Blocking worker call; Kotlin must invoke off its UI thread.
    pub fn sign(
        &self,
        expected_id: u64,
        observer: Box<dyn TransactionObserver>,
    ) -> Result<(), SessionError> {
        self.run(expected_id, false, observer)
    }
    pub fn resume(
        &self,
        expected_id: u64,
        observer: Box<dyn TransactionObserver>,
    ) -> Result<(), SessionError> {
        self.run(expected_id, true, observer)
    }
    pub fn cancel(&self) -> Result<(), SessionError> {
        self.owner.terminate(Some(self.revision))
    }
    /// Discard a review/export without ending the seed session.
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
    fn run(
        &self,
        expected: u64,
        resume: bool,
        observer: Box<dyn TransactionObserver>,
    ) -> Result<(), SessionError> {
        let lease = {
            let mut guard = self
                .owner
                .state
                .lock()
                .map_err(|_| SessionError::Internal)?;
            let state = guard.as_mut().ok_or(SessionError::SessionEnded)?;
            if expected != self.revision
                || self.owner.revision.load(Ordering::SeqCst) != self.revision
                || self.cancel.is_cancelled()
            {
                return Err(SessionError::InvalidState);
            }
            if state.running {
                return Err(SessionError::Busy);
            }
            let status = self.status.lock().map_err(|_| SessionError::Internal)?;
            if status.state
                != if resume {
                    SignState::Interrupted
                } else {
                    SignState::Review
                }
            {
                return Err(SessionError::InvalidState);
            }
            let lease = state.backend.lease()?;
            state.running = true;
            lease
        };
        let _running = Running(self);
        let mut flow = self
            .flow
            .lock()
            .map_err(|_| SessionError::Internal)?
            .take()
            .ok_or(SessionError::Busy)?;
        self.status
            .lock()
            .map_err(|_| SessionError::Internal)?
            .state = SignState::Signing;
        let progress = |p: VerifiedProgress| {
            if !lease.is_current()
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
        };
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            if resume {
                if matches!(flow.state(), FlowState::Interrupted(_)) {
                    flow.resume()?;
                } else if !matches!(flow.state(), FlowState::Authorizing) {
                    return Err(oms_core::FlowError::InvalidTransition(flow.state().clone()));
                }
            } else {
                flow.confirm()?;
            }
            flow.authorize(lease.signer.as_ref())?;
            flow.sign_with_progress(lease.signer.as_ref(), &self.cancel, &progress)
        }));
        let mut interruption = None;
        let mut refusal = None;
        let result = match result {
            Ok(Err(FlowError::Wallet(error)))
                if lease.is_card() && matches!(flow.state(), FlowState::Authorizing) =>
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
                    error => {
                        let error = crate::backend::map_card_wallet_error(error);
                        if lease.is_current()
                            && !self.cancel.is_cancelled()
                            && self.owner.revision.load(Ordering::SeqCst) == self.revision
                        {
                            self.owner.forget_card_session_pin();
                        }
                        refusal = Some(error.to_string());
                        Err(error)
                    }
                }
            }
            Ok(result) => result.map_err(|_| SessionError::Internal),
            Err(_) => {
                self.owner.end_session();
                Err(SessionError::Internal)
            }
        };
        if lease.is_card() {
            self.owner.close_card_authorization_after_operation();
        }
        if !flow.verified_signatures().is_empty()
            && let Ok(mut guard) = self.owner.state.lock()
            && let Some(state) = guard.as_mut()
        {
            state.tx_guard.record_flow(&flow);
        }
        let closed = self.cancel.is_cancelled()
            || self.owner.revision.load(Ordering::SeqCst) != self.revision;
        if closed || result.is_err() {
            flow.close();
        }
        let mut snapshot = initial_status(&flow, self.owner.id, self.revision);
        if !closed {
            if let Some(reason) = interruption {
                // Keep the flow at Authorizing so resume repeats the account check.
                snapshot.state = SignState::Interrupted;
                snapshot.reason = Some(format!("{reason:?}"));
            } else if let Some(reason) = refusal {
                snapshot.state = SignState::Rejected;
                snapshot.reason = Some(reason);
            }
        }
        *self.flow.lock().unwrap_or_else(|e| e.into_inner()) = Some(flow);
        *self.status.lock().unwrap_or_else(|e| e.into_inner()) = snapshot;
        result
    }
}
