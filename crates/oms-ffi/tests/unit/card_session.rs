use crate::backend::{CardAuthorization, CardBackend};
use crate::secret::WalletState;
use crate::{
    AppNetwork, CardChannel, CardChannelAdapter, CardChannelError, PendingCardPin, SignProgress,
    TransactionObserver, WalletSession,
};
use oms_core::{CurrentWallet, Network, bip84_account_path};
use oms_signer_api::{
    AccountInfo, CancellationToken, Capabilities, DerivationPath, InterruptReason, SignOutcome,
    SignProgressListener, Signer, SignerError, SigningPlan,
};
use oms_signer_seed_testing::{Faults, TestSeedSigner};
use std::sync::{
    Arc, Condvar, Mutex,
    atomic::{AtomicBool, Ordering},
    mpsc,
};
use std::time::Duration;

const TWO_INPUTS: &str = "two-inputs";
const TEST_AUTHENTIKEY: [u8; 33] = [
    0x02, 0x79, 0xbe, 0x66, 0x7e, 0xf9, 0xdc, 0xbb, 0xac, 0x55, 0xa0, 0x62, 0x95, 0xce, 0x87, 0x0b,
    0x07, 0x02, 0x9b, 0xfc, 0xdb, 0x2d, 0xce, 0x28, 0xd9, 0x59, 0xf2, 0x81, 0x5b, 0x16, 0xf8, 0x17,
    0x98,
];

fn fixture() -> (Vec<u16>, Vec<u8>) {
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/psbt/seedsigner.json"
    ))
    .expect("fixture JSON");
    assert_eq!(vectors["cases"][0]["id"], TWO_INPUTS);
    let indices = vectors["wallets"]["two_input_seed"]["word_indices"]
        .as_array()
        .expect("word indices")
        .iter()
        .map(|word| word.as_u64().expect("word index") as u16)
        .collect();
    let psbt = vectors["cases"][0]["psbt_base64"]
        .as_str()
        .expect("PSBT")
        .as_bytes()
        .to_vec();
    (indices, psbt)
}

#[derive(Default)]
struct ProbeState {
    transmits: std::sync::atomic::AtomicU64,
    closed: AtomicBool,
}

struct ProbeChannel(Arc<ProbeState>);

impl CardChannel for ProbeChannel {
    fn transmit(&self, _: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        self.0.transmits.fetch_add(1, Ordering::SeqCst);
        Ok(vec![0x90, 0x00])
    }

    fn is_connected(&self) -> bool {
        !self.0.closed.load(Ordering::SeqCst)
    }

    fn set_timeout(&self, _: u32) -> Result<(), CardChannelError> {
        Ok(())
    }

    fn close(&self) {
        self.0.closed.store(true, Ordering::SeqCst);
    }
}

fn install_fake_authorization(
    backend: &CardBackend,
    signer: Arc<dyn Signer>,
    channel: Arc<CardChannelAdapter>,
    end_session: impl Fn() + Send + Sync + 'static,
) {
    let (generation, previous) = backend.begin_authorization().expect("advance generation");
    previous.close(true);
    let authorization = CardAuthorization::new(signer, channel, end_session);
    assert!(
        backend
            .install_authorization(generation, authorization)
            .is_ok()
    );
}

fn fake_card_tap_authorization<S: Signer + 'static>(
    signer: Arc<S>,
    channel_state: Arc<ProbeState>,
) -> Arc<crate::CardTapAuthorization> {
    let signer: Arc<dyn Signer> = signer;
    let authorization = CardAuthorization::new(
        signer,
        CardChannelAdapter::new(Box::new(ProbeChannel(channel_state))),
        || {},
    );
    crate::CardTapAuthorization::from_authorization_for_test(authorization, TEST_AUTHENTIKEY)
}

struct RecordingAccountSigner {
    accounts: Vec<AccountInfo>,
    fail_once: AtomicBool,
    paths: Mutex<Vec<DerivationPath>>,
}

struct AccountGateSigner {
    seed: TestSeedSigner,
    started: Mutex<Option<mpsc::Sender<()>>>,
    release: Arc<(Mutex<bool>, Condvar)>,
}

impl Signer for AccountGateSigner {
    fn capabilities(&self) -> Capabilities {
        self.seed.capabilities()
    }
    fn get_account(&self, path: &DerivationPath) -> Result<AccountInfo, SignerError> {
        if let Some(started) = self.started.lock().unwrap().take() {
            started.send(()).unwrap();
            let (lock, wake) = &*self.release;
            let mut released = lock.lock().unwrap();
            while !*released {
                released = wake.wait(released).unwrap();
            }
        }
        self.seed.get_account(path)
    }
    fn sign(
        &self,
        plan: &SigningPlan,
        listener: &dyn SignProgressListener,
        cancel: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        self.seed.sign(plan, listener, cancel)
    }
}

#[test]
fn cancelled_card_account_change_depends_on_commit_order() {
    let seed = TestSeedSigner::new();
    let backend = CardBackend::new(TEST_AUTHENTIKEY);
    let wallet = wallet_with_card_backend(&seed, Arc::clone(&backend));
    let (started_tx, started_rx) = mpsc::channel();
    let release = Arc::new((Mutex::new(false), Condvar::new()));
    let signer = Arc::new(AccountGateSigner {
        seed: TestSeedSigner::new(),
        started: Mutex::new(Some(started_tx)),
        release: Arc::clone(&release),
    });
    let channel = Arc::new(ProbeState::default());
    install_fake_authorization(
        &backend,
        signer,
        CardChannelAdapter::new(Box::new(ProbeChannel(Arc::clone(&channel)))),
        || {},
    );
    let worker_wallet = Arc::clone(&wallet);
    let worker = std::thread::spawn(move || worker_wallet.change_account(1));
    started_rx
        .recv_timeout(Duration::from_secs(5))
        .expect("account derivation started");
    assert_eq!(wallet.snapshot().unwrap().account, 0);
    wallet.close_card_authorization().unwrap();
    assert!(channel.closed.load(Ordering::SeqCst));
    let (lock, wake) = &*release;
    *lock.lock().unwrap() = true;
    wake.notify_one();
    assert!(worker.join().unwrap().is_err());
    assert_eq!(
        wallet.snapshot().unwrap().account,
        0,
        "revocation before commit preserves account"
    );

    install_fake_authorization(
        &backend,
        Arc::new(TestSeedSigner::new()),
        CardChannelAdapter::new(Box::new(ProbeChannel(Arc::new(ProbeState::default())))),
        || {},
    );
    wallet.change_account(1).unwrap();
    wallet.close_card_authorization().unwrap();
    assert_eq!(
        wallet.snapshot().unwrap().account,
        1,
        "revocation after commit does not undo the account change"
    );
}

impl Signer for RecordingAccountSigner {
    fn capabilities(&self) -> Capabilities {
        Capabilities {
            backend_id: "public-account-fixture",
            algorithms: vec![],
            script_types: vec![oms_signer_api::ScriptType::P2wpkh],
        }
    }

    fn get_account(&self, path: &DerivationPath) -> Result<AccountInfo, SignerError> {
        self.paths.lock().unwrap().push(path.clone());
        if self.fail_once.swap(false, Ordering::SeqCst) {
            return Err(SignerError::Disconnected);
        }
        self.accounts
            .iter()
            .find(|account| &account.path == path)
            .cloned()
            .ok_or(SignerError::InvalidPath)
    }

    fn sign(
        &self,
        _: &SigningPlan,
        _: &dyn SignProgressListener,
        _: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        Err(SignerError::Unsupported)
    }
}

fn public_fixture_bytes<const N: usize>(value: &serde_json::Value) -> [u8; N] {
    let text = value.as_str().unwrap().as_bytes();
    assert_eq!(text.len(), N * 2);
    std::array::from_fn(|index| {
        u8::from_str_radix(
            std::str::from_utf8(&text[index * 2..index * 2 + 2]).unwrap(),
            16,
        )
        .unwrap()
    })
}

#[test]
fn card_account_retry_and_change_keep_the_selected_network() {
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/qr/native-accounts.json"
    ))
    .unwrap();
    for (app_network, network, name) in [
        (AppNetwork::Bitcoin, Network::Bitcoin, "bitcoin"),
        (AppNetwork::Signet, Network::Signet, "signet"),
    ] {
        let signer = Arc::new(RecordingAccountSigner {
            accounts: (0..=1)
                .map(|number| {
                    let case = vectors["cases"]
                        .as_array()
                        .unwrap()
                        .iter()
                        .find(|case| case["network"] == name && case["account"] == number)
                        .unwrap();
                    AccountInfo {
                        master_fingerprint: public_fixture_bytes(&case["fingerprint"]),
                        path: bip84_account_path(network, number).unwrap(),
                        parent_fingerprint: public_fixture_bytes(&case["parent_fingerprint"]),
                        chain_code: public_fixture_bytes(&case["chain_code"]),
                        public_key: public_fixture_bytes(&case["public_key"]),
                    }
                })
                .collect(),
            fail_once: AtomicBool::new(true),
            paths: Mutex::new(Vec::new()),
        });
        let failed_channel = Arc::new(ProbeState::default());
        let failed = fake_card_tap_authorization(Arc::clone(&signer), Arc::clone(&failed_channel));
        assert!(
            WalletSession::new_card_candidate(failed, app_network, 0, crate::AccountType::P2wpkh)
                .is_err()
        );
        assert!(failed_channel.closed.load(Ordering::SeqCst));

        let retry =
            fake_card_tap_authorization(Arc::clone(&signer), Arc::new(ProbeState::default()));
        let wallet =
            WalletSession::new_card_candidate(retry, app_network, 0, crate::AccountType::P2wpkh)
                .unwrap();
        let expected = vectors["cases"]
            .as_array()
            .unwrap()
            .iter()
            .find(|case| case["network"] == name && case["account"] == 0)
            .unwrap();
        assert_eq!(wallet.snapshot().unwrap().network, app_network);
        assert_eq!(wallet.export_account().unwrap().text, expected["text_qr"]);
        assert_eq!(
            wallet.address(crate::AddressChain::Receive, 0).unwrap(),
            expected["receive"][0]
        );

        let backend = Arc::clone(&wallet.state.lock().unwrap().as_ref().unwrap().backend);
        install_fake_authorization(
            &backend,
            signer.clone(),
            CardChannelAdapter::new(Box::new(ProbeChannel(Arc::new(ProbeState::default())))),
            || {},
        );
        wallet.change_account(1).unwrap();
        assert_eq!(wallet.snapshot().unwrap().network, app_network);
        let paths = signer.paths.lock().unwrap();
        let account0 = bip84_account_path(network, 0).unwrap();
        let account1 = bip84_account_path(network, 1).unwrap();
        assert!(paths.iter().filter(|path| **path == account0).count() >= 2);
        assert!(paths.contains(&account1));
        drop(paths);
        wallet.end_session();
    }
}

fn wallet_with_card_backend(
    seed: &TestSeedSigner,
    backend: Arc<CardBackend>,
) -> Arc<WalletSession> {
    wallet_with_card_backend_on_network(seed, backend, Network::Signet)
}

fn wallet_with_card_backend_on_network(
    seed: &TestSeedSigner,
    backend: Arc<CardBackend>,
    network: Network,
) -> Arc<WalletSession> {
    let account_path = bip84_account_path(network, 0).expect("account path");
    let fingerprint = seed
        .get_account(&account_path)
        .expect("account data")
        .master_fingerprint;
    let wallet =
        CurrentWallet::establish(seed, fingerprint, network, 0).expect("wallet matches backend");
    Arc::new(WalletSession {
        state: Mutex::new(Some(WalletState {
            account_types: vec![crate::AccountType::P2wpkh],
            backend,
            wallet,
            active: None,
            running: false,
            profile_locked: false,
            tx_guard: oms_core::SessionTxGuard::new(),
        })),
        revision: std::sync::atomic::AtomicU64::new(0),
        id: crate::signing::next_session_id().expect("session id"),
    })
}

fn three_input_fixture() -> Vec<u8> {
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/psbt/shieldsigner.json"
    ))
    .expect("external PSBT vectors");
    let case = vectors["cases"]
        .as_array()
        .expect("cases")
        .iter()
        .find(|case| case["id"] == "NORMAL-4_multi_input")
        .expect("external three-input vector");
    assert_eq!(
        case["expected"]["signed_inputs"],
        serde_json::json!([0, 1, 2])
    );
    case["psbt_base64"]
        .as_str()
        .expect("PSBT")
        .as_bytes()
        .to_vec()
}

struct NoEvents;

impl TransactionObserver for NoEvents {
    fn on_progress(&self, _: SignProgress) {
        panic!("a revoked authorization must not report progress");
    }
}

#[test]
fn card_tap_rejects_a_consumed_pin_before_any_apdu() {
    let signer = Arc::new(TestSeedSigner::new());
    let tap = fake_card_tap_authorization(signer, Arc::new(ProbeState::default()));
    let later_state = Arc::new(ProbeState::default());
    let later_pin = pin_request(b"1234".to_vec());
    later_pin.cancel();
    assert_eq!(
        tap.identity()
            .authorize(
                CardChannelAdapter::new(Box::new(ProbeChannel(Arc::clone(&later_state)))),
                later_pin,
            )
            .err(),
        Some(crate::SessionError::InvalidState)
    );
    assert_eq!(later_state.transmits.load(Ordering::SeqCst), 0);
    assert!(later_state.closed.load(Ordering::SeqCst));
}

#[test]
fn first_tap_reads_the_selected_multisig_account_and_closes_the_channel() {
    let signer = Arc::new(TestSeedSigner::new());
    let channel = Arc::new(ProbeState::default());
    let tap = fake_card_tap_authorization(Arc::clone(&signer), Arc::clone(&channel));
    let candidate = WalletSession::new_card_candidate(
        Arc::clone(&tap),
        AppNetwork::Signet,
        3,
        crate::AccountType::P2wsh,
    )
    .expect("read the selected account");
    assert!(channel.closed.load(Ordering::SeqCst));
    let snapshot = candidate
        .snapshot()
        .expect("read snapshot without the card");
    assert_eq!(snapshot.path, "m/48h/1h/3h/2h");
    assert_eq!(snapshot.account, 3);
    assert!(snapshot.descriptor.is_empty());
    assert!(matches!(
        WalletSession::new_card_candidate(tap, AppNetwork::Signet, 0, crate::AccountType::P2wpkh),
        Err(crate::SessionError::InvalidState)
    ));
}

#[test]
fn saved_card_profile_requires_the_locked_identity_and_complete_account() {
    let seed = TestSeedSigner::new();
    let original = wallet_with_card_backend_on_network(
        &seed,
        CardBackend::new(TEST_AUTHENTIKEY),
        Network::Bitcoin,
    );
    let profile = original.confirmed_profile_account().unwrap();
    original.end_session();

    assert_eq!(
        WalletSession::open_card_profile(
            profile.clone(),
            crate::CardModel::SatochipV0_12,
            vec![0; 33],
        )
        .err(),
        Some(crate::SessionError::InvalidCardIdentity)
    );

    for (signer, expected) in [
        (
            Arc::new(TestSeedSigner::new()) as Arc<dyn Signer>,
            Ok(crate::SignState::Export),
        ),
        (
            Arc::new(TestSeedSigner::with_passphrase(b"other")) as Arc<dyn Signer>,
            Err(crate::SessionError::CardWalletMismatch),
        ),
        (
            Arc::new(DecoyAccountSigner {
                inner: TestSeedSigner::new(),
                decoy: TestSeedSigner::with_passphrase(b"other"),
                lie: AccountLie::ChainCode,
            }) as Arc<dyn Signer>,
            Err(crate::SessionError::CardWalletMismatch),
        ),
    ] {
        let wallet = WalletSession::open_card_profile(
            profile.clone(),
            crate::CardModel::SatochipV0_12,
            TEST_AUTHENTIKEY.to_vec(),
        )
        .expect("saved profile opens with zero card tap");
        assert_eq!(wallet.has_card_session_pin(), Ok(false));
        assert_eq!(wallet.confirmed_profile_account().unwrap(), profile);

        let tx = wallet
            .clone()
            .import_transaction(three_input_fixture())
            .expect("offline review");
        let review = tx.review().expect("review snapshot");
        tx.confirm(review.transaction_id).expect("confirm review");

        let state = Arc::new(ProbeState::default());
        let adapter = CardChannelAdapter::new(Box::new(ProbeChannel(state.clone())));
        let actual = tx.run_with_card_using(
            review.transaction_id,
            false,
            adapter,
            Some(pin_request(b"1234".to_vec())),
            Box::new(IgnoreEvents),
            move |locked, channel, _| {
                assert_eq!(locked.model(), crate::CardModel::SatochipV0_12);
                Ok(CardAuthorization::new(signer, channel, || {}))
            },
        );
        assert!(state.closed.load(Ordering::SeqCst));
        assert_eq!(wallet.has_card_session_pin(), Ok(false));
        match expected {
            Ok(sign_state) => {
                let snapshot = actual.expect("matching card signs");
                assert_eq!(snapshot.state, sign_state);
                assert!(!tx.signed_psbt().unwrap().is_empty());
            }
            Err(err) => {
                assert_eq!(actual.err(), Some(err));
                assert_eq!(tx.status().unwrap().state, crate::SignState::Rejected);
                assert_eq!(tx.status().unwrap().progress.completed, 0);
            }
        }
        wallet.end_session();
    }
}

