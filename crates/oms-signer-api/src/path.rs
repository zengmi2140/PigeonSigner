//! BIP32 derivation paths without depending on `bitcoin` types.

use std::fmt;
use std::str::FromStr;

const HARDENED: u32 = 0x8000_0000;
/// BIP32 serializes depth in one byte.
const MAX_DEPTH: usize = 255;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ChildNumber {
    Normal(u32),
    Hardened(u32),
}

impl ChildNumber {
    /// Builds a child number from its BIP32 index, rejecting indices with the hardened bit set.
    pub fn normal(index: u32) -> Result<Self, PathError> {
        if index & HARDENED != 0 {
            return Err(PathError::IndexOutOfRange);
        }
        Ok(Self::Normal(index))
    }

    pub fn hardened(index: u32) -> Result<Self, PathError> {
        if index & HARDENED != 0 {
            return Err(PathError::IndexOutOfRange);
        }
        Ok(Self::Hardened(index))
    }

    /// The 32-bit value used in BIP32 serialization (hardened bit included).
    pub fn to_u32(self) -> u32 {
        match self {
            Self::Normal(index) => index,
            Self::Hardened(index) => index | HARDENED,
        }
    }

    pub fn from_u32(value: u32) -> Self {
        if value & HARDENED != 0 {
            Self::Hardened(value & !HARDENED)
        } else {
            Self::Normal(value)
        }
    }
}

/// A path from the master key, written `m/84h/1h/0h`.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct DerivationPath(Vec<ChildNumber>);

impl DerivationPath {
    pub fn new(children: Vec<ChildNumber>) -> Result<Self, PathError> {
        if children.len() > MAX_DEPTH {
            return Err(PathError::TooDeep);
        }
        for child in &children {
            let index = match child {
                ChildNumber::Normal(index) | ChildNumber::Hardened(index) => *index,
            };
            if index & HARDENED != 0 {
                return Err(PathError::IndexOutOfRange);
            }
        }
        Ok(Self(children))
    }

    pub fn children(&self) -> &[ChildNumber] {
        &self.0
    }

    /// Returns this path extended by `child`.
    pub fn child(&self, child: ChildNumber) -> Result<Self, PathError> {
        let mut children = self.0.clone();
        children.push(child);
        Self::new(children)
    }
}

impl fmt::Display for DerivationPath {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("m")?;
        for child in &self.0 {
            match child {
                ChildNumber::Normal(index) => write!(f, "/{index}")?,
                ChildNumber::Hardened(index) => write!(f, "/{index}h")?,
            }
        }
        Ok(())
    }
}

impl FromStr for DerivationPath {
    type Err = PathError;

    /// Accepts `h` or `'` as the hardened marker; indices are decimal without signs.
    fn from_str(text: &str) -> Result<Self, PathError> {
        let mut parts = text.split('/');
        if parts.next() != Some("m") {
            return Err(PathError::Syntax);
        }
        let mut children = Vec::new();
        for part in parts {
            let (digits, hardened) = match part.strip_suffix(['h', '\'']) {
                Some(digits) => (digits, true),
                None => (part, false),
            };
            if digits.is_empty() || !digits.bytes().all(|b| b.is_ascii_digit()) {
                return Err(PathError::Syntax);
            }
            let index: u32 = digits.parse().map_err(|_| PathError::IndexOutOfRange)?;
            children.push(if hardened {
                ChildNumber::hardened(index)?
            } else {
                ChildNumber::normal(index)?
            });
        }
        Self::new(children)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum PathError {
    #[error("derivation path must look like m/84h/1h/0h")]
    Syntax,
    #[error("child index must be below 2^31")]
    IndexOutOfRange,
    #[error("derivation path deeper than 255 levels")]
    TooDeep,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_and_displays_hardened_paths() {
        let path: DerivationPath = "m/84h/1'/0h/1/7".parse().expect("valid path");
        assert_eq!(path.to_string(), "m/84h/1h/0h/1/7");
        assert_eq!(
            path.children()
                .iter()
                .map(|c| c.to_u32())
                .collect::<Vec<_>>(),
            [0x8000_0054, 0x8000_0001, 0x8000_0000, 1, 7]
        );
        assert_eq!(
            "m".parse::<DerivationPath>().map(|p| p.children().len()),
            Ok(0)
        );
    }

    #[test]
    fn rejects_malformed_paths() {
        for text in [
            "", "84h/0h", "m/", "m//1", "m/+1", "m/1hh", "m/-1", "M/1", "m/1 ",
        ] {
            assert_eq!(
                text.parse::<DerivationPath>(),
                Err(PathError::Syntax),
                "{text}"
            );
        }
        for text in ["m/2147483648", "m/2147483648h", "m/99999999999"] {
            assert_eq!(
                text.parse::<DerivationPath>(),
                Err(PathError::IndexOutOfRange),
                "{text}"
            );
        }
        let deep = format!("m{}", "/0".repeat(256));
        assert_eq!(deep.parse::<DerivationPath>(), Err(PathError::TooDeep));
    }

    #[test]
    fn child_number_round_trips_through_u32() {
        for value in [0, 1, 0x7fff_ffff, 0x8000_0000, 0xffff_ffff] {
            assert_eq!(ChildNumber::from_u32(value).to_u32(), value);
        }
        assert_eq!(
            DerivationPath::new(vec![ChildNumber::Normal(HARDENED)]),
            Err(PathError::IndexOutOfRange)
        );
    }
}
