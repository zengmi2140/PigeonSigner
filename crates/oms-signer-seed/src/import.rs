//! Backend-owned seed entry workflow. Only public status and fingerprint leave it.

use oms_signer_api::{DerivationPath, Signer, SignerError};

use crate::worker::on_secret_thread;
use crate::{
    CardInitializationMaterial, GenerationError, Passphrase, SeedError, SeedImport, SeedQrScan,
    SeedSigner, WordIndices,
};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ImportStage {
    EnteringWords,
    AwaitingPassphrase,
    AwaitingFingerprint,
    Ended,
}

#[derive(Debug, thiserror::Error)]
pub enum ImportError {
    #[error("operation is unavailable at this import step")]
    InvalidState,
    #[error("fingerprint was not confirmed; import ended")]
    FingerprintMismatch,
    #[error("{0}")]
    Seed(#[from] SeedError),
    #[error("{0}")]
    Backend(#[from] SignerError),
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
            signer: None,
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

    /// The luma buffer is taken and zeroized even when the step is wrong.
    pub fn scan_frame(
        &mut self,
        luma: Vec<u8>,
        width: u32,
        height: u32,
    ) -> Result<bool, ImportError> {
        let mut luma = zeroize::Zeroizing::new(luma);
        self.require(ImportStage::EnteringWords)?;
        // Transfer ownership without leaving an extra camera-frame copy.
        match crate::scan_seedqr_luma(std::mem::take(&mut *luma), width, height)? {
            SeedQrScan::NoCode => Ok(false),
            SeedQrScan::Imported(words) => {
                self.words.replace_with(words);
                self.stage = ImportStage::AwaitingPassphrase;
                Ok(true)
            }
        }
    }

    /// Passing an empty buffer is the explicit choice to use no passphrase.
    pub fn choose_passphrase(&mut self, passphrase: Passphrase) -> Result<[u8; 4], ImportError> {
        self.require(ImportStage::AwaitingPassphrase)?;
        let signer = SeedSigner::new(&self.words, passphrase)?;
        let root = DerivationPath::new(Vec::new()).map_err(|_| SeedError::Internal)?;
        let fingerprint = signer.get_account(&root)?.master_fingerprint;
        self.words.clear();
        self.signer = Some(signer);
        self.stage = ImportStage::AwaitingFingerprint;
        Ok(fingerprint)
    }

    /// Derives a temporary signer while retaining the entered words so a profile
    /// mismatch can retry passphrase entry without re-entering all words.
    pub fn build_signer_keeping_words(
        &self,
        passphrase: Passphrase,
    ) -> Result<SeedSigner, ImportError> {
        self.require(ImportStage::AwaitingPassphrase)?;
        Ok(SeedSigner::new(&self.words, passphrase)?)
    }

    /// Consumes the entered backup for card initialization instead of seed signing.
    /// The import ends whether or not derivation succeeds.
    pub fn finish_card_initialization(
        &mut self,
        passphrase: Passphrase,
        network: bitcoin::Network,
        path: &DerivationPath,
    ) -> Result<CardInitializationMaterial, ImportError> {
        self.require(ImportStage::AwaitingPassphrase)?;
        let words = std::mem::take(&mut self.words);
        self.close();
        CardInitializationMaterial::from_backup(words, passphrase, network, path).map_err(|error| {
            match error {
                GenerationError::Seed(error) => ImportError::Seed(error),
                _ => ImportError::Seed(SeedError::Internal),
            }
        })
    }

    pub fn confirm_fingerprint(&mut self, expected: [u8; 4]) -> Result<SeedSigner, ImportError> {
        self.require(ImportStage::AwaitingFingerprint)?;
        let signer = self.signer.take().ok_or(ImportError::InvalidState)?;
        self.stage = ImportStage::Ended;
        let root = DerivationPath::new(Vec::new()).map_err(|_| SeedError::Internal)?;
        if signer.get_account(&root)?.master_fingerprint != expected {
            signer.end_session();
            return Err(ImportError::FingerprintMismatch);
        }
        Ok(signer)
    }

    pub fn close(&mut self) {
        self.words.clear();
        if let Some(signer) = self.signer.take() {
            signer.end_session();
        }
        self.stage = ImportStage::Ended;
    }

    fn require(&self, stage: ImportStage) -> Result<(), ImportError> {
        if self.stage != stage {
            return Err(ImportError::InvalidState);
        }
        Ok(())
    }
}