#[test]
fn saved_keycard_profile_rejects_unknown_identity_and_changed_chain_code() {
    let seed = TestSeedSigner::new();
    let original = wallet_with_card_backend_on_network(
        &seed,
        CardBackend::new(TEST_AUTHENTIKEY),
        Network::Bitcoin,
    );
    let profile = original.confirmed_profile_account().unwrap();
    original.end_session();

    assert_eq!(
        WalletSession::open_card_profile(profile.clone(), crate::CardModel::Keycard4, vec![0; 33],)
            .err(),
        Some(crate::SessionError::InvalidCardIdentity)
    );

    for (changed, expected) in [
        (false, Ok(crate::SignState::Export)),
        (true, Err(crate::SessionError::CardWalletMismatch)),
    ] {
        let signer: Arc<dyn Signer> = if changed {
            Arc::new(DecoyAccountSigner {
                inner: TestSeedSigner::new(),
                decoy: TestSeedSigner::with_passphrase(b"other"),
                lie: AccountLie::ChainCode,
            })
        } else {
            Arc::new(TestSeedSigner::new())
        };
        let wallet = WalletSession::open_card_profile(
            profile.clone(),
            crate::CardModel::Keycard4,
            TEST_AUTHENTIKEY.to_vec(),
        )
        .expect("saved keycard profile opens offline");
        assert_eq!(wallet.has_card_session_pin(), Ok(false));

        let tx = wallet
            .clone()
            .import_transaction(three_input_fixture())
            .expect("offline review");
        let review = tx.review().expect("review snapshot");
        tx.confirm(review.transaction_id).expect("confirm review");

        let (state, adapter) = probe_adapter();
        let actual = tx.run_with_card_using(
            review.transaction_id,
            false,
            adapter,
            Some(
                PendingCardPin::new_for_model(b"123456".to_vec(), crate::CardModel::Keycard4)
                    .unwrap(),
            ),
            Box::new(IgnoreEvents),
            move |locked, channel, _| {
                assert_eq!(locked.model(), crate::CardModel::Keycard4);
                Ok(CardAuthorization::new(signer, channel, || {}))
            },
        );
        assert!(state.closed.load(Ordering::SeqCst));
        assert_eq!(wallet.has_card_session_pin(), Ok(false));
        match expected {
            Ok(sign_state) => {
                assert_eq!(actual.unwrap().state, sign_state);
                assert!(!tx.signed_psbt().unwrap().is_empty());
            }
            Err(err) => {
                assert_eq!(actual.err(), Some(err));
                assert_eq!(tx.status().unwrap().state, crate::SignState::Rejected);
                assert_eq!(tx.status().unwrap().progress.completed, 0);
            }
        }
        wallet.end_session();
    }
}

#[test]
fn card_wallet_locks_the_identity_bound_on_its_setup_tap() {
    let signer = Arc::new(TestSeedSigner::new());
    let tap = fake_card_tap_authorization(Arc::clone(&signer), Arc::new(ProbeState::default()));
    let identity = tap.identity();
    assert_eq!(format!("{identity:?}"), "CardSessionIdentity(<public key>)");
    assert_eq!(identity.identity_public_key(), TEST_AUTHENTIKEY.to_vec());
    let wallet =
        WalletSession::new_card_candidate(tap, AppNetwork::Signet, 0, crate::AccountType::P2wpkh)
            .expect("candidate card wallet");
    let guard = wallet.state.lock().expect("wallet state");
    let backend = &guard.as_ref().expect("active wallet").backend;
    assert_eq!(
        backend.identity,
        crate::card_family::CardIdentity::Satochip {
            model: crate::CardModel::SatochipV0_12,
            authentikey: TEST_AUTHENTIKEY,
            unknown: false,
        }
    );
}

#[test]
fn card_wallet_preview_requires_confirmation_and_matches_independent_signet_vectors() {
    let indices = [vec![0; 11], vec![3]].concat();
    let signer = Arc::new(TestSeedSigner::from_word_indices(&indices, b"").expect("test signer"));
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/qr/native-accounts.json"
    ))
    .expect("independent account vectors");
    let expected = vectors["cases"]
        .as_array()
        .expect("cases")
        .iter()
        .find(|case| case["network"] == "signet" && case["account"] == 0)
        .expect("Signet account zero vector");
    let expected_fingerprint: Vec<u8> = expected["fingerprint"]
        .as_str()
        .expect("fingerprint")
        .as_bytes()
        .as_chunks::<2>()
        .0
        .iter()
        .map(|byte| {
            u8::from_str_radix(std::str::from_utf8(byte).expect("hex"), 16).expect("hex byte")
        })
        .collect();

    let invalid_state = Arc::new(ProbeState::default());
    let invalid_tap = fake_card_tap_authorization(Arc::clone(&signer), Arc::clone(&invalid_state));
    assert_eq!(
        WalletSession::new_card_candidate(
            invalid_tap,
            AppNetwork::Signet,
            1 << 31,
            crate::AccountType::P2wpkh,
        )
        .err(),
        Some(crate::SessionError::InvalidAccount)
    );
    assert!(invalid_state.closed.load(Ordering::SeqCst));

    let wallet_state = Arc::new(ProbeState::default());
    let authorization = fake_card_tap_authorization(Arc::clone(&signer), Arc::clone(&wallet_state));
    let wallet = WalletSession::new_card_candidate(
        authorization,
        AppNetwork::Signet,
        0,
        crate::AccountType::P2wpkh,
    )
    .expect("candidate wallet");
    let snapshot = wallet.snapshot().expect("wallet snapshot");
    assert_eq!(snapshot.fingerprint, expected_fingerprint);
    assert_eq!(snapshot.path, "m/84h/1h/0h");
    assert!(wallet_state.closed.load(Ordering::SeqCst));

    let exported = wallet.export_account().expect("account export");
    let hex = |bytes: &[u8]| {
        bytes
            .iter()
            .map(|byte| format!("{byte:02x}"))
            .collect::<String>()
    };
    assert_eq!(hex(&exported.public_key), expected["public_key"]);
    assert_eq!(hex(&exported.chain_code), expected["chain_code"]);
    assert_eq!(
        hex(&exported.parent_fingerprint),
        expected["parent_fingerprint"]
    );
    let receive = expected["receive"].as_array().expect("receive addresses");
    let change = expected["change"].as_array().expect("change addresses");
    for index in 0..3 {
        assert_eq!(
            wallet
                .address(crate::AddressChain::Receive, index)
                .expect("receive address"),
            receive[index as usize].as_str().expect("address")
        );
    }
    assert_eq!(
        wallet
            .address(crate::AddressChain::Change, 0)
            .expect("change address"),
        change[0].as_str().expect("change address")
    );
    assert!(wallet_state.closed.load(Ordering::SeqCst));
    wallet.end_session();
    assert!(wallet_state.closed.load(Ordering::SeqCst));
}

/// Account field a decoy card reports differently while keeping this wallet's
/// master fingerprint, the shape a coerced card would present.
#[derive(Clone, Copy, Debug)]
enum AccountLie {
    MasterFingerprint,
    PublicKey,
    ChainCode,
}

/// Answers with another wallet's account data under the honest master
/// fingerprint and path.
struct DecoyAccountSigner {
    inner: TestSeedSigner,
    decoy: TestSeedSigner,
    lie: AccountLie,
}

impl Signer for DecoyAccountSigner {
    fn capabilities(&self) -> Capabilities {
        self.inner.capabilities()
    }

    fn get_account(&self, path: &DerivationPath) -> Result<AccountInfo, SignerError> {
        let mut account = self.inner.get_account(path)?;
        let decoy = self.decoy.get_account(path)?;
        match self.lie {
            AccountLie::MasterFingerprint => account.master_fingerprint = decoy.master_fingerprint,
            AccountLie::PublicKey => {
                account.parent_fingerprint = decoy.parent_fingerprint;
                account.chain_code = decoy.chain_code;
                account.public_key = decoy.public_key;
            }
            AccountLie::ChainCode => account.chain_code = decoy.chain_code,
        }
        Ok(account)
    }

    fn sign(
        &self,
        _: &SigningPlan,
        _: &dyn SignProgressListener,
        _: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        Err(SignerError::Unsupported)
    }
}

/// Reads the account only until the tag is lost: the shape of a card removed
/// while the renewal tap checks the account.
struct InterruptedAccountSigner {
    inner: TestSeedSigner,
}

impl Signer for InterruptedAccountSigner {
    fn capabilities(&self) -> Capabilities {
        self.inner.capabilities()
    }

    fn get_account(&self, _: &DerivationPath) -> Result<AccountInfo, SignerError> {
        Err(SignerError::Disconnected)
    }

    fn sign(
        &self,
        _: &SigningPlan,
        _: &dyn SignProgressListener,
        _: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        Err(SignerError::Unsupported)
    }
}

#[test]
fn renewal_rejects_a_card_with_the_same_fingerprint_but_a_different_account() {
    for lie in [
        AccountLie::MasterFingerprint,
        AccountLie::PublicKey,
        AccountLie::ChainCode,
    ] {
        let seed = Arc::new(TestSeedSigner::new());
        let (wallet, backend) = card_wallet_with_session_pin(&seed, Some(session_pin()));
        let before = wallet.snapshot().expect("wallet snapshot");
        let (state, adapter) = probe_adapter();
        let decoy = Arc::new(DecoyAccountSigner {
            inner: TestSeedSigner::new(),
            decoy: TestSeedSigner::with_passphrase(b"decoy account"),
            lie,
        });
        assert_eq!(
            wallet.install_card_authorization_using(
                adapter,
                Some(session_pin()),
                move |channel, _, _| { Ok(CardAuthorization::new(decoy, channel, || {})) }
            ),
            Err(crate::SessionError::CardWalletMismatch),
            "{lie:?}"
        );
        assert_eq!(
            state.transmits.load(Ordering::SeqCst),
            0,
            "the account check sends no APDU: {lie:?}"
        );
        assert!(state.closed.load(Ordering::SeqCst));
        assert_eq!(
            wallet.has_card_session_pin(),
            Ok(false),
            "a mismatched account erases the session PIN: {lie:?}"
        );
        assert_eq!(
            wallet.snapshot().expect("wallet survives"),
            before,
            "the rejected tap keeps the original wallet: {lie:?}"
        );
        assert!(
            backend.lease().is_err(),
            "no authorization is installed: {lie:?}"
        );
        wallet.end_session();
        assert!(!backend.has_session_pin());
    }
}

#[test]
fn renewal_keeps_the_session_pin_when_the_account_read_is_interrupted() {
    let seed = Arc::new(TestSeedSigner::new());
    let (wallet, backend) = card_wallet_with_session_pin(&seed, Some(session_pin()));
    let (state, adapter) = probe_adapter();
    let interrupted = Arc::new(InterruptedAccountSigner {
        inner: TestSeedSigner::new(),
    });
    assert_eq!(
        wallet.install_card_authorization_using(adapter, None, move |channel, _, _| {
            Ok(CardAuthorization::new(interrupted, channel, || {}))
        }),
        Err(crate::SessionError::CardChannelFailed),
        "a lost tag is an interruption, not a card verdict"
    );
    assert!(state.closed.load(Ordering::SeqCst));
    assert_eq!(
        wallet.has_card_session_pin(),
        Ok(true),
        "an interruption keeps the session PIN"
    );
    assert!(backend.lease().is_err());
    wallet.end_session();
    assert!(!backend.has_session_pin());
}

#[test]
fn first_wallet_creation_cannot_detect_a_same_fingerprint_account_swap() {
    // Records a limitation, not a desired property: the setup tap has no earlier
    // account to compare, and `CurrentWallet::read_typed` only checks the
    // confirmed master fingerprint, so a card that keeps the fingerprint and
    // swaps the account is accepted and its descriptor is used. Closing this
    // needs a product decision (compare the full account across the setup tap
    // reads, or confirm the account export), not another test.
    let path = bip84_account_path(Network::Signet, 0).expect("account path");
    let honest = Arc::new(TestSeedSigner::new());
    let fingerprint = honest
        .get_account(&path)
        .expect("account data")
        .master_fingerprint;
    let honest_wallet = WalletSession::new_card_candidate(
        fake_card_tap_authorization(honest, Arc::new(ProbeState::default())),
        AppNetwork::Signet,
        0,
        crate::AccountType::P2wpkh,
    )
    .expect("honest wallet");
    let honest_descriptor = honest_wallet.snapshot().expect("snapshot").descriptor;
    for lie in [AccountLie::PublicKey, AccountLie::ChainCode] {
        let decoy = Arc::new(DecoyAccountSigner {
            inner: TestSeedSigner::new(),
            decoy: TestSeedSigner::with_passphrase(b"decoy account"),
            lie,
        });
        let wallet = WalletSession::new_card_candidate(
            fake_card_tap_authorization(decoy, Arc::new(ProbeState::default())),
            AppNetwork::Signet,
            0,
            crate::AccountType::P2wpkh,
        )
        .expect("only the confirmed fingerprint is checked");
        let snapshot = wallet.snapshot().expect("snapshot");
        assert_eq!(snapshot.fingerprint, fingerprint.to_vec(), "{lie:?}");
        assert_ne!(
            snapshot.descriptor, honest_descriptor,
            "the wallet is built from the swapped account: {lie:?}"
        );
    }
}

#[test]
fn card_wallet_construction_requires_a_fresh_tap_before_signing() {
    let (indices, psbt) = fixture();
    let signer = Arc::new(TestSeedSigner::from_word_indices(&indices, b"").expect("test signer"));
    let path = bip84_account_path(Network::Signet, 0).expect("account path");
    let fingerprint = signer
        .get_account(&path)
        .expect("account data")
        .master_fingerprint;
    let channel_state = Arc::new(ProbeState::default());
    let authorization =
        fake_card_tap_authorization(Arc::clone(&signer), Arc::clone(&channel_state));
    let wallet = WalletSession::new_card_candidate(
        authorization,
        AppNetwork::Signet,
        0,
        crate::AccountType::P2wpkh,
    )
    .expect("candidate card wallet");
    assert_eq!(wallet.snapshot().unwrap().fingerprint, fingerprint);
    assert!(channel_state.closed.load(Ordering::SeqCst));

    let transaction = wallet
        .clone()
        .import_transaction(psbt)
        .expect("public wallet remains usable after setup tap closes");
    let review = transaction.review().expect("transaction review");
    transaction.confirm(review.transaction_id).unwrap();
    let (tap_state, tap_adapter) = probe_adapter();
    assert_eq!(
        transaction.run_with_card_using(
            review.transaction_id,
            false,
            tap_adapter,
            None,
            Box::new(IgnoreEvents),
            |_, _, _| unreachable!("must reject before authorization"),
        ),
        Err(crate::SessionError::CardAuthorizationRequired),
        "a card signing operation must require a fresh authorization"
    );
    assert!(tap_state.closed.load(Ordering::SeqCst));
    assert_eq!(transaction.status().unwrap().progress.completed, 0);
    assert!(transaction.signed_psbt().is_err());
}

#[test]
fn pending_card_pin_is_redacted_single_use_and_cancelable() {
    let cancelled = pin_request(b"1234".to_vec());
    assert_eq!(format!("{cancelled:?}"), "<redacted>");
    assert!(cancelled.pin.lock().expect("PIN mutex").is_some());
    cancelled.cancel();
    assert!(cancelled.pin.lock().expect("PIN mutex").is_none());
    assert!(matches!(
        cancelled.take(),
        Err(crate::SessionError::InvalidState)
    ));

    let consumed = pin_request(b"9876".to_vec());
    let secret = consumed.take().expect("one-time PIN take");
    assert_eq!(format!("{secret:?}"), "<redacted>");
    assert!(matches!(
        consumed.take(),
        Err(crate::SessionError::InvalidState)
    ));
}

#[test]
fn pending_card_pin_for_model_keeps_the_satochip_rule_for_every_model() {
    for model in [
        crate::CardModel::SatochipV0_12,
        crate::CardModel::SatochipV0_16,
    ] {
        assert!(matches!(
            PendingCardPin::new_for_model(vec![b'1'; 3], model),
            Err(crate::SessionError::InvalidPin)
        ));
        assert!(PendingCardPin::new_for_model(vec![b'1'; 4], model).is_ok());
        assert!(PendingCardPin::new_for_model(vec![b'1'; 16], model).is_ok());
        assert!(matches!(
            PendingCardPin::new_for_model(vec![b'1'; 17], model),
            Err(crate::SessionError::InvalidPin)
        ));
        assert!(matches!(
            PendingCardPin::new_for_model(b"12a4".to_vec(), model),
            Err(crate::SessionError::InvalidPin)
        ));
        assert!(matches!(
            PendingCardPin::new_for_model(Vec::new(), model),
            Err(crate::SessionError::InvalidPin)
        ));
    }
}

#[test]
fn card_model_info_states_the_pin_bounds_and_the_account_type_order() {
    use crate::AccountType;
    assert_eq!(
        crate::card_model_info(crate::CardModel::SatochipV0_12),
        crate::CardModelInfo {
            pin_min_length: 4,
            pin_max_length: 16,
            account_types: vec![
                AccountType::P2pkh,
                AccountType::P2shP2wpkh,
                AccountType::P2wpkh,
                AccountType::P2wsh,
            ],
        }
    );
    assert_eq!(
        crate::card_model_info(crate::CardModel::SatochipV0_16),
        crate::CardModelInfo {
            pin_min_length: 4,
            pin_max_length: 16,
            account_types: vec![
                AccountType::P2pkh,
                AccountType::P2shP2wpkh,
                AccountType::P2wpkh,
                AccountType::P2tr,
                AccountType::P2wsh,
            ],
        }
    );
}

/// Reports the capability set a Satochip answers with for one model, so the
/// pre-tap list can be checked against what the card accepts after the tap.
struct CardCapabilitySigner {
    seed: TestSeedSigner,
    script_types: Vec<oms_signer_api::ScriptType>,
}

impl Signer for CardCapabilitySigner {
    fn capabilities(&self) -> Capabilities {
        Capabilities {
            backend_id: "satochip",
            algorithms: vec![],
            script_types: self.script_types.clone(),
        }
    }

    fn get_account(&self, path: &DerivationPath) -> Result<AccountInfo, SignerError> {
        self.seed.get_account(path)
    }

    fn sign(
        &self,
        plan: &SigningPlan,
        listener: &dyn SignProgressListener,
        cancel: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        self.seed.sign(plan, listener, cancel)
    }
}

