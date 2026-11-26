//! Seed-mode signing backend (docs/04 section 3, items 9 to 13).
//!
//! Seed signing stays in this crate; card initialization can transfer an owned
//! zeroizing seed to the Rust FFI initialization session.
#![forbid(unsafe_code)]

mod entropy;
mod generation;
mod import;
mod secret;
mod seedqr;
mod worker;

use std::fmt;
use std::sync::{Arc, Mutex};

use bitcoin::NetworkKind;
use bitcoin::bip32::{self, Xpriv};
use bitcoin::secp256k1::{Message, PublicKey, Secp256k1, Signing};
use oms_signer_api::{
    AccountInfo, CancellationToken, Capabilities, DerivationPath, ItemFailure, ItemResult,
    ScriptType, SignOutcome, SignProgressListener, Signature, SignatureAlgorithm, Signer,
    SignerError, SigningItem, SigningPlan,
};
use zeroize::Zeroizing;

pub use generation::{ExpectedInitializationAccount, GenerationError};
pub use import::{ImportError, ImportStage};
pub use secret::{
    CardInitializationMaterial, ExternalEntropy, GeneratedMnemonic, Passphrase, SeedImport,
    WordIndices,
};
pub use seedqr::{SeedQrScan, scan_seedqr_luma};

use secret::Seed;
use worker::on_secret_thread;

pub const BACKEND_ID: &str = "seed";

/// Why a seed could not be imported. Messages never contain secret material.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum SeedError {
    #[error("only 12 or 24 words are supported")]
    InvalidWordCount,
    #[error("more than 24 words")]
    TooManyWords,
    #[error("word index must be below 2048")]
    WordIndexOutOfRange,
    #[error("no word has been entered at this position")]
    InvalidPosition,
    #[error("BIP39 checksum does not match")]
    InvalidChecksum,
    #[error("passphrase is not valid UTF-8")]
    PassphraseNotUtf8,
    #[error("camera frame size does not match its dimensions")]
    InvalidFrame,
    #[error("more than one QR code in the frame")]
    MultipleCodes,
    #[error("QR code is not a SeedQR")]
    NotASeedQr,
    #[error("QR decoder failed")]
    DecoderFailure,
    #[error("internal seed backend error")]
    Internal,
}

/// A seed held in memory for one session. Ending the session erases it.
pub struct SeedSigner {
    // `Arc` lets a running `sign` keep the seed while `end_session` returns immediately;
    // the last holder's drop erases it.
    seed: Mutex<Option<Arc<Seed>>>,
}

impl SeedSigner {
    /// Validates the words and derives the BIP39 seed (passphrase NFKD-normalized).
    pub fn new(words: &WordIndices, passphrase: Passphrase) -> Result<Self, SeedError> {
        let seed = on_secret_thread(|| {
            let mnemonic = words.to_mnemonic()?;
            Seed::from_mnemonic(&mnemonic, &passphrase)
        })??;
        drop(passphrase);
        Ok(Self::from_seed(seed))
    }

    pub(crate) fn from_seed(seed: Seed) -> Self {
        Self {
            seed: Mutex::new(Some(Arc::new(seed))),
        }
    }

    /// Drops this session's seed. Later calls fail with [`SignerError::SessionEnded`].
    pub fn end_session(&self) {
        // A poisoned lock still owns a seed that must be erased.
        let mut guard = match self.seed.lock() {
            Ok(guard) => guard,
            Err(poisoned) => poisoned.into_inner(),
        };
        *guard = None;
    }

    fn current_seed(&self) -> Result<Arc<Seed>, SignerError> {
        self.seed
            .lock()
            .map_err(|_| SignerError::Internal)?
            .clone()
            .ok_or(SignerError::SessionEnded)
    }

    pub fn is_active(&self) -> bool {
        self.seed.lock().map(|seed| seed.is_some()).unwrap_or(false)
    }
}

impl fmt::Debug for SeedSigner {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("<redacted>")
    }
}

impl Signer for SeedSigner {
    fn capabilities(&self) -> Capabilities {
        Capabilities {
            backend_id: BACKEND_ID,
            algorithms: vec![SignatureAlgorithm::Ecdsa, SignatureAlgorithm::Schnorr],
            script_types: vec![
                ScriptType::P2pkh,
                ScriptType::P2shP2wpkh,
                ScriptType::P2wpkh,
                ScriptType::P2tr,
            ],
        }
    }

    fn get_account(&self, path: &DerivationPath) -> Result<AccountInfo, SignerError> {
        let seed = self.current_seed()?;
        on_secret_thread(|| derive_account(&seed, path)).map_err(|_| SignerError::Internal)?
    }

