//! Secret buffers owned by this crate (layer 1 of docs/02 section 4).
//!
//! Upstream copies (`Mnemonic` internals, `Xpriv`, `SecretKey`) are layer 2 and
//! are handled where they are created; nothing here claims to clear them.

use std::fmt;

use bip39::Mnemonic;
use zeroize::{Zeroize, Zeroizing};

use crate::SeedError;

const MAX_WORDS: usize = 24;
const WORD_COUNT: u16 = 2048;
const DEFAULT_ENTRY_WORDS: usize = 12;

/// Secret-bearing import state; no word sequence or passphrase is readable by callers.
pub struct SeedImport {
    pub(crate) words: WordIndices,
    pub(crate) signer: Option<crate::SeedSigner>,
    pub(crate) stage: crate::ImportStage,
}

impl fmt::Debug for SeedImport {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

impl Drop for SeedImport {
    fn drop(&mut self) {
        self.close();
    }
}

/// BIP39 word indices entered one at a time or decoded from a SeedQR.
pub struct WordIndices {
    words: Zeroizing<[u16; MAX_WORDS]>,
    len: usize,
    target: usize,
}

impl WordIndices {
    pub fn new() -> Self {
        Self {
            words: Zeroizing::new([0; MAX_WORDS]),
            len: 0,
            target: MAX_WORDS,
        }
    }

    /// Keyboard entry starts at the default word count until the user switches it.
    pub(crate) fn for_entry() -> Self {
        Self {
            target: DEFAULT_ENTRY_WORDS,
            ..Self::new()
        }
    }

    /// Wipes every slot and starts a new entry of exactly `count` words.
    pub fn begin(&mut self, count: usize) -> Result<(), SeedError> {
        if count != 12 && count != 24 {
            return Err(SeedError::InvalidWordCount);
        }
        self.clear();
        self.target = count;
        Ok(())
    }

    /// Changes the target word count while keeping entered words unless shrinking past `12`.
    pub fn resize_target(&mut self, count: usize) -> Result<(), SeedError> {
        if count != 12 && count != 24 {
            return Err(SeedError::InvalidWordCount);
        }
        if count == 12 && self.len > 12 {
            self.clear();
        }
        self.target = count;
        Ok(())
    }

    pub fn push(&mut self, index: u16) -> Result<(), SeedError> {
        if index >= WORD_COUNT {
            return Err(SeedError::WordIndexOutOfRange);
        }
        if self.len == self.target {
            return Err(SeedError::TooManyWords);
        }
        self.words[self.len] = index;
        self.len += 1;
        Ok(())
    }

    /// Overwrites an entered word in place; no copy of the old value is kept.
    pub fn replace(&mut self, position: usize, index: u16) -> Result<(), SeedError> {
        if position >= self.len {
            return Err(SeedError::InvalidPosition);
        }
        if index >= WORD_COUNT {
            return Err(SeedError::WordIndexOutOfRange);
        }
        self.words[position] = index;
        Ok(())
    }

    pub fn get(&self, position: usize) -> Result<u16, SeedError> {
        if position >= self.len {
            return Err(SeedError::InvalidPosition);
        }
        Ok(self.words[position])
    }

    pub fn target(&self) -> usize {
        self.target
    }

    /// Takes over `other`'s words, overwriting all slots so no earlier entry survives.
    pub(crate) fn replace_with(&mut self, other: WordIndices) {
        self.words.copy_from_slice(other.words.as_slice());
        self.len = other.len;
        self.target = other.target;
    }

    /// Removes the last word (keyboard backspace).
    pub fn pop(&mut self) {
        if self.len > 0 {
            self.len -= 1;
            self.words[self.len] = 0;
        }
    }

    pub fn len(&self) -> usize {
        self.len
    }

    pub fn is_empty(&self) -> bool {
        self.len == 0
    }

    pub fn clear(&mut self) {
        self.words.zeroize();
        self.len = 0;
    }