#[test]
fn card_model_info_matches_the_account_types_the_card_reports_after_the_tap() {
    use oms_signer_api::ScriptType;
    // 0.16 reports P2TR only while its Schnorr policy is enabled, which is the
    // default this upper bound describes; a card with the policy blocked
    // reports a strict subset once authorized (docs/zh-CN/protocols/card-interface.md card model rules).
    let cases = [
        (
            crate::CardModel::SatochipV0_12,
            vec![
                ScriptType::P2pkh,
                ScriptType::P2shP2wpkh,
                ScriptType::P2wpkh,
            ],
        ),
        (
            crate::CardModel::SatochipV0_16,
            vec![
                ScriptType::P2pkh,
                ScriptType::P2shP2wpkh,
                ScriptType::P2wpkh,
                ScriptType::P2tr,
            ],
        ),
        (
            crate::CardModel::Keycard4,
            vec![
                ScriptType::P2pkh,
                ScriptType::P2shP2wpkh,
                ScriptType::P2wpkh,
                ScriptType::P2tr,
            ],
        ),
    ];
    for (model, script_types) in cases {
        let signer = CardCapabilitySigner {
            seed: TestSeedSigner::new(),
            script_types,
        };
        assert_eq!(
            crate::session::account_types(&signer),
            crate::card_model_info(model).account_types,
            "{model:?} must offer exactly the account types its shell entry allows"
        );
    }
    let keycard = crate::card_model_info(crate::CardModel::Keycard4).account_types;
    assert!(
        keycard.contains(&crate::AccountType::P2tr),
        "the product build must offer the Keycard BIP86 entry"
    );
}

#[test]
fn keycard_p2tr_wallet_uses_the_official_address_and_requires_backend_support() {
    use crate::card_family::CardIdentity;
    use oms_signer_api::ScriptType;

    let tap_for = |signer: Arc<dyn Signer>| {
        let (state, adapter) = probe_adapter();
        let tap = crate::CardTapAuthorization::verified(
            CardAuthorization::new(signer, adapter, || {}),
            CardIdentity::Keycard4 {
                key: TEST_AUTHENTIKEY,
                unknown: false,
            },
            session_pin(),
        );
        (tap, state)
    };
    let (tap, _) = tap_for(Arc::new(TestSeedSigner::new()));
    let wallet =
        WalletSession::new_card_candidate(tap, AppNetwork::Bitcoin, 0, crate::AccountType::P2tr)
            .expect("Keycard P2TR account");
    assert!(
        wallet
            .snapshot()
            .unwrap()
            .account_types
            .contains(&crate::AccountType::P2tr)
    );
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/keycard/schnorr-vectors.json"
    ))
    .expect("official BIP86 vector");
    assert_eq!(
        wallet.address(crate::AddressChain::Receive, 0).unwrap(),
        vectors["bip86"]["address"].as_str().unwrap()
    );

    let limited = CardCapabilitySigner {
        seed: TestSeedSigner::new(),
        script_types: vec![ScriptType::P2wpkh],
    };
    let (tap, state) = tap_for(Arc::new(limited));
    assert_eq!(
        WalletSession::new_card_candidate(tap, AppNetwork::Bitcoin, 0, crate::AccountType::P2tr)
            .err(),
        Some(crate::SessionError::InvalidAccount)
    );
    assert!(state.closed.load(Ordering::SeqCst));
}

#[test]
fn saved_keycard_p2tr_profile_signs_only_with_a_capable_backend() {
    use crate::card_family::CardIdentity;
    use oms_signer_api::ScriptType;

    let (_, adapter) = probe_adapter();
    let tap = crate::CardTapAuthorization::verified(
        CardAuthorization::new(Arc::new(TestSeedSigner::new()), adapter, || {}),
        CardIdentity::Keycard4 {
            key: TEST_AUTHENTIKEY,
            unknown: false,
        },
        session_pin(),
    );
    let original =
        WalletSession::new_card_candidate(tap, AppNetwork::Signet, 0, crate::AccountType::P2tr)
            .unwrap();
    let profile = original.confirmed_profile_account().unwrap();
    original.end_session();
    let vectors: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../test-vectors/psbt/single-sig-core.json"
    ))
    .unwrap();
    let psbt = vectors["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|case| case["type"] == "p2tr" && case["sighash"] == "DEFAULT")
        .unwrap()["psbt"]
        .as_str()
        .unwrap()
        .as_bytes()
        .to_vec();

    for supports_p2tr in [true, false] {
        let wallet = WalletSession::open_card_profile(
            profile.clone(),
            crate::CardModel::Keycard4,
            TEST_AUTHENTIKEY.to_vec(),
        )
        .unwrap();
        let tx = wallet.clone().import_transaction(psbt.clone()).unwrap();
        let review = tx.review().unwrap();
        tx.confirm(review.transaction_id).unwrap();
        let (state, adapter) = probe_adapter();
        let signer: Arc<dyn Signer> = if supports_p2tr {
            Arc::new(TestSeedSigner::new())
        } else {
            Arc::new(CardCapabilitySigner {
                seed: TestSeedSigner::new(),
                script_types: vec![ScriptType::P2wpkh],
            })
        };
        let result = tx.run_with_card_using(
            review.transaction_id,
            false,
            adapter,
            Some(
                PendingCardPin::new_for_model(b"123456".to_vec(), crate::CardModel::Keycard4)
                    .unwrap(),
            ),
            Box::new(IgnoreEvents),
            move |locked, channel, _| {
                assert_eq!(locked.model(), crate::CardModel::Keycard4);
                Ok(CardAuthorization::new(signer, channel, || {}))
            },
        );
        assert!(state.closed.load(Ordering::SeqCst));
        if supports_p2tr {
            let snapshot = result.unwrap();
            assert_eq!(snapshot.state, crate::SignState::Export);
            assert_eq!(snapshot.progress.completed, 1);
            assert!(!tx.signed_psbt().unwrap().is_empty());
        } else {
            assert_eq!(result.err(), Some(crate::SessionError::InvalidAccount));
            assert_eq!(tx.status().unwrap().progress.completed, 0);
            assert!(tx.signed_psbt().is_err());
        }
        wallet.end_session();
    }
}

#[test]
fn session_identity_reports_its_model_and_a_display_only_public_key() {
    let signer: Arc<dyn Signer> = Arc::new(TestSeedSigner::new());
    let authorization = CardAuthorization::new(
        signer,
        CardChannelAdapter::new(Box::new(ProbeChannel(Arc::new(ProbeState::default())))),
        || {},
    );
    let tap = crate::CardTapAuthorization::from_authorization_with_model_for_test(
        authorization,
        TEST_AUTHENTIKEY,
        None,
        crate::CardModel::SatochipV0_16,
    );
    let identity = tap.identity();
    assert_eq!(identity.model(), crate::CardModel::SatochipV0_16);
    assert_eq!(identity.identity_public_key(), TEST_AUTHENTIKEY.to_vec());
}

fn pin_request(bytes: Vec<u8>) -> Arc<PendingCardPin> {
    PendingCardPin::new_for_model(bytes, crate::CardModel::SatochipV0_12).expect("valid test PIN")
}

struct IgnoreEvents;

impl TransactionObserver for IgnoreEvents {
    fn on_progress(&self, _: SignProgress) {}
}

#[test]
fn card_reauthorization_keeps_the_same_flow_and_verified_prefix() {
    let (indices, psbt) = fixture();
    let first = Arc::new(
        TestSeedSigner::from_word_indices(&indices, b"")
            .expect("first test signer")
            .with_faults(Faults {
                interrupt_at: Some((1, InterruptReason::Disconnected)),
                ..Faults::default()
            }),
    );
    let backend = CardBackend::new(TEST_AUTHENTIKEY);
    let wallet = wallet_with_card_backend(&first, backend);
    let transaction = wallet
        .clone()
        .import_transaction(psbt)
        .expect("review transaction");
    let review = transaction.review().expect("review");
    transaction.confirm(review.transaction_id).unwrap();

    let (first_channel, first_adapter) = probe_adapter();
    let first_signer = Arc::clone(&first);
    let first_snap = transaction
        .run_with_card_using(
            review.transaction_id,
            false,
            first_adapter,
            Some(pin_request(b"1234".to_vec())),
            Box::new(IgnoreEvents),
            move |_, channel, _| Ok(CardAuthorization::new(first_signer, channel, || {})),
        )
        .expect("first signing attempt");
    assert!(
        first_channel.closed.load(Ordering::SeqCst),
        "every card signing attempt must revoke and close its one-tap authorization"
    );
    assert_eq!(first_snap.progress.completed, 1);
    assert_eq!(first_snap.state, crate::SignState::Interrupted);
    assert_eq!(wallet.has_card_session_pin(), Ok(true));

    assert_eq!(
        transaction.review().unwrap().transaction_id,
        review.transaction_id
    );
    assert_eq!(transaction.status().unwrap().progress.completed, 1);
    wallet.forget_card_session_pin();
    let (no_pin_channel, no_pin_adapter) = probe_adapter();
    assert_eq!(
        transaction.resume_with_card(
            review.transaction_id,
            no_pin_adapter,
            None,
            Box::new(NoEvents)
        ),
        Err(crate::SessionError::CardAuthorizationRequired)
    );
    assert!(no_pin_channel.closed.load(Ordering::SeqCst));

    let second = Arc::new(TestSeedSigner::from_word_indices(&indices, b"").expect("new signer"));
    let (second_channel, second_adapter) = probe_adapter();
    let second_snap = transaction
        .run_with_card_using(
            review.transaction_id,
            true,
            second_adapter,
            Some(pin_request(b"1234".to_vec())),
            Box::new(IgnoreEvents),
            move |_, channel, _| Ok(CardAuthorization::new(second, channel, || {})),
        )
        .expect("resume the same flow with new authorization");
    assert_eq!(second_snap.state, crate::SignState::Export);
    assert_eq!(second_snap.progress.completed, 2);
    assert!(!transaction.signed_psbt().unwrap().is_empty());
    assert!(
        second_channel.closed.load(Ordering::SeqCst),
        "a resumed signing attempt must also close its authorization"
    );
    assert_eq!(wallet.has_card_session_pin(), Ok(false));

    let (_, psbt) = fixture();
    let rejected = wallet
        .clone()
        .import_transaction(psbt)
        .expect("second transaction review");
    let rejected_review = rejected.review().expect("second review");
    rejected.confirm(rejected_review.transaction_id).unwrap();
    let bad_signer = Arc::new(
        TestSeedSigner::from_word_indices(&indices, b"")
            .expect("fault-injected test signer")
            .with_faults(Faults {
                fail_at: Some((0, oms_signer_api::ItemFailure::PublicKeyMismatch)),
                ..Faults::default()
            }),
    );
    let (failed_channel, failed_adapter) = probe_adapter();
    rejected
        .run_with_card_using(
            rejected_review.transaction_id,
            false,
            failed_adapter,
            Some(pin_request(b"1234".to_vec())),
            Box::new(IgnoreEvents),
            move |_, channel, _| Ok(CardAuthorization::new(bad_signer, channel, || {})),
        )
        .expect("core records backend refusal in transaction state");
    assert_eq!(rejected.status().unwrap().state, crate::SignState::Rejected);
    assert_eq!(rejected.status().unwrap().progress.completed, 0);
    assert!(rejected.signed_psbt().is_err());
    assert!(failed_channel.closed.load(Ordering::SeqCst));
}

#[test]
fn authorization_required_after_pin_verification_rejects_and_burns_pin() {
    let (indices, psbt) = fixture();
    let seed = Arc::new(TestSeedSigner::from_word_indices(&indices, b"").expect("seed"));
    let wallet = wallet_with_card_backend(&seed, CardBackend::new(TEST_AUTHENTIKEY));
    let transaction = wallet
        .clone()
        .import_transaction(psbt)
        .expect("transaction");
    let review = transaction.review().expect("review");
    transaction.confirm(review.transaction_id).unwrap();

    let signer = Arc::new(
        TestSeedSigner::from_word_indices(&indices, b"")
            .expect("fault-injected signer")
            .with_faults(Faults {
                interrupt_at: Some((1, InterruptReason::AuthorizationRequired)),
                ..Faults::default()
            }),
    );
    let (channel, adapter) = probe_adapter();
    let snapshot = transaction
        .run_with_card_using(
            review.transaction_id,
            false,
            adapter,
            Some(pin_request(b"1234".to_vec())),
            Box::new(IgnoreEvents),
            move |_, channel, _| Ok(CardAuthorization::new(signer, channel, || {})),
        )
        .expect("post-PIN authorization loss becomes a terminal FFI result");

    assert_eq!(snapshot.state, crate::SignState::Rejected);
    assert_eq!(
        snapshot.reason.as_deref(),
        Some("卡片授权已失效，本次签名已停止。")
    );
    assert_eq!(snapshot.progress.completed, 1);
    assert_eq!(transaction.status().unwrap(), snapshot);
    assert_eq!(
        transaction.flow.lock().unwrap().as_ref().unwrap().state(),
        &oms_core::FlowState::Closed
    );
    assert_eq!(wallet.has_card_session_pin(), Ok(false));
    assert!(transaction.signed_psbt().is_err());
    assert!(channel.closed.load(Ordering::SeqCst));

    let (_, retry_adapter) = probe_adapter();
    assert_eq!(
        transaction.resume_with_card(
            review.transaction_id,
            retry_adapter,
            None,
            Box::new(IgnoreEvents),
        ),
        Err(crate::SessionError::InvalidState)
    );
    assert_eq!(wallet.has_card_session_pin(), Ok(false));
}

type AccountReadFault = Box<dyn FnOnce(AccountInfo) -> Result<AccountInfo, SignerError> + Send>;

struct SecondAccountRead {
    seed: TestSeedSigner,
    reads: std::sync::atomic::AtomicUsize,
    after_install: Mutex<Option<AccountReadFault>>,
}

impl Signer for SecondAccountRead {
    fn capabilities(&self) -> Capabilities {
        self.seed.capabilities()
    }

    fn get_account(&self, path: &DerivationPath) -> Result<AccountInfo, SignerError> {
        let account = self.seed.get_account(path)?;
        if self.reads.fetch_add(1, Ordering::SeqCst) == 0 {
            return Ok(account);
        }
        self.after_install
            .lock()
            .unwrap()
            .take()
            .expect("second account read")(account)
    }

    fn sign(
        &self,
        _: &SigningPlan,
        _: &dyn SignProgressListener,
        _: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        panic!("an unsuccessful account check must not reach signing");
    }
}

fn card_recheck_fixture() -> (
    Arc<TestSeedSigner>,
    Arc<WalletSession>,
    Arc<crate::Transaction>,
    u64,
) {
    let seed = Arc::new(TestSeedSigner::new());
    let backend = CardBackend::with_session_pin(TEST_AUTHENTIKEY, Some(session_pin()));
    let wallet = wallet_with_card_backend_on_network(&seed, backend, Network::Bitcoin);
    let transaction = wallet
        .clone()
        .import_transaction(three_input_fixture())
        .unwrap();
    let id = transaction.review().unwrap().transaction_id;
    (seed, wallet, transaction, id)
}

fn tap_with_second_account_fault(
    transaction: &crate::Transaction,
    id: u64,
    resume: bool,
    pin: Option<Arc<PendingCardPin>>,
    fault: AccountReadFault,
) -> (
    Arc<ProbeState>,
    Result<crate::SignSnapshot, crate::SessionError>,
) {
    let (probe, adapter) = probe_adapter();
    let signer = Arc::new(SecondAccountRead {
        seed: TestSeedSigner::new(),
        reads: std::sync::atomic::AtomicUsize::new(1),
        after_install: Mutex::new(Some(fault)),
    });
    let result = transaction.run_with_card_using(
        id,
        resume,
        adapter,
        pin,
        Box::new(IgnoreEvents),
        move |_, channel, _| Ok(CardAuthorization::new(signer, channel, || {})),
    );
    (probe, result)
}

#[test]
fn account_recheck_timeout_allows_the_same_transaction_to_resume() {
    let (seed, wallet, transaction, id) = card_recheck_fixture();
    transaction.confirm(id).unwrap();
    let (channel, result) = tap_with_second_account_fault(
        &transaction,
        id,
        false,
        Some(pin_request(b"1234".to_vec())),
        Box::new(|_| Err(SignerError::Timeout)),
    );
    let snapshot = result.expect("timeout during account recheck interrupts");
    assert_eq!(snapshot.state, crate::SignState::Interrupted);
    assert_eq!(snapshot.reason.as_deref(), Some("Timeout"));
    assert_eq!(snapshot.progress.completed, 0);
    assert!(channel.closed.load(Ordering::SeqCst));
    assert_eq!(wallet.has_card_session_pin(), Ok(true));
    assert!(transaction.signed_psbt().is_err());

    let (_, adapter) = probe_adapter();
    let resume_snap = transaction
        .run_with_card_using(
            id,
            true,
            adapter,
            None,
            Box::new(IgnoreEvents),
            move |_, channel, _| Ok(CardAuthorization::new(seed, channel, || {})),
        )
        .unwrap();
    assert_eq!(resume_snap.state, crate::SignState::Export);
    assert_eq!(wallet.has_card_session_pin(), Ok(false));
    assert!(!transaction.signed_psbt().unwrap().is_empty());
}

#[test]
fn account_recheck_mismatch_rejects_and_erases_pin() {
    let (_, wallet, transaction, id) = card_recheck_fixture();
    transaction.confirm(id).unwrap();
    let (channel, result) = tap_with_second_account_fault(
        &transaction,
        id,
        false,
        Some(pin_request(b"1234".to_vec())),
        Box::new(|mut account| {
            let other = TestSeedSigner::with_passphrase(b"different account");
            account.public_key = other.get_account(&account.path)?.public_key;
            Ok(account)
        }),
    );

    assert_eq!(result, Err(crate::SessionError::CardWalletMismatch));
    assert_eq!(
        transaction.status().unwrap().state,
        crate::SignState::Rejected
    );
    assert_eq!(transaction.status().unwrap().progress.completed, 0);
    assert!(channel.closed.load(Ordering::SeqCst));
    assert_eq!(wallet.has_card_session_pin(), Ok(false));
    assert!(transaction.signed_psbt().is_err());
}

