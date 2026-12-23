//! Card initialization assembly: seed entry, public expectations and the Satochip
//! write session. Platform code only sees word indices, progress and public results.

use crate::card_family::satochip::{
    SatochipIdentityStatus, SatochipRegistration, backend_profile, model_from_profile,
    parse_registered_entries,
};
use crate::secret::{SessionPin, SetupEntropy};
use crate::{
    AppNetwork, CardChannelAdapter, CardEntropyHandle, CardInitBackupEntry, CardInitMaterial,
    CardInitSession, CardModel, CardRandomAvailability, CardSetupSession, ImportStep,
    PendingCardPin,
};
use oms_card_provisioning::{
    CardInitializationMaterial, ExpectedInitializationAccount, GenerationError, ImportError,
    ImportStage, Passphrase, SeedError, SeedImport,
};
use oms_core::bip84_account_path;
use oms_signer_api::CardChannel as SignerCardChannel;
use oms_signer_satochip::{
    ExpectedCardAccount, InitializationCardState, InitializationError, InitializationIdentityProbe,
    InitializationPinKind, InitializationProgress, InitializationSession,
    InitializationTermination, SatochipError, SecretPin,
};
use std::sync::{Arc, Mutex, MutexGuard};
use zeroize::Zeroizing;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum CardInitCardState {
    NeedsSetup,
    NeedsSeed,
    Seeded,
}

/// One read-only initialization inspection. The model only selects the protocol
/// rule set and the PIN page; nothing here is trusted.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct CardInitInspection {
    pub model: CardModel,
    pub state: CardInitCardState,
}

/// Initialization inspection paired with a zero-PIN handshake identity probe.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SatochipInitInspection {
    pub model: CardModel,
    pub state: CardInitCardState,
    pub identity_status: Option<SatochipIdentityStatus>,
    pub identity_public_key: Option<Vec<u8>>,
}

/// `New` sets the PIN during SETUP; `Existing` is the PIN of an already set-up card.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum CardInitPinKind {
    New,
    Existing,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum CardInitStep {
    AwaitingCard,
    AwaitingIdentity,
    AwaitingRiskConfirmation,
    ReadyToWrite,
    Completed,
    Ended,
}

/// What the user may conclude when the session stops; cancelling never rolls back the card.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum CardInitOutcome {
    SeedNotSent,
    ResultUnknownKeepBackup,
    ReadbackMatched,
}

/// Public account derived from the backup before any card is touched.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct CardInitAccount {
    pub network: AppNetwork,
    pub account: u32,
    pub path: String,
    pub master_fingerprint: Vec<u8>,
    pub account_xpub: String,
    pub child_0_0_public_key: Vec<u8>,
}

/// A stopped write can be checked with a fresh PIN, using only public expectations.
#[uniffi::export]
pub fn verify_interrupted_card_write(
    channel: Arc<CardChannelAdapter>,
    pin: Arc<PendingCardPin>,
    model: CardModel,
    identity: Vec<u8>,
    account: CardInitAccount,
) -> Result<bool, CardInitError> {
    let result = (|| {
        let pin = pin.take().map_err(|_| CardInitError::InvalidPin)?;
        let identity: [u8; 33] = identity
            .try_into()
            .map_err(|_| CardInitError::InvalidCardIdentity)?;
        let path = bip84_account_path(account.network.into(), account.account)
            .map_err(|_| CardInitError::InvalidAccount)?;
        if path.to_string() != account.path {
            return Err(CardInitError::InvalidAccount);
        }
        let account_xpub = ExpectedInitializationAccount::decode_account_xpub(
            &account.account_xpub,
            account.network == AppNetwork::Bitcoin,
        )
        .map_err(|_| CardInitError::InvalidAccount)?;
        let child_0_0_public_key = account
            .child_0_0_public_key
            .try_into()
            .map_err(|_| CardInitError::InvalidAccount)?;
        if model == CardModel::Keycard4 {
            use oms_signer_keycard::{
                CardPin, CardTrust, ExpectedWalletAccount, TrustAnchors, verify_wallet,
            };
            let pin = CardPin::new(pin.one_use_copy().as_slice())
                .map_err(crate::keycard_wallet::map_error)?;
            let anchors = TrustAnchors::default();
            let trusted = [identity];
            let expected = ExpectedWalletAccount {
                identity_public_key: identity,
                path,
                master_fingerprint: account
                    .master_fingerprint
                    .try_into()
                    .map_err(|_| CardInitError::InvalidAccount)?,
                account_xpub,
                child_0_0_public_key,
            };
            Ok(verify_wallet(
                channel.clone(),
                &CardTrust::new(&anchors, &trusted),
                &pin,
                &expected,
            )
            .map_err(crate::keycard_wallet::map_error)?
            .has_wallet)
        } else {
            let expected = ExpectedCardAccount {
                path,
                account_xpub,
                child_0_0_public_key,
            };
            Ok(InitializationSession::verify_interrupted_write(
                channel.clone(),
                satochip_pin(&pin)?,
                expected,
                backend_profile(model).map_err(|_| CardInitError::CardUnsupportedVersion)?,
                identity,
            )?)
        }
    })();
    SignerCardChannel::close(channel.as_ref());
    result
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Error)]
pub enum CardInitError {
    InvalidState,
    Busy,
    Ended,
    NotReady,
    InvalidWordCount,
    WordOutOfRange,
    TooManyWords,
    InvalidChecksum,
    InvalidPassphrase,
    PassphraseMismatch,
    RandomUnavailable,
    InvalidPosition,
    BackupIncomplete,
    BackupOutOfOrder,
    BackupMismatch,
    BackupNotVerified,
    InvalidAccount,
    InvalidPin,
    PinMismatch,
    AlreadySeeded,
    PartialSetup,
    CardStateChanged,
    ReadbackMismatch,
    WrongPin { remaining: u8 },
    RiskDeclined,
    CardAppletUnavailable,
    CardUnsupportedVersion,
    CardVersionMismatch,
    CardNfcDisabled,
    CardTwoFactorEnabled,
    CardPinRejected,
    CardPinBlocked,
    CardChannelFailed,
    CardSecurityFailure,
    InvalidCardIdentity,
    Internal,
}

