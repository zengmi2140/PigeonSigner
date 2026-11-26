//! One-use entropy transfer and immutable generation modes; secrets stay in Rust.
use crate::initialization::{account_path, material_handle};
use crate::secret::{EntropyState, GenerationMode, GenerationState};
use crate::{AppNetwork, CardEntropyHandle, CardInitError, CardInitGeneration, CardInitMaterial};
use oms_signer_seed::{ExternalEntropy, GeneratedMnemonic, GenerationError, Passphrase};
use std::sync::{
    Arc, Mutex,
    atomic::{AtomicBool, Ordering},
};

#[uniffi::export]
impl CardEntropyHandle {
    /// Discard only unconsumed entropy. A consumer owns its own cleanup.
    pub fn discard(&self) {
        let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if matches!(*state, EntropyState::Available(_)) {
            *state = EntropyState::Discarded;
        }
    }
}

impl CardEntropyHandle {
    pub(crate) fn new(card: ExternalEntropy) -> Arc<Self> {
        Arc::new(Self {
            state: Mutex::new(EntropyState::Available(card)),
        })
    }

    /// Session cancellation also revokes a generator that already consumed the handle.
    pub(crate) fn end_session(&self) {
        let previous = std::mem::replace(
            &mut *self.state.lock().unwrap_or_else(|e| e.into_inner()),
            EntropyState::Ended,
        );
        if let EntropyState::Consumed(generator) = previous
            && let Some(generator) = generator.upgrade()
        {
            generator.cancel();
        }
    }
}

impl GenerationState {
    pub(crate) fn clear(&mut self) {
        self.mnemonic.take();
        self.card.take();
    }
}

impl CardInitGeneration {
    fn empty(mode: GenerationMode, card: Option<ExternalEntropy>) -> Arc<Self> {
        Arc::new(Self {
            generation: Mutex::new(GenerationState {
                mnemonic: None,
                card,
            }),
            mode,
            ended: AtomicBool::new(false),
        })
    }

    fn require_active(&self) -> Result<(), CardInitError> {
        if self.ended.load(Ordering::SeqCst) {
            Err(CardInitError::Ended)
        } else {
            Ok(())
        }
    }

    pub(crate) fn generate_using(
        &self,
        generate: impl FnOnce(Option<&ExternalEntropy>) -> Result<GeneratedMnemonic, GenerationError>,
    ) -> Result<(), CardInitError> {
        let mut state = self
            .generation
            .lock()
            .map_err(|_| CardInitError::Internal)?;
        self.require_active()?;
        state.mnemonic.take();
        let card = state.card.take();
        let result = generate(card.as_ref());
        if self.ended.load(Ordering::SeqCst) {
            state.clear();
            return Err(CardInitError::Ended);
        }
        match result {
            Ok(mnemonic) => {
                state.mnemonic = Some(mnemonic);
                Ok(())
            }
            Err(error) => {
                self.ended.store(true, Ordering::SeqCst);
                state.clear();
                Err(error.into())
            }
        }
    }

    fn with_mnemonic<T>(
        &self,
        f: impl FnOnce(&mut GeneratedMnemonic) -> Result<T, GenerationError>,
    ) -> Result<T, CardInitError> {
        let mut state = self
            .generation
            .lock()
            .map_err(|_| CardInitError::Internal)?;
        self.require_active()?;
        let result = f(state.mnemonic.as_mut().ok_or(CardInitError::Ended)?);
        self.require_active()?;
        result.map_err(Into::into)
    }
}

#[uniffi::export]
impl CardInitGeneration {
    #[uniffi::constructor]
    pub fn new(word_count: u32) -> Result<Arc<Self>, CardInitError> {
        let count = usize::try_from(word_count).map_err(|_| CardInitError::InvalidWordCount)?;
        let generator = Self::empty(GenerationMode::PhoneOnly, None);
        generator.generate_using(|_| GeneratedMnemonic::generate(count))?;
        Ok(generator)
    }

    /// Mixed generation: 24 words from phone randomness and one card challenge.
    ///
    /// `Some` is the Satochip 0.16 and Keycard 4.0 path. `None` keeps the 0.16 phone-only
    /// mode the user explicitly confirmed after a card that could not supply randomness.
    #[uniffi::constructor]
    pub fn new_mixed(entropy: Option<Arc<CardEntropyHandle>>) -> Result<Arc<Self>, CardInitError> {
        let generator = if let Some(entropy) = entropy {
            let mut state = entropy.state.lock().map_err(|_| CardInitError::Internal)?;
            if !matches!(*state, EntropyState::Available(_)) {
                return Err(CardInitError::InvalidState);
            }
            let EntropyState::Available(card) =
                std::mem::replace(&mut *state, EntropyState::Discarded)
            else {
                return Err(CardInitError::Internal);
            };
            let generator = Self::empty(GenerationMode::Mixed, Some(card));
            *state = EntropyState::Consumed(Arc::downgrade(&generator));
            generator
        } else {
            Self::empty(GenerationMode::PhoneOnlyFixed24, None)
        };
        if generator.mode == GenerationMode::Mixed {
            generator.generate_using(|card| match card {
                Some(card) => GeneratedMnemonic::generate_mixed(card),
                None => Err(GenerationError::RandomUnavailable),
            })?;
        } else {
            generator.regenerate_mixed()?;
        }
        Ok(generator)
    }

