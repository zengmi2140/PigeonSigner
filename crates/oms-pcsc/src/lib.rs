//! PC/SC implementation of `CardChannel` for desktop development with a USB reader
//! (docs/03 section 4). Used by `oms-cli` and hardware tests only; never part of the
//! phone release dependency graph.
#![forbid(unsafe_code)]

use std::ffi::{CStr, CString};
use std::sync::{Mutex, MutexGuard};
use std::time::Duration;

use oms_signer_api::{CardChannel, ChannelError};
use zeroize::Zeroizing;

/// Errors reported while locating and opening a PC/SC reader.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum PcscError {
    #[error("reader not found")]
    ReaderNotFound,
    #[error("reader is unavailable")]
    ReaderUnavailable,
    #[error("no card present in reader")]
    NoCard,
    #[error("card is unavailable")]
    CardUnavailable,
    #[error("PC/SC operation failed")]
    Transport,
    #[error("PC/SC operation timed out")]
    Timeout,
}

impl From<pcsc::Error> for PcscError {
    fn from(error: pcsc::Error) -> Self {
        match error {
            pcsc::Error::Timeout => Self::Timeout,
            pcsc::Error::UnknownReader | pcsc::Error::NoReadersAvailable => Self::ReaderNotFound,
            pcsc::Error::ReaderUnavailable => Self::ReaderUnavailable,
            pcsc::Error::NoSmartcard | pcsc::Error::RemovedCard => Self::NoCard,
            pcsc::Error::ResetCard | pcsc::Error::UnresponsiveCard | pcsc::Error::UnpoweredCard => {
                Self::CardUnavailable
            }
            _ => Self::Transport,
        }
    }
}

/// Lists the reader names currently visible to the PC/SC resource manager.
///
/// An empty vector means the service is available but no readers are present.
pub fn list_readers() -> Result<Vec<String>, PcscError> {
    let context = pcsc::Context::establish(pcsc::Scope::User).map_err(PcscError::from)?;
    context
        .list_readers_owned()
        .map_err(PcscError::from)?
        .into_iter()
        .map(|reader| {
            reader
                .to_str()
                .map(str::to_owned)
                .map_err(|_| PcscError::Transport)
        })
        .collect()
}

/// A serialized PC/SC connection implementing the platform-neutral APDU channel.
pub struct PcscChannel {
    card: Mutex<Option<Box<dyn CardTransport>>>,
}

impl PcscChannel {
    /// Connects exclusively to the named reader, preventing other PC/SC clients
    /// from interleaving commands with a stateful card protocol session.
    pub fn connect(reader_name: &str) -> Result<Self, PcscError> {
        let context = pcsc::Context::establish(pcsc::Scope::User).map_err(PcscError::from)?;
        let readers = context.list_readers_owned().map_err(PcscError::from)?;
        let reader = select_reader(&readers, reader_name)?;
        let card = context
            .connect(reader, pcsc::ShareMode::Exclusive, pcsc::Protocols::ANY)
            .map_err(PcscError::from)?;

        Ok(Self {
            card: Mutex::new(Some(Box::new(PcscCardTransport { card: Some(card) }))),
        })
    }

    fn lock_card(&self) -> Result<MutexGuard<'_, Option<Box<dyn CardTransport>>>, ChannelError> {
        self.card.lock().map_err(|_| ChannelError::Transport)
    }

    #[cfg(test)]
    fn from_transport_for_test(transport: Box<dyn CardTransport>) -> Self {
        Self {
            card: Mutex::new(Some(transport)),
        }
    }
}

impl CardChannel for PcscChannel {
    fn transmit(&self, apdu: &[u8]) -> Result<Vec<u8>, ChannelError> {
        let mut card = self.lock_card()?;
        let Some(transport) = card.as_mut() else {
            return Err(ChannelError::NotConnected);
        };

        if apdu.len() > u32::MAX as usize {
            let transport = card.take();
            drop(card);
            disconnect(transport);
            return Err(ChannelError::Transport);
        }

        match transport.transmit(apdu) {
            Ok(response) if response.len() >= 2 => Ok(response),
            Ok(_) => {
                let transport = card.take();
                drop(card);
                disconnect(transport);
                Err(ChannelError::Transport)
            }
            Err(error) => {
                let channel_error = map_channel_error(error);
                let transport = card.take();
                drop(card);
                disconnect(transport);
                Err(channel_error)
            }
        }
    }