#[test]
fn account_recheck_timeout_after_cancel_cannot_restore_the_transaction() {
    let (_, wallet, transaction, id) = card_recheck_fixture();
    transaction.confirm(id).unwrap();
    let pending = Arc::downgrade(&transaction);
    let (channel, _) = tap_with_second_account_fault(
        &transaction,
        id,
        false,
        Some(pin_request(b"1234".to_vec())),
        Box::new(move |_| {
            pending.upgrade().unwrap().cancel().unwrap();
            Err(SignerError::Timeout)
        }),
    );
    assert_eq!(
        transaction.status().unwrap().state,
        crate::SignState::Closed
    );
    assert_eq!(
        transaction.status.lock().unwrap().state,
        crate::SignState::Closed
    );
    assert_eq!(
        transaction.flow.lock().unwrap().as_ref().unwrap().state(),
        &oms_core::FlowState::Closed
    );
    assert!(channel.closed.load(Ordering::SeqCst));
    assert_eq!(
        wallet.has_card_session_pin(),
        Err(crate::SessionError::SessionEnded)
    );
    let (_, adapter) = probe_adapter();
    assert_eq!(
        transaction.resume_with_card(id, adapter, None, Box::new(IgnoreEvents)),
        Err(crate::SessionError::SessionEnded)
    );
    assert!(transaction.signed_psbt().is_err());
}

#[test]
fn three_input_card_flow_resumes_the_same_transaction_and_preserves_verified_progress() {
    let psbt = three_input_fixture();
    let first = Arc::new(TestSeedSigner::new().with_faults(Faults {
        interrupt_at: Some((1, InterruptReason::Disconnected)),
        ..Faults::default()
    }));
    let backend = CardBackend::new(TEST_AUTHENTIKEY);
    let wallet = wallet_with_card_backend_on_network(&first, backend, Network::Bitcoin);
    let transaction = wallet
        .clone()
        .import_transaction(psbt.clone())
        .expect("three-input vector review");
    let review = transaction.review().expect("review");
    assert_eq!(review.input_count, 3);
    transaction.confirm(review.transaction_id).unwrap();

    let (first_channel, first_adapter) = probe_adapter();
    let first_snap = transaction
        .run_with_card_using(
            review.transaction_id,
            false,
            first_adapter,
            Some(pin_request(b"1234".to_vec())),
            Box::new(IgnoreEvents),
            move |_, channel, _| Ok(CardAuthorization::new(first, channel, || {})),
        )
        .expect("first tap signs one verified input, then disconnects");
    assert_eq!(first_snap.state, crate::SignState::Interrupted);
    assert_eq!(first_snap.progress.completed, 1);
    assert_eq!(first_snap.progress.total, 3);
    assert!(transaction.signed_psbt().is_err());
    assert!(first_channel.closed.load(Ordering::SeqCst));
    assert_eq!(wallet.has_card_session_pin(), Ok(true));

    let (interrupted_channel, interrupted_result) = tap_with_second_account_fault(
        &transaction,
        review.transaction_id,
        true,
        None,
        Box::new(|_| Err(SignerError::Disconnected)),
    );
    let status = interrupted_result
        .expect("a disconnect during resume's account check keeps the verified prefix");
    assert_eq!(status.state, crate::SignState::Interrupted);
    assert_eq!(status.reason.as_deref(), Some("Disconnected"));
    assert_eq!(status.progress.completed, 1);
    assert!(interrupted_channel.closed.load(Ordering::SeqCst));
    assert_eq!(wallet.has_card_session_pin(), Ok(true));

    let second = Arc::new(TestSeedSigner::new().with_faults(Faults {
        interrupt_at: Some((1, InterruptReason::Timeout)),
        ..Faults::default()
    }));
    let (second_channel, second_adapter) = probe_adapter();
    let second_snap = transaction
        .run_with_card_using(
            review.transaction_id,
            true,
            second_adapter,
            None,
            Box::new(IgnoreEvents),
            move |_, channel, _| Ok(CardAuthorization::new(second, channel, || {})),
        )
        .expect("second tap resumes only the two unfinished inputs");
    assert_eq!(second_snap.state, crate::SignState::Interrupted);
    assert_eq!(second_snap.progress.completed, 2);
    assert_eq!(second_snap.progress.total, 3);
    assert!(second_channel.closed.load(Ordering::SeqCst));
    assert_eq!(wallet.has_card_session_pin(), Ok(true));

    let third = Arc::new(TestSeedSigner::new());
    let (third_channel, third_adapter) = probe_adapter();
    let third_snap = transaction
        .run_with_card_using(
            review.transaction_id,
            true,
            third_adapter,
            None,
            Box::new(IgnoreEvents),
            move |_, channel, _| Ok(CardAuthorization::new(third, channel, || {})),
        )
        .expect("third tap resumes the same flow and finishes the last input");
    assert_eq!(third_snap.state, crate::SignState::Export);
    assert_eq!(third_snap.progress.completed, 3);
    assert_eq!(third_snap.progress.total, 3);
    assert_eq!(wallet.has_card_session_pin(), Ok(false));
    assert!(!transaction.signed_psbt().unwrap().is_empty());
    assert!(third_channel.closed.load(Ordering::SeqCst));

    let repeated = wallet
        .clone()
        .import_transaction(psbt.clone())
        .expect("repeated import builds rejected tx");
    assert!(matches!(
        repeated.review(),
        Err(crate::SessionError::ReviewRejected { ref code, .. }) if code == "repeated_unverified_tx"
    ));

    let backend = CardBackend::new(TEST_AUTHENTIKEY);
    let fourth = Arc::new(TestSeedSigner::new().with_faults(Faults {
        interrupt_at: Some((0, InterruptReason::Disconnected)),
        ..Faults::default()
    }));
    let second_wallet = wallet_with_card_backend_on_network(&fourth, backend, Network::Bitcoin);
    let before_first = second_wallet
        .clone()
        .import_transaction(psbt)
        .expect("second review");
    let before_first_review = before_first.review().expect("second review");
    before_first
        .confirm(before_first_review.transaction_id)
        .unwrap();
    let (fourth_channel, fourth_adapter) = probe_adapter();
    let fourth_snap = before_first
        .run_with_card_using(
            before_first_review.transaction_id,
            false,
            fourth_adapter,
            Some(pin_request(b"1234".to_vec())),
            Box::new(IgnoreEvents),
            move |_, channel, _| Ok(CardAuthorization::new(fourth, channel, || {})),
        )
        .expect("interruption before the first input");
    assert_eq!(fourth_snap.progress.completed, 0);
    assert!(fourth_channel.closed.load(Ordering::SeqCst));

    let near_final = Arc::new(TestSeedSigner::new().with_faults(Faults {
        interrupt_at: Some((2, InterruptReason::Disconnected)),
        ..Faults::default()
    }));
    let (fifth_channel, fifth_adapter) = probe_adapter();
    let fifth_snap = before_first
        .run_with_card_using(
            before_first_review.transaction_id,
            true,
            fifth_adapter,
            None,
            Box::new(IgnoreEvents),
            move |_, channel, _| Ok(CardAuthorization::new(near_final, channel, || {})),
        )
        .expect("two inputs verify before the last tap is interrupted");
    assert_eq!(fifth_snap.state, crate::SignState::Interrupted);
    assert_eq!(fifth_snap.progress.completed, 2);
    assert!(fifth_channel.closed.load(Ordering::SeqCst));

    let sixth = Arc::new(TestSeedSigner::new());
    let (sixth_channel, sixth_adapter) = probe_adapter();
    let sixth_snap = before_first
        .run_with_card_using(
            before_first_review.transaction_id,
            true,
            sixth_adapter,
            None,
            Box::new(IgnoreEvents),
            move |_, channel, _| Ok(CardAuthorization::new(sixth, channel, || {})),
        )
        .expect("last tap resumes the same transaction");
    assert_eq!(sixth_snap.state, crate::SignState::Export);
    assert_eq!(sixth_snap.progress.completed, 3);
    assert!(sixth_channel.closed.load(Ordering::SeqCst));
}

#[derive(Default)]
struct BlockingState {
    closed: bool,
    started: Option<mpsc::Sender<()>>,
}

struct BlockingChannel {
    state: Mutex<BlockingState>,
    wake: Condvar,
}

impl BlockingChannel {
    fn new(started: mpsc::Sender<()>) -> Self {
        Self {
            state: Mutex::new(BlockingState {
                closed: false,
                started: Some(started),
            }),
            wake: Condvar::new(),
        }
    }

    fn is_closed(&self) -> bool {
        self.state.lock().expect("blocking channel state").closed
    }
}

impl CardChannel for BlockingChannel {
    fn transmit(&self, _: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        let mut state = self.state.lock().expect("blocking channel state");
        if let Some(started) = state.started.take() {
            started.send(()).expect("test receiver remains open");
        }
        while !state.closed {
            state = self.wake.wait(state).expect("blocking channel state");
        }
        // Deliberately return a late response after close to exercise the FFI generation guard.
        Ok(vec![0x90, 0x00])
    }

    fn is_connected(&self) -> bool {
        !self.is_closed()
    }

    fn set_timeout(&self, _: u32) -> Result<(), CardChannelError> {
        Ok(())
    }

    fn close(&self) {
        self.state.lock().expect("blocking channel state").closed = true;
        self.wake.notify_all();
    }
}

struct LateResultSigner {
    seed: Arc<TestSeedSigner>,
    channel: Arc<BlockingChannel>,
}

impl Signer for LateResultSigner {
    fn capabilities(&self) -> Capabilities {
        self.seed.capabilities()
    }

    fn get_account(&self, path: &DerivationPath) -> Result<AccountInfo, SignerError> {
        self.seed.get_account(path)
    }

    fn sign(
        &self,
        plan: &SigningPlan,
        listener: &dyn SignProgressListener,
        cancel: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        CardChannel::transmit(self.channel.as_ref(), vec![0xB0, 0x7A])
            .map_err(|_| SignerError::Disconnected)?;
        assert!(
            self.channel.is_closed(),
            "close must happen before late results"
        );
        self.seed.sign(plan, listener, cancel)
    }
}

struct ForwardingChannel(Arc<BlockingChannel>);

impl CardChannel for ForwardingChannel {
    fn transmit(&self, apdu: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        CardChannel::transmit(self.0.as_ref(), apdu)
    }

    fn is_connected(&self) -> bool {
        self.0.is_connected()
    }

    fn set_timeout(&self, timeout_ms: u32) -> Result<(), CardChannelError> {
        self.0.set_timeout(timeout_ms)
    }

    fn close(&self) {
        self.0.close();
    }
}

#[test]
fn closing_a_busy_card_authorization_unblocks_transport_and_drops_late_results() {
    let (indices, psbt) = fixture();
    let seed = Arc::new(TestSeedSigner::from_word_indices(&indices, b"").expect("seed"));
    let (started_tx, started_rx) = mpsc::channel();
    let raw_channel = Arc::new(BlockingChannel::new(started_tx));
    let late_signer = Arc::new(LateResultSigner {
        seed: Arc::clone(&seed),
        channel: Arc::clone(&raw_channel),
    });
    let ended = Arc::new(AtomicBool::new(false));
    let ended_on_close = Arc::clone(&ended);
    let backend = CardBackend::new(TEST_AUTHENTIKEY);
    let wallet = wallet_with_card_backend(&seed, backend);
    let transaction = wallet
        .clone()
        .import_transaction(psbt)
        .expect("review transaction");
    let transaction_id = transaction.review().unwrap().transaction_id;
    transaction.confirm(transaction_id).unwrap();
    let worker_transaction = Arc::clone(&transaction);
    let worker_channel =
        CardChannelAdapter::new(Box::new(ForwardingChannel(Arc::clone(&raw_channel))));
    let worker = std::thread::spawn(move || {
        worker_transaction.run_with_card_using(
            transaction_id,
            false,
            worker_channel,
            Some(pin_request(b"1234".to_vec())),
            Box::new(NoEvents),
            move |_, channel, _| {
                Ok(CardAuthorization::new(late_signer, channel, move || {
                    ended_on_close.store(true, Ordering::SeqCst)
                }))
            },
        )
    });

    started_rx
        .recv_timeout(Duration::from_secs(5))
        .expect("transport started");
    assert_eq!(wallet.change_account(1), Err(crate::SessionError::Busy));
    let (busy_probe, busy_adapter) = probe_adapter();
    assert_eq!(
        transaction.sign_with_card(
            transaction_id,
            busy_adapter,
            pin_request(b"1234".to_vec()),
            Box::new(NoEvents)
        ),
        Err(crate::SessionError::Busy)
    );
    assert!(busy_probe.closed.load(Ordering::SeqCst));

    let attempted_channel = Arc::new(Mutex::new(false));
    let attempted_channel_closed = Arc::clone(&attempted_channel);
    let rejected_channel = CardChannelAdapter::new(Box::new(FlagChannel(attempted_channel_closed)));
    assert_eq!(
        wallet.install_card_authorization(rejected_channel, pin_request(b"1234".to_vec())),
        Err(crate::SessionError::Busy)
    );
    assert!(*attempted_channel.lock().expect("channel flag"));

    wallet
        .close_card_authorization()
        .expect("close authorization while transfer is blocked");
    assert!(raw_channel.is_closed(), "platform close ran before return");
    assert!(
        !ended.load(Ordering::SeqCst),
        "close does not wait on signer state"
    );
    let snap = worker
        .join()
        .expect("signing worker joins")
        .expect("interrupted flow");
    assert_eq!(snap.state, crate::SignState::Interrupted);
    assert_eq!(
        transaction.status().unwrap().state,
        crate::SignState::Interrupted
    );
    assert_eq!(transaction.status().unwrap().progress.completed, 0);
    assert_eq!(wallet.has_card_session_pin(), Ok(false));
    assert!(transaction.signed_psbt().is_err());
    assert!(transaction.review().is_ok());
}

struct CountProgress(Arc<std::sync::atomic::AtomicU64>);

impl TransactionObserver for CountProgress {
    fn on_progress(&self, _: SignProgress) {
        self.0.fetch_add(1, Ordering::SeqCst);
    }
}

fn terminate_busy_card_signing(cancel_transaction: bool) {
    let (indices, psbt) = fixture();
    let seed = Arc::new(TestSeedSigner::from_word_indices(&indices, b"").expect("seed"));
    let (started_tx, started_rx) = mpsc::channel();
    let raw_channel = Arc::new(BlockingChannel::new(started_tx));
    let late_signer = Arc::new(LateResultSigner {
        seed: Arc::clone(&seed),
        channel: Arc::clone(&raw_channel),
    });
    let backend = CardBackend::new(TEST_AUTHENTIKEY);
    let wallet = wallet_with_card_backend(&seed, backend);
    let transaction = wallet
        .clone()
        .import_transaction(psbt)
        .expect("review transaction");
    let transaction_id = transaction.review().unwrap().transaction_id;
    transaction.confirm(transaction_id).unwrap();
    let progress = Arc::new(std::sync::atomic::AtomicU64::new(0));
    let worker_transaction = Arc::clone(&transaction);
    let worker_progress = Arc::clone(&progress);
    let worker_channel =
        CardChannelAdapter::new(Box::new(ForwardingChannel(Arc::clone(&raw_channel))));
    let worker = std::thread::spawn(move || {
        worker_transaction.run_with_card_using(
            transaction_id,
            false,
            worker_channel,
            Some(pin_request(b"1234".to_vec())),
            Box::new(CountProgress(worker_progress)),
            move |_, channel, _| Ok(CardAuthorization::new(late_signer, channel, || {})),
        )
    });

    started_rx
        .recv_timeout(Duration::from_secs(5))
        .expect("card transport entered signing");
    if cancel_transaction {
        transaction
            .cancel()
            .expect("cancel revokes the transaction and card authorization");
    } else {
        wallet.end_session();
    }
    assert!(
        raw_channel.is_closed(),
        "termination closes transport promptly"
    );
    let _ = worker.join().expect("late signer callback returns");

    assert_eq!(progress.load(Ordering::SeqCst), 0);
    assert_eq!(
        transaction.status().unwrap().state,
        crate::SignState::Closed
    );
    assert!(transaction.signed_psbt().is_err());
    assert_eq!(wallet.snapshot(), Err(crate::SessionError::SessionEnded));
}

#[test]
fn cancelling_busy_card_signing_discards_late_signature_and_progress() {
    terminate_busy_card_signing(true);
}

#[test]
fn ending_session_during_busy_card_signing_discards_late_signature_and_progress() {
    terminate_busy_card_signing(false);
}

#[derive(Default)]
struct PendingState {
    closed: bool,
    started: Option<mpsc::Sender<()>>,
}

struct PendingAuthorizationChannel {
    state: Mutex<PendingState>,
    wake: Condvar,
}

impl PendingAuthorizationChannel {
    fn new(started: mpsc::Sender<()>) -> Self {
        Self {
            state: Mutex::new(PendingState {
                closed: false,
                started: Some(started),
            }),
            wake: Condvar::new(),
        }
    }

    fn is_closed(&self) -> bool {
        self.state.lock().expect("pending channel state").closed
    }
}

impl CardChannel for PendingAuthorizationChannel {
    fn transmit(&self, _: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        let mut state = self.state.lock().expect("pending channel state");
        if let Some(started) = state.started.take() {
            started.send(()).expect("test receiver remains open");
        }
        while !state.closed {
            state = self.wake.wait(state).expect("pending channel state");
        }
        Err(CardChannelError::Disconnected)
    }

    fn is_connected(&self) -> bool {
        !self.is_closed()
    }

    fn set_timeout(&self, _: u32) -> Result<(), CardChannelError> {
        Ok(())
    }

    fn close(&self) {
        self.state.lock().expect("pending channel state").closed = true;
        self.wake.notify_all();
    }
}

