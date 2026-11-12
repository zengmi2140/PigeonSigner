//! Desktop fixture check: stdin contains the public test scalar and expected compressed key.
#![forbid(unsafe_code)]

use std::io::{self, Read};

use secp256k1::{Secp256k1, SecretKey};
use zeroize::Zeroizing;

fn verify(mut input: impl Read) -> bool {
    let mut scalar = Zeroizing::new([0; 32]);
    let mut expected = [0; 33];
    if input.read_exact(&mut *scalar).is_err() || input.read_exact(&mut expected).is_err() {
        return false;
    }
    let Ok(mut key) = SecretKey::from_slice(&*scalar) else {
        return false;
    };
    let actual = key.public_key(&Secp256k1::new()).serialize();
    key.non_secure_erase();
    actual == expected
}

fn main() -> Result<(), &'static str> {
    verify(io::stdin().lock())
        .then_some(())
        .ok_or("invalid test CA input or public key mismatch")
}