    pub(crate) fn as_slice(&self) -> &[u16] {
        &self.words[..self.len]
    }

    #[cfg(test)]
    pub(crate) fn storage_is_zero(&self) -> bool {
        self.words.iter().all(|word| *word == 0)
    }

    /// Validates word count and checksum; the returned `Mnemonic` zeroizes itself on drop.
    pub(crate) fn to_mnemonic(&self) -> Result<Mnemonic, SeedError> {
        if self.len != 12 && self.len != 24 {
            return Err(SeedError::InvalidWordCount);
        }
        let words = self.as_slice();
        // 11 bits per word, packed big-endian; the last len/3 bits are the checksum.
        let mut packed = Zeroizing::new([0u8; 33]);
        for (i, &word) in words.iter().enumerate() {
            for bit in 0..11 {
                let pos = i * 11 + bit;
                packed[pos / 8] |= (((word >> (10 - bit)) & 1) as u8) << (7 - pos % 8);
            }
        }
        let mnemonic =
            Mnemonic::from_entropy(&packed[..self.len * 4 / 3]).map_err(|_| SeedError::Internal)?;
        // Entropy fixes every bit except the checksum, so any mismatch is a checksum error.
        if mnemonic
            .word_indices()
            .eq(words.iter().map(|&w| usize::from(w)))
        {
            Ok(mnemonic)
        } else {
            Err(SeedError::InvalidChecksum)
        }
    }
}

impl Default for WordIndices {
    fn default() -> Self {
        Self::new()
    }
}

impl fmt::Debug for WordIndices {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

/// The explicit passphrase choice of docs/02 section 4: none, or caller bytes (UTF-8).
pub struct Passphrase(Zeroizing<Vec<u8>>);

impl Passphrase {
    pub fn none() -> Self {
        Self(Zeroizing::new(Vec::new()))
    }

    /// Takes ownership of `bytes`; they are erased when this value drops.
    pub fn from_bytes(bytes: Vec<u8>) -> Self {
        Self(Zeroizing::new(bytes))
    }

    pub(crate) fn as_str(&self) -> Result<&str, SeedError> {
        std::str::from_utf8(&self.0).map_err(|_| SeedError::PassphraseNotUtf8)
    }

    pub(crate) fn matches(&self, other: &Self) -> bool {
        self.0.as_slice() == other.0.as_slice()
    }
}

impl fmt::Debug for Passphrase {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

/// BIP32 seed bytes (64 from BIP39; 16 to 64 in raw BIP32 vectors).
pub(crate) struct Seed(Zeroizing<Vec<u8>>);

impl Seed {
    pub(crate) fn from_mnemonic(
        mnemonic: &Mnemonic,
        passphrase: &Passphrase,
    ) -> Result<Self, SeedError> {
        let mut raw = mnemonic.to_seed(passphrase.as_str()?);
        let seed = Self(Zeroizing::new(raw.to_vec()));
        raw.zeroize();
        Ok(seed)
    }

    #[cfg(test)]
    pub(crate) fn from_slice(bytes: &[u8]) -> Self {
        Self(Zeroizing::new(bytes.to_vec()))
    }

    pub(crate) fn as_bytes(&self) -> &[u8] {
        &self.0
    }
}

impl fmt::Debug for Seed {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

/// Card contribution transferred between Rust backends for one generation session.
pub struct ExternalEntropy(Zeroizing<[u8; 32]>);

impl ExternalEntropy {
    /// Takes ownership of the zeroizing card buffer.
    pub fn new(bytes: Zeroizing<[u8; 32]>) -> Self {
        Self(bytes)
    }