struct ForwardingPendingChannel(Arc<PendingAuthorizationChannel>);

impl CardChannel for ForwardingPendingChannel {
    fn transmit(&self, apdu: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        CardChannel::transmit(self.0.as_ref(), apdu)
    }

    fn is_connected(&self) -> bool {
        self.0.is_connected()
    }

    fn set_timeout(&self, timeout_ms: u32) -> Result<(), CardChannelError> {
        self.0.set_timeout(timeout_ms)
    }

    fn close(&self) {
        self.0.close();
    }
}

#[test]
fn failed_replacement_closes_pending_channel_and_leaves_old_authorization_revoked() {
    let (indices, psbt) = fixture();
    let seed = Arc::new(TestSeedSigner::from_word_indices(&indices, b"").expect("seed"));
    let old_channel_closed = Arc::new(Mutex::new(false));
    let old_closed = Arc::clone(&old_channel_closed);
    let old_ended = Arc::new(AtomicBool::new(false));
    let old_ended_flag = Arc::clone(&old_ended);
    let backend = CardBackend::new(TEST_AUTHENTIKEY);
    install_fake_authorization(
        &backend,
        seed.clone(),
        CardChannelAdapter::new(Box::new(FlagChannel(old_closed))),
        move || old_ended_flag.store(true, Ordering::SeqCst),
    );
    let wallet = wallet_with_card_backend(&seed, Arc::clone(&backend));
    let transaction = wallet
        .clone()
        .import_transaction(psbt)
        .expect("review transaction");

    let (started_tx, started_rx) = mpsc::channel();
    let pending = Arc::new(PendingAuthorizationChannel::new(started_tx));
    let pending_adapter =
        CardChannelAdapter::new(Box::new(ForwardingPendingChannel(Arc::clone(&pending))));
    let worker_wallet = Arc::clone(&wallet);
    let worker = std::thread::spawn(move || {
        worker_wallet.install_card_authorization(pending_adapter, pin_request(b"1234".to_vec()))
    });
    started_rx
        .recv_timeout(Duration::from_secs(5))
        .expect("authorization APDU started");
    assert!(*old_channel_closed.lock().expect("old channel flag"));
    assert!(old_ended.load(Ordering::SeqCst));

    wallet
        .close_card_authorization()
        .expect("close pending authorization");
    assert!(
        pending.is_closed(),
        "pending platform channel closed promptly"
    );
    assert_eq!(
        worker.join().expect("authorization worker joins"),
        Err(crate::SessionError::CardChannelFailed)
    );
    assert!(backend.lease().is_err());
    assert_eq!(
        wallet.change_account(1),
        Err(crate::SessionError::CardAuthorizationRequired)
    );
    assert!(
        transaction.review().is_ok(),
        "failed replacement leaves Flow intact"
    );
}

#[test]
fn ending_session_during_pending_card_authorization_rejects_late_apdu_result() {
    let (indices, _) = fixture();
    let seed = Arc::new(TestSeedSigner::from_word_indices(&indices, b"").expect("seed"));
    let backend = CardBackend::new(TEST_AUTHENTIKEY);
    let wallet = wallet_with_card_backend(&seed, backend);
    let (started_tx, started_rx) = mpsc::channel();
    let pending = Arc::new(PendingAuthorizationChannel::new(started_tx));
    let pending_adapter =
        CardChannelAdapter::new(Box::new(ForwardingPendingChannel(Arc::clone(&pending))));
    let worker_wallet = Arc::clone(&wallet);
    let worker = std::thread::spawn(move || {
        worker_wallet.install_card_authorization(pending_adapter, pin_request(b"1234".to_vec()))
    });

    started_rx
        .recv_timeout(Duration::from_secs(5))
        .expect("authorization APDU started");
    wallet.end_session();
    assert!(
        pending.is_closed(),
        "session end closes the pending channel first"
    );
    assert_eq!(
        worker.join().expect("authorization worker joins"),
        Err(crate::SessionError::CardChannelFailed)
    );
    assert_eq!(wallet.snapshot(), Err(crate::SessionError::SessionEnded));
}

#[test]
fn card_failures_keep_safe_categories_for_the_android_error_matrix() {
    use oms_signer_api::ChannelError;
    use oms_signer_satochip::SatochipError;

    let cases = [
        (
            SatochipError::AppletUnavailable,
            crate::SessionError::CardAppletUnavailable,
        ),
        (
            SatochipError::Uninitialized,
            crate::SessionError::CardUninitialized,
        ),
        (
            SatochipError::SetupIncomplete,
            crate::SessionError::CardUninitialized,
        ),
        (
            SatochipError::UnsupportedApplet,
            crate::SessionError::CardUnsupportedVersion,
        ),
        (
            SatochipError::UnsupportedProtocol,
            crate::SessionError::CardUnsupportedVersion,
        ),
        (
            SatochipError::TwoFactorEnabled,
            crate::SessionError::CardTwoFactorEnabled,
        ),
        (
            SatochipError::WrongPin { remaining: Some(3) },
            crate::SessionError::CardWrongPin { remaining: 3 },
        ),
        (
            SatochipError::WrongPin { remaining: Some(0) },
            crate::SessionError::CardPinBlocked,
        ),
        (
            SatochipError::WrongPin { remaining: None },
            crate::SessionError::CardPinRejected,
        ),
        (
            SatochipError::PinBlocked,
            crate::SessionError::CardPinBlocked,
        ),
        (
            SatochipError::AuthorizationRequired,
            crate::SessionError::CardAuthorizationRequired,
        ),
        (
            SatochipError::Channel(ChannelError::Timeout),
            crate::SessionError::CardChannelFailed,
        ),
        (
            SatochipError::Channel(ChannelError::Disconnected),
            crate::SessionError::CardChannelFailed,
        ),
        (
            SatochipError::InvalidResponse,
            crate::SessionError::CardSecurityFailure,
        ),
        (
            SatochipError::InvalidSignature,
            crate::SessionError::CardSecurityFailure,
        ),
        (
            SatochipError::CardRejected(0x9c23),
            crate::SessionError::CardSecurityFailure,
        ),
    ];

    for (failure, expected) in cases {
        assert_eq!(crate::card_family::map_card_error(failure), expected);
    }
}

struct FlagChannel(Arc<Mutex<bool>>);

impl CardChannel for FlagChannel {
    fn transmit(&self, _: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        Ok(vec![])
    }

    fn is_connected(&self) -> bool {
        true
    }

    fn set_timeout(&self, _: u32) -> Result<(), CardChannelError> {
        Ok(())
    }

    fn close(&self) {
        *self.0.lock().expect("channel flag") = true;
    }
}

fn session_pin() -> crate::secret::SessionPin {
    pin_request(b"1234".to_vec())
        .take()
        .expect("valid test PIN")
}

fn card_wallet_with_session_pin(
    seed: &TestSeedSigner,
    pin: Option<crate::secret::SessionPin>,
) -> (Arc<WalletSession>, Arc<CardBackend>) {
    let backend = CardBackend::with_session_pin(TEST_AUTHENTIKEY, pin);
    let wallet = wallet_with_card_backend(seed, Arc::clone(&backend));
    (wallet, backend)
}

fn probe_adapter() -> (Arc<ProbeState>, Arc<CardChannelAdapter>) {
    let state = Arc::new(ProbeState::default());
    let adapter = CardChannelAdapter::new(Box::new(ProbeChannel(Arc::clone(&state))));
    (state, adapter)
}

#[test]
fn session_pin_is_redacted_and_yields_one_use_copies() {
    let pin = session_pin();
    assert_eq!(format!("{pin:?}"), "<redacted>");
    let first = crate::card_family::satochip::secret_pin(&pin).expect("first copy");
    let second = crate::card_family::satochip::secret_pin(&pin).expect("second copy");
    assert_eq!(format!("{first:?}"), "<redacted>");
    assert_eq!(format!("{second:?}"), "<redacted>");
}

#[test]
fn card_wallet_setup_does_not_retain_pin_for_signing() {
    let signer = Arc::new(TestSeedSigner::new());
    let channel_state = Arc::new(ProbeState::default());
    let signer_dyn: Arc<dyn Signer> = signer;
    let authorization = CardAuthorization::new(
        signer_dyn,
        CardChannelAdapter::new(Box::new(ProbeChannel(Arc::clone(&channel_state)))),
        || {},
    );
    let tap = crate::CardTapAuthorization::from_authorization_with_pin_for_test(
        authorization,
        TEST_AUTHENTIKEY,
        Some(session_pin()),
    );
    let wallet =
        WalletSession::new_card_candidate(tap, AppNetwork::Signet, 0, crate::AccountType::P2wpkh)
            .expect("candidate card wallet");
    assert!(
        channel_state.closed.load(Ordering::SeqCst),
        "setup tap still closes"
    );
    assert_eq!(wallet.has_card_session_pin(), Ok(false));
    wallet.forget_card_session_pin();
    assert_eq!(wallet.has_card_session_pin(), Ok(false));
}

#[test]
fn session_pin_tap_without_a_session_pin_sends_nothing() {
    let seed = TestSeedSigner::new();
    let (wallet, _) = card_wallet_with_session_pin(&seed, None);
    assert_eq!(wallet.has_card_session_pin(), Ok(false));
    let (state, adapter) = probe_adapter();
    assert_eq!(
        wallet.install_card_authorization_with_session_pin(adapter),
        Err(crate::SessionError::CardAuthorizationRequired)
    );
    assert_eq!(state.transmits.load(Ordering::SeqCst), 0);
    assert!(state.closed.load(Ordering::SeqCst));
}

#[test]
fn pin_retention_depends_on_error_and_entered_pin() {
    let seed = TestSeedSigner::new();
    for (entered, error, retained) in [
        (false, crate::SessionError::CardChannelFailed, true),
        (false, crate::SessionError::CardPinRejected, false),
        (false, crate::SessionError::CardWalletMismatch, false),
        (true, crate::SessionError::CardChannelFailed, true),
        (true, crate::SessionError::CardPinRejected, false),
        (true, crate::SessionError::CardWalletMismatch, false),
    ] {
        let (wallet, _) = card_wallet_with_session_pin(&seed, Some(session_pin()));
        let (channel, adapter) = probe_adapter();
        let expected = error.clone();
        let provided = entered.then(session_pin);
        assert_eq!(
            wallet.install_card_authorization_using(adapter, provided, |_, _, _| Err(error)),
            Err(expected)
        );
        assert!(channel.closed.load(Ordering::SeqCst));
        assert_eq!(
            channel.transmits.load(Ordering::SeqCst),
            0,
            "injected error does not simulate APDUs"
        );
        assert_eq!(
            wallet.has_card_session_pin(),
            Ok(retained),
            "entered={entered}"
        );
    }
}

#[test]
fn busy_preflight_does_not_consume_existing_session_pin() {
    let seed = TestSeedSigner::new();
    let (wallet, _) = card_wallet_with_session_pin(&seed, Some(session_pin()));
    wallet.state.lock().unwrap().as_mut().unwrap().running = true;
    let (channel, adapter) = probe_adapter();
    assert_eq!(
        wallet.install_card_authorization_using(adapter, None, |_, _, _| panic!(
            "busy must reject before authorization"
        )),
        Err(crate::SessionError::Busy)
    );
    assert!(channel.closed.load(Ordering::SeqCst));
    assert_eq!(channel.transmits.load(Ordering::SeqCst), 0);
    assert_eq!(wallet.has_card_session_pin(), Ok(true));
    wallet.state.lock().unwrap().as_mut().unwrap().running = false;
    wallet.end_session();
    assert_eq!(
        wallet.has_card_session_pin(),
        Err(crate::SessionError::SessionEnded)
    );
}

#[test]
fn revoked_inflight_authorization_keeps_existing_pin_without_installing_result() {
    let seed = Arc::new(TestSeedSigner::new());
    let (wallet, backend) = card_wallet_with_session_pin(&seed, Some(session_pin()));
    let (probe, adapter) = probe_adapter();
    let (started_tx, started_rx) = mpsc::channel();
    let release = Arc::new((Mutex::new(false), Condvar::new()));
    let worker_release = Arc::clone(&release);
    let worker_wallet = Arc::clone(&wallet);
    let worker = std::thread::spawn(move || {
        worker_wallet.install_card_authorization_using(adapter, None, |channel, _, _| {
            started_tx.send(()).unwrap();
            let (lock, wake) = &*worker_release;
            let mut released = lock.lock().unwrap();
            while !*released {
                released = wake.wait(released).unwrap();
            }
            Ok(CardAuthorization::new(seed, channel, || {}))
        })
    });
    started_rx.recv_timeout(Duration::from_secs(5)).unwrap();
    wallet.close_card_authorization().unwrap();
    assert!(probe.closed.load(Ordering::SeqCst));
    let (lock, wake) = &*release;
    *lock.lock().unwrap() = true;
    wake.notify_one();
    assert_eq!(
        worker.join().unwrap(),
        Err(crate::SessionError::InvalidState)
    );
    assert_eq!(wallet.has_card_session_pin(), Ok(true));
    assert_eq!(probe.transmits.load(Ordering::SeqCst), 0);
    assert!(backend.lease().is_err());
    wallet.end_session();
    assert!(!backend.has_session_pin());
}

#[test]
fn late_authorization_failure_does_not_clear_newer_pin() {
    let seed = TestSeedSigner::new();
    let (wallet, backend) = card_wallet_with_session_pin(&seed, Some(session_pin()));
    let (_, adapter) = probe_adapter();
    let (started_tx, started_rx) = mpsc::channel();
    let release = Arc::new((Mutex::new(false), Condvar::new()));
    let worker_release = Arc::clone(&release);
    let worker_wallet = Arc::clone(&wallet);
    let worker = std::thread::spawn(move || {
        worker_wallet.install_card_authorization_using(adapter, Some(session_pin()), |_, _, _| {
            started_tx.send(()).unwrap();
            let (lock, wake) = &*worker_release;
            let mut ready = lock.lock().unwrap();
            while !*ready {
                ready = wake.wait(ready).unwrap();
            }
            Err(crate::SessionError::CardPinRejected)
        })
    });
    started_rx.recv_timeout(Duration::from_secs(5)).unwrap();
    wallet.close_card_authorization().unwrap();
    backend.remember_pin(session_pin());
    let (lock, wake) = &*release;
    *lock.lock().unwrap() = true;
    wake.notify_one();
    assert_eq!(
        worker.join().unwrap(),
        Err(crate::SessionError::CardPinRejected)
    );
    assert_eq!(wallet.has_card_session_pin(), Ok(true));
    wallet.end_session();
    assert!(!backend.has_session_pin());
}

#[test]
fn late_success_after_session_end_cannot_restore_pin() {
    let seed = Arc::new(TestSeedSigner::new());
    let (wallet, backend) = card_wallet_with_session_pin(&seed, Some(session_pin()));
    let (_, adapter) = probe_adapter();
    let (started_tx, started_rx) = mpsc::channel();
    let release = Arc::new((Mutex::new(false), Condvar::new()));
    let worker_release = Arc::clone(&release);
    let worker_wallet = Arc::clone(&wallet);
    let worker = std::thread::spawn(move || {
        worker_wallet.install_card_authorization_using(
            adapter,
            Some(session_pin()),
            |channel, _, _| {
                started_tx.send(()).unwrap();
                let (lock, wake) = &*worker_release;
                let mut ready = lock.lock().unwrap();
                while !*ready {
                    ready = wake.wait(ready).unwrap();
                }
                Ok(CardAuthorization::new(seed, channel, || {}))
            },
        )
    });
    started_rx.recv_timeout(Duration::from_secs(5)).unwrap();
    wallet.end_session();
    assert!(!backend.has_session_pin());
    let (lock, wake) = &*release;
    *lock.lock().unwrap() = true;
    wake.notify_one();
    assert!(worker.join().unwrap().is_err());
    assert!(!backend.has_session_pin());
}

#[test]
fn unknown_keycard_never_retains_a_pin_even_after_successful_reauthorization() {
    use crate::card_family::CardIdentity;
    for unknown in [false, true] {
        let seed = Arc::new(TestSeedSigner::new());
        let (_, adapter) = probe_adapter();
        let identity = CardIdentity::Keycard4 {
            key: TEST_AUTHENTIKEY,
            unknown,
        };
        let tap = crate::CardTapAuthorization::verified(
            CardAuthorization::new(seed.clone(), adapter, || {}),
            identity,
            session_pin(),
        );
        let wallet = WalletSession::new_card_candidate(
            tap,
            AppNetwork::Bitcoin,
            0,
            crate::AccountType::P2wpkh,
        )
        .expect("wallet");
        assert_eq!(
            wallet.export_account().unwrap().xpub,
            "xpub6CatWdiZiodmUeTDp8LT5or8nmbKNcuyvz7WyksVFkKB4RHwCD3XyuvPEbvqAQY3rAPshWcMLoP2fMFMKHPJ4ZeZXYVUhLv1VMrjPC7PW6V"
        );
        assert_eq!(
            wallet.address(crate::AddressChain::Receive, 0).unwrap(),
            "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu"
        );
        assert_eq!(wallet.has_card_session_pin(), Ok(false));
        let (_, adapter) = probe_adapter();
        wallet
            .install_card_authorization_using(adapter, Some(session_pin()), |channel, _, locked| {
                assert_eq!(*locked, identity);
                Ok(CardAuthorization::new(seed, channel, || {}))
            })
            .expect("same account");
        assert_eq!(wallet.has_card_session_pin(), Ok(!unknown));
        assert_eq!(
            wallet.change_account_type(0, crate::AccountType::P2shMultisig),
            Err(crate::SessionError::InvalidAccount)
        );
        assert!(
            wallet
                .snapshot()
                .unwrap()
                .account_types
                .contains(&crate::AccountType::P2tr)
        );
        if unknown {
            let (state, adapter) = probe_adapter();
            assert_eq!(
                wallet.install_card_authorization_with_session_pin(adapter),
                Err(crate::SessionError::CardAuthorizationRequired)
            );
            assert_eq!(state.transmits.load(Ordering::SeqCst), 0);
            assert!(state.closed.load(Ordering::SeqCst));
        }
    }
}

