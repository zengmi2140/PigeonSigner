//! UniFFI bindings and backend assembly for the platform shells.

uniffi::setup_scaffolding!();

mod backend;
mod card;
mod card_credentials;
mod card_family;
mod factory_reset;
mod generation;
mod identity;
mod initialization;
mod keycard_credentials;
mod keycard_manage;
mod keycard_setup;
mod keycard_wallet;
mod newpassphrase;
mod public_wallet;
mod review;
mod secret;
mod session;
mod types;
pub use card::{CardChannel, CardChannelAdapter, CardChannelError};
pub use card_credentials::{
    CardCredentialAction, CardCredentialOutcomeCheck, CardCredentialProbe, CardCredentialResult,
    CardCredentialSession, CardCredentialStep, CardPinRules, KeycardIssuer,
};
pub use card_family::keycard::{
    KeycardIdentityProbe, KeycardIdentityStatus, keycard_identity_backup,
    parse_keycard_identity_backup,
};
pub use card_family::probe::{
    CardManagementIdentification, CardReadiness, CrossFamilyCardProbe, identify_card_for_management,
};
pub use card_family::satochip::{
    SatochipCardInfo, SatochipIdentityBackup, SatochipIdentityProbe, SatochipIdentityStatus,
    SatochipRegistration, identify_satochip, parse_satochip_identity_backup,
    satochip_identity_backup,
};
pub use factory_reset::{
    CardResetError, CardResetOutcome, CardResetProgress, CardResetSession, CardResetStep,
};
pub use identity::{CardSessionIdentity, CardTapAuthorization};
pub use initialization::{
    CardInitAccount, CardInitCardState, CardInitError, CardInitInspection, CardInitOutcome,
    CardInitPinKind, CardInitStep, SatochipInitInspection, inspect_initialization_card,
    inspect_initialization_card_auto, inspect_initialization_card_for_model,
    inspect_satochip_init_with_identity,
};
pub use keycard_credentials::{
    KeycardCredentialSetup, KeycardCredentialStatus, verify_keycard_credentials,
};
pub use keycard_manage::{
    KeycardCardState, KeycardResetReadback, identify_keycard, verify_keycard_reset,
};
pub use keycard_setup::{KeycardIdentitySetup, KeycardSetupStatus, verify_keycard_setup};
pub use keycard_wallet::{KeycardWalletSetup, KeycardWalletStatus, fetch_keycard_card_entropy};
pub use public_wallet::{
    AutoImportedMultisigView, PsbtMatchKind, PublicWallet, PublicWalletAccount,
    inspect_multisig_auto, validate_psbt_bytes,
};
pub use review::{ChangeView, PaymentDestination, PaymentView, ReviewSnapshot, WarningView};
pub use secret::{
    CardEntropyHandle, CardInitBackupEntry, CardInitGeneration, CardInitMaterial, CardInitSession,
    CardSetupSession, PassphraseInput, PendingCardPin, SeedEntry, Transaction, WalletSession,
};
pub use types::{
    AccountExportView, AccountType, AddressChain, AddressMatch, AddressResult, AppNetwork,
    CardModel, CardModelInfo, CardRandomAvailability, ImportStep, MultisigPreview, SessionError,
    WalletSnapshot, card_model_info,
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

// These unit tests need crate-private access but use fault injection, which
// ci/check-source.sh forbids anywhere under src/; keep them outside src/.
#[cfg(test)]
#[path = "../tests/unit/signing.rs"]
mod signing_tests;

#[cfg(test)]
#[path = "../tests/unit/card_session.rs"]
mod card_session_tests;

#[cfg(test)]
#[path = "../tests/unit/initialization.rs"]
mod initialization_tests;

#[cfg(test)]
#[path = "../tests/unit/keycard_setup.rs"]
mod keycard_setup_tests;

#[cfg(test)]
#[path = "../tests/unit/keycard_credentials.rs"]
mod keycard_credentials_tests;

#[cfg(test)]
#[path = "../tests/unit/keycard_wallet.rs"]
mod keycard_wallet_tests;

#[cfg(test)]
#[path = "../tests/unit/keycard_manage.rs"]
mod keycard_manage_tests;

#[cfg(test)]
#[path = "../tests/unit/satochip_identify.rs"]
mod satochip_identify_tests;

#[cfg(test)]
#[path = "../tests/unit/cross_family_probe.rs"]
mod cross_family_probe_tests;

#[cfg(test)]
#[path = "../tests/unit/factory_reset.rs"]
mod factory_reset_tests;

#[cfg(test)]
#[path = "../tests/unit/card_credentials.rs"]
mod card_credentials_tests;

mod qr;
pub use qr::{CodecResult, QrBudget, QrCodec, QrFormat, QrSession, QrUpdate, qr_budget};

#[cfg(test)]
#[path = "../tests/unit/qr.rs"]
mod qr_tests;

#[cfg(test)]
#[path = "../tests/unit/entropy.rs"]
mod entropy_tests;

#[cfg(test)]
#[path = "../tests/unit/passphrase.rs"]
mod passphrase_tests;
