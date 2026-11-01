//! The only operating-system randomness entry point in the seed backend.

use zeroize::Zeroizing;

use crate::GenerationError;
use crate::secret::Entropy;

pub(crate) fn generate(word_count: usize) -> Result<Entropy, GenerationError> {
    generate_with(word_count, |bytes| getrandom::fill(bytes).map_err(|_| ()))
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