    pub(crate) fn as_slice(&self) -> &[u8] {
        self.0.as_slice()
    }
}

impl fmt::Debug for ExternalEntropy {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

impl Drop for ExternalEntropy {
    fn drop(&mut self) {
        self.0.zeroize();
        #[cfg(test)]
        assert!(self.0.iter().all(|byte| *byte == 0));
    }
}

/// Fresh entropy is always owned by a zeroizing buffer.
pub(crate) enum Entropy {
    Twelve(Zeroizing<[u8; 16]>),
    TwentyFour(Zeroizing<[u8; 32]>),
}

impl Entropy {
    pub(crate) fn as_slice(&self) -> &[u8] {
        match self {
            Self::Twelve(bytes) => bytes.as_slice(),
            Self::TwentyFour(bytes) => bytes.as_slice(),
        }
    }
}

impl fmt::Debug for Entropy {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

impl Drop for Entropy {
    fn drop(&mut self) {
        match self {
            Self::Twelve(bytes) => bytes.zeroize(),
            Self::TwentyFour(bytes) => bytes.zeroize(),
        }
        #[cfg(test)]
        assert!(self.as_slice().iter().all(|byte| *byte == 0));
    }
}

/// Generated words and the independently entered backup, kept only in Rust.
pub struct GeneratedMnemonic {
    pub(crate) words: WordIndices,
    pub(crate) verification: Zeroizing<[u16; MAX_WORDS]>,
    pub(crate) entered: u32,
    pub(crate) verified: bool,
    pub(crate) ended: bool,
}

impl fmt::Debug for GeneratedMnemonic {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

/// Opaque Rust-only material for a card initialization session.
pub struct CardInitializationMaterial {
    pub(crate) _seed: Box<Zeroizing<[u8; 64]>>,
    pub(crate) account: crate::ExpectedInitializationAccount,
}

impl fmt::Debug for CardInitializationMaterial {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

/// Camera luma frames and decoded SeedQR payloads.
pub(crate) struct SecretBytes(Zeroizing<Vec<u8>>);

impl SecretBytes {
    pub(crate) fn new(bytes: Vec<u8>) -> Self {
        Self(Zeroizing::new(bytes))
    }

    pub(crate) fn as_slice(&self) -> &[u8] {
        &self.0
    }
}

impl fmt::Debug for SecretBytes {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::Cell;

    struct WipeProbe<'a>(&'a Cell<bool>);

    impl Zeroize for WipeProbe<'_> {
        fn zeroize(&mut self) {
            self.0.set(true);
        }
    }

    impl Drop for WipeProbe<'_> {
        fn drop(&mut self) {
            assert!(self.0.get(), "inner value dropped before wipe");
        }
    }

    #[test]
    fn import_close_wipes_word_storage_and_is_redacted() {
        let mut entry = SeedImport::new();
        entry.push_word(123).expect("in range");
        assert_eq!(format!("{entry:?}"), "<redacted>");
        entry.close();
        assert!(entry.words.words.iter().all(|&word| word == 0));
        assert!(entry.signer.is_none());
    }

    #[test]
    fn zeroizing_wrapper_wipes_before_drop() {
        // Every secret type here stores its bytes in `Zeroizing`; this pins that wrapper's contract.
        let wiped = Cell::new(false);
        drop(Zeroizing::new(WipeProbe(&wiped)));
        assert!(wiped.get());
    }

    #[test]
    fn debug_is_redacted() {
        let mut words = WordIndices::new();
        words.push(3).expect("in range");
        assert_eq!(format!("{words:?}"), "<redacted>");
        assert_eq!(
            format!("{:?}", Passphrase::from_bytes(b"secret".to_vec())),
            "<redacted>"
        );
        assert_eq!(format!("{:?}", Seed::from_slice(&[7; 64])), "<redacted>");
        assert_eq!(format!("{:?}", SecretBytes::new(vec![9; 16])), "<redacted>");
        assert_eq!(
            format!("{:?}", Entropy::Twelve(Zeroizing::new([7; 16]))),
            "<redacted>"
        );
        assert_eq!(
            format!("{:?}", Entropy::TwentyFour(Zeroizing::new([7; 32]))),
            "<redacted>"
        );
    }