impl std::fmt::Display for CardInitError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}

impl std::error::Error for CardInitError {}

impl From<SeedError> for CardInitError {
    fn from(error: SeedError) -> Self {
        match error {
            SeedError::InvalidWordCount => Self::InvalidWordCount,
            SeedError::TooManyWords => Self::TooManyWords,
            SeedError::WordIndexOutOfRange => Self::WordOutOfRange,
            SeedError::InvalidPosition => Self::InvalidPosition,
            SeedError::InvalidChecksum => Self::InvalidChecksum,
            SeedError::PassphraseNotUtf8 => Self::InvalidPassphrase,
            SeedError::Internal => Self::Internal,
        }
    }
}

impl From<ImportError> for CardInitError {
    fn from(error: ImportError) -> Self {
        match error {
            ImportError::InvalidState => Self::InvalidState,
            ImportError::PassphraseMismatch => Self::PassphraseMismatch,
            ImportError::Seed(error) => error.into(),
        }
    }
}

impl From<GenerationError> for CardInitError {
    fn from(error: GenerationError) -> Self {
        match error {
            GenerationError::InvalidWordCount => Self::InvalidWordCount,
            GenerationError::RandomUnavailable => Self::RandomUnavailable,
            GenerationError::InvalidPosition => Self::InvalidPosition,
            GenerationError::InvalidWordIndex => Self::WordOutOfRange,
            GenerationError::BackupIncomplete => Self::BackupIncomplete,
            GenerationError::BackupOutOfOrder => Self::BackupOutOfOrder,
            GenerationError::BackupMismatch => Self::BackupMismatch,
            GenerationError::BackupNotVerified => Self::BackupNotVerified,
            GenerationError::PassphraseMismatch => Self::PassphraseMismatch,
            GenerationError::Ended => Self::Ended,
            GenerationError::Seed(error) => error.into(),
            GenerationError::InvalidEntropyLength | GenerationError::DerivationFailed => {
                Self::Internal
            }
        }
    }
}

impl From<InitializationError> for CardInitError {
    fn from(error: InitializationError) -> Self {
        match error {
            InitializationError::Backend(error) => map_satochip_error(error),
            InitializationError::InvalidResponse => Self::CardSecurityFailure,
            InitializationError::AlreadySeeded => Self::AlreadySeeded,
            InitializationError::PartialSetup => Self::PartialSetup,
            InitializationError::CardStateChanged => Self::CardStateChanged,
            InitializationError::InvalidExpectedAccount => Self::InvalidAccount,
            InitializationError::ReadbackMismatch => Self::ReadbackMismatch,
            InitializationError::WrongPin { remaining } => Self::WrongPin { remaining },
            InitializationError::Busy => Self::Busy,
            InitializationError::Ended => Self::Ended,
            InitializationError::NotReady => Self::NotReady,
            InitializationError::RiskDeclined => Self::RiskDeclined,
        }
    }
}

fn map_satochip_error(error: SatochipError) -> CardInitError {
    match error {
        SatochipError::InvalidPinLength => CardInitError::InvalidPin,
        SatochipError::AppletUnavailable => CardInitError::CardAppletUnavailable,
        SatochipError::UnsupportedApplet
        | SatochipError::UnsupportedProtocol
        | SatochipError::SecureChannelNotRequired => CardInitError::CardUnsupportedVersion,
        // The backend keeps its own `ProfileMismatch` name; the FFI reports the user-visible
        // condition, a card version that differs from the one selected.
        SatochipError::ProfileMismatch => CardInitError::CardVersionMismatch,
        SatochipError::NfcDisabled => CardInitError::CardNfcDisabled,
        SatochipError::TwoFactorEnabled => CardInitError::CardTwoFactorEnabled,
        SatochipError::WrongPin { remaining: Some(0) } => CardInitError::CardPinBlocked,
        SatochipError::WrongPin {
            remaining: Some(remaining),
        } => CardInitError::WrongPin { remaining },
        SatochipError::WrongPin { remaining: None } => CardInitError::CardPinRejected,
        SatochipError::PinBlocked => CardInitError::CardPinBlocked,
        SatochipError::InvalidAuthentikey | SatochipError::IdentityMismatch => {
            CardInitError::InvalidCardIdentity
        }
        SatochipError::Channel(_) => CardInitError::CardChannelFailed,
        SatochipError::SessionEnded => CardInitError::Ended,
        _ => CardInitError::CardSecurityFailure,
    }
}

impl From<InitializationProgress> for CardInitStep {
    fn from(progress: InitializationProgress) -> Self {
        match progress {
            InitializationProgress::AwaitingCard => Self::AwaitingCard,
            InitializationProgress::AwaitingIdentity => Self::AwaitingIdentity,
            InitializationProgress::AwaitingRiskConfirmation => Self::AwaitingRiskConfirmation,
            InitializationProgress::ReadyToWrite => Self::ReadyToWrite,
            InitializationProgress::Completed => Self::Completed,
            InitializationProgress::Ended => Self::Ended,
        }
    }
}