    fn is_connected(&self) -> bool {
        self.card.lock().map(|card| card.is_some()).unwrap_or(false)
    }

    /// PC/SC 2.9.0 exposes no per-connection or per-call timeout setter.
    /// The resource manager and reader driver control an in-flight call's
    /// duration, so this adapter cannot guarantee a caller-supplied deadline.
    fn set_timeout(&self, _timeout: Duration) -> Result<(), ChannelError> {
        let card = self.lock_card()?;
        if card.is_none() {
            Err(ChannelError::NotConnected)
        } else {
            Err(ChannelError::Transport)
        }
    }

    fn close(&self) {
        let transport = match self.card.lock() {
            Ok(mut card) => card.take(),
            Err(poisoned) => poisoned.into_inner().take(),
        };
        disconnect(transport);
    }
}

impl Drop for PcscChannel {
    fn drop(&mut self) {
        self.close();
    }
}

fn disconnect(transport: Option<Box<dyn CardTransport>>) {
    if let Some(mut transport) = transport {
        let _ = transport.disconnect_leave();
    }
}

fn preserve_no_reset_on_disconnect_error<T>(
    result: Result<(), (T, pcsc::Error)>,
) -> Result<(), pcsc::Error> {
    match result {
        Ok(()) => Ok(()),
        Err((handle, error)) => {
            // Dropping pcsc::Card defaults to Disposition::ResetCard. On a
            // failed LeaveCard disconnect, keep the handle until process exit.
            std::mem::forget(handle);
            Err(error)
        }
    }
}

fn select_reader<'a>(readers: &'a [CString], requested_name: &str) -> Result<&'a CStr, PcscError> {
    readers
        .iter()
        .find(|reader| reader.as_bytes() == requested_name.as_bytes())
        .map(CString::as_c_str)
        .ok_or(PcscError::ReaderNotFound)
}

fn map_channel_error(error: pcsc::Error) -> ChannelError {
    match PcscError::from(error) {
        PcscError::Timeout => ChannelError::Timeout,
        PcscError::NoCard
        | PcscError::CardUnavailable
        | PcscError::ReaderNotFound
        | PcscError::ReaderUnavailable => ChannelError::Disconnected,
        PcscError::Transport => ChannelError::Transport,
    }
}

trait CardTransport: Send {
    fn transmit(&mut self, apdu: &[u8]) -> Result<Vec<u8>, pcsc::Error>;
    fn disconnect_leave(&mut self) -> Result<(), pcsc::Error>;
}

struct PcscCardTransport {
    card: Option<pcsc::Card>,
}

impl CardTransport for PcscCardTransport {
    fn transmit(&mut self, apdu: &[u8]) -> Result<Vec<u8>, pcsc::Error> {
        let card = self.card.as_ref().ok_or(pcsc::Error::InvalidHandle)?;
        let mut response = Zeroizing::new([0u8; pcsc::MAX_BUFFER_SIZE]);
        card.transmit2(apdu, response.as_mut_slice())
            .map(|response| response.to_vec())
            .map_err(|(error, _)| error)
    }

    fn disconnect_leave(&mut self) -> Result<(), pcsc::Error> {
        let Some(card) = self.card.take() else {
            return Ok(());
        };
        preserve_no_reset_on_disconnect_error(card.disconnect(pcsc::Disposition::LeaveCard))
    }
}

#[cfg(test)]
mod tests {
    use std::ffi::CString;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::sync::{Arc, Barrier, Condvar, Mutex};
    use std::thread;
    use std::time::Duration;

    use oms_signer_api::{CardChannel, ChannelError};

    use super::{CardTransport, PcscChannel, PcscError};

    #[derive(Default)]
    struct FakeState {
        apdus: Vec<Vec<u8>>,
        response: Vec<u8>,
        error: Option<pcsc::Error>,
        disconnect_count: usize,
    }

    struct FakeTransport(Arc<Mutex<FakeState>>);

    impl CardTransport for FakeTransport {
        fn transmit(&mut self, apdu: &[u8]) -> Result<Vec<u8>, pcsc::Error> {
            let mut state = self.0.lock().expect("fake state lock");
            state.apdus.push(apdu.to_vec());
            match state.error {
                Some(error) => Err(error),
                None => Ok(state.response.clone()),
            }
        }

        fn disconnect_leave(&mut self) -> Result<(), pcsc::Error> {
            self.0.lock().expect("fake state lock").disconnect_count += 1;
            Ok(())
        }
    }