    #[test]
    fn completed_generation_erases_word_and_reentry_buffers() {
        use bitcoin::Network;
        use oms_signer_api::DerivationPath;

        let mut generated = GeneratedMnemonic::from_entropy_for_test(&[0x7f; 16]).expect("entropy");
        for position in 0..generated.word_count() {
            generated
                .set_verification_word(position, generated.word_at(position).expect("word"))
                .expect("entry");
        }
        generated.verify_backup().expect("backup");
        let path = "m/84h/1h/0h".parse::<DerivationPath>().expect("path");
        let material = generated
            .finish(
                Passphrase::none(),
                Passphrase::none(),
                Network::Signet,
                &path,
            )
            .expect("material");
        assert_eq!(format!("{generated:?}"), "<redacted>");
        assert_eq!(format!("{material:?}"), "<redacted>");
        assert!(generated.words.words.iter().all(|word| *word == 0));
        assert!(generated.verification.iter().all(|word| *word == 0));
        assert_eq!(generated.entered, 0);
        assert!(generated.ended);
    }

    #[test]
    fn initialization_secrets_are_redacted_and_wiped_during_drop() {
        use bitcoin::Network;
        use oms_signer_api::DerivationPath;

        let card = ExternalEntropy::new(Zeroizing::new([8; 32]));
        assert!(card.as_slice().iter().any(|byte| *byte != 0));
        assert_eq!(format!("{card:?}"), "<redacted>");
        drop(card);

        for entropy in [
            Entropy::Twelve(Zeroizing::new([7; 16])),
            Entropy::TwentyFour(Zeroizing::new([9; 32])),
        ] {
            assert!(entropy.as_slice().iter().any(|byte| *byte != 0));
            assert_eq!(format!("{entropy:?}"), "<redacted>");
            drop(entropy);
        }
        let mut draft = GeneratedMnemonic::from_entropy_for_test(&[0x7f; 16]).expect("entropy");
        draft
            .set_verification_word(0, draft.word_at(0).expect("word"))
            .expect("entry");
        assert!(draft.words.words.iter().any(|word| *word != 0));
        assert_eq!(format!("{draft:?}"), "<redacted>");
        drop(draft);

        let mut draft = GeneratedMnemonic::from_entropy_for_test(&[0x7f; 16]).expect("entropy");
        for position in 0..draft.word_count() {
            draft
                .set_verification_word(position, draft.word_at(position).expect("word"))
                .expect("entry");
        }
        draft.verify_backup().expect("verified");
        let path = "m/84h/1h/0h".parse::<DerivationPath>().expect("path");
        let material = draft
            .finish(
                Passphrase::none(),
                Passphrase::none(),
                Network::Signet,
                &path,
            )
            .expect("material");
        assert!(material._seed.iter().any(|byte| *byte != 0));
        assert_eq!(format!("{material:?}"), "<redacted>");
        drop(material);
    }

    #[test]
    fn word_indices_clear_and_pop_wipe_storage() {
        let mut words = WordIndices::new();
        for index in [5, 6, 7] {
            words.push(index).expect("in range");
        }
        words.pop();
        assert_eq!(words.as_slice(), [5, 6]);
        assert_eq!(words.words[2], 0, "popped slot not wiped");
        words.clear();
        assert!(words.is_empty());
        assert!(
            words.words.iter().all(|&w| w == 0),
            "cleared words not wiped"
        );
    }

    #[test]
    fn word_indices_reject_out_of_range_and_overflow() {
        let mut words = WordIndices::new();
        assert_eq!(words.push(2048), Err(SeedError::WordIndexOutOfRange));
        for _ in 0..24 {
            words.push(1).expect("in range");
        }
        assert_eq!(words.push(1), Err(SeedError::TooManyWords));
    }