impl From<InitializationTermination> for CardInitOutcome {
    fn from(termination: InitializationTermination) -> Self {
        match termination {
            InitializationTermination::SeedNotSent => Self::SeedNotSent,
            InitializationTermination::ResultUnknownKeepBackup => Self::ResultUnknownKeepBackup,
            InitializationTermination::ReadbackMatched => Self::ReadbackMatched,
        }
    }
}

/// The card-side write session. Production uses `InitializationSession`; the
/// seam keeps the FFI assembly testable without a card.
pub(crate) trait InitializationCard: Send + Sync {
    fn progress(&self) -> Result<InitializationProgress, InitializationError>;
    fn connect(
        &self,
        channel: Arc<dyn SignerCardChannel>,
    ) -> Result<InitializationProgress, InitializationError>;
    fn verify_identity(&self) -> Result<InitializationProgress, InitializationError>;
    fn identity_public_key(&self) -> Option<Vec<u8>>;
    fn confirm_risk(&self, accepted: bool) -> Result<(), InitializationError>;
    fn write_and_verify(&self) -> Result<InitializationProgress, InitializationError>;
    fn cancel(&self) -> InitializationTermination;
    fn termination(&self) -> InitializationTermination;
}

impl InitializationCard for InitializationSession {
    fn progress(&self) -> Result<InitializationProgress, InitializationError> {
        InitializationSession::progress(self)
    }
    fn connect(
        &self,
        channel: Arc<dyn SignerCardChannel>,
    ) -> Result<InitializationProgress, InitializationError> {
        InitializationSession::connect(self, channel)
    }
    fn verify_identity(&self) -> Result<InitializationProgress, InitializationError> {
        InitializationSession::verify_identity(self)
    }
    fn identity_public_key(&self) -> Option<Vec<u8>> {
        InitializationSession::identity_public_key(self).map(|key| key.to_vec())
    }
    fn confirm_risk(&self, accepted: bool) -> Result<(), InitializationError> {
        InitializationSession::confirm_risk(self, accepted)
    }
    fn write_and_verify(&self) -> Result<InitializationProgress, InitializationError> {
        InitializationSession::write_and_verify(self)
    }
    fn cancel(&self) -> InitializationTermination {
        InitializationSession::cancel(self)
    }
    fn termination(&self) -> InitializationTermination {
        InitializationSession::termination(self)
    }
}

impl InitializationCard for Arc<InitializationSession> {
    fn progress(&self) -> Result<InitializationProgress, InitializationError> {
        InitializationCard::progress(self.as_ref())
    }
    fn connect(
        &self,
        channel: Arc<dyn SignerCardChannel>,
    ) -> Result<InitializationProgress, InitializationError> {
        InitializationCard::connect(self.as_ref(), channel)
    }
    fn verify_identity(&self) -> Result<InitializationProgress, InitializationError> {
        InitializationCard::verify_identity(self.as_ref())
    }
    fn identity_public_key(&self) -> Option<Vec<u8>> {
        InitializationCard::identity_public_key(self.as_ref())
    }
    fn confirm_risk(&self, accepted: bool) -> Result<(), InitializationError> {
        InitializationCard::confirm_risk(self.as_ref(), accepted)
    }
    fn write_and_verify(&self) -> Result<InitializationProgress, InitializationError> {
        InitializationCard::write_and_verify(self.as_ref())
    }
    fn cancel(&self) -> InitializationTermination {
        InitializationCard::cancel(self.as_ref())
    }
    fn termination(&self) -> InitializationTermination {
        InitializationCard::termination(self.as_ref())
    }
}

pub(crate) type CardFactory = dyn Fn(
    Box<Zeroizing<[u8; 64]>>,
    SecretPin,
    InitializationPinKind,
    ExpectedCardAccount,
) -> Result<Box<dyn InitializationCard>, InitializationError>;

#[uniffi::export]
pub fn inspect_initialization_card_for_model(
    channel: Arc<CardChannelAdapter>,
    model: CardModel,
) -> Result<CardInitCardState, CardInitError> {
    let result = backend_profile(model)
        .map_err(|_| CardInitError::CardUnsupportedVersion)
        .and_then(|profile| {
            InitializationSession::inspect_for_profile(channel.as_ref(), profile)
                .map(init_card_state)
                .map_err(CardInitError::from)
        });
    SignerCardChannel::close(channel.as_ref());
    result
}

/// Read-only inspection for an entry flow that does not know the version yet.
/// The card's response shape picks the profile and the same tap reports the
/// state that chooses the PIN page. No PIN, no secure channel, no write, and the
/// channel is closed before returning.
#[uniffi::export]
pub fn inspect_initialization_card_auto(
    channel: Arc<CardChannelAdapter>,
) -> Result<CardInitInspection, CardInitError> {
    let result = InitializationSession::inspect_auto(channel.as_ref())
        .map(|(profile, state)| CardInitInspection {
            model: model_from_profile(profile),
            state: init_card_state(state),
        })
        .map_err(CardInitError::from);
    SignerCardChannel::close(channel.as_ref());
    result
}

