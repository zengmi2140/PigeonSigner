use std::sync::Arc;

use clap::ArgMatches;
use oms_core::{AccountType, Network, account_path, read_master_fingerprint};
use oms_pcsc::PcscChannel;
use oms_signer_api::{
    AccountInfo, CancellationToken, Capabilities, CardChannel, DerivationPath, InterruptReason,
    SignOutcome, SignProgressListener, Signer, SignerError, SigningPlan,
};
use oms_signer_keycard::{CardTrust, KeycardSigner, TrustAnchors};
use oms_signer_satochip::{ConfirmedCardIdentity, SatochipSigner};
use oms_signer_seed_testing::{INTEGRATION_WORD_INDICES, TestSeedSigner};

use crate::cli_args::{backend_profile, card_profile, parse_hex_array};
use crate::keycard_account;
use crate::terminal::{prompt_pin, resolve_reader};

pub(crate) enum BackendConfig {
    TestSeed {
        integration: bool,
    },
    Card {
        reader: Option<String>,
        authentikey: [u8; 33],
        master_fingerprint: [u8; 4],
        profile: oms_ffi::CardModel,
    },
    Keycard {
        reader: Option<String>,
        trusted: Vec<[u8; 33]>,
        drop_after: Option<usize>,
    },
}

impl BackendConfig {
    pub(crate) fn is_card(&self) -> bool {
        matches!(self, Self::Card { .. } | Self::Keycard { .. })
    }

    /// Only Satochip sessions need the card taken out and put back; a Keycard
    /// re-handshake starts on the reader that is still connected.
    pub(crate) fn needs_card_reinsertion(&self) -> bool {
        matches!(self, Self::Card { .. })
    }

    pub(crate) fn expected_master_fingerprint(&self) -> Option<[u8; 4]> {
        match self {
            Self::TestSeed { .. } => None,
            Self::Card {
                master_fingerprint, ..
            } => Some(*master_fingerprint),
            Self::Keycard { .. } => None,
        }
    }

    pub(crate) fn open(&self) -> Result<CliSigner, String> {
        self.open_locked(None)
    }

    /// `locked` is the identity a resumed session must present again; other backends
    /// keep their own identity checks.
    pub(crate) fn open_locked(&self, locked: Option<[u8; 33]>) -> Result<CliSigner, String> {
        match self {
            Self::TestSeed { integration: true } => {
                let signer = TestSeedSigner::from_word_indices(&INTEGRATION_WORD_INDICES, b"")
                    .map_err(|_| "cannot initialize public integration test signer".to_owned())?;
                Ok(CliSigner::TestSeed(signer))
            }
            Self::TestSeed { integration: false } => Ok(CliSigner::TestSeed(TestSeedSigner::new())),
            Self::Card {
                reader,
                authentikey,
                profile,
                ..
            } => {
                let profile = backend_profile(*profile)?;
                let reader_name = resolve_reader(reader.as_deref())?;
                let channel: Arc<dyn CardChannel> = Arc::new(
                    PcscChannel::connect(&reader_name)
                        .map_err(|error| format!("cannot connect to PC/SC reader: {error}"))?,
                );
                let pin = prompt_pin()?;
                let identity = ConfirmedCardIdentity::from_trusted_authentikey_for_profile(
                    authentikey,
                    profile,
                )
                .map_err(|error| format!("invalid trusted Authentikey: {error}"))?;
                let signer = SatochipSigner::authorize(channel, pin, identity)
                    .map_err(|error| format!("Satochip authorization failed: {error}"))?;
                Ok(CliSigner::Card(signer))
            }
            Self::Keycard {
                reader,
                trusted,
                drop_after,
            } => {
                let reader_name = resolve_reader(reader.as_deref())?;
                let card = PcscChannel::connect(&reader_name)
                    .map_err(|error| format!("cannot connect to PC/SC reader: {error}"))?;
                let channel: Arc<dyn CardChannel> = Arc::new(card);
                let anchors = TrustAnchors::test_cards_only();
                let trust = CardTrust::new(&anchors, trusted);
                let authorized =
                    oms_signer_keycard::authorize_locked(channel, &trust, locked.as_ref())
                        .map_err(|error| format!("Keycard authorization failed: {error}"))?;
                let pin = keycard_account::prompt_card_pin()?;
                let signer = KeycardSigner::unlock(authorized, &pin)
                    .map_err(|error| format!("Keycard authorization failed: {error}"))?;
                // The hook simulates one interruption; a resumed session is clean.
                match (drop_after, locked.is_some()) {
                    (Some(signatures), false) => Ok(CliSigner::KeycardDropping {
                        inner: signer,
                        remaining: std::sync::atomic::AtomicUsize::new(*signatures),
                    }),
                    _ => Ok(CliSigner::Keycard(signer)),
                }
            }
        }
    }
}

pub(crate) enum CliSigner {
    TestSeed(TestSeedSigner),
    Card(SatochipSigner),
    Keycard(KeycardSigner),
    /// Test hook: delivers at most `remaining` signatures, then reports a lost card.
    KeycardDropping {
        inner: KeycardSigner,
        remaining: std::sync::atomic::AtomicUsize,
    },
}

impl CliSigner {
    /// The card identity this backend locked, for a resumed session.
    pub(crate) fn identity_public_key(&self) -> Option<[u8; 33]> {
        match self {
            Self::Keycard(signer) => Some(*signer.identity_public_key()),
            Self::KeycardDropping { inner, .. } => Some(*inner.identity_public_key()),
            _ => None,
        }
    }
}