    fn test_channel(
        response: Vec<u8>,
        error: Option<pcsc::Error>,
    ) -> (PcscChannel, Arc<Mutex<FakeState>>) {
        let state = Arc::new(Mutex::new(FakeState {
            response,
            error,
            ..FakeState::default()
        }));
        let transport = FakeTransport(Arc::clone(&state));
        (
            PcscChannel::from_transport_for_test(Box::new(transport)),
            state,
        )
    }

    #[test]
    fn card_channel_transmits_apdu_and_close_is_idempotent() {
        let (channel, state) = test_channel(vec![0x01, 0x02, 0x90, 0x00], None);
        assert_eq!(
            channel.transmit(&[0x00, 0xA4]),
            Ok(vec![0x01, 0x02, 0x90, 0x00])
        );
        assert!(channel.is_connected());

        channel.close();
        channel.close();

        assert_eq!(channel.transmit(&[0x00]), Err(ChannelError::NotConnected));
        assert!(!channel.is_connected());
        let state = state.lock().expect("fake state lock");
        assert_eq!(state.apdus, vec![vec![0x00, 0xA4]]);
        assert_eq!(state.disconnect_count, 1);
    }

    #[test]
    fn pcsc_timeout_and_removed_card_map_to_channel_errors_and_close() {
        for (pcsc_error, expected) in [
            (pcsc::Error::Timeout, ChannelError::Timeout),
            (pcsc::Error::RemovedCard, ChannelError::Disconnected),
            (pcsc::Error::NoSmartcard, ChannelError::Disconnected),
            (pcsc::Error::ResetCard, ChannelError::Disconnected),
            (pcsc::Error::UnresponsiveCard, ChannelError::Disconnected),
            (pcsc::Error::UnpoweredCard, ChannelError::Disconnected),
            (pcsc::Error::ReaderUnavailable, ChannelError::Disconnected),
            (pcsc::Error::CommError, ChannelError::Transport),
        ] {
            let (channel, state) = test_channel(Vec::new(), Some(pcsc_error));

            assert_eq!(channel.transmit(&[0x00]), Err(expected));
            assert!(!channel.is_connected());
            assert_eq!(channel.transmit(&[0x00]), Err(ChannelError::NotConnected));
            assert_eq!(state.lock().expect("fake state lock").disconnect_count, 1);
        }
    }

    #[test]
    fn invalid_response_and_unsupported_timeout_fail_closed() {
        let (channel, state) = test_channel(vec![0x90], None);

        assert_eq!(channel.transmit(&[0x00]), Err(ChannelError::Transport));
        assert_eq!(state.lock().expect("fake state lock").disconnect_count, 1);

        let (channel, _) = test_channel(vec![0x90, 0x00], None);
        assert_eq!(
            channel.set_timeout(Duration::from_secs(1)),
            Err(ChannelError::Transport)
        );
        assert!(channel.is_connected());
        channel.close();
        assert_eq!(
            channel.set_timeout(Duration::from_secs(1)),
            Err(ChannelError::NotConnected)
        );
    }

    #[test]
    fn reader_and_card_connection_errors_are_specific() {
        assert_eq!(
            PcscError::from(pcsc::Error::UnknownReader),
            PcscError::ReaderNotFound
        );
        assert_eq!(
            PcscError::from(pcsc::Error::NoReadersAvailable),
            PcscError::ReaderNotFound
        );
        assert_eq!(PcscError::from(pcsc::Error::NoSmartcard), PcscError::NoCard);
        assert_eq!(PcscError::from(pcsc::Error::RemovedCard), PcscError::NoCard);
        assert_eq!(
            PcscError::from(pcsc::Error::ReaderUnavailable),
            PcscError::ReaderUnavailable
        );
        assert_eq!(
            PcscError::from(pcsc::Error::ResetCard),
            PcscError::CardUnavailable
        );
        assert_eq!(
            PcscError::from(pcsc::Error::UnresponsiveCard),
            PcscError::CardUnavailable
        );
        assert_eq!(
            PcscError::from(pcsc::Error::UnpoweredCard),
            PcscError::CardUnavailable
        );
        assert_eq!(PcscError::from(pcsc::Error::Timeout), PcscError::Timeout);
        assert_eq!(
            PcscError::from(pcsc::Error::CommError),
            PcscError::Transport
        );
        let reader = CString::new("ACS ACR39U ICC Reader").expect("test reader name");
        assert_eq!(
            super::select_reader(std::slice::from_ref(&reader), "ACS ACR39U ICC Reader"),
            Ok(reader.as_c_str())
        );
        assert_eq!(
            super::select_reader(&[], "ACS ACR39U ICC Reader"),
            Err(PcscError::ReaderNotFound)
        );
        assert_eq!(
            super::select_reader(&[reader], "unknown reader"),
            Err(PcscError::ReaderNotFound)
        );
    }