/// Read-only initialization inspect + zero-PIN handshake identity probe against
/// the host's verified registry. Never sends PIN or writes to the card.
#[uniffi::export]
pub fn inspect_satochip_init_with_identity(
    channel: Arc<CardChannelAdapter>,
    expected_model: Option<CardModel>,
    registered: Vec<SatochipRegistration>,
) -> Result<SatochipInitInspection, CardInitError> {
    let result = (|| {
        let expected_profile = expected_model
            .map(backend_profile)
            .transpose()
            .map_err(|_| CardInitError::CardUnsupportedVersion)?;
        let pairs =
            parse_registered_entries(registered).map_err(|_| CardInitError::InvalidCardIdentity)?;
        let (profile, state, probe) =
            oms_signer_satochip::inspect_initialization_card_with_identity(
                channel.as_ref(),
                expected_profile,
                &pairs,
            )?;
        let (identity_status, identity_public_key) = match probe {
            InitializationIdentityProbe::AlreadySeeded => (None, None),
            InitializationIdentityProbe::Matched { authentikey } => (
                Some(SatochipIdentityStatus::Registered),
                Some(authentikey.to_vec()),
            ),
            InitializationIdentityProbe::UnregisteredV0_16 { authentikey } => (
                Some(SatochipIdentityStatus::UnregisteredV0_16),
                Some(authentikey.to_vec()),
            ),
            InitializationIdentityProbe::UnregisteredV0_12 { authentikey } => (
                Some(SatochipIdentityStatus::UnregisteredV0_12),
                Some(authentikey.to_vec()),
            ),
        };
        Ok(SatochipInitInspection {
            model: model_from_profile(profile),
            state: init_card_state(state),
            identity_status,
            identity_public_key,
        })
    })();
    SignerCardChannel::close(channel.as_ref());
    result
}

fn init_card_state(state: InitializationCardState) -> CardInitCardState {
    match state {
        InitializationCardState::NeedsSetup => CardInitCardState::NeedsSetup,
        InitializationCardState::NeedsSeed => CardInitCardState::NeedsSeed,
        InitializationCardState::Seeded => CardInitCardState::Seeded,
    }
}

pub(crate) fn account_path(
    network: AppNetwork,
    account: u32,
) -> Result<oms_signer_api::DerivationPath, CardInitError> {
    bip84_account_path(network.into(), account).map_err(|_| CardInitError::InvalidAccount)
}

pub(crate) fn material_handle(
    material: CardInitializationMaterial,
    network: AppNetwork,
    account: u32,
) -> Result<Arc<CardInitMaterial>, CardInitError> {
    let view = account_view(material.account(), network, account)?;
    let expected = ExpectedCardAccount {
        path: material.account().path.clone(),
        account_xpub: material.account().account_xpub,
        child_0_0_public_key: material.account().child_0_0_public_key,
    };
    Ok(Arc::new(CardInitMaterial {
        seed: Mutex::new(Some(material.into_card_initialization_seed())),
        expected,
        account: view,
    }))
}

/// Takes both entries before reporting either failure, so a rejected partner never
/// leaves the other one unerased.
pub(crate) fn take_passphrase_pair(
    passphrase: &crate::PassphraseInput,
    passphrase_revision: u64,
    confirmation: &crate::PassphraseInput,
    confirmation_revision: u64,
) -> Result<(Passphrase, Passphrase), CardInitError> {
    let take = |input: &crate::PassphraseInput, revision| {
        input
            .take_confirmed_zeroizing(revision)
            .map(|mut bytes| Passphrase::from_bytes(std::mem::take(&mut *bytes)))
            .map_err(|error| match error {
                crate::SessionError::InvalidPassphrase => CardInitError::InvalidPassphrase,
                crate::SessionError::InvalidState => CardInitError::InvalidState,
                _ => CardInitError::Internal,
            })
    };
    let first = take(passphrase, passphrase_revision);
    let second = take(confirmation, confirmation_revision);
    Ok((first?, second?))
}

fn account_view(
    expected: &ExpectedInitializationAccount,
    network: AppNetwork,
    account: u32,
) -> Result<CardInitAccount, CardInitError> {
    Ok(CardInitAccount {
        network,
        account,
        path: expected.path.to_string(),
        master_fingerprint: expected.master_fingerprint.to_vec(),
        account_xpub: expected.account_xpub_text()?,
        child_0_0_public_key: expected.child_0_0_public_key.to_vec(),
    })
}

fn satochip_pin(pin: &SessionPin) -> Result<SecretPin, CardInitError> {
    crate::card_family::satochip::secret_pin(pin).map_err(|_| CardInitError::InvalidPin)
}

fn lock<T>(mutex: &Mutex<T>) -> Result<MutexGuard<'_, T>, CardInitError> {
    mutex.lock().map_err(|_| CardInitError::Internal)
}