#[test]
fn unknown_keycard_multisig_exposes_cosigner_without_claiming_an_address() {
    use crate::card_family::CardIdentity;
    let seed = Arc::new(TestSeedSigner::new());
    let (_, adapter) = probe_adapter();
    let tap = crate::CardTapAuthorization::verified(
        CardAuthorization::new(seed, adapter, || {}),
        CardIdentity::Keycard4 {
            key: TEST_AUTHENTIKEY,
            unknown: true,
        },
        session_pin(),
    );
    let wallet =
        WalletSession::new_card_candidate(tap, AppNetwork::Bitcoin, 3, crate::AccountType::P2wsh)
            .expect("multisig wallet");
    let snapshot = wallet.snapshot().unwrap();
    assert_eq!(snapshot.account_type, crate::AccountType::P2wsh);
    assert_eq!(snapshot.account, 3);
    assert!(!wallet.export_account().unwrap().xpub.is_empty());
    assert!(wallet.address(crate::AddressChain::Receive, 0).is_err());
    assert_eq!(wallet.has_card_session_pin(), Ok(false));
}

#[test]
fn session_pin_tap_rejects_a_bad_card_before_the_pin_and_erases_it() {
    let seed = TestSeedSigner::new();
    let (wallet, _) = card_wallet_with_session_pin(&seed, Some(session_pin()));
    let (state, adapter) = probe_adapter();
    assert_eq!(
        wallet.install_card_authorization_with_session_pin(adapter),
        Err(crate::SessionError::CardSecurityFailure),
        "an empty GET_STATUS response is rejected before the PIN is sent"
    );
    assert_eq!(state.transmits.load(Ordering::SeqCst), 2);
    assert!(state.closed.load(Ordering::SeqCst));
    assert_eq!(wallet.has_card_session_pin(), Ok(false));
}

#[test]
fn session_pin_is_sent_once_per_tap_and_survives_only_transport_failures() {
    let seed = Arc::new(TestSeedSigner::new());
    let (wallet, backend) = card_wallet_with_session_pin(&seed, Some(session_pin()));
    let calls = std::sync::atomic::AtomicU64::new(0);

    let (_, adapter) = probe_adapter();
    assert_eq!(
        wallet.install_card_authorization_using(adapter, None, |_, _, _| {
            calls.fetch_add(1, Ordering::SeqCst);
            Err(crate::SessionError::CardChannelFailed)
        }),
        Err(crate::SessionError::CardChannelFailed)
    );
    assert_eq!(calls.load(Ordering::SeqCst), 1, "no automatic retry");
    assert_eq!(
        wallet.has_card_session_pin(),
        Ok(true),
        "a lost tag keeps the PIN"
    );

    let (_, adapter) = probe_adapter();
    let signer: Arc<dyn Signer> = Arc::clone(&seed) as Arc<dyn Signer>;
    let (accepted_state, accepted_channel) = probe_adapter();
    assert_eq!(
        wallet.install_card_authorization_using(adapter, None, |_, _, _| {
            calls.fetch_add(1, Ordering::SeqCst);
            Ok(CardAuthorization::new(signer, accepted_channel, || {}))
        }),
        Ok(())
    );
    assert_eq!(calls.load(Ordering::SeqCst), 2);
    assert_eq!(wallet.has_card_session_pin(), Ok(true));
    assert!(
        backend.lease().is_ok(),
        "the session PIN tap installs an authorization"
    );
    wallet.close_card_authorization().expect("close tap");
    assert!(accepted_state.closed.load(Ordering::SeqCst));

    for error in [
        crate::SessionError::CardPinRejected,
        crate::SessionError::CardPinBlocked,
        crate::SessionError::InvalidCardIdentity,
        crate::SessionError::CardSecurityFailure,
        crate::SessionError::CardWalletMismatch,
        crate::SessionError::CardAuthorizationFailed,
    ] {
        backend.remember_pin(session_pin());
        let (state, adapter) = probe_adapter();
        let before = calls.load(Ordering::SeqCst);
        let expected = error.clone();
        assert_eq!(
            wallet.install_card_authorization_using(adapter, None, |_, _, _| {
                calls.fetch_add(1, Ordering::SeqCst);
                Err(error)
            }),
            Err(expected.clone())
        );
        assert_eq!(
            calls.load(Ordering::SeqCst),
            before + 1,
            "no automatic retry"
        );
        assert!(state.closed.load(Ordering::SeqCst));
        assert_eq!(
            wallet.has_card_session_pin(),
            Ok(false),
            "{expected:?} must erase the session PIN"
        );
    }

    let (_, adapter) = probe_adapter();
    assert_eq!(
        wallet.install_card_authorization_using(adapter, None, |_, _, _| {
            panic!("no PIN may be sent without a session PIN")
        }),
        Err(crate::SessionError::CardAuthorizationRequired)
    );
}

#[test]
fn entered_pin_accepted_by_the_card_becomes_the_session_pin() {
    let seed = Arc::new(TestSeedSigner::new());
    let (wallet, _) = card_wallet_with_session_pin(&seed, None);
    let (_, rejected) = probe_adapter();
    assert_eq!(
        wallet.install_card_authorization_using(rejected, Some(session_pin()), |_, _, _| {
            Err(crate::SessionError::CardPinRejected)
        }),
        Err(crate::SessionError::CardPinRejected)
    );
    assert_eq!(wallet.has_card_session_pin(), Ok(false));

    let (_, adapter) = probe_adapter();
    let (_, accepted_channel) = probe_adapter();
    let signer: Arc<dyn Signer> = Arc::clone(&seed) as Arc<dyn Signer>;
    assert_eq!(
        wallet.install_card_authorization_using(adapter, Some(session_pin()), |_, _, _| {
            Ok(CardAuthorization::new(signer, accepted_channel, || {}))
        }),
        Ok(())
    );
    assert_eq!(wallet.has_card_session_pin(), Ok(true));
}

#[test]
fn session_end_erases_the_session_pin() {
    let seed = TestSeedSigner::new();
    let (wallet, backend) = card_wallet_with_session_pin(&seed, Some(session_pin()));
    assert!(backend.has_session_pin());
    wallet.end_session();
    assert!(!backend.has_session_pin());
    assert_eq!(
        wallet.has_card_session_pin(),
        Err(crate::SessionError::SessionEnded)
    );
}

/// Expected retention for a failed tap, stated independently of the production
/// `session_pin_survives` so this file fails when the rule changes. The match is
/// exhaustive: a new `SessionError` variant stops the tests from compiling until
/// its rule is written down here.
fn expected_session_pin_retention(error: &crate::SessionError) -> bool {
    use crate::SessionError::*;
    match error {
        // No verdict on this tap: the channel was lost, the preflight refused
        // before any PIN APDU, or the result is stale/finished so the erase
        // guard cannot apply. A stale result must never erase a newer PIN.
        CardChannelFailed | Busy | InvalidState | SessionEnded => true,
        // Any verdict on the PIN, the card identity, the wallet account or the
        // protocol forces explicit PIN entry on the next tap.
        InvalidWordCount
        | WordOutOfRange
        | TooManyWords
        | InvalidPosition
        | InvalidChecksum
        | InvalidPassphrase
        | FingerprintMismatch
        | InvalidAccount
        | InvalidAddress
        | InvalidCardIdentity
        | InvalidPin
        | PinMismatch
        | CardAuthorizationRequired
        | CardAuthorizationFailed
        | ReviewRejected { .. }
        | Internal
        | CardAppletUnavailable
        | CardUninitialized
        | CardAlreadyInitialized
        | CardWrongPin { .. }
        | CardUnsupportedVersion
        | CardVersionMismatch
        | CardNfcDisabled
        | CardTwoFactorEnabled
        | CardPinRejected
        | CardPinBlocked
        | CardWrongPuk { .. }
        | CardPukBlocked
        | CardPinNotBlocked
        | CardSamePin
        | CardPinMatchesDuressDefault
        | CardInvalidPuk
        | CardPinChangeOutcomeUnknown
        | CardSecurityFailure
        | CardWalletMismatch
        | WalletAccountMismatch => false,
    }
}

/// One value per `SessionError` variant, in `types.rs` order.
fn every_session_error() -> Vec<crate::SessionError> {
    use crate::SessionError::*;
    vec![
        InvalidState,
        Busy,
        InvalidWordCount,
        WordOutOfRange,
        TooManyWords,
        InvalidPosition,
        InvalidChecksum,
        InvalidPassphrase,
        FingerprintMismatch,
        InvalidAccount,
        InvalidAddress,
        InvalidCardIdentity,
        InvalidPin,
        PinMismatch,
        CardAuthorizationRequired,
        CardAuthorizationFailed,
        SessionEnded,
        ReviewRejected {
            code: "public-review".into(),
            reason: "public reason".into(),
        },
        Internal,
        CardAppletUnavailable,
        CardUninitialized,
        CardAlreadyInitialized,
        CardWrongPin { remaining: 3 },
        CardUnsupportedVersion,
        CardVersionMismatch,
        CardNfcDisabled,
        CardTwoFactorEnabled,
        CardPinRejected,
        CardPinBlocked,
        CardWrongPuk { remaining: 4 },
        CardPukBlocked,
        CardPinNotBlocked,
        CardSamePin,
        CardPinMatchesDuressDefault,
        CardInvalidPuk,
        CardPinChangeOutcomeUnknown,
        CardChannelFailed,
        CardSecurityFailure,
        CardWalletMismatch,
    ]
}

#[test]
fn every_session_error_keeps_or_clears_the_session_pin_for_both_entries() {
    let seed = TestSeedSigner::new();
    let errors = every_session_error();
    assert_eq!(
        errors.len(),
        39,
        "list every SessionError variant exactly once"
    );
    for error in errors {
        let expected = expected_session_pin_retention(&error);
        for entered in [false, true] {
            let (wallet, _) = card_wallet_with_session_pin(&seed, Some(session_pin()));
            let (state, adapter) = probe_adapter();
            let case = format!("{error:?}, entered={entered}");
            assert_eq!(
                wallet.install_card_authorization_using(
                    adapter,
                    entered.then(session_pin),
                    |_, _, _| { Err(error.clone()) }
                ),
                Err(error.clone()),
                "{case}"
            );
            assert_eq!(
                state.transmits.load(Ordering::SeqCst),
                0,
                "an injected verdict sends no APDU: {case}"
            );
            assert!(
                state.closed.load(Ordering::SeqCst),
                "the failed tap closes its channel: {case}"
            );
            assert_eq!(
                wallet.has_card_session_pin(),
                Ok(expected),
                "session PIN retention: {case}"
            );
        }
    }
}

#[test]
fn authorization_result_after_a_revision_change_is_discarded() {
    let seed = Arc::new(TestSeedSigner::new());
    let (wallet, backend) = card_wallet_with_session_pin(&seed, Some(session_pin()));
    let (probe, adapter) = probe_adapter();
    let (started_tx, started_rx) = mpsc::channel();
    let release = Arc::new((Mutex::new(false), Condvar::new()));
    let worker_release = Arc::clone(&release);
    let worker_wallet = Arc::clone(&wallet);
    let worker_seed = Arc::clone(&seed);
    let worker = std::thread::spawn(move || {
        worker_wallet.install_card_authorization_using(
            adapter,
            Some(session_pin()),
            |channel, _, _| {
                started_tx.send(()).unwrap();
                let (lock, wake) = &*worker_release;
                let mut released = lock.lock().unwrap();
                while !*released {
                    released = wake.wait(released).unwrap();
                }
                Ok(CardAuthorization::new(worker_seed, channel, || {}))
            },
        )
    });
    started_rx
        .recv_timeout(Duration::from_secs(5))
        .expect("authorization started");
    // A transaction review or account switch commits a new revision while the
    // tap is still in flight.
    wallet.bump_revision().expect("bump revision");
    let (lock, wake) = &*release;
    *lock.lock().unwrap() = true;
    wake.notify_one();
    assert_eq!(
        worker.join().expect("authorization worker joins"),
        Err(crate::SessionError::InvalidState),
        "a result from an older revision is discarded"
    );
    assert!(
        backend.lease().is_err(),
        "the discarded result installs no authorization"
    );
    assert_eq!(
        wallet.has_card_session_pin(),
        Ok(true),
        "a stale result never erases the session PIN"
    );
    assert_eq!(probe.transmits.load(Ordering::SeqCst), 0);
    assert!(probe.closed.load(Ordering::SeqCst));
    wallet.end_session();
    assert!(!backend.has_session_pin());
}

#[test]
fn a_second_tap_during_an_inflight_authorization_is_refused_without_disturbing_it() {
    let seed = Arc::new(TestSeedSigner::new());
    let (wallet, backend) = card_wallet_with_session_pin(&seed, Some(session_pin()));
    let (first_probe, first_adapter) = probe_adapter();
    let (started_tx, started_rx) = mpsc::channel();
    let release = Arc::new((Mutex::new(false), Condvar::new()));
    let worker_release = Arc::clone(&release);
    let worker_wallet = Arc::clone(&wallet);
    let worker_seed = Arc::clone(&seed);
    let worker = std::thread::spawn(move || {
        worker_wallet.install_card_authorization_using(first_adapter, None, |channel, _, _| {
            started_tx.send(()).unwrap();
            let (lock, wake) = &*worker_release;
            let mut released = lock.lock().unwrap();
            while !*released {
                released = wake.wait(released).unwrap();
            }
            Ok(CardAuthorization::new(worker_seed, channel, || {}))
        })
    });
    started_rx
        .recv_timeout(Duration::from_secs(5))
        .expect("authorization started");
    let (second_probe, second_adapter) = probe_adapter();
    assert_eq!(
        wallet.install_card_authorization(second_adapter, pin_request(b"1234".to_vec())),
        Err(crate::SessionError::Busy),
        "a second tap cannot overlap the in-flight authorization"
    );
    assert_eq!(second_probe.transmits.load(Ordering::SeqCst), 0);
    assert!(
        second_probe.closed.load(Ordering::SeqCst),
        "the refused tap closes its own channel"
    );
    assert_eq!(wallet.has_card_session_pin(), Ok(true));
    let (lock, wake) = &*release;
    *lock.lock().unwrap() = true;
    wake.notify_one();
    assert_eq!(
        worker.join().expect("authorization worker joins"),
        Ok(()),
        "the in-flight tap is neither cancelled nor replaced"
    );
    assert!(
        backend.lease().is_ok(),
        "the in-flight tap still installs its authorization"
    );
    assert_eq!(wallet.has_card_session_pin(), Ok(true));
    assert_eq!(first_probe.transmits.load(Ordering::SeqCst), 0);
    wallet.close_card_authorization().unwrap();
    assert!(first_probe.closed.load(Ordering::SeqCst));
    wallet.end_session();
    assert!(!backend.has_session_pin());
}

// Locked-card boundary: a card of the other protocol version, or a card whose
// handshake is not signed by the locked Authentikey, is refused before any PIN
// APDU. The PIN only ever travels inside PROCESS_SECURE_CHANNEL (or as a plain
// VERIFY_PIN), so the absence of both commands proves it was never sent.

const SATOCHIP_CLA: u8 = 0xB0;
const INS_VERIFY_PIN: u8 = 0x42;
const INS_INIT_SECURE_CHANNEL: u8 = 0x81;
const INS_PROCESS_SECURE_CHANNEL: u8 = 0x82;

#[derive(Default)]
struct RecordingCardState {
    replies: Mutex<std::collections::VecDeque<Vec<u8>>>,
    commands: Mutex<Vec<Vec<u8>>>,
    closed: AtomicBool,
}

impl RecordingCardState {
    fn commands(&self) -> Vec<Vec<u8>> {
        self.commands.lock().expect("commands").clone()
    }

    fn sent(&self, ins: u8) -> bool {
        self.commands()
            .iter()
            .any(|apdu| apdu.len() >= 2 && apdu[0] == SATOCHIP_CLA && apdu[1] == ins)
    }

    fn sent_pin(&self) -> bool {
        self.sent(INS_VERIFY_PIN) || self.sent(INS_PROCESS_SECURE_CHANNEL)
    }
}

struct RecordingCard(Arc<RecordingCardState>);

impl CardChannel for RecordingCard {
    fn transmit(&self, apdu: Vec<u8>) -> Result<Vec<u8>, CardChannelError> {
        self.0.commands.lock().expect("commands").push(apdu);
        self.0
            .replies
            .lock()
            .expect("replies")
            .pop_front()
            .ok_or(CardChannelError::Transport)
    }

    fn is_connected(&self) -> bool {
        !self.0.closed.load(Ordering::SeqCst)
    }

    fn set_timeout(&self, _: u32) -> Result<(), CardChannelError> {
        Ok(())
    }

