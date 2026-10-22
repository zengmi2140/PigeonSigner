//! Test-only seed backend with a public fixed mnemonic and fault injection
//! (docs/02 section 6). Only a dev-dependency, except for the desktop `oms-cli`.
#![forbid(unsafe_code)]

use std::fmt;
use std::sync::Mutex;
use std::time::Duration;

use oms_signer_api::{
    AccountInfo, CancellationToken, Capabilities, DerivationPath, InterruptReason, ItemFailure,
    ItemResult, SignOutcome, SignProgressListener, Signer, SignerError, SigningPlan,
};
use oms_signer_seed::{Passphrase, SeedError, SeedSigner, WordIndices};

/// BIP39 test vector mnemonic. Public; never fund it.
pub const TEST_MNEMONIC: &str =
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
/// Word indices of [`TEST_MNEMONIC`] ("abandon" is 0, "about" is 3).
pub const TEST_WORD_INDICES: [u16; 12] = [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3];

/// Public signet integration fixture, authorized by its owner (approval A-014).
pub const INTEGRATION_WORD_INDICES: [u16; 12] = [
    75, 1208, 900, 1383, 1207, 1086, 929, 714, 513, 370, 1602, 1788,
];

/// Faults to inject. Each one-shot fault fires once and is then cleared, so a
/// resumed `sign` call after the fault runs normally.
#[derive(Debug, Clone, Default)]
pub struct Faults {
    /// Stop before the item at this 0-based position of the next plan, after
    /// delivering the earlier items. One-shot.
    pub interrupt_at: Option<(usize, InterruptReason)>,
    /// Report this failure for the item at this 0-based position instead of signing it. One-shot.
    pub fail_at: Option<(usize, ItemFailure)>,
    /// Return this error from the next `sign` call before any item. One-shot.
    pub sign_error: Option<SignerError>,
    /// Return this error from the next `get_account` call. One-shot.
    pub account_error: Option<SignerError>,
    /// Keep signing and reporting after cancellation, like a backend whose
    /// results arrive late. Persistent.
    pub ignore_cancellation: bool,
    /// Sleep before each item. Persistent.
    pub delay_per_item: Option<Duration>,
}

/// The seed backend instantiated with [`TEST_MNEMONIC`].
pub struct TestSeedSigner {
    inner: SeedSigner,
    faults: Mutex<Faults>,
}

impl TestSeedSigner {
    pub fn new() -> Self {
        Self::with_passphrase(b"")
    }

    /// Same mnemonic, different wallet: models a backend that is not the current wallet.
    pub fn with_passphrase(passphrase: &[u8]) -> Self {
        Self::from_word_indices(&TEST_WORD_INDICES, passphrase)
            .expect("fixed test mnemonic is valid")
    }

    /// A public fixture mnemonic other than [`TEST_MNEMONIC`], given as BIP39
    /// word indices (for example the wallets of third-party PSBT test vectors).
    pub fn from_word_indices(indices: &[u16], passphrase: &[u8]) -> Result<Self, SeedError> {
        let mut words = WordIndices::new();
        for index in indices {
            words.push(*index)?;
        }
        let passphrase = if passphrase.is_empty() {
            Passphrase::none()
        } else {
            Passphrase::from_bytes(passphrase.to_vec())
        };
        let inner = SeedSigner::new(&words, passphrase)?;
        Ok(Self {
            inner,
            faults: Mutex::new(Faults::default()),
        })
    }

    pub fn with_faults(self, faults: Faults) -> Self {
        self.set_faults(faults);
        self
    }

    /// Replaces the pending faults (for example between a failed and a resumed call).
    pub fn set_faults(&self, faults: Faults) {
        *self.lock_faults() = faults;
    }

    pub fn end_session(&self) {
        self.inner.end_session();
    }

    fn lock_faults(&self) -> std::sync::MutexGuard<'_, Faults> {
        match self.faults.lock() {
            Ok(guard) => guard,
            Err(poisoned) => poisoned.into_inner(),
        }
    }
}

impl Default for TestSeedSigner {
    fn default() -> Self {
        Self::new()
    }
}

impl fmt::Debug for TestSeedSigner {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("TestSeedSigner")
            .field("faults", &*self.lock_faults())
            .finish_non_exhaustive()
    }
}

impl Signer for TestSeedSigner {
    fn capabilities(&self) -> Capabilities {
        self.inner.capabilities()
    }

    fn get_account(&self, path: &DerivationPath) -> Result<AccountInfo, SignerError> {
        if let Some(error) = self.lock_faults().account_error.take() {
            return Err(error);
        }
        self.inner.get_account(path)
    }

    fn sign(
        &self,
        plan: &SigningPlan,
        listener: &dyn SignProgressListener,
        cancel: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        let (ignore_cancellation, delay) = {
            let mut faults = self.lock_faults();
            if let Some(error) = faults.sign_error.take() {
                return Err(error);
            }
            (faults.ignore_cancellation, faults.delay_per_item)
        };
        // A token the inner signer never sees cancelled, so late results keep coming.
        let never = CancellationToken::new();
        let inner_cancel = if ignore_cancellation { &never } else { cancel };
        for (position, item) in plan.items().iter().enumerate() {
            if inner_cancel.is_cancelled() {
                return Ok(SignOutcome::Cancelled);
            }
            {
                let mut faults = self.lock_faults();
                if let Some((at, reason)) = faults.interrupt_at
                    && at == position
                {
                    faults.interrupt_at = None;
                    return Ok(SignOutcome::Interrupted(reason));
                }
            }
            if let Some(delay) = delay {
                std::thread::sleep(delay);
            }
            let failure = {
                let mut faults = self.lock_faults();
                match faults.fail_at {
                    Some((at, failure)) if at == position => {
                        faults.fail_at = None;
                        Some(failure)
                    }
                    _ => None,
                }
            };
            if let Some(failure) = failure {
                listener.on_item(ItemResult {
                    id: item.id,
                    outcome: Err(failure),
                });
                continue;
            }
            let single = SigningPlan::new(vec![item.clone()]).map_err(|_| SignerError::Internal)?;
            match self.inner.sign(&single, listener, inner_cancel)? {
                SignOutcome::Completed => {}
                other => return Ok(other),
            }
        }
        Ok(SignOutcome::Completed)
    }
}

#[cfg(test)]
mod tests;
