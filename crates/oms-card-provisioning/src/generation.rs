//! Card initialization seed generation and backup verification.

use bip39::Mnemonic;
use bitcoin::bip32::{self, Xpriv, Xpub};
use bitcoin::secp256k1::Secp256k1;
use bitcoin::{Network, NetworkKind};
use oms_signer_api::DerivationPath;
use zeroize::{Zeroize, Zeroizing};

use crate::SeedError;
use crate::entropy;
use crate::secret::{
    CardInitializationMaterial, ExternalEntropy, GeneratedMnemonic, Passphrase, WordIndices,
};
use crate::worker::on_secret_thread;

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum GenerationError {
    #[error("only 12 or 24 words are supported")]
    InvalidWordCount,
    #[error("entropy must contain 16 or 32 bytes")]
    InvalidEntropyLength,
    #[error("operating system randomness unavailable")]
    RandomUnavailable,
    #[error("word position is outside the generated mnemonic")]
    InvalidPosition,
    #[error("word index must be below 2048")]
    InvalidWordIndex,
    #[error("backup reentry is incomplete")]
    BackupIncomplete,
    #[error("backup words must be entered in order")]
    BackupOutOfOrder,
    #[error("backup does not match the generated mnemonic")]
    BackupMismatch,
    #[error("backup has not been verified")]
    BackupNotVerified,
    #[error("passphrase entries differ")]
    PassphraseMismatch,
    #[error("initialization generation session ended")]
    Ended,
    #[error("invalid mnemonic or passphrase: {0}")]
    Seed(#[from] SeedError),
    #[error("account derivation failed")]
    DerivationFailed,
}

/// Public data independently derived before writing a card.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ExpectedInitializationAccount {
    pub network: Network,
    pub path: DerivationPath,
    pub master_fingerprint: [u8; 4],
    /// BIP32 extended public key, including its chain code and network version.
    pub account_xpub: [u8; 78],
    pub child_0_0_public_key: [u8; 33],
}

impl ExpectedInitializationAccount {
    pub fn decode_account_xpub(text: &str, mainnet: bool) -> Result<[u8; 78], GenerationError> {
        let xpub = text
            .parse::<Xpub>()
            .map_err(|_| GenerationError::DerivationFailed)?;
        if (xpub.network == NetworkKind::Main) != mainnet {
            return Err(GenerationError::DerivationFailed);
        }
        Ok(xpub.encode())
    }

    /// Base58 account extended public key (xpub or tpub) for display.
    pub fn account_xpub_text(&self) -> Result<String, GenerationError> {
        Xpub::decode(&self.account_xpub)
            .map(|xpub| xpub.to_string())
            .map_err(|_| GenerationError::DerivationFailed)
    }
}

impl GeneratedMnemonic {
    /// Generate a new 12- or 24-word backup from the operating system CSPRNG.
    pub fn generate(word_count: usize) -> Result<Self, GenerationError> {
        on_secret_thread(|| {
            let entropy = entropy::generate(word_count)?;
            Self::from_entropy(entropy.as_slice())
        })?
    }

    /// Generate a 24-word backup from fresh phone entropy and one card contribution.
    pub fn generate_mixed(card: &ExternalEntropy) -> Result<Self, GenerationError> {
        on_secret_thread(|| {
            let entropy = entropy::generate_mixed(card)?;
            Self::from_entropy(entropy.as_slice())
        })?
    }

    /// Erase the previous generation before attempting to generate another.
    pub fn regenerate(&mut self, word_count: usize) -> Result<(), GenerationError> {
        self.require_active()?;
        self.end();
        *self = Self::generate(word_count)?;
        Ok(())
    }

    /// Erase the previous generation before mixing fresh phone entropy with the card.
    pub fn regenerate_mixed(&mut self, card: &ExternalEntropy) -> Result<(), GenerationError> {
        self.regenerate_mixed_with(|| Self::generate_mixed(card))
    }

    fn regenerate_mixed_with(
        &mut self,
        generate: impl FnOnce() -> Result<Self, GenerationError>,
    ) -> Result<(), GenerationError> {
        self.require_active()?;
        self.end();
        *self = generate()?;
        Ok(())
    }