    fn close(&self) {
        self.0.closed.store(true, Ordering::SeqCst);
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
enum PresentedCard {
    V0_12,
    V0_16,
}

impl PresentedCard {
    fn model(self) -> crate::CardModel {
        match self {
            Self::V0_12 => crate::CardModel::SatochipV0_12,
            Self::V0_16 => crate::CardModel::SatochipV0_16,
        }
    }

    fn other(self) -> Self {
        match self {
            Self::V0_12 => Self::V0_16,
            Self::V0_16 => Self::V0_12,
        }
    }

    /// APDUs sent while selecting and identifying the card version.
    fn select_commands(self) -> usize {
        match self {
            Self::V0_12 => 2, // SELECT with empty data, then GET_STATUS
            Self::V0_16 => 1, // SELECT returns the status
        }
    }

    /// Public synthetic replies up to and including INIT_SECURE_CHANNEL.
    fn replies(self) -> Vec<Vec<u8>> {
        match self {
            Self::V0_12 => vec![
                vec![0x90, 0x00],
                ok_reply(json_hex(
                    SIGNER_VECTORS_V012,
                    &["status", "response_data_supported_profile"],
                )),
                ok_reply(json_hex(
                    CRYPTO_VECTORS_V012,
                    &["handshake", "response_payload"],
                )),
            ],
            Self::V0_16 => vec![
                ok_reply(json_hex(SIGNER_VECTORS_V016, &["status_supported"])),
                ok_reply(json_hex(
                    SIGNER_VECTORS_V016,
                    &["channels", "first_tap", "response_hex"],
                )),
            ],
        }
    }

    /// The Authentikey that signed `replies()`' handshake.
    fn authentikey(self) -> [u8; 33] {
        let (vectors, path): (&str, &[&str]) = match self {
            Self::V0_12 => (
                SIGNER_VECTORS_V012,
                &["identity", "authentikey_public_key_compressed"],
            ),
            Self::V0_16 => (
                SIGNER_VECTORS_V016,
                &["identity", "authentikey_public_key_compressed"],
            ),
        };
        json_hex(vectors, path).try_into().expect("compressed key")
    }
}

const SIGNER_VECTORS_V012: &str =
    include_str!("../../../../test-vectors/satochip/signer-vectors.json");
const CRYPTO_VECTORS_V012: &str =
    include_str!("../../../../test-vectors/satochip/crypto-vectors.json");
const FIRST_USE_VECTORS_V012: &str =
    include_str!("../../../../test-vectors/satochip/first-use-vectors.json");
const SIGNER_VECTORS_V016: &str =
    include_str!("../../../../test-vectors/satochip/v0.16/signer-vectors.json");

fn json_hex(vectors: &str, path: &[&str]) -> Vec<u8> {
    let data: serde_json::Value = serde_json::from_str(vectors).expect("vector JSON");
    let mut value = &data;
    for segment in path {
        value = &value[*segment];
    }
    let hex = value.as_str().expect("hex string");
    (0..hex.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).expect("hex byte"))
        .collect()
}

fn ok_reply(mut data: Vec<u8>) -> Vec<u8> {
    data.extend([0x90, 0x00]);
    data
}

/// A valid Authentikey that signed none of the handshakes above.
fn foreign_authentikey() -> [u8; 33] {
    json_hex(
        FIRST_USE_VECTORS_V012,
        &["mismatched_identity", "authentikey_public_key_compressed"],
    )
    .try_into()
    .expect("compressed key")
}

fn recording_card(card: PresentedCard) -> (Arc<RecordingCardState>, Arc<CardChannelAdapter>) {
    let state = Arc::new(RecordingCardState::default());
    *state.replies.lock().expect("replies") = card.replies().into();
    let adapter = CardChannelAdapter::new(Box::new(RecordingCard(Arc::clone(&state))));
    (state, adapter)
}

const RECOVERY_VECTORS_V012: &str =
    include_str!("../../../../test-vectors/satochip/v012-identity-recovery.json");

fn recovery_reply(name: &str) -> Vec<u8> {
    ok_reply(json_hex(
        RECOVERY_VECTORS_V012,
        &["handshakes", name, "response_payload"],
    ))
}

/// A card absent from the registry; 0.12 is asked for a second handshake.
fn unregistered_recording_card(
    card: PresentedCard,
) -> (Arc<RecordingCardState>, Arc<CardChannelAdapter>) {
    let (state, adapter) = recording_card(card);
    if card == PresentedCard::V0_12 {
        state
            .replies
            .lock()
            .expect("replies")
            .push_back(recovery_reply("second_low_s"));
    }
    (state, adapter)
}

/// `card.replies()` with the handshake of a card holding another Authentikey.
fn other_identity_replies(card: PresentedCard) -> Vec<Vec<u8>> {
    let mut replies = card.replies();
    *replies.last_mut().expect("handshake") = match card {
        PresentedCard::V0_12 => recovery_reply("other_card"),
        PresentedCard::V0_16 => ok_reply(json_hex(
            SIGNER_VECTORS_V016,
            &["channels", "foreign_card", "response_hex"],
        )),
    };
    replies
}

#[derive(Clone, Copy, Debug)]
enum LockedEntry {
    SessionIdentity,
    WalletEnteredPin,
    WalletSessionPin,
}

const LOCKED_ENTRIES: [LockedEntry; 3] = [
    LockedEntry::SessionIdentity,
    LockedEntry::WalletEnteredPin,
    LockedEntry::WalletSessionPin,
];

/// Authorizes `channel` against a session locked to `locked_key` and
/// `locked_model`; wallet entries also report whether the session PIN
/// survived the attempt.
fn authorize_locked(
    entry: LockedEntry,
    locked_key: [u8; 33],
    locked_model: crate::CardModel,
    channel: Arc<CardChannelAdapter>,
) -> (Result<(), crate::SessionError>, Option<bool>) {
    match entry {
        LockedEntry::SessionIdentity => {
            let signer: Arc<dyn Signer> = Arc::new(TestSeedSigner::new());
            let authorization = CardAuthorization::new(
                signer,
                CardChannelAdapter::new(Box::new(ProbeChannel(Arc::new(ProbeState::default())))),
                || {},
            );
            let tap = crate::CardTapAuthorization::from_authorization_with_model_for_test(
                authorization,
                locked_key,
                None,
                locked_model,
            );
            let result = tap
                .identity()
                .authorize(channel, pin_request(b"1234".to_vec()))
                .map(|_| ());
            (result, None)
        }
        LockedEntry::WalletEnteredPin | LockedEntry::WalletSessionPin => {
            let seed = TestSeedSigner::new();
            let backend = CardBackend::with_model(locked_key, Some(session_pin()), locked_model);
            let wallet = wallet_with_card_backend(&seed, backend);
            let result = match entry {
                LockedEntry::WalletEnteredPin => {
                    wallet.install_card_authorization(channel, pin_request(b"1234".to_vec()))
                }
                _ => wallet.install_card_authorization_with_session_pin(channel),
            };
            let retained = wallet.has_card_session_pin().expect("live session");
            wallet.end_session();
            (result, Some(retained))
        }
    }
}

#[test]
fn unregistered_probe_rejects_a_card_of_the_other_version_before_the_handshake() {
    for expected in [PresentedCard::V0_12, PresentedCard::V0_16] {
        let presented = expected.other();
        let (state, channel) = recording_card(presented);
        assert_eq!(
            crate::SatochipIdentityProbe::probe_against_registry(
                channel,
                Some(expected.model()),
                vec![],
            )
            .err(),
            Some(crate::SessionError::CardVersionMismatch),
            "{expected:?}"
        );
        assert_eq!(state.commands().len(), presented.select_commands());
        assert!(!state.sent(INS_INIT_SECURE_CHANNEL));
        assert!(!state.sent_pin());
        assert!(state.closed.load(Ordering::SeqCst));
    }
}

fn unregistered_probe(card: PresentedCard) -> Arc<crate::SatochipIdentityProbe> {
    let (state, channel) = unregistered_recording_card(card);
    let probe = crate::SatochipIdentityProbe::probe_against_registry(channel, None, vec![])
        .expect("probe unregistered card");
    assert!(!state.sent_pin());
    probe
}

#[test]
fn unregistered_card_locks_the_confirmed_identity_before_the_first_pin() {
    for card in [PresentedCard::V0_12, PresentedCard::V0_16] {
        // Without the user's confirmation the second tap sends nothing.
        let probe = unregistered_probe(card);
        let (state, channel) = recording_card(card);
        assert_eq!(
            probe
                .authorize(channel, pin_request(b"1234".to_vec()))
                .err(),
            Some(crate::SessionError::InvalidState),
            "{card:?}"
        );
        assert!(state.commands().is_empty(), "{card:?}");

        // A confirmed identity still rejects any card that did not sign.
        let probe = unregistered_probe(card);
        probe.confirm_unknown_risk().expect("confirm");
        let (state, channel) = recording_card(card);
        *state.replies.lock().expect("replies") = other_identity_replies(card).into();
        assert_eq!(
            probe
                .authorize(channel, pin_request(b"1234".to_vec()))
                .err(),
            Some(crate::SessionError::InvalidCardIdentity),
            "{card:?}"
        );
        assert_eq!(state.commands().len(), card.select_commands() + 1);
        assert!(!state.sent_pin(), "{card:?}");
        assert!(state.closed.load(Ordering::SeqCst), "{card:?}");

        // Control: the confirmed card gets the PIN right after its handshake.
        let probe = unregistered_probe(card);
        probe.confirm_unknown_risk().expect("confirm");
        let (state, channel) = recording_card(card);
        assert_eq!(
            probe
                .authorize(channel, pin_request(b"1234".to_vec()))
                .err(),
            Some(crate::SessionError::CardChannelFailed),
            "{card:?}"
        );
        assert_eq!(state.commands().len(), card.select_commands() + 2);
        assert!(state.sent_pin(), "{card:?}");
    }
}

#[test]
fn unregistered_012_probe_without_one_recovered_identity_is_not_confirmable() {
    for second in ["first", "other_card"] {
        let (state, channel) = recording_card(PresentedCard::V0_12);
        state
            .replies
            .lock()
            .expect("replies")
            .push_back(recovery_reply(second));
        assert_eq!(
            crate::SatochipIdentityProbe::probe_against_registry(channel, None, vec![]).err(),
            Some(crate::SessionError::InvalidCardIdentity),
            "{second}"
        );
        assert!(!state.sent_pin(), "{second}");
        assert!(state.closed.load(Ordering::SeqCst), "{second}");
    }
}

#[test]
fn locked_session_rejects_a_card_of_the_other_version_before_the_pin() {
    for locked in [PresentedCard::V0_12, PresentedCard::V0_16] {
        let presented = locked.other();
        for entry in LOCKED_ENTRIES {
            let (state, channel) = recording_card(presented);
            // Same Authentikey as the presented card: only the version differs.
            let (result, retained) =
                authorize_locked(entry, presented.authentikey(), locked.model(), channel);
            let case = format!("{entry:?}, locked {locked:?}, presented {presented:?}");
            assert_eq!(
                result,
                Err(crate::SessionError::CardVersionMismatch),
                "{case}"
            );
            assert_eq!(
                state.commands().len(),
                presented.select_commands(),
                "{case}"
            );
            assert!(!state.sent(INS_INIT_SECURE_CHANNEL), "{case}");
            assert!(!state.sent_pin(), "{case}");
            assert!(state.closed.load(Ordering::SeqCst), "{case}");
            assert_ne!(
                retained,
                Some(true),
                "{case}: a card verdict erases the PIN"
            );
        }
    }
}

#[test]
fn locked_session_rejects_a_foreign_handshake_before_the_pin() {
    for card in [PresentedCard::V0_12, PresentedCard::V0_16] {
        for entry in LOCKED_ENTRIES {
            let (state, channel) = recording_card(card);
            let (result, retained) =
                authorize_locked(entry, foreign_authentikey(), card.model(), channel);
            let case = format!("{entry:?}, {card:?}");
            assert_eq!(
                result,
                Err(crate::SessionError::InvalidCardIdentity),
                "{case}"
            );
            assert_eq!(state.commands().len(), card.select_commands() + 1, "{case}");
            assert!(state.sent(INS_INIT_SECURE_CHANNEL), "{case}");
            assert!(!state.sent_pin(), "{case}");
            assert!(state.closed.load(Ordering::SeqCst), "{case}");
            assert_ne!(
                retained,
                Some(true),
                "{case}: a card verdict erases the PIN"
            );
        }
    }
}

/// Control for the two tests above: with the matching Authentikey and version
/// the same replies pass the identity check and the next APDU carries the PIN,
/// so their "no PIN sent" assertions are not vacuous.
#[test]
fn locked_session_sends_the_pin_only_after_the_locked_handshake_verifies() {
    for card in [PresentedCard::V0_12, PresentedCard::V0_16] {
        for entry in LOCKED_ENTRIES {
            let (state, channel) = recording_card(card);
            let (result, _) = authorize_locked(entry, card.authentikey(), card.model(), channel);
            let case = format!("{entry:?}, {card:?}");
            // The scripted card has no reply for the PIN command.
            assert_eq!(
                result,
                Err(crate::SessionError::CardChannelFailed),
                "{case}"
            );
            let commands = state.commands();
            assert_eq!(commands.len(), card.select_commands() + 2, "{case}");
            assert_eq!(
                commands.last().map(|apdu| apdu[1]),
                Some(INS_PROCESS_SECURE_CHANNEL),
                "{case}"
            );
            assert!(state.closed.load(Ordering::SeqCst), "{case}");
        }
    }
}

#[test]
fn session_pin_tap_without_a_session_pin_sends_nothing_for_either_version() {
    for card in [PresentedCard::V0_12, PresentedCard::V0_16] {
        let seed = TestSeedSigner::new();
        let backend = CardBackend::with_model(card.authentikey(), None, card.model());
        let wallet = wallet_with_card_backend(&seed, backend);
        let (state, channel) = recording_card(card);
        assert_eq!(
            wallet.install_card_authorization_with_session_pin(channel),
            Err(crate::SessionError::CardAuthorizationRequired),
            "{card:?}"
        );
        assert!(state.commands().is_empty(), "{card:?}");
        assert!(state.closed.load(Ordering::SeqCst), "{card:?}");
        wallet.end_session();
    }
}

#[test]
fn version_and_identity_verdicts_map_to_their_exact_session_errors() {
    use oms_signer_satochip::SatochipError;
    for (error, expected) in [
        (
            SatochipError::ProfileMismatch,
            crate::SessionError::CardVersionMismatch,
        ),
        (
            SatochipError::IdentityMismatch,
            crate::SessionError::InvalidCardIdentity,
        ),
        (
            SatochipError::InvalidAuthentikey,
            crate::SessionError::InvalidCardIdentity,
        ),
        (
            SatochipError::InvalidSignature,
            crate::SessionError::CardSecurityFailure,
        ),
    ] {
        assert_eq!(
            crate::card_family::map_card_error(error),
            expected,
            "{error:?}"
        );
    }
    // Before the PIN, the locked handshake signature is the only signature a
    // locked authorization checks, so its failure means a different card.
    assert_eq!(
        crate::card_family::satochip::map_locked_authorization_error(
            SatochipError::InvalidSignature
        ),
        crate::SessionError::InvalidCardIdentity
    );
    for error in [
        SatochipError::ProfileMismatch,
        SatochipError::InvalidAuthentikey,
        SatochipError::WrongPin { remaining: Some(3) },
        SatochipError::WrongPin { remaining: None },
        SatochipError::InvalidResponse,
    ] {
        assert_eq!(
            crate::card_family::satochip::map_locked_authorization_error(error),
            crate::card_family::map_card_error(error),
            "{error:?}"
        );
    }
}

/// A locked identity that cannot be rebuilt is rejected before any APDU and
/// before the PIN is used, on every locked entry, and the channel is closed.
#[test]
fn locked_identity_that_cannot_be_rebuilt_sends_nothing() {
    const NOT_A_KEY: [u8; 33] = [0; 33];
    let (state, channel) = probe_adapter();
    let signer: Arc<dyn Signer> = Arc::new(TestSeedSigner::new());
    let setup = CardAuthorization::new(
        signer,
        CardChannelAdapter::new(Box::new(ProbeChannel(Arc::new(ProbeState::default())))),
        || {},
    );
    let tap = crate::CardTapAuthorization::from_authorization_for_test(setup, NOT_A_KEY);
    // The platform keeps its own reference, so only an explicit close counts.
    let platform = Arc::clone(&channel);
    assert_eq!(
        tap.identity()
            .authorize(channel, pin_request(b"1234".to_vec()))
            .map(|_| ()),
        Err(crate::SessionError::InvalidCardIdentity)
    );
    assert_eq!(state.transmits.load(Ordering::SeqCst), 0);
    assert!(state.closed.load(Ordering::SeqCst));
    drop(platform);

    let seed = TestSeedSigner::new();
    for entered in [true, false] {
        let backend = CardBackend::with_session_pin(NOT_A_KEY, Some(session_pin()));
        let wallet = wallet_with_card_backend(&seed, backend);
        let (state, channel) = probe_adapter();
        let platform = Arc::clone(&channel);
        let result = if entered {
            wallet.install_card_authorization(channel, pin_request(b"1234".to_vec()))
        } else {
            wallet.install_card_authorization_with_session_pin(channel)
        };
        assert_eq!(
            result,
            Err(crate::SessionError::InvalidCardIdentity),
            "entered={entered}"
        );
        assert_eq!(
            state.transmits.load(Ordering::SeqCst),
            0,
            "entered={entered}"
        );
        assert!(state.closed.load(Ordering::SeqCst), "entered={entered}");
        assert_eq!(
            wallet.has_card_session_pin(),
            Ok(false),
            "an identity verdict erases the session PIN: entered={entered}"
        );
        drop(platform);
        wallet.end_session();
    }
}

#[test]
fn satochip_identity_probe_verifies_without_pin_and_enforces_registration() {
    let key = PresentedCard::V0_12.authentikey().to_vec();
    assert_eq!(crate::validate_card_identity_key(key.clone()), Ok(()));
    assert_eq!(
        crate::validate_card_identity_key(vec![0; 33]),
        Err(crate::SessionError::InvalidCardIdentity)
    );

    // 1. Registered 0.12 matches zero-PIN and unlocks second-tap confirmation
    let (state_012, ch_012) = recording_card(PresentedCard::V0_12);
    let probe_012 = crate::SatochipIdentityProbe::probe_against_registry(
        ch_012,
        None,
        vec![
            crate::SatochipRegistration {
                model: crate::CardModel::SatochipV0_12,
                identity_public_key: foreign_authentikey().to_vec(),
            },
            crate::SatochipRegistration {
                model: crate::CardModel::SatochipV0_12,
                identity_public_key: key.clone(),
            },
        ],
    )
    .expect("probe registered 0.12");
    assert_eq!(
        probe_012.status(),
        crate::SatochipIdentityStatus::Registered
    );
    assert_eq!(probe_012.model(), crate::CardModel::SatochipV0_12);
    assert_eq!(probe_012.identity_public_key(), Some(key.clone()));
    assert!(!state_012.sent_pin());
    assert!(state_012.closed.load(Ordering::SeqCst));
    assert!(probe_012.confirm_unknown_risk().is_err());
    probe_012.confirm().expect("confirm registered 0.12");
    assert!(probe_012.is_confirmed());

    // 2. Unregistered 0.12 recovers its Authentikey without PIN and requires unknown-risk confirmation
    let (state_unreg_012, ch_unreg_012) = unregistered_recording_card(PresentedCard::V0_12);
    let unreg_012 = crate::SatochipIdentityProbe::probe_against_registry(
        ch_unreg_012,
        Some(crate::CardModel::SatochipV0_12),
        vec![crate::SatochipRegistration {
            model: crate::CardModel::SatochipV0_12,
            identity_public_key: foreign_authentikey().to_vec(),
        }],
    )
    .expect("probe unregistered 0.12");
    assert_eq!(
        unreg_012.status(),
        crate::SatochipIdentityStatus::UnregisteredV0_12
    );
    assert_eq!(unreg_012.identity_public_key(), Some(key));
    assert!(!state_unreg_012.sent_pin());
    assert!(unreg_012.confirm().is_err());
    assert!(unreg_012.can_confirm_unknown_risk());
    unreg_012
        .confirm_unknown_risk()
        .expect("confirm unknown 0.12");
    assert!(unreg_012.is_confirmed());

    // 3. Unregistered 0.16 extracts Authentikey without PIN and requires unknown-risk confirmation
    let (state_016, ch_016) = recording_card(PresentedCard::V0_16);
    let unreg_016 = crate::SatochipIdentityProbe::probe_against_registry(ch_016, None, vec![])
        .expect("probe unregistered 0.16");
    assert_eq!(
        unreg_016.status(),
        crate::SatochipIdentityStatus::UnregisteredV0_16
    );
    assert_eq!(unreg_016.model(), crate::CardModel::SatochipV0_16);
    assert_eq!(
        unreg_016.identity_public_key(),
        Some(PresentedCard::V0_16.authentikey().to_vec())
    );
    assert!(!state_016.sent_pin());
    assert!(unreg_016.confirm().is_err());
    assert!(unreg_016.can_confirm_unknown_risk());
    unreg_016
        .confirm_unknown_risk()
        .expect("confirm unknown 0.16");
    assert!(unreg_016.is_confirmed());

    // 4. verify_other_card reports UnregisteredV0_12 for foreign registry and Registered for match
    let (_, ch_mismatch) = unregistered_recording_card(PresentedCard::V0_12);
    let mismatch = crate::SatochipIdentityProbe::verify_other_card(
        ch_mismatch,
        Some(crate::CardModel::SatochipV0_12),
        vec![crate::SatochipRegistration {
            model: crate::CardModel::SatochipV0_12,
            identity_public_key: foreign_authentikey().to_vec(),
        }],
    )
    .expect("verify unregistered probe");
    assert_eq!(
        mismatch.status(),
        crate::SatochipIdentityStatus::UnregisteredV0_12
    );
    assert!(!mismatch.can_confirm_unknown_risk());
    assert!(mismatch.confirm_unknown_risk().is_err());
}

#[test]
fn open_card_profile_reviews_offline_supports_cancel_authorization_and_locks_profile_mutations() {
    let seed = TestSeedSigner::new();
    let original = wallet_with_card_backend_on_network(
        &seed,
        CardBackend::new(TEST_AUTHENTIKEY),
        Network::Bitcoin,
    );
    let profile = original.confirmed_profile_account().unwrap();
    original.end_session();

    for (model, expected_types) in [
        (
            crate::CardModel::SatochipV0_12,
            crate::card_model_info(crate::CardModel::SatochipV0_12).account_types,
        ),
        (
            crate::CardModel::SatochipV0_16,
            crate::card_model_info(crate::CardModel::SatochipV0_16).account_types,
        ),
        (
            crate::CardModel::Keycard4,
            crate::card_model_info(crate::CardModel::Keycard4).account_types,
        ),
    ] {
        let wallet =
            WalletSession::open_card_profile(profile.clone(), model, TEST_AUTHENTIKEY.to_vec())
                .expect("zero-tap card profile open");
        assert_eq!(wallet.has_card_session_pin(), Ok(false));
        assert_eq!(wallet.snapshot().unwrap().account_types, expected_types);
        assert_eq!(
            wallet.change_account(1),
            Err(crate::SessionError::InvalidState)
        );
        assert_eq!(
            wallet.change_account_type(0, crate::AccountType::P2pkh),
            Err(crate::SessionError::InvalidState)
        );
        let tx = wallet
            .clone()
            .import_transaction(three_input_fixture())
            .expect("offline PSBT review");
        let review = tx.review().expect("review snapshot");
        assert_eq!(tx.status().unwrap().state, crate::SignState::Review);
        assert_eq!(
            tx.confirm(review.transaction_id).unwrap().state,
            crate::SignState::Authorizing
        );
        assert_eq!(
            tx.cancel_authorization(review.transaction_id)
                .unwrap()
                .state,
            crate::SignState::Review
        );
        assert_eq!(
            tx.confirm(review.transaction_id).unwrap().state,
            crate::SignState::Authorizing
        );
        tx.discard_review().unwrap();
        wallet.end_session();
    }
}

#[test]
fn card_session_pin_burns_on_export_and_resumes_only_same_interrupted_transaction() {
    let seed = TestSeedSigner::new();
    let original = wallet_with_card_backend_on_network(
        &seed,
        CardBackend::new(TEST_AUTHENTIKEY),
        Network::Bitcoin,
    );
    let profile = original.confirmed_profile_account().unwrap();
    original.end_session();

    let wallet = WalletSession::open_card_profile(
        profile,
        crate::CardModel::SatochipV0_16,
        TEST_AUTHENTIKEY.to_vec(),
    )
    .expect("open card profile");

    // 1. Interrupt on input 1 -> retains tx-scoped PIN for this transaction only.
    let tx1 = wallet
        .clone()
        .import_transaction(three_input_fixture())
        .expect("tx1");
    let id1 = tx1.review().unwrap().transaction_id;
    tx1.confirm(id1).unwrap();
    let interrupted_signer = Arc::new(TestSeedSigner::new().with_faults(Faults {
        interrupt_at: Some((1, InterruptReason::Disconnected)),
        ..Faults::default()
    }));
    let (ch1, ad1) = probe_adapter();
    let snap1 = tx1
        .run_with_card_using(
            id1,
            false,
            ad1,
            Some(pin_request(b"1234".to_vec())),
            Box::new(IgnoreEvents),
            move |_, channel, _| Ok(CardAuthorization::new(interrupted_signer, channel, || {})),
        )
        .expect("interrupted tx1");
    assert_eq!(snap1.state, crate::SignState::Interrupted);
    assert_eq!(snap1.progress.completed, 1);
    assert!(ch1.closed.load(Ordering::SeqCst));
    assert_eq!(wallet.has_card_session_pin(), Ok(true));
    assert_eq!(
        tx1.cancel_authorization(id1),
        Err(crate::SessionError::InvalidState)
    );

    // Step 3 recheck Timeout during resume keeps tx-scoped PIN, then clean resume finishes and burns PIN.
    let (_, timeout_ad) = probe_adapter();
    let timeout_signer = Arc::new(SecondAccountRead {
        seed: TestSeedSigner::new(),
        reads: std::sync::atomic::AtomicUsize::new(1),
        after_install: Mutex::new(Some(Box::new(|_| Err(SignerError::Timeout)))),
    });
    let snap2 = tx1
        .run_with_card_using(
            id1,
            true,
            timeout_ad,
            None,
            Box::new(IgnoreEvents),
            move |_, channel, _| Ok(CardAuthorization::new(timeout_signer, channel, || {})),
        )
        .expect("timeout during recheck keeps interrupted");
    assert_eq!(snap2.state, crate::SignState::Interrupted);
    assert_eq!(snap2.progress.completed, 1);
    assert_eq!(wallet.has_card_session_pin(), Ok(true));

    let (_, complete_ad) = probe_adapter();
    let honest = Arc::new(TestSeedSigner::new());
    let snap3 = tx1
        .run_with_card_using(
            id1,
            true,
            complete_ad,
            None,
            Box::new(IgnoreEvents),
            move |_, channel, _| Ok(CardAuthorization::new(honest, channel, || {})),
        )
        .expect("final resume completes tx1");
    assert_eq!(snap3.state, crate::SignState::Export);
    assert_eq!(snap3.progress.completed, 3);
    assert!(!tx1.signed_psbt().unwrap().is_empty());
    assert_eq!(wallet.has_card_session_pin(), Ok(false));

    // 2. Even if interrupted on an unverified input and user imports a new tx, old tx PIN is erased.
    let tx2 = wallet
        .clone()
        .import_transaction(three_input_fixture())
        .expect("repeated check or new tx import clears prior pin");
    assert_eq!(wallet.has_card_session_pin(), Ok(false));
    let _ = tx2;
    wallet.end_session();
}

#[test]
fn interrupted_tx_scoped_pin_is_burned_on_wallet_mismatch_and_rejected_by_new_tx() {
    let seed = TestSeedSigner::new();
    let original = wallet_with_card_backend_on_network(
        &seed,
        CardBackend::new(TEST_AUTHENTIKEY),
        Network::Bitcoin,
    );
    let profile = original.confirmed_profile_account().unwrap();
    original.end_session();

    let wallet = WalletSession::open_card_profile(
        profile,
        crate::CardModel::SatochipV0_12,
        TEST_AUTHENTIKEY.to_vec(),
    )
    .expect("open card profile");
    let tx = wallet
        .clone()
        .import_transaction(three_input_fixture())
        .expect("tx");
    let id = tx.review().unwrap().transaction_id;
    tx.confirm(id).unwrap();

    // First tap interrupts on input 1 -> tx-scoped PIN kept.
    let interrupted = Arc::new(TestSeedSigner::new().with_faults(Faults {
        interrupt_at: Some((1, InterruptReason::Disconnected)),
        ..Faults::default()
    }));
    let (_, ad1) = probe_adapter();
    let snap = tx
        .run_with_card_using(
            id,
            false,
            ad1,
            Some(pin_request(b"1234".to_vec())),
            Box::new(IgnoreEvents),
            move |_, channel, _| Ok(CardAuthorization::new(interrupted, channel, || {})),
        )
        .unwrap();
    assert_eq!(snap.state, crate::SignState::Interrupted);
    assert_eq!(wallet.has_card_session_pin(), Ok(true));

    // Resume with wrong-wallet decoy card -> rejects and erases tx-scoped PIN immediately.
    let decoy = Arc::new(DecoyAccountSigner {
        inner: TestSeedSigner::new(),
        decoy: TestSeedSigner::with_passphrase(b"coerced"),
        lie: AccountLie::ChainCode,
    });
    let (ch2, ad2) = probe_adapter();
    assert_eq!(
        tx.run_with_card_using(
            id,
            true,
            ad2,
            None,
            Box::new(IgnoreEvents),
            move |_, channel, _| Ok(CardAuthorization::new(decoy, channel, || {})),
        )
        .err(),
        Some(crate::SessionError::CardWalletMismatch)
    );
    assert!(ch2.closed.load(Ordering::SeqCst));
    assert_eq!(tx.status().unwrap().state, crate::SignState::Rejected);
    assert_eq!(wallet.has_card_session_pin(), Ok(false));
    wallet.end_session();
}

#[test]
fn one_tap_card_signing_stops_before_pin_on_wrong_satochip_card() {
    let seed = TestSeedSigner::new();
    let original = wallet_with_card_backend_on_network(
        &seed,
        CardBackend::new(TEST_AUTHENTIKEY),
        Network::Bitcoin,
    );
    let profile = original.confirmed_profile_account().unwrap();
    original.end_session();

    for (model, presented) in [
        (crate::CardModel::SatochipV0_12, PresentedCard::V0_12),
        (crate::CardModel::SatochipV0_16, PresentedCard::V0_16),
    ] {
        let wallet = WalletSession::open_card_profile(
            profile.clone(),
            model,
            foreign_authentikey().to_vec(),
        )
        .expect("saved profile");
        let tx = wallet
            .clone()
            .import_transaction(three_input_fixture())
            .expect("tx");
        let id = tx.review().unwrap().transaction_id;
        tx.confirm(id).unwrap();

        let (state, adapter) = recording_card(presented);
        let pin = pin_request(b"1234".to_vec());
        assert_eq!(
            tx.sign_with_card(id, adapter, pin.clone(), Box::new(IgnoreEvents)),
            Err(crate::SessionError::InvalidCardIdentity)
        );
        assert!(!state.sent_pin(), "{model:?} must stop before PIN APDU");
        assert!(state.closed.load(Ordering::SeqCst));
        assert!(pin.take().is_err());
        assert_eq!(wallet.has_card_session_pin(), Ok(false));
        assert_eq!(tx.status().unwrap().state, crate::SignState::Authorizing);
        wallet.end_session();
    }
}

#[test]
fn public_sign_with_card_and_resume_with_card_enforce_locked_handshake_and_pin_lifecycle() {
    let seed = TestSeedSigner::new();
    let original = wallet_with_card_backend_on_network(
        &seed,
        CardBackend::new(TEST_AUTHENTIKEY),
        Network::Bitcoin,
    );
    let profile = original.confirmed_profile_account().unwrap();
    original.end_session();

    for card in [PresentedCard::V0_12, PresentedCard::V0_16] {
        // 1. Public `sign_with_card` verifies the locked handshake before sending PIN.
        let wallet = WalletSession::open_card_profile(
            profile.clone(),
            card.model(),
            card.authentikey().to_vec(),
        )
        .expect("saved profile");
        let tx = wallet
            .clone()
            .import_transaction(three_input_fixture())
            .expect("tx");
        let id = tx.review().unwrap().transaction_id;
        tx.confirm(id).unwrap();

        let (sign_state, sign_adapter) = recording_card(card);
        let pin = pin_request(b"1234".to_vec());
        assert_eq!(
            tx.sign_with_card(id, sign_adapter, pin.clone(), Box::new(IgnoreEvents)),
            Err(crate::SessionError::CardChannelFailed)
        );
        let sign_commands = sign_state.commands();
        assert_eq!(sign_commands.len(), card.select_commands() + 2);
        assert_eq!(
            sign_commands.last().map(|apdu| apdu[1]),
            Some(INS_PROCESS_SECURE_CHANNEL)
        );
        assert!(sign_state.closed.load(Ordering::SeqCst));
        assert!(pin.take().is_err());
        assert_eq!(wallet.has_card_session_pin(), Ok(false));
        assert_eq!(tx.status().unwrap().state, crate::SignState::Authorizing);

        // 2. Public `resume_with_card` uses retained tx-scoped PIN after an interrupted tap,
        // keeps it across transport failures, and burns it immediately on card verdicts.
        let interrupted = Arc::new(TestSeedSigner::new().with_faults(Faults {
            interrupt_at: Some((1, InterruptReason::Disconnected)),
            ..Faults::default()
        }));
        let (_, ad1) = probe_adapter();
        let snap1 = tx
            .run_with_card_using(
                id,
                false,
                ad1,
                Some(pin_request(b"1234".to_vec())),
                Box::new(IgnoreEvents),
                move |_, channel, _| Ok(CardAuthorization::new(interrupted, channel, || {})),
            )
            .unwrap();
        assert_eq!(snap1.state, crate::SignState::Interrupted);
        assert_eq!(snap1.progress.completed, 1);
        assert_eq!(wallet.has_card_session_pin(), Ok(true));

        let (resume_state, resume_adapter) = recording_card(card);
        assert_eq!(
            tx.resume_with_card(id, resume_adapter, None, Box::new(IgnoreEvents)),
            Err(crate::SessionError::CardChannelFailed)
        );
        let resume_commands = resume_state.commands();
        assert_eq!(resume_commands.len(), card.select_commands() + 2);
        assert_eq!(
            resume_commands.last().map(|apdu| apdu[1]),
            Some(INS_PROCESS_SECURE_CHANNEL)
        );
        assert!(resume_state.closed.load(Ordering::SeqCst));
        assert_eq!(wallet.has_card_session_pin(), Ok(true));
        assert_eq!(tx.status().unwrap().state, crate::SignState::Interrupted);
        assert_eq!(tx.status().unwrap().progress.completed, 1);

        let (wrong_state, wrong_adapter) = recording_card(card.other());
        assert_eq!(
            tx.resume_with_card(id, wrong_adapter, None, Box::new(IgnoreEvents)),
            Err(crate::SessionError::CardVersionMismatch)
        );
        assert!(!wrong_state.sent_pin());
        assert!(wrong_state.closed.load(Ordering::SeqCst));
        assert_eq!(wallet.has_card_session_pin(), Ok(false));
        assert_eq!(tx.status().unwrap().state, crate::SignState::Interrupted);
        assert_eq!(tx.status().unwrap().progress.completed, 1);

        let (empty_state, empty_adapter) = recording_card(card);
        assert_eq!(
            tx.resume_with_card(id, empty_adapter, None, Box::new(IgnoreEvents)),
            Err(crate::SessionError::CardAuthorizationRequired)
        );
        assert!(empty_state.commands().is_empty());
        assert!(empty_state.closed.load(Ordering::SeqCst));

        let (reentered_state, reentered_adapter) = recording_card(card);
        assert_eq!(
            tx.resume_with_card(
                id,
                reentered_adapter,
                Some(pin_request(b"1234".to_vec())),
                Box::new(IgnoreEvents)
            ),
            Err(crate::SessionError::CardChannelFailed)
        );
        assert_eq!(reentered_state.commands().len(), card.select_commands() + 2);
        assert!(reentered_state.sent(INS_PROCESS_SECURE_CHANNEL));
        assert!(reentered_state.closed.load(Ordering::SeqCst));
        wallet.end_session();
    }
}