#[uniffi::export]
impl CardInitBackupEntry {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            entry: Mutex::new(SeedImport::new()),
        })
    }

    pub fn step(&self) -> Result<ImportStep, CardInitError> {
        Ok(match lock(&self.entry)?.stage() {
            ImportStage::EnteringWords => ImportStep::Words,
            ImportStage::AwaitingPassphrase => ImportStep::Passphrase,
            ImportStage::Ended => ImportStep::Ended,
        })
    }

    pub fn word_count(&self) -> Result<u32, CardInitError> {
        Ok(lock(&self.entry)?.word_count() as u32)
    }

    pub fn begin_words(&self, count: u32) -> Result<(), CardInitError> {
        let count = usize::try_from(count).map_err(|_| CardInitError::InvalidWordCount)?;
        Ok(lock(&self.entry)?.begin_words(count)?)
    }

    pub fn resize_word_target(&self, count: u32) -> Result<(), CardInitError> {
        let count = usize::try_from(count).map_err(|_| CardInitError::InvalidWordCount)?;
        Ok(lock(&self.entry)?.resize_word_target(count)?)
    }

    pub fn push_word(&self, index: u16) -> Result<(), CardInitError> {
        Ok(lock(&self.entry)?.push_word(index)?)
    }

    pub fn replace_word(&self, position: u32, index: u16) -> Result<(), CardInitError> {
        let position = usize::try_from(position).map_err(|_| CardInitError::InvalidPosition)?;
        Ok(lock(&self.entry)?.replace_word(position, index)?)
    }

    pub fn word_at(&self, position: u32) -> Result<u16, CardInitError> {
        let position = usize::try_from(position).map_err(|_| CardInitError::InvalidPosition)?;
        Ok(lock(&self.entry)?.word_at(position)?)
    }

    pub fn pop_word(&self) -> Result<(), CardInitError> {
        Ok(lock(&self.entry)?.pop_word()?)
    }

    pub fn clear_words(&self) -> Result<(), CardInitError> {
        Ok(lock(&self.entry)?.clear_words()?)
    }

    pub fn finish_words(&self) -> Result<(), CardInitError> {
        Ok(lock(&self.entry)?.finish_words()?)
    }

    /// Ends the entry without a passphrase and derives the public account the card must read back.
    pub fn choose_empty_passphrase(
        &self,
        network: AppNetwork,
        account: u32,
    ) -> Result<Arc<CardInitMaterial>, CardInitError> {
        self.choose_passphrase_inner(Passphrase::none(), Passphrase::none(), network, account)
    }

    /// Consumes both reviewed `PassphraseInput` entries directly inside Rust without exporting
    /// UTF-8 bytes to the host VM heap, then derives the public account the card must read back.
    /// Differing entries fail with `PassphraseMismatch` and leave the entered words in place.
    pub fn choose_passphrase_input(
        &self,
        input: Arc<crate::PassphraseInput>,
        revision: u64,
        confirmation: Arc<crate::PassphraseInput>,
        confirmation_revision: u64,
        network: AppNetwork,
        account: u32,
    ) -> Result<Arc<CardInitMaterial>, CardInitError> {
        let (passphrase, confirmation) =
            take_passphrase_pair(&input, revision, &confirmation, confirmation_revision)?;
        self.choose_passphrase_inner(passphrase, confirmation, network, account)
    }

    pub fn cancel(&self) {
        self.entry.lock().unwrap_or_else(|e| e.into_inner()).close();
    }
}

impl CardInitBackupEntry {
    fn choose_passphrase_inner(
        &self,
        passphrase: Passphrase,
        confirmation: Passphrase,
        network: AppNetwork,
        account: u32,
    ) -> Result<Arc<CardInitMaterial>, CardInitError> {
        let mut entry = lock(&self.entry)?;
        let path = match account_path(network, account) {
            Ok(path) => path,
            Err(error) => {
                entry.close();
                return Err(error);
            }
        };
        let core_network: oms_core::Network = network.into();
        let material = entry.finish_card_initialization(
            passphrase,
            confirmation,
            core_network.to_bitcoin(),
            &path,
        )?;
        material_handle(material, network, account)
    }
}

#[uniffi::export]
impl CardInitMaterial {
    pub fn account(&self) -> CardInitAccount {
        self.account.clone()
    }

    /// Starts a card write session for a card that has already completed setup.
    /// This entry accepts only `CardInitPinKind::Existing`; a new PIN must be
    /// established in the setup phase first, then its setup authorization must
    /// be passed to `begin_with_setup` for the write phase. PIN handles are
    /// consumed. The material stays available until the session's first tap
    /// resolves, so a PIN mismatch, a card whose state changed since
    /// identification, or a rejected existing PIN lets the user start again
    /// without re-entering the backup. Any other outcome erases it.
    pub fn begin(
        self: Arc<Self>,
        pin: Arc<PendingCardPin>,
        confirmation: Option<Arc<PendingCardPin>>,
        pin_kind: CardInitPinKind,
    ) -> Result<Arc<CardInitSession>, CardInitError> {
        self.begin_for_model(pin, confirmation, pin_kind, CardModel::SatochipV0_12)
    }

    pub fn begin_for_model(
        self: Arc<Self>,
        pin: Arc<PendingCardPin>,
        confirmation: Option<Arc<PendingCardPin>>,
        pin_kind: CardInitPinKind,
        model: CardModel,
    ) -> Result<Arc<CardInitSession>, CardInitError> {
        self.begin_for_model_with_expected_identity(pin, confirmation, pin_kind, model, None)
    }