    fn from_entropy(entropy: &[u8]) -> Result<Self, GenerationError> {
        if !matches!(entropy.len(), 16 | 32) {
            return Err(GenerationError::InvalidEntropyLength);
        }
        let mnemonic =
            Mnemonic::from_entropy(entropy).map_err(|_| GenerationError::InvalidEntropyLength)?;
        let mut words = WordIndices::new();
        for index in mnemonic.word_indices() {
            words.push(index as u16)?;
        }
        Ok(Self {
            words,
            verification: Zeroizing::new([0; 24]),
            entered: 0,
            verified: false,
            ended: false,
        })
    }

    pub fn word_count(&self) -> usize {
        self.words.len()
    }

    /// End the session immediately and erase the generated and reentered words.
    pub fn cancel(&mut self) {
        self.end();
    }

    /// Return one BIP39 word index at a time.
    pub fn word_at(&self, position: usize) -> Result<u16, GenerationError> {
        self.require_active()?;
        self.words
            .as_slice()
            .get(position)
            .copied()
            .ok_or(GenerationError::InvalidPosition)
    }

    pub fn set_verification_word(
        &mut self,
        position: usize,
        index: u16,
    ) -> Result<(), GenerationError> {
        self.require_active()?;
        if position >= self.words.len() {
            return Err(GenerationError::InvalidPosition);
        }
        if index >= 2048 {
            return Err(GenerationError::InvalidWordIndex);
        }
        if self.verified {
            self.clear_verification();
        }
        let earlier = (1u32 << position) - 1;
        if self.entered & earlier != earlier {
            return Err(GenerationError::BackupOutOfOrder);
        }
        self.verification[position] = index;
        self.entered |= 1 << position;
        Ok(())
    }

    /// Discards the current attempt and any approval, retaining the generated mnemonic.
    pub fn reset_verification(&mut self) -> Result<(), GenerationError> {
        self.require_active()?;
        self.clear_verification();
        Ok(())
    }

    /// Compares a complete attempt and clears its answers once the comparison ends.
    pub fn verify_backup(&mut self) -> Result<(), GenerationError> {
        self.require_active()?;
        if self.verified {
            return Ok(());
        }
        if self.entered != (1u32 << self.words.len()) - 1 {
            return Err(GenerationError::BackupIncomplete);
        }
        let matches =
            on_secret_thread(|| self.words.as_slice() == &self.verification[..self.words.len()]);
        self.clear_verification();
        if !matches? {
            return Err(GenerationError::BackupMismatch);
        }
        self.verified = true;
        Ok(())
    }

    /// Consume the verified backup into a card-initialization-only handle.
    pub fn finish(
        &mut self,
        passphrase: Passphrase,
        confirmation: Passphrase,
        network: Network,
        path: &DerivationPath,
    ) -> Result<CardInitializationMaterial, GenerationError> {
        self.require_active()?;
        if !self.verified {
            return Err(GenerationError::BackupNotVerified);
        }
        if !on_secret_thread(|| passphrase.matches(&confirmation))? {
            return Err(GenerationError::PassphraseMismatch);
        }
        let material = on_secret_thread(|| {
            let mnemonic = self.words.to_mnemonic()?;
            material_from_mnemonic(&mnemonic, &passphrase, network, path)
        })??;
        self.end();
        Ok(material)
    }

    fn require_active(&self) -> Result<(), GenerationError> {
        if self.ended {
            Err(GenerationError::Ended)
        } else {
            Ok(())
        }
    }

    fn clear_verification(&mut self) {
        self.verification.zeroize();
        self.entered = 0;
        self.verified = false;
    }

    fn end(&mut self) {
        self.words.clear();
        self.clear_verification();
        self.ended = true;
    }

    #[cfg(test)]
    pub(crate) fn from_entropy_for_test(bytes: &[u8]) -> Result<Self, GenerationError> {
        let bytes = Zeroizing::new(bytes.to_vec());
        on_secret_thread(|| Self::from_entropy(bytes.as_slice()))?
    }

    #[cfg(test)]
    pub(crate) fn generate_for_test(
        word_count: usize,
        fill: impl FnOnce(&mut [u8]) -> Result<(), ()> + Send,
    ) -> Result<Self, GenerationError> {
        on_secret_thread(|| {
            let entropy = entropy::generate_for_test(word_count, fill)?;
            Self::from_entropy(entropy.as_slice())
        })?
    }