impl Signer for CliSigner {
    fn capabilities(&self) -> Capabilities {
        match self {
            Self::TestSeed(signer) => signer.capabilities(),
            Self::Card(signer) => signer.capabilities(),
            Self::Keycard(signer) => signer.capabilities(),
            Self::KeycardDropping { inner, .. } => inner.capabilities(),
        }
    }

    fn get_account(&self, path: &DerivationPath) -> Result<AccountInfo, SignerError> {
        match self {
            Self::TestSeed(signer) => signer.get_account(path),
            Self::Card(signer) => signer.get_account(path),
            Self::Keycard(signer) => signer.get_account(path),
            Self::KeycardDropping { inner, .. } => inner.get_account(path),
        }
    }

    fn sign(
        &self,
        plan: &SigningPlan,
        listener: &dyn SignProgressListener,
        cancel: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        match self {
            Self::TestSeed(signer) => signer.sign(plan, listener, cancel),
            Self::Card(signer) => signer.sign(plan, listener, cancel),
            Self::Keycard(signer) => signer.sign(plan, listener, cancel),
            Self::KeycardDropping { inner, remaining } => {
                for item in plan.items() {
                    if remaining.load(std::sync::atomic::Ordering::SeqCst) == 0 {
                        return Ok(SignOutcome::Interrupted(InterruptReason::Disconnected));
                    }
                    remaining.fetch_sub(1, std::sync::atomic::Ordering::SeqCst);
                    let single =
                        SigningPlan::new(vec![item.clone()]).map_err(|_| SignerError::Internal)?;
                    let outcome = inner.sign(&single, listener, cancel)?;
                    if outcome != SignOutcome::Completed {
                        return Ok(outcome);
                    }
                }
                Ok(SignOutcome::Completed)
            }
        }
    }
}

pub(crate) fn backend_config(args: &ArgMatches) -> Result<BackendConfig, String> {
    if args.get_flag("keycard") {
        let mut trusted = Vec::new();
        for value in args
            .get_many::<String>("trusted-card")
            .into_iter()
            .flatten()
        {
            trusted.push(keycard_account::compressed_key(value)?);
        }
        if trusted.is_empty() {
            return Err("--keycard requires at least one --trusted-card identity key".to_owned());
        }
        let reader = args.get_one::<String>("reader").cloned();
        if reader.as_ref().is_some_and(String::is_empty) {
            return Err("--reader must contain the full PC/SC reader name".to_owned());
        }
        let drop_after = args.get_one::<usize>("drop-after").copied();
        return Ok(BackendConfig::Keycard {
            reader,
            trusted,
            drop_after,
        });
    }

    if args.get_flag("card") {
        let authentikey = parse_hex_array::<33>(
            args.get_one::<String>("authentikey")
                .ok_or("missing --authentikey")?,
            "--authentikey",
        )?;
        ConfirmedCardIdentity::from_trusted_authentikey(&authentikey).map_err(|_| {
            "--authentikey must be a valid compressed secp256k1 public key".to_owned()
        })?;
        let master_fingerprint = parse_hex_array::<4>(
            args.get_one::<String>("master-fingerprint")
                .ok_or("missing --master-fingerprint")?,
            "--master-fingerprint",
        )?;
        let reader = args.get_one::<String>("reader").cloned();
        if reader.as_ref().is_some_and(String::is_empty) {
            return Err("--reader must contain the full PC/SC reader name".to_owned());
        }
        return Ok(BackendConfig::Card {
            reader,
            authentikey,
            master_fingerprint,
            profile: card_profile(args),
        });
    }

    if args.get_flag("integration-test-seed") {
        Ok(BackendConfig::TestSeed { integration: true })
    } else if args.get_flag("test-seed") {
        Ok(BackendConfig::TestSeed { integration: false })
    } else {
        Err("no backend selected; pass a test-seed option or --card".to_owned())
    }
}

/// Applet 4.0 refuses the master chain code, so a Keycard's master fingerprint comes
/// from the account read itself instead of a master-path account.
pub(crate) fn backend_master_fingerprint(
    backend: &BackendConfig,
    signer: &dyn Signer,
    kind: AccountType,
    network: Network,
    account: u32,
) -> Result<[u8; 4], String> {
    match backend {
        BackendConfig::Keycard { .. } => signer
            .get_account(&account_path(kind, network, account).map_err(|error| error.to_string())?)
            .map_err(|error| error.to_string())
            .map(|info| info.master_fingerprint),
        _ => confirmed_master_fingerprint(backend, signer),
    }
}

/// Releases the previous connection before reconnecting: PC/SC shares the reader
/// exclusively, so the old session must be gone before the card is opened again.
pub(crate) fn reopen_for_resume(
    backend: &BackendConfig,
    previous: CliSigner,
) -> Result<CliSigner, String> {
    let locked = previous.identity_public_key();
    drop(previous);
    backend.open_locked(locked)
}

pub(crate) fn confirmed_master_fingerprint(
    backend: &BackendConfig,
    signer: &dyn Signer,
) -> Result<[u8; 4], String> {
    let actual = read_master_fingerprint(signer).map_err(|error| error.to_string())?;
    if let Some(expected) = backend.expected_master_fingerprint() {
        if actual != expected {
            return Err("card wallet does not match --master-fingerprint".to_owned());
        }
        Ok(expected)
    } else {
        Ok(actual)
    }
}