    /// Starts a write session for an already set-up card, optionally locking an
    /// expected Authentikey that must sign the handshake before PIN or seed is sent.
    pub fn begin_for_model_with_expected_identity(
        self: Arc<Self>,
        pin: Arc<PendingCardPin>,
        confirmation: Option<Arc<PendingCardPin>>,
        pin_kind: CardInitPinKind,
        model: CardModel,
        expected_identity: Option<Vec<u8>>,
    ) -> Result<Arc<CardInitSession>, CardInitError> {
        let profile = backend_profile(model);
        let expected_authentikey =
            parse_expected_authentikey(expected_identity, &pin, confirmation.as_ref())?;
        if let Some(key) = expected_authentikey
            && let Ok(_) = profile
            && oms_signer_satochip::validate_identity_public_key(&key).is_err()
        {
            cancel_pins(&pin, confirmation.as_ref());
            return Err(CardInitError::InvalidCardIdentity);
        }
        if pin_kind != CardInitPinKind::Existing || profile.is_err() {
            cancel_pins(&pin, confirmation.as_ref());
            profile.map_err(|_| CardInitError::CardUnsupportedVersion)?;
            return Err(CardInitError::CardStateChanged);
        }
        let profile = profile.map_err(|_| CardInitError::CardUnsupportedVersion)?;
        self.begin_using(
            pin,
            confirmation,
            pin_kind,
            &move |seed, pin, kind, expected| {
                InitializationSession::new_for_profile_with_expected_identity(
                    seed,
                    pin,
                    kind,
                    expected,
                    profile,
                    expected_authentikey,
                )
                .map(|session| Box::new(session) as Box<dyn InitializationCard>)
            },
        )
    }

    /// Moves the same-card setup authorization into the write phase without exposing PIN.
    /// Its authorization is consumed by the resulting write session. The caller
    /// must retain the setup session throughout the write session's lifetime:
    /// cancelling or dropping setup revokes the live write session as well.
    pub fn begin_with_setup(
        self: Arc<Self>,
        setup: Arc<CardSetupSession>,
    ) -> Result<Arc<CardInitSession>, CardInitError> {
        let mut owner = lock(&setup.entropy)?;
        if owner.ended || owner.write_session.is_some() {
            return Err(CardInitError::Ended);
        }
        let seed = lock(&self.seed)?
            .take()
            .ok_or(CardInitError::InvalidState)?;
        let card = setup.card.begin_write(seed, self.expected.clone())?;
        let session = Arc::new(CardInitSession {
            card: Box::new(card),
            account: self.account.clone(),
            retained: Mutex::new(None),
        });
        owner.write_session = Some(Arc::downgrade(&session));
        Ok(session)
    }

    pub fn cancel(&self) {
        self.seed.lock().unwrap_or_else(|e| e.into_inner()).take();
    }
}

impl CardInitMaterial {
    pub(crate) fn begin_using(
        self: &Arc<Self>,
        pin: Arc<PendingCardPin>,
        confirmation: Option<Arc<PendingCardPin>>,
        pin_kind: CardInitPinKind,
        factory: &CardFactory,
    ) -> Result<Arc<CardInitSession>, CardInitError> {
        let pin = pin.take().map_err(|_| CardInitError::InvalidPin)?;
        let confirmation = confirmation
            .map(|confirmation| confirmation.take().map_err(|_| CardInitError::InvalidPin))
            .transpose()?;
        let kind = checked_pin_kind(&pin, confirmation.as_ref(), pin_kind)?;
        drop(confirmation);
        let secret = satochip_pin(&pin)?;
        drop(pin);
        let seed = lock(&self.seed)?
            .as_ref()
            .map(|seed| {
                let mut boxed = Box::new(Zeroizing::new([0u8; 64]));
                boxed.copy_from_slice(seed.as_slice());
                boxed
            })
            .ok_or(CardInitError::InvalidState)?;
        let card = match factory(seed, secret, kind, self.expected.clone()) {
            Ok(card) => card,
            Err(error) => {
                self.cancel();
                return Err(error.into());
            }
        };
        Ok(Arc::new(CardInitSession {
            card,
            account: self.account.clone(),
            retained: Mutex::new(Some(Arc::clone(self))),
        }))
    }
}

enum Retention {
    /// The session continues and may still release the material.
    Keep,
    /// The session ended before anything was written for this PIN choice; the
    /// material goes back to its owner so the user can identify the card again.
    Return,
    Erase,
}

fn retention(error: &CardInitError, progress: Option<CardInitStep>) -> Retention {
    match error {
        CardInitError::CardStateChanged => Retention::Return,
        CardInitError::WrongPin { remaining } if *remaining > 0 => Retention::Return,
        _ if progress == Some(CardInitStep::AwaitingCard) => Retention::Keep,
        _ => Retention::Erase,
    }
}

impl CardInitSession {
    pub(crate) fn release_material(&self) {
        let retained = self
            .retained
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take();
        if let Some(material) = retained {
            material.cancel();
        }
    }

    fn settle_material(&self, result: &Result<InitializationProgress, InitializationError>) {
        let Err(error) = result else {
            self.release_material();
            return;
        };
        let progress = self.card.progress().ok().map(CardInitStep::from);
        match retention(&CardInitError::from(error.clone()), progress) {
            Retention::Keep => {}
            Retention::Return => {
                self.retained
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .take();
            }
            Retention::Erase => self.release_material(),
        }
    }
}

fn cancel_pins(pin: &Arc<PendingCardPin>, confirmation: Option<&Arc<PendingCardPin>>) {
    pin.cancel();
    if let Some(confirmation) = confirmation {
        confirmation.cancel();
    }
}

fn parse_expected_authentikey(
    expected_identity: Option<Vec<u8>>,
    pin: &Arc<PendingCardPin>,
    confirmation: Option<&Arc<PendingCardPin>>,
) -> Result<Option<[u8; 33]>, CardInitError> {
    match expected_identity
        .map(|bytes| <[u8; 33]>::try_from(bytes.as_slice()))
        .transpose()
    {
        Ok(value) => Ok(value),
        Err(_) => {
            cancel_pins(pin, confirmation);
            Err(CardInitError::InvalidCardIdentity)
        }
    }
}

