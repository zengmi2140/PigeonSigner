//! The only operating-system randomness entry point in the seed backend.

use bitcoin::hashes::{Hash, sha256};
use zeroize::Zeroizing;

use crate::GenerationError;
use crate::secret::{Entropy, ExternalEntropy};

const DOMAIN: &[u8] = b"PigeonSigner/bip39-entropy/phone+card/v1";

pub(crate) fn generate(word_count: usize) -> Result<Entropy, GenerationError> {
    generate_with(word_count, |bytes| getrandom::fill(bytes).map_err(|_| ()))
}

pub(crate) fn generate_mixed(card: &ExternalEntropy) -> Result<Entropy, GenerationError> {
    generate_mixed_with(card, |bytes| getrandom::fill(bytes).map_err(|_| ()))
}

pub(crate) fn fill_aux_rand(bytes: &mut [u8; 32]) -> Result<(), ()> {
    getrandom::fill(bytes).map_err(|_| ())
}

fn generate_mixed_with(
    card: &ExternalEntropy,
    fill: impl FnOnce(&mut [u8]) -> Result<(), ()>,
) -> Result<Entropy, GenerationError> {
    let mut input = Zeroizing::new([0u8; DOMAIN.len() + 64]);
    input[..DOMAIN.len()].copy_from_slice(DOMAIN);
    fill(&mut input[DOMAIN.len()..DOMAIN.len() + 32])
        .map_err(|_| GenerationError::RandomUnavailable)?;
    input[DOMAIN.len() + 32..].copy_from_slice(card.as_slice());
    let result = Zeroizing::new(sha256::Hash::hash(input.as_slice()).to_byte_array());
    Ok(Entropy::TwentyFour(result))
}

fn generate_with(
    word_count: usize,
    fill: impl FnOnce(&mut [u8]) -> Result<(), ()>,
) -> Result<Entropy, GenerationError> {
    match word_count {
        12 => {
            let mut bytes = Zeroizing::new([0u8; 16]);
            fill(bytes.as_mut()).map_err(|_| GenerationError::RandomUnavailable)?;
            Ok(Entropy::Twelve(bytes))
        }
        24 => {
            let mut bytes = Zeroizing::new([0u8; 32]);
            fill(bytes.as_mut()).map_err(|_| GenerationError::RandomUnavailable)?;
            Ok(Entropy::TwentyFour(bytes))
        }
        _ => Err(GenerationError::InvalidWordCount),
    }
}

#[cfg(test)]
pub(crate) fn generate_for_test(
    word_count: usize,
    fill: impl FnOnce(&mut [u8]) -> Result<(), ()>,
) -> Result<Entropy, GenerationError> {
    generate_with(word_count, fill)
}

#[cfg(test)]
pub(crate) fn generate_mixed_for_test(
    card: &ExternalEntropy,
    fill: impl FnOnce(&mut [u8]) -> Result<(), ()>,
) -> Result<Entropy, GenerationError> {
    generate_mixed_with(card, fill)
}
