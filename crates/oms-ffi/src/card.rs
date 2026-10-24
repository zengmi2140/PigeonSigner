//! UniFFI bridge from Android byte transport to the platform-neutral channel.
use oms_signer_api::{CardChannel as SignerCardChannel, ChannelError};
use std::sync::{
    Arc,
    atomic::{AtomicBool, Ordering},
};
use std::time::Duration;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Error)]
pub enum CardChannelError {
    NotConnected,
    Disconnected,
    Timeout,
    Transport,
}

impl std::fmt::Display for CardChannelError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Self::NotConnected => "no card connected",
            Self::Disconnected => "card connection lost",
            Self::Timeout => "card did not answer in time",
            Self::Transport => "card transport failed",
        })
    }
}

impl std::error::Error for CardChannelError {}

impl From<CardChannelError> for ChannelError {
    fn from(error: CardChannelError) -> Self {
        match error {
            CardChannelError::NotConnected => Self::NotConnected,
            CardChannelError::Disconnected => Self::Disconnected,
            CardChannelError::Timeout => Self::Timeout,
            CardChannelError::Transport => Self::Transport,
        }
    }
}

/// Synchronous byte-only platform transport. Call from a worker, never the UI thread.
#[uniffi::export(callback_interface)]
pub trait CardChannel: Send + Sync {
    fn transmit(&self, apdu: Vec<u8>) -> Result<Vec<u8>, CardChannelError>;
    fn is_connected(&self) -> bool;
    fn set_timeout(&self, timeout_ms: u32) -> Result<(), CardChannelError>;
    fn close(&self);
}

/// Owns one platform connection and exposes it through the existing signer API.
#[derive(uniffi::Object)]
pub struct CardChannelAdapter {
    channel: Box<dyn CardChannel>,
    closed: AtomicBool,
}

#[uniffi::export]
impl CardChannelAdapter {
    #[uniffi::constructor]
    pub fn new(channel: Box<dyn CardChannel>) -> Arc<Self> {
        Arc::new(Self {
            channel,
            closed: AtomicBool::new(false),
        })
    }
}

impl CardChannelAdapter {
    fn close_inner(&self) {
        if !self.closed.swap(true, Ordering::AcqRel) {
            self.channel.close();
        }
    }
}

impl SignerCardChannel for CardChannelAdapter {
    fn transmit(&self, apdu: &[u8]) -> Result<Vec<u8>, ChannelError> {
        if self.closed.load(Ordering::Acquire) {
            return Err(ChannelError::NotConnected);
        }
        self.channel
            .transmit(apdu.to_vec())
            .map_err(ChannelError::from)
    }

    fn is_connected(&self) -> bool {
        !self.closed.load(Ordering::Acquire) && self.channel.is_connected()
    }

    fn set_timeout(&self, timeout: Duration) -> Result<(), ChannelError> {
        if self.closed.load(Ordering::Acquire) {
            return Err(ChannelError::NotConnected);
        }
        let timeout_ms = u32::try_from(timeout.as_millis()).map_err(|_| ChannelError::Transport)?;
        if timeout_ms == 0 || Duration::from_millis(u64::from(timeout_ms)) != timeout {
            return Err(ChannelError::Transport);
        }
        self.channel
            .set_timeout(timeout_ms)
            .map_err(ChannelError::from)
    }

    fn close(&self) {
        self.close_inner();
    }
}

impl Drop for CardChannelAdapter {
    fn drop(&mut self) {
        self.close_inner();
    }
}

#[cfg(test)]
mod tests {
    use super::{CardChannelAdapter, CardChannelError};
    use oms_signer_api::{CardChannel as SignerCardChannel, ChannelError};
    use std::sync::{Arc, Mutex};
    use std::time::Duration;

    #[derive(Default)]
    struct Calls {
        apdus: Vec<Vec<u8>>,
        timeouts: Vec<u32>,
        closes: usize,
    }

    struct MockChannel {
        calls: Arc<Mutex<Calls>>,
        connected: bool,
        error: Option<CardChannelError>,
    }

    impl super::CardChannel for MockChannel {
        fn transmit(&self, apdu: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
            self.calls.lock().expect("calls lock").apdus.push(apdu);
            if let Some(error) = self.error {
                return Err(error);
            }
            Ok(vec![0xA1, 0x90, 0x00])
        }

        fn is_connected(&self) -> bool {
            self.connected
        }

        fn set_timeout(&self, timeout_ms: u32) -> Result<(), CardChannelError> {
            self.calls
                .lock()
                .expect("calls lock")
                .timeouts
                .push(timeout_ms);
            Ok(())
        }

        fn close(&self) {
            self.calls.lock().expect("calls lock").closes += 1;
        }
    }

    fn adapter(error: Option<CardChannelError>) -> (Arc<CardChannelAdapter>, Arc<Mutex<Calls>>) {
        let calls = Arc::new(Mutex::new(Calls::default()));
        let channel = MockChannel {
            calls: Arc::clone(&calls),
            connected: true,
            error,
        };
        (CardChannelAdapter::new(Box::new(channel)), calls)
    }

    #[test]
    fn returns_response_bytes_and_status_word_unchanged() {
        let (adapter, calls) = adapter(None);
        let response = adapter.transmit(&[0xB0, 0x7A]).expect("transmit");
        assert_eq!(response, [0xA1, 0x90, 0x00]);
        assert_eq!(calls.lock().expect("calls lock").apdus, [vec![0xB0, 0x7A]]);
    }

    #[test]
    fn preserves_each_platform_channel_error() {
        for (platform, expected) in [
            (CardChannelError::NotConnected, ChannelError::NotConnected),
            (CardChannelError::Disconnected, ChannelError::Disconnected),
            (CardChannelError::Timeout, ChannelError::Timeout),
            (CardChannelError::Transport, ChannelError::Transport),
        ] {
            let (adapter, _) = adapter(Some(platform));
            assert_eq!(adapter.transmit(&[0]), Err(expected));
        }
    }

    #[test]
    fn timeout_requires_a_positive_exact_android_millisecond_value() {
        let (adapter, calls) = adapter(None);
        adapter
            .set_timeout(Duration::from_millis(1_250))
            .expect("timeout applied");
        assert_eq!(calls.lock().expect("calls lock").timeouts, [1_250]);
        assert_eq!(
            adapter.set_timeout(Duration::ZERO),
            Err(ChannelError::Transport)
        );
        assert_eq!(
            adapter.set_timeout(Duration::from_nanos(1)),
            Err(ChannelError::Transport)
        );
        assert_eq!(
            adapter.set_timeout(Duration::from_millis(u64::from(u32::MAX) + 1)),
            Err(ChannelError::Transport)
        );
        assert_eq!(calls.lock().expect("calls lock").timeouts, [1_250]);
    }

    #[test]
    fn close_is_idempotent_and_blocks_later_calls() {
        let (adapter, calls) = adapter(None);
        adapter.close();
        adapter.close();
        assert!(!adapter.is_connected());
        assert_eq!(adapter.transmit(&[0x00]), Err(ChannelError::NotConnected));
        assert_eq!(
            adapter.set_timeout(Duration::from_millis(100)),
            Err(ChannelError::NotConnected)
        );
        let calls = calls.lock().expect("calls lock");
        assert_eq!(calls.closes, 1);
        assert!(calls.apdus.is_empty());
        assert!(calls.timeouts.is_empty());
    }
}