fn checked_pin_kind(
    pin: &SessionPin,
    confirmation: Option<&SessionPin>,
    pin_kind: CardInitPinKind,
) -> Result<InitializationPinKind, CardInitError> {
    match (pin_kind, confirmation) {
        (CardInitPinKind::New, Some(confirmation)) if pin.matches(confirmation) => {
            Ok(InitializationPinKind::New)
        }
        (CardInitPinKind::New, _) => Err(CardInitError::PinMismatch),
        (CardInitPinKind::Existing, None) => Ok(InitializationPinKind::Existing),
        (CardInitPinKind::Existing, Some(_)) => Err(CardInitError::InvalidState),
    }
}

#[uniffi::export]
impl CardSetupSession {
    #[uniffi::constructor]
    pub fn new_for_model(
        pin: Arc<PendingCardPin>,
        confirmation: Option<Arc<PendingCardPin>>,
        pin_kind: CardInitPinKind,
        model: CardModel,
    ) -> Result<Arc<Self>, CardInitError> {
        Self::new_for_model_with_expected_identity(pin, confirmation, pin_kind, model, None)
    }

    #[uniffi::constructor]
    pub fn new_for_model_with_expected_identity(
        pin: Arc<PendingCardPin>,
        confirmation: Option<Arc<PendingCardPin>>,
        pin_kind: CardInitPinKind,
        model: CardModel,
        expected_identity: Option<Vec<u8>>,
    ) -> Result<Arc<Self>, CardInitError> {
        let expected_authentikey =
            parse_expected_authentikey(expected_identity, &pin, confirmation.as_ref())?;
        let pin = pin.take().map_err(|_| CardInitError::InvalidPin)?;
        let confirmation = confirmation
            .map(|value| value.take().map_err(|_| CardInitError::InvalidPin))
            .transpose()?;
        let profile = backend_profile(model).map_err(|_| CardInitError::CardUnsupportedVersion)?;
        let kind = checked_pin_kind(&pin, confirmation.as_ref(), pin_kind)?;
        let secret = satochip_pin(&pin)?;
        let card = InitializationSession::new_setup_for_profile_with_expected_identity(
            secret,
            kind,
            profile,
            expected_authentikey,
        )?;
        Ok(Arc::new(Self {
            card,
            entropy: Mutex::new(SetupEntropy::default()),
        }))
    }

    pub fn confirm_risk(&self, accepted: bool) -> Result<(), CardInitError> {
        Ok(self.card.confirm_setup_risk(accepted)?)
    }

    pub fn progress(&self) -> Result<CardInitStep, CardInitError> {
        Ok(self.card.progress()?.into())
    }

    pub fn connect(&self, channel: Arc<CardChannelAdapter>) -> Result<CardInitStep, CardInitError> {
        let signer_channel: Arc<dyn SignerCardChannel> = channel.clone();
        self.card
            .connect(signer_channel)
            .map(Into::into)
            .map_err(|error| {
                SignerCardChannel::close(channel.as_ref());
                error.into()
            })
    }

    pub fn verify_identity(&self) -> Result<CardInitStep, CardInitError> {
        Ok(self.card.verify_identity()?.into())
    }

    pub fn card_random_availability(&self) -> Result<CardRandomAvailability, CardInitError> {
        Ok(self.card.card_random_availability()?.into())
    }

    pub fn card_random_failure(&self) -> Result<Option<CardInitError>, CardInitError> {
        Ok(self.card.card_random_failure()?.map(Into::into))
    }

    pub fn set_card_random_retry_pin(&self, pin: Arc<PendingCardPin>) -> Result<(), CardInitError> {
        let pin = pin.take().map_err(|_| CardInitError::InvalidPin)?;
        self.card.set_card_random_retry_pin(satochip_pin(&pin)?)?;
        Ok(())
    }

    pub fn discard_generation(&self) -> Result<(), CardInitError> {
        let mut state = lock(&self.entropy)?;
        self.reset_generation_round_locked(&mut state)
    }

    pub fn has_session_pin(&self) -> bool {
        self.card.has_session_pin()
    }

    pub fn clear_completed_setup_pin(&self) -> Result<(), CardInitError> {
        Ok(self.card.clear_completed_setup_pin()?)
    }

    /// End the previous generation round before accepting a fresh contribution.
    pub fn fetch_card_random(
        &self,
        channel: Arc<CardChannelAdapter>,
    ) -> Result<CardInitStep, CardInitError> {
        let result = (|| {
            {
                let mut state = lock(&self.entropy)?;
                self.reset_generation_round_locked(&mut state)?;
            }
            Ok(self.card.fetch_card_random(channel.clone())?.into())
        })();
        if result.is_err() {
            SignerCardChannel::close(channel.as_ref());
        }
        result
    }

