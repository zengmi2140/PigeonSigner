use std::sync::atomic::{AtomicBool, AtomicU8, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;

use oms_signer_api::{CardChannel, ChannelError};

pub(super) fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

pub(super) const ENDED: u8 = 1;
pub(super) const SETUP_SENT: u8 = 2;
pub(super) const IMPORT_SENT: u8 = 4;
pub(super) const MATCHED: u8 = 8;
pub(super) const PIN_SENT: u8 = 16;
pub(super) const RANDOM_TAKEN: u8 = 32;
pub(super) const AUTHORIZATION_TAKEN: u8 = 64;

/// Cancellation, dispatch and success share one atomic ordering. A canceled
/// session cannot later change "seed not sent" into "seed sent" or "matched".
pub(super) struct Lifecycle(pub(super) AtomicU8, pub(super) Arc<Mutex<bool>>);

impl Lifecycle {
    pub(super) fn new() -> Self {
        Self(AtomicU8::new(0), Arc::new(Mutex::new(false)))
    }
    pub(super) fn has(&self, flag: u8) -> bool {
        self.0.load(Ordering::SeqCst) & flag != 0 || (flag & ENDED != 0 && *lock(&self.1))
    }
    pub(super) fn mark(&self, flag: u8) -> bool {
        // Release the shared gate before any platform call. Cancellation can
        // close in-flight work, but no new dispatch may reserve after it wins.
        let revoked = lock(&self.1);
        if *revoked {
            return false;
        }
        self.0
            .try_update(Ordering::SeqCst, Ordering::SeqCst, |flags| {
                (flags & ENDED == 0).then_some(flags | flag)
            })
            .is_ok()
    }
    pub(super) fn end(&self) {
        let mut revoked = lock(&self.1);
        *revoked = true;
        self.finish();
    }
    pub(super) fn finish(&self) {
        self.0.fetch_or(ENDED, Ordering::SeqCst);
    }
}

pub(super) struct Tap<'a> {
    pub(super) channel: &'a dyn CardChannel,
    pub(super) lifecycle: &'a Lifecycle,
    pub(super) sent: Option<u8>,
}

impl CardChannel for Tap<'_> {
    fn transmit(&self, command: &[u8]) -> Result<Vec<u8>, ChannelError> {
        if !self.lifecycle.mark(self.sent.unwrap_or(0)) {
            return Err(ChannelError::Disconnected);
        }
        let response = self.channel.transmit(command);
        if self.lifecycle.has(ENDED) {
            return Err(ChannelError::Disconnected);
        }
        response
    }
    fn is_connected(&self) -> bool {
        !self.lifecycle.has(ENDED) && self.channel.is_connected()
    }
    fn set_timeout(&self, timeout: Duration) -> Result<(), ChannelError> {
        self.channel.set_timeout(timeout)
    }
    fn close(&self) {
        self.channel.close();
    }
}

/// All close paths share ownership of one tap, including late error cleanup.
pub(super) struct Connection {
    pub(super) channel: Arc<dyn CardChannel>,
    pub(super) closed: AtomicBool,
}

impl CardChannel for Connection {
    fn transmit(&self, command: &[u8]) -> Result<Vec<u8>, ChannelError> {
        if self.closed.load(Ordering::SeqCst) {
            return Err(ChannelError::NotConnected);
        }
        self.channel.transmit(command)
    }
    fn is_connected(&self) -> bool {
        !self.closed.load(Ordering::SeqCst) && self.channel.is_connected()
    }
    fn set_timeout(&self, timeout: Duration) -> Result<(), ChannelError> {
        self.channel.set_timeout(timeout)
    }
    fn close(&self) {
        if !self.closed.swap(true, Ordering::SeqCst) {
            self.channel.close();
        }
    }
}
