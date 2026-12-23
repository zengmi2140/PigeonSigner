//! Backend-owned backup entry workflow for card initialization.

use oms_signer_api::DerivationPath;

use crate::worker::on_secret_thread;
use crate::{
    CardInitializationMaterial, GenerationError, Passphrase, SeedError, SeedImport, WordIndices,
};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ImportStage {
    EnteringWords,
    AwaitingPassphrase,
    Ended,
}

#[derive(Debug, thiserror::Error)]
pub enum ImportError {
    #[error("operation is unavailable at this import step")]
    InvalidState,
    #[error("the two passphrase entries differ")]
    PassphraseMismatch,
    #[error("{0}")]
    Seed(#[from] SeedError),
}

impl Default for SeedImport {
    fn default() -> Self {
        Self::new()
    }
}

impl SeedImport {
    pub fn new() -> Self {
        Self {
            words: WordIndices::for_entry(),
            stage: ImportStage::EnteringWords,
        }
    }

    pub fn stage(&self) -> ImportStage {
        self.stage
    }

    pub fn word_count(&self) -> usize {
        self.words.len()
    }

    pub fn word_target(&self) -> usize {
        self.words.target()
    }

    /// Switching the word count always discards earlier entry.
    pub fn begin_words(&mut self, count: usize) -> Result<(), ImportError> {
        self.require(ImportStage::EnteringWords)?;
        self.words.begin(count)?;
        Ok(())
    }

    /// Switches target word count while preserving entered words up to 12.
    pub fn resize_word_target(&mut self, count: usize) -> Result<(), ImportError> {
        self.require(ImportStage::EnteringWords)?;
        self.words.resize_target(count)?;
        Ok(())
    }

    pub fn push_word(&mut self, index: u16) -> Result<(), ImportError> {
        self.require(ImportStage::EnteringWords)?;
        self.words.push(index)?;
        Ok(())
    }

    pub fn replace_word(&mut self, position: usize, index: u16) -> Result<(), ImportError> {
        self.require(ImportStage::EnteringWords)?;
        self.words.replace(position, index)?;
        Ok(())
    }

    /// One entered index for on-screen display; only scalar reads leave this type.
    pub fn word_at(&self, position: usize) -> Result<u16, ImportError> {
        self.require(ImportStage::EnteringWords)?;
        Ok(self.words.get(position)?)
    }

    pub fn pop_word(&mut self) -> Result<(), ImportError> {
        self.require(ImportStage::EnteringWords)?;
        self.words.pop();
        Ok(())
    }

    pub fn clear_words(&mut self) -> Result<(), ImportError> {
        self.require(ImportStage::EnteringWords)?;
        self.words.clear();
        Ok(())
    }

    pub fn finish_words(&mut self) -> Result<(), ImportError> {
        self.require(ImportStage::EnteringWords)?;
        if self.words.len() != self.words.target() {
            return Err(SeedError::InvalidWordCount.into());
        }
        // Keep entered words on checksum failure so the user can correct a mistyped slot in place;
        // words are still wiped on clear_words, target switch (begin_words), completion, close, or drop.
        on_secret_thread(|| self.words.to_mnemonic().map(drop))??;
        self.stage = ImportStage::AwaitingPassphrase;
        Ok(())
    }

    /// Consumes the entered backup for card initialization instead of seed signing.
    ///
    /// Differing passphrase entries are rejected before the words are consumed, so
    /// both can be typed again. Once they agree, the import ends whether or not
    /// derivation succeeds.
    pub fn finish_card_initialization(
        &mut self,
        passphrase: Passphrase,
        confirmation: Passphrase,
        network: bitcoin::Network,
        path: &DerivationPath,
    ) -> Result<CardInitializationMaterial, ImportError> {
        self.require(ImportStage::AwaitingPassphrase)?;
        if !on_secret_thread(|| passphrase.matches(&confirmation))? {
            return Err(ImportError::PassphraseMismatch);
        }
        let words = std::mem::take(&mut self.words);
        self.close();
        CardInitializationMaterial::from_backup(words, passphrase, network, path).map_err(|error| {
            match error {
                GenerationError::Seed(error) => ImportError::Seed(error),
                _ => ImportError::Seed(SeedError::Internal),
            }
        })
    }

    pub fn close(&mut self) {
        self.words.clear();
        self.stage = ImportStage::Ended;
    }

    fn require(&self, stage: ImportStage) -> Result<(), ImportError> {
        if self.stage != stage {
            return Err(ImportError::InvalidState);
        }
        Ok(())
    }
}