    /// Bind generation mode to the completed round, including explicit fallback.
    pub fn generate_mnemonic(&self) -> Result<Arc<crate::CardInitGeneration>, CardInitError> {
        let (entropy, round) = {
            let mut state = lock(&self.entropy)?;
            if state.ended || state.generated {
                return Err(CardInitError::InvalidState);
            }
            if self.card.progress()? != InitializationProgress::Completed {
                return Err(CardInitError::NotReady);
            }
            let entropy = match self.card.card_random_availability()? {
                oms_signer_satochip::CardRandomAvailability::Collected => {
                    if state.handle.is_some() {
                        return Err(CardInitError::InvalidState);
                    }
                    let card = self.card.take_card_random()?;
                    let handle = CardEntropyHandle::new(
                        oms_card_provisioning::ExternalEntropy::new(card.into_bytes()),
                    );
                    state.handle = Some(handle.clone());
                    Some(handle)
                }
                _ if self.card.phone_only_confirmed()? => None,
                _ => return Err(CardInitError::InvalidState),
            };
            state.generated = true;
            (entropy, state.round)
        };
        let generator = crate::CardInitGeneration::new_from_setup(entropy)?;
        let mut state = lock(&self.entropy)?;
        if state.ended || state.round != round {
            generator.cancel();
            return Err(CardInitError::Ended);
        }
        state.generation = Some(Arc::downgrade(&generator));
        Ok(generator)
    }

    pub fn retry_card_random(
        &self,
        channel: Arc<CardChannelAdapter>,
    ) -> Result<CardInitStep, CardInitError> {
        let result = self.card.retry_card_random(channel.clone());
        if result.is_err() {
            SignerCardChannel::close(channel.as_ref());
        }
        Ok(result?.into())
    }

    pub fn confirm_phone_only(&self, accepted: bool) -> Result<CardInitStep, CardInitError> {
        Ok(self.card.confirm_phone_only(accepted)?.into())
    }

    pub fn finish_setup_for_import(&self) -> Result<CardInitStep, CardInitError> {
        let step = self.card.finish_setup_for_import()?;
        self.discard_generation()?;
        Ok(step.into())
    }

    pub fn setup_sent(&self) -> bool {
        self.card.setup_sent()
    }

    /// Public compressed Authentikey bound by this setup session, if any.
    pub fn identity_public_key(&self) -> Option<Vec<u8>> {
        self.card.identity_public_key().map(|key| key.to_vec())
    }

    pub fn cancel(&self) {
        let (handle, write, generator) = {
            let mut state = self.entropy.lock().unwrap_or_else(|e| e.into_inner());
            state.ended = true;
            (
                state.handle.take(),
                state.write_session.take().and_then(|s| s.upgrade()),
                state.generation.take().and_then(|g| g.upgrade()),
            )
        };
        if let Some(handle) = handle {
            handle.end_session();
        }
        if let Some(write) = write {
            write.cancel();
        }
        if let Some(generator) = generator {
            generator.cancel();
        }
        self.card.cancel();
    }
}

impl CardSetupSession {
    fn reset_generation_round_locked(&self, state: &mut SetupEntropy) -> Result<(), CardInitError> {
        if state.ended || state.write_session.is_some() {
            return Err(CardInitError::Ended);
        }
        self.card.discard_generation()?;
        state.round += 1;
        state.generated = false;
        if let Some(generator) = state.generation.take().and_then(|g| g.upgrade()) {
            generator.cancel();
        }
        if let Some(handle) = state.handle.take() {
            handle.end_session();
        }
        Ok(())
    }

    /// Transfer to an opaque handle exactly once, serialized against cancellation.
    pub fn take_card_entropy(&self) -> Result<Arc<CardEntropyHandle>, CardInitError> {
        let mut state = lock(&self.entropy)?;
        if state.ended {
            return Err(CardInitError::Ended);
        }
        if state.handle.is_some() {
            return Err(CardInitError::InvalidState);
        }
        let card = self.card.take_card_random()?;
        let handle = CardEntropyHandle::new(oms_card_provisioning::ExternalEntropy::new(
            card.into_bytes(),
        ));
        state.handle = Some(Arc::clone(&handle));
        Ok(handle)
    }
}

#[uniffi::export]
impl CardInitSession {
    pub fn progress(&self) -> Result<CardInitStep, CardInitError> {
        Ok(self.card.progress()?.into())
    }

    /// Expected public account; on `Completed` the card read it back byte for byte.
    pub fn account(&self) -> CardInitAccount {
        self.account.clone()
    }

    /// One tap. The first tap sends the PIN and stops for identity verification;
    /// a reconnect verifies the locked identity before any PIN.
    pub fn connect(&self, channel: Arc<CardChannelAdapter>) -> Result<CardInitStep, CardInitError> {
        let signer_channel: Arc<dyn SignerCardChannel> = channel.clone();
        let result = self.card.connect(signer_channel);
        self.settle_material(&result);
        match result {
            Ok(progress) => Ok(progress.into()),
            Err(error) => {
                SignerCardChannel::close(channel.as_ref());
                Err(error.into())
            }
        }
    }

    pub fn verify_identity(&self) -> Result<CardInitStep, CardInitError> {
        Ok(self.card.verify_identity()?.into())
    }

    /// Public compressed Authentikey verified during this session, if bound.
    pub fn identity_public_key(&self) -> Option<Vec<u8>> {
        self.card.identity_public_key()
    }

    /// The unified risk prompt answer; declining ends the session without sending the seed.
    pub fn confirm_risk(&self, accepted: bool) -> Result<CardInitStep, CardInitError> {
        self.card.confirm_risk(accepted)?;
        Ok(self.card.progress()?.into())
    }

    pub fn write_and_verify(&self) -> Result<CardInitStep, CardInitError> {
        Ok(self.card.write_and_verify()?.into())
    }

    pub fn outcome(&self) -> CardInitOutcome {
        self.card.termination().into()
    }

    /// Ends the phone session and erases its secrets, including the retained
    /// material; it does not undo card commands.
    pub fn cancel(&self) -> CardInitOutcome {
        self.release_material();
        self.card.cancel().into()
    }
}