    #[test]
    fn leave_disconnection_error_does_not_drop_reset_sensitive_handle() {
        struct DropProbe(Arc<std::sync::atomic::AtomicBool>);

        impl Drop for DropProbe {
            fn drop(&mut self) {
                self.0.store(true, Ordering::SeqCst);
            }
        }

        let was_dropped = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let result = super::preserve_no_reset_on_disconnect_error(Err((
            DropProbe(Arc::clone(&was_dropped)),
            pcsc::Error::NoService,
        )));

        assert_eq!(result, Err(pcsc::Error::NoService));
        assert!(!was_dropped.load(Ordering::SeqCst));
    }

    #[test]
    fn concurrent_transmits_are_serialized() {
        struct ConcurrencyProbe {
            active: Arc<AtomicUsize>,
            maximum: Arc<AtomicUsize>,
            entered: Arc<(Mutex<usize>, Condvar)>,
        }

        impl CardTransport for ConcurrencyProbe {
            fn transmit(&mut self, _apdu: &[u8]) -> Result<Vec<u8>, pcsc::Error> {
                let active = self.active.fetch_add(1, Ordering::SeqCst) + 1;
                self.maximum.fetch_max(active, Ordering::SeqCst);
                let (entered, changed) = &*self.entered;
                let mut entered = entered.lock().expect("transmit entry lock");
                *entered += 1;
                changed.notify_all();
                let _ = changed
                    .wait_timeout_while(entered, Duration::from_millis(50), |count| *count < 2)
                    .expect("transmit entry condition");
                self.active.fetch_sub(1, Ordering::SeqCst);
                Ok(vec![0x90, 0x00])
            }

            fn disconnect_leave(&mut self) -> Result<(), pcsc::Error> {
                Ok(())
            }
        }

        let active = Arc::new(AtomicUsize::new(0));
        let maximum = Arc::new(AtomicUsize::new(0));
        let entered = Arc::new((Mutex::new(0), Condvar::new()));
        let channel = Arc::new(PcscChannel::from_transport_for_test(Box::new(
            ConcurrencyProbe {
                active: Arc::clone(&active),
                maximum: Arc::clone(&maximum),
                entered,
            },
        )));
        let start = Arc::new(Barrier::new(3));
        let workers: Vec<_> = (0..2)
            .map(|_| {
                let channel = Arc::clone(&channel);
                let start = Arc::clone(&start);
                thread::spawn(move || {
                    start.wait();
                    channel.transmit(&[0x00])
                })
            })
            .collect();
        start.wait();

        for worker in workers {
            assert_eq!(worker.join().expect("worker thread"), Ok(vec![0x90, 0x00]));
        }
        assert_eq!(maximum.load(Ordering::SeqCst), 1);
    }

    #[test]
    #[ignore = "requires the dedicated initialized Satochip card in the ACR39U reader"]
    fn satochip_read_only_select_and_get_status() {
        let reader = super::list_readers()
            .expect("PC/SC reader enumeration")
            .into_iter()
            .find(|name| name.contains("ACR39U"))
            .expect("ACR39U reader present");
        let channel = PcscChannel::connect(&reader).expect("connect to ACR39U card");

        let select = channel
            .transmit(&[
                0x00, 0xA4, 0x04, 0x00, 0x08, 0x53, 0x61, 0x74, 0x6F, 0x43, 0x68, 0x69, 0x70,
            ])
            .expect("select Satochip applet");
        assert_eq!(&select[select.len() - 2..], &[0x90, 0x00]);

        let status = channel
            .transmit(&[0xB0, 0x3C, 0x00, 0x00])
            .expect("read Satochip applet status");
        assert_eq!(&status[status.len() - 2..], &[0x90, 0x00]);
        assert_eq!(status.len(), 14);
        assert_eq!(&status[..4], &[0, 12, 0, 5]);
        assert_eq!(status[8], 0, "2FA remains disabled");
        assert_eq!(status[9], 1, "card remains initialized with a seed");
        assert_eq!(status[10], 1, "setup remains complete");

        channel.close();
    }
}