    fn sign(
        &self,
        plan: &SigningPlan,
        listener: &dyn SignProgressListener,
        cancel: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        let seed = self.current_seed()?;
        on_secret_thread(|| {
            let secp = Secp256k1::new();
            for item in plan.items() {
                if cancel.is_cancelled() {
                    return Ok(SignOutcome::Cancelled);
                }
                if !self.is_active() {
                    return Err(SignerError::SessionEnded);
                }
                let outcome = sign_item(&secp, &seed, item);
                listener.on_item(ItemResult {
                    id: item.id,
                    outcome,
                });
            }
            Ok(SignOutcome::Completed)
        })
        .map_err(|_| SignerError::Internal)?
    }
}

fn to_bip32(path: &DerivationPath) -> Vec<bip32::ChildNumber> {
    path.children()
        .iter()
        .map(|child| bip32::ChildNumber::from(child.to_u32()))
        .collect()
}

/// Derives the extended private key at `path`. Callers must erase the result.
fn derive_xpriv<C: Signing>(
    secp: &Secp256k1<C>,
    seed: &Seed,
    path: &DerivationPath,
) -> Result<(Xpriv, bip32::Fingerprint), bip32::Error> {
    // The network kind only affects serialization, which never happens here.
    let mut master = Xpriv::new_master(NetworkKind::Main, seed.as_bytes())?;
    let fingerprint = master.fingerprint(secp);
    let derived = master.derive_priv(secp, &to_bip32(path));
    master.private_key.non_secure_erase();
    Ok((derived?, fingerprint))
}

fn derive_account(seed: &Seed, path: &DerivationPath) -> Result<AccountInfo, SignerError> {
    let secp = Secp256k1::signing_only();
    let (mut xpriv, master_fingerprint) =
        derive_xpriv(&secp, seed, path).map_err(|_| SignerError::InvalidPath)?;
    let public_key = PublicKey::from_secret_key(&secp, &xpriv.private_key).serialize();
    xpriv.private_key.non_secure_erase();
    Ok(AccountInfo {
        master_fingerprint: master_fingerprint.to_bytes(),
        path: path.clone(),
        parent_fingerprint: xpriv.parent_fingerprint.to_bytes(),
        chain_code: xpriv.chain_code.to_bytes(),
        public_key,
    })
}

fn sign_item<C: Signing + bitcoin::secp256k1::Verification>(
    secp: &Secp256k1<C>,
    seed: &Seed,
    item: &SigningItem,
) -> Result<Signature, ItemFailure> {
    sign_item_with_aux_rand(secp, seed, item, entropy::fill_aux_rand)
}

fn sign_item_with_aux_rand<C: Signing + bitcoin::secp256k1::Verification>(
    secp: &Secp256k1<C>,
    seed: &Seed,
    item: &SigningItem,
    fill_aux: impl FnOnce(&mut [u8; 32]) -> Result<(), ()>,
) -> Result<Signature, ItemFailure> {
    let (mut xpriv, _) = derive_xpriv(secp, seed, &item.path).map_err(|_| ItemFailure::Internal)?;
    let public_key = PublicKey::from_secret_key(secp, &xpriv.private_key);
    if public_key.serialize() != item.expected_public_key {
        xpriv.private_key.non_secure_erase();
        return Err(ItemFailure::PublicKeyMismatch);
    }
    use bitcoin::key::TapTweak;
    let result = match (item.algorithm, item.bip86_output_key) {
        // libsecp256k1 supplies RFC 6979 nonces and low-S normalization.
        (SignatureAlgorithm::Ecdsa, None) => Ok(Signature {
            algorithm: SignatureAlgorithm::Ecdsa,
            bytes: secp
                .sign_ecdsa(&Message::from_digest(item.sighash), &xpriv.private_key)
                .serialize_der()
                .to_vec(),
        }),
        (SignatureAlgorithm::Schnorr, Some(expected)) => {
            let mut pair = bitcoin::secp256k1::Keypair::from_secret_key(secp, &xpriv.private_key);
            let mut tweaked = pair.tap_tweak(secp, None).to_keypair();
            pair.non_secure_erase();
            let result = if tweaked.x_only_public_key().0.serialize() != expected {
                Err(ItemFailure::PublicKeyMismatch)
            } else {
                let mut aux_rand = Zeroizing::new([0u8; 32]);
                if fill_aux(&mut aux_rand).is_err() {
                    Err(ItemFailure::Internal)
                } else {
                    Ok(Signature {
                        algorithm: SignatureAlgorithm::Schnorr,
                        bytes: secp
                            .sign_schnorr_with_aux_rand(
                                &Message::from_digest(item.sighash),
                                &tweaked,
                                &aux_rand,
                            )
                            .as_ref()
                            .to_vec(),
                    })
                }
            };
            tweaked.non_secure_erase();
            result
        }
        _ => Err(ItemFailure::UnsupportedAlgorithm),
    };
    xpriv.private_key.non_secure_erase();
    result
}

#[cfg(test)]
mod tests;

#[cfg(test)]
mod generation_tests;