    pub fn regenerate(&self, word_count: u32) -> Result<(), CardInitError> {
        if self.mode != GenerationMode::PhoneOnly {
            return Err(CardInitError::InvalidState);
        }
        let count = usize::try_from(word_count).map_err(|_| CardInitError::InvalidWordCount)?;
        self.generate_using(|_| GeneratedMnemonic::generate(count))
    }

    /// Draws a fresh 24-word mnemonic in phone-only fallback mode; mixed card entropy is single-use.
    pub fn regenerate_mixed(&self) -> Result<(), CardInitError> {
        self.require_active()?;
        if self.mode != GenerationMode::PhoneOnlyFixed24 {
            return Err(CardInitError::InvalidState);
        }
        self.generate_using(|_| GeneratedMnemonic::generate(24))
    }

    pub fn word_count(&self) -> Result<u32, CardInitError> {
        self.with_mnemonic(|mnemonic| Ok(mnemonic.word_count() as u32))
    }
    pub fn word_at(&self, position: u32) -> Result<u16, CardInitError> {
        let position = usize::try_from(position).map_err(|_| CardInitError::InvalidPosition)?;
        self.with_mnemonic(|mnemonic| mnemonic.word_at(position))
    }
    pub fn set_verification_word(&self, position: u32, index: u16) -> Result<(), CardInitError> {
        let position = usize::try_from(position).map_err(|_| CardInitError::InvalidPosition)?;
        self.with_mnemonic(|mnemonic| mnemonic.set_verification_word(position, index))
    }
    pub fn reset_verification(&self) -> Result<(), CardInitError> {
        self.with_mnemonic(GeneratedMnemonic::reset_verification)
    }
    pub fn verify_backup(&self) -> Result<(), CardInitError> {
        self.with_mnemonic(GeneratedMnemonic::verify_backup)
    }

    pub fn finish_without_passphrase(
        &self,
        network: AppNetwork,
        account: u32,
    ) -> Result<Arc<CardInitMaterial>, CardInitError> {
        self.finish_passphrases(Passphrase::none(), Passphrase::none(), network, account)
    }

    pub fn finish_with_passphrase(
        &self,
        passphrase: Arc<crate::PassphraseInput>,
        passphrase_revision: u64,
        confirmation: Arc<crate::PassphraseInput>,
        confirmation_revision: u64,
        network: AppNetwork,
        account: u32,
    ) -> Result<Arc<CardInitMaterial>, CardInitError> {
        let map_err = |err: crate::SessionError| match err {
            crate::SessionError::InvalidPassphrase => CardInitError::InvalidPassphrase,
            crate::SessionError::InvalidState => CardInitError::InvalidState,
            _ => CardInitError::Internal,
        };
        let mut first = passphrase
            .take_confirmed_zeroizing(passphrase_revision)
            .map_err(map_err)?;
        let mut second = confirmation
            .take_confirmed_zeroizing(confirmation_revision)
            .map_err(map_err)?;
        self.finish_passphrases(
            Passphrase::from_bytes(std::mem::take(&mut *first)),
            Passphrase::from_bytes(std::mem::take(&mut *second)),
            network,
            account,
        )
    }

    pub fn cancel(&self) {
        self.ended.store(true, Ordering::SeqCst);
        self.generation
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clear();
    }
}

impl CardInitGeneration {
    fn finish_passphrases(
        &self,
        passphrase: Passphrase,
        confirmation: Passphrase,
        network: AppNetwork,
        account: u32,
    ) -> Result<Arc<CardInitMaterial>, CardInitError> {
        let path = account_path(network, account)?;
        let core_network: oms_core::Network = network.into();
        self.finish_using(network, account, |mnemonic| {
            mnemonic.finish(passphrase, confirmation, core_network.to_bitcoin(), &path)
        })
    }
    pub(crate) fn finish_using(
        &self,
        network: AppNetwork,
        account: u32,
        finish: impl FnOnce(
            &mut GeneratedMnemonic,
        )
            -> Result<oms_signer_seed::CardInitializationMaterial, GenerationError>,
    ) -> Result<Arc<CardInitMaterial>, CardInitError> {
        let mut state = self
            .generation
            .lock()
            .map_err(|_| CardInitError::Internal)?;
        self.require_active()?;
        let result = finish(state.mnemonic.as_mut().ok_or(CardInitError::Ended)?);
        if self.ended.load(Ordering::SeqCst) {
            state.clear();
            return Err(CardInitError::Ended);
        }
        match result {
            Ok(material) => {
                // Commit material and cancellation compete at one atomic point.
                let committed = self
                    .ended
                    .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
                    .is_ok();
                state.clear();
                if !committed {
                    return Err(CardInitError::Ended);
                }
                material_handle(material, network, account)
            }
            Err(error) => {
                if matches!(
                    error,
                    GenerationError::RandomUnavailable
                        | GenerationError::DerivationFailed
                        | GenerationError::Seed(oms_signer_seed::SeedError::Internal)
                ) {
                    self.ended.store(true, Ordering::SeqCst);
                    state.clear();
                }
                Err(error.into())
            }
        }
    }
}
