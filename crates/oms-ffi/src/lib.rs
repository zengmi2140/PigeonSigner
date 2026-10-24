//! UniFFI bindings and backend assembly for the platform shells.

uniffi::setup_scaffolding!();

mod backend;
mod card;
mod identity;
mod review;
mod secret;
mod session;
mod types;
pub use card::{CardChannel, CardChannelAdapter, CardChannelError};
pub use identity::{CardIdentityBootstrap, CardTapAuthorization, TrustedCardIdentity};
pub use review::{ChangeView, PaymentDestination, PaymentView, ReviewSnapshot, WarningView};
pub use secret::{PendingCardPin, SeedEntry, Transaction, WalletSession};
pub use types::{
    AccountExportView, AddressChain, AddressResult, AppNetwork, ImportStep, SessionError,
    WalletSnapshot,
};

use zeroizing_alloc::ZeroAlloc;

// Zeroes every Rust heap block on free, covering copies left by upstream crates and FFI buffers.
#[global_allocator]
static ALLOC: ZeroAlloc<std::alloc::System> = ZeroAlloc(std::alloc::System);

/// Version of the native API loaded by the platform shell.
#[uniffi::export]
pub fn binding_version() -> String {
    env!("CARGO_PKG_VERSION").into()
}

mod signing;
pub use signing::{SignProgress, SignSnapshot, SignState, TransactionObserver};

#[cfg(test)]
#[path = "../tests/unit/signing.rs"]
mod signing_tests;

#[cfg(test)]
#[path = "../tests/unit/card_session.rs"]
mod card_session_tests;

mod qr;
pub use qr::{CodecResult, QrBudget, QrCodec, QrFormat, QrSession, QrUpdate};
