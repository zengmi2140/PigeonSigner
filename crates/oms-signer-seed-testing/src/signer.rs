//! Test-only software seed signer (moved out of `oms-card-provisioning` so release APKs contain zero software signing).

use std::fmt;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use bip39::Mnemonic;
use bitcoin::NetworkKind;
use bitcoin::bip32::{self, Xpriv};
use bitcoin::hashes::{Hash, sha256};
use bitcoin::secp256k1::{Message, PublicKey, Secp256k1, Signing};
use oms_card_provisioning::SeedError;
use oms_signer_api::{
    AccountInfo, CancellationToken, Capabilities, DerivationPath, ItemFailure, ItemResult,
    ScriptType, SignOutcome, SignProgressListener, Signature, SignatureAlgorithm, Signer,
    SignerError, SigningItem, SigningPlan,
};
use zeroize::{Zeroize, Zeroizing};

pub const BACKEND_ID: &str = "seed";

static AUX_COUNTER: AtomicU64 = AtomicU64::new(1);

pub(crate) struct Seed(Zeroizing<Vec<u8>>);

impl Seed {
    pub(crate) fn from_mnemonic(mnemonic: &Mnemonic, passphrase: &[u8]) -> Result<Self, SeedError> {
        let pass_str = std::str::from_utf8(passphrase).map_err(|_| SeedError::PassphraseNotUtf8)?;
        let mut raw = mnemonic.to_seed(pass_str);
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

pub(crate) fn indices_to_mnemonic(indices: &[u16]) -> Result<Mnemonic, SeedError> {
    if indices.len() != 12 && indices.len() != 24 {
        return Err(SeedError::InvalidWordCount);
    }
    for &idx in indices {
        if idx >= 2048 {
            return Err(SeedError::WordIndexOutOfRange);
        }
    }
    let mut packed = Zeroizing::new([0u8; 33]);
    for (i, &word) in indices.iter().enumerate() {
        for bit in 0..11 {
            let pos = i * 11 + bit;
            packed[pos / 8] |= (((word >> (10 - bit)) & 1) as u8) << (7 - pos % 8);
        }
    }
    let mnemonic = Mnemonic::from_entropy(&packed[..indices.len() * 4 / 3])
        .map_err(|_| SeedError::Internal)?;
    if mnemonic
        .word_indices()
        .eq(indices.iter().map(|&w| usize::from(w)))
    {
        Ok(mnemonic)
    } else {
        Err(SeedError::InvalidChecksum)
    }
}

/// Software seed signer for tests and desktop `oms-cli`.
pub(crate) struct SeedSigner {
    seed: Mutex<Option<Arc<Seed>>>,
}

impl SeedSigner {
    pub(crate) fn from_indices(indices: &[u16], passphrase: &[u8]) -> Result<Self, SeedError> {
        let mnemonic = indices_to_mnemonic(indices)?;
        let seed = Seed::from_mnemonic(&mnemonic, passphrase)?;
        Ok(Self::from_seed(seed))
    }

    pub(crate) fn from_seed(seed: Seed) -> Self {
        Self {
            seed: Mutex::new(Some(Arc::new(seed))),
        }
    }

    pub(crate) fn end_session(&self) {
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

    fn is_active(&self) -> bool {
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
        derive_account(&seed, path)
    }

    fn sign(
        &self,
        plan: &SigningPlan,
        listener: &dyn SignProgressListener,
        cancel: &CancellationToken,
    ) -> Result<SignOutcome, SignerError> {
        let seed = self.current_seed()?;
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
    }
}

fn to_bip32(path: &DerivationPath) -> Vec<bip32::ChildNumber> {
    path.children()
        .iter()
        .map(|child| bip32::ChildNumber::from(child.to_u32()))
        .collect()
}

pub(crate) fn derive_xpriv<C: Signing>(
    secp: &Secp256k1<C>,
    seed: &Seed,
    path: &DerivationPath,
) -> Result<(Xpriv, bip32::Fingerprint), bip32::Error> {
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

fn next_test_aux_rand(sighash: &[u8; 32], bytes: &mut [u8; 32]) -> Result<(), ()> {
    let seq = AUX_COUNTER.fetch_add(1, Ordering::Relaxed).to_le_bytes();
    let mut input = [0u8; 40];
    input[..8].copy_from_slice(&seq);
    input[8..].copy_from_slice(sighash);
    *bytes = sha256::Hash::hash(&input).to_byte_array();
    Ok(())
}

fn sign_item<C: Signing + bitcoin::secp256k1::Verification>(
    secp: &Secp256k1<C>,
    seed: &Seed,
    item: &SigningItem,
) -> Result<Signature, ItemFailure> {
    sign_item_with_aux_rand(secp, seed, item, |buf| {
        next_test_aux_rand(&item.sighash, buf)
    })
}

pub(crate) fn sign_item_with_aux_rand<C: Signing + bitcoin::secp256k1::Verification>(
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