    #[cfg(test)]
    pub(crate) fn regenerate_for_test(
        &mut self,
        word_count: usize,
        fill: impl FnOnce(&mut [u8]) -> Result<(), ()> + Send,
    ) -> Result<(), GenerationError> {
        self.require_active()?;
        self.end();
        *self = Self::generate_for_test(word_count, fill)?;
        Ok(())
    }

    #[cfg(test)]
    pub(crate) fn generate_mixed_for_test(
        card: &ExternalEntropy,
        fill: impl FnOnce(&mut [u8]) -> Result<(), ()> + Send,
    ) -> Result<Self, GenerationError> {
        on_secret_thread(|| {
            let entropy = entropy::generate_mixed_for_test(card, fill)?;
            Self::from_entropy(entropy.as_slice())
        })?
    }

    #[cfg(test)]
    pub(crate) fn regenerate_mixed_for_test(
        &mut self,
        card: &ExternalEntropy,
        fill: impl FnOnce(&mut [u8]) -> Result<(), ()> + Send,
    ) -> Result<(), GenerationError> {
        self.regenerate_mixed_with(|| Self::generate_mixed_for_test(card, fill))
    }
}

impl Drop for GeneratedMnemonic {
    fn drop(&mut self) {
        self.end();
        #[cfg(test)]
        {
            assert!(self.words.storage_is_zero());
            assert!(self.verification.iter().all(|word| *word == 0));
        }
    }
}

impl CardInitializationMaterial {
    /// Restore an already-backed-up mnemonic for card initialization.
    pub fn from_backup(
        words: WordIndices,
        passphrase: Passphrase,
        network: Network,
        path: &DerivationPath,
    ) -> Result<Self, GenerationError> {
        on_secret_thread(|| {
            let mnemonic = words.to_mnemonic()?;
            material_from_mnemonic(&mnemonic, &passphrase, network, path)
        })?
    }

    pub fn account(&self) -> &ExpectedInitializationAccount {
        &self.account
    }

    /// Transfer the seed to the Rust FFI card-initialization session.
    ///
    /// This is not part of the platform bindings; the source guard limits product
    /// call sites to `oms-ffi`.
    pub fn into_card_initialization_seed(mut self) -> Box<Zeroizing<[u8; 64]>> {
        std::mem::replace(&mut self._seed, Box::new(Zeroizing::new([0; 64])))
    }

    #[cfg(test)]
    pub(crate) fn seed_for_test(&self) -> &[u8; 64] {
        &self._seed
    }
}

impl Drop for CardInitializationMaterial {
    fn drop(&mut self) {
        self._seed.zeroize();
        #[cfg(test)]
        assert!(self._seed.iter().all(|byte| *byte == 0));
    }
}

fn material_from_mnemonic(
    mnemonic: &Mnemonic,
    passphrase: &Passphrase,
    network: Network,
    path: &DerivationPath,
) -> Result<CardInitializationMaterial, GenerationError> {
    if path.children().len() > 253 {
        return Err(GenerationError::DerivationFailed);
    }
    let seed = Box::new(Zeroizing::new(mnemonic.to_seed(passphrase.as_str()?)));
    let secp = Secp256k1::new();
    let mut master = Xpriv::new_master(NetworkKind::from(network), seed.as_slice())
        .map_err(|_| GenerationError::DerivationFailed)?;
    let fingerprint = master.fingerprint(&secp).to_bytes();
    let children: Vec<bip32::ChildNumber> = path
        .children()
        .iter()
        .map(|child| bip32::ChildNumber::from(child.to_u32()))
        .collect();
    let derived = master.derive_priv(&secp, &children);
    master.private_key.non_secure_erase();
    let mut account_private = derived.map_err(|_| GenerationError::DerivationFailed)?;
    let account = Xpub::from_priv(&secp, &account_private);
    account_private.private_key.non_secure_erase();
    let zero = bip32::ChildNumber::Normal { index: 0 };
    let child = account
        .derive_pub(&secp, &[zero, zero])
        .map_err(|_| GenerationError::DerivationFailed)?;
    Ok(CardInitializationMaterial {
        _seed: seed,
        account: ExpectedInitializationAccount {
            network,
            path: path.clone(),
            master_fingerprint: fingerprint,
            account_xpub: account.encode(),
            child_0_0_public_key: child.public_key.serialize(),
        },
    })
}