    #[test]
    fn begin_wipes_all_slots_and_limits_entry_to_target() {
        let mut words = WordIndices::new();
        for index in 1..=24 {
            words.push(index).expect("in range");
        }
        assert_eq!(words.begin(18), Err(SeedError::InvalidWordCount));
        assert_eq!(words.len(), 24, "rejected count must not clear");
        words.begin(12).expect("12 words");
        assert!(words.storage_is_zero());
        assert_eq!((words.len(), words.target()), (0, 12));
        for _ in 0..12 {
            words.push(5).expect("in range");
        }
        assert_eq!(words.push(5), Err(SeedError::TooManyWords));
    }

    #[test]
    fn replace_and_get_only_touch_entered_positions() {
        let mut words = WordIndices::new();
        words.begin(12).expect("12 words");
        words.push(7).expect("in range");
        words.push(8).expect("in range");
        assert_eq!(words.replace(2, 1), Err(SeedError::InvalidPosition));
        assert_eq!(words.replace(0, 2048), Err(SeedError::WordIndexOutOfRange));
        assert_eq!(words.get(2), Err(SeedError::InvalidPosition));
        assert_eq!(words.as_slice(), [7, 8]);
        words.replace(0, 9).expect("entered position");
        assert_eq!((words.get(0), words.get(1)), (Ok(9), Ok(8)));
        assert!(words.words[2..].iter().all(|&w| w == 0));
    }

    #[test]
    fn replace_with_overwrites_every_earlier_slot() {
        let mut entered = WordIndices::new();
        for index in 1..=24 {
            entered.push(index).expect("in range");
        }
        let mut scanned = WordIndices::new();
        for index in [3, 4] {
            scanned.push(index).expect("in range");
        }
        entered.replace_with(scanned);
        assert_eq!(entered.as_slice(), [3, 4]);
        assert!(
            entered.words[2..].iter().all(|&w| w == 0),
            "earlier entry survived replacement"
        );
    }

    #[test]
    fn import_checksum_failure_keeps_words_for_edit_and_wipes_on_clear_or_close() {
        let mut entry = SeedImport::new();
        entry.begin_words(12).expect("12 words");
        // First BIP39 vector (indices 0 x11, 3) with the checksum bit of the last word flipped.
        for index in [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3 ^ 1] {
            entry.push_word(index).expect("in range");
        }
        assert!(matches!(
            entry.finish_words(),
            Err(crate::ImportError::Seed(SeedError::InvalidChecksum))
        ));
        assert_eq!(entry.word_count(), 12);
        assert_eq!(entry.word_target(), 12);
        assert_eq!(entry.word_at(11).expect("last slot kept"), 3 ^ 1);
        assert_eq!(entry.stage(), crate::ImportStage::EnteringWords);

        // Fixing only the mistyped slot lets validation pass without re-entering all words.
        entry.replace_word(11, 3).expect("replace mistyped slot");
        entry.finish_words().expect("corrected checksum passes");
        assert_eq!(entry.stage(), crate::ImportStage::AwaitingPassphrase);

        // Explicit clear, target switch, and close still zeroize storage completely.
        let mut cleared = SeedImport::new();
        cleared.begin_words(12).expect("12 words");
        for index in [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3 ^ 1] {
            cleared.push_word(index).expect("in range");
        }
        assert!(matches!(
            cleared.finish_words(),
            Err(crate::ImportError::Seed(SeedError::InvalidChecksum))
        ));
        cleared.clear_words().expect("clear");
        assert_eq!(cleared.word_count(), 0);
        assert!(cleared.words.storage_is_zero());

        for index in [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3 ^ 1] {
            cleared.push_word(index).expect("in range");
        }
        cleared.begin_words(24).expect("switch target wipes");
        assert_eq!(cleared.word_count(), 0);
        assert!(cleared.words.storage_is_zero());

        cleared.push_word(7).expect("word");
        cleared.close();
        assert!(cleared.words.storage_is_zero());
    }
}
