use std::collections::BTreeSet;

use miniscript::descriptor::{ShInner, Wildcard, WshInner, checksum::desc_checksum};

use super::*;

const MAX_POLICY_BYTES: usize = 2048;

impl CurrentWallet {
    /// Returns the canonical public policy for review. Does not activate it.
    pub fn preview_multisig(&self, text: &str) -> Result<String, WalletError> {
        Ok(self.parse_multisig(text)?.to_string())
    }

    /// Call only after the user confirms the displayed complete policy.
    pub fn confirm_multisig(&mut self, text: &str) -> Result<(), WalletError> {
        self.descriptor = Some(self.parse_multisig(text)?);
        Ok(())
    }

    fn parse_multisig(&self, text: &str) -> Result<Descriptor<DescriptorPublicKey>, WalletError> {
        let invalid = WalletError::InvalidPolicy;
        if text.len() > MAX_POLICY_BYTES || !text.is_ascii() || !self.account_type.is_multisig() {
            return Err(invalid);
        }
        let mut lines = text.trim().lines();
        let first = checked_body(lines.next().ok_or(WalletError::InvalidPolicy)?)?;
        let combined;
        let body = if let Some(second) = lines.next() {
            let second = checked_body(second)?;
            if lines.next().is_some()
                || first.contains("/<")
                || first.replace("/0/*", "/1/*") != second
            {
                return Err(invalid);
            }
            combined = first.replace("/0/*", "/<0;1>/*");
            &combined
        } else {
            first
        };
        let descriptor =
            Descriptor::<DescriptorPublicKey>::from_str(body).map_err(|_| invalid.clone())?;
        let (kind, threshold, keys) = policy_parts(&descriptor).ok_or_else(|| invalid.clone())?;
        if kind != self.account_type
            || !(2..=5).contains(&keys.len())
            || !(1..=keys.len()).contains(&threshold)
        {
            return Err(invalid);
        }
        let account = account_xpub(&self.account, self.network)?;
        let path: bitcoin::bip32::DerivationPath = self
            .account
            .path
            .children()
            .iter()
            .map(|child| Bip32Child::from(child.to_u32()))
            .collect::<Vec<_>>()
            .into();
        let mut unique = BTreeSet::new();
        let mut local_count = 0;
        for key in keys {
            let DescriptorPublicKey::MultiXPub(key) = key else {
                return Err(invalid);
            };
            let Some((fingerprint, origin)) = &key.origin else {
                return Err(invalid);
            };
            let xpub = key.xkey;
            let branches = key.derivation_paths.paths();
            if origin != &path
                || xpub.network != self.network.kind()
                || xpub.depth != account.depth
                || xpub.child_number != account.child_number
                || key.wildcard != Wildcard::Unhardened
                || !matches!(branches.as_slice(), [receive, change]
                    if receive.as_ref() == [Bip32Child::from(0)] && change.as_ref() == [Bip32Child::from(1)])
                || !unique.insert(xpub.public_key)
            {
                return Err(invalid);
            }
            if xpub.public_key == account.public_key {
                if xpub != account
                    || *fingerprint != Fingerprint::from(self.account.master_fingerprint)
                {
                    return Err(WalletError::LocalAccountMissing);
                }
                local_count += 1;
            }
        }
        if local_count != 1 {
            return Err(WalletError::LocalAccountMissing);
        }
        Ok(descriptor)
    }
}

fn checked_body(line: &str) -> Result<&str, WalletError> {
    let (body, checksum) = line.rsplit_once('#').ok_or(WalletError::InvalidPolicy)?;
    if desc_checksum(body).is_ok_and(|expected| expected == checksum) {
        Ok(body)
    } else {
        Err(WalletError::InvalidPolicy)
    }
}

pub(crate) fn policy_parts<Pk: miniscript::MiniscriptKey>(
    descriptor: &Descriptor<Pk>,
) -> Option<(AccountType, usize, &[Pk])> {
    let (kind, witness) = match descriptor {
        Descriptor::Sh(sh) => match sh.as_inner() {
            ShInner::SortedMulti(multi) => {
                return Some((AccountType::P2shMultisig, multi.k(), multi.pks()));
            }
            ShInner::Wsh(wsh) => (AccountType::P2shP2wsh, wsh),
            _ => return None,
        },
        Descriptor::Wsh(wsh) => (AccountType::P2wsh, wsh),
        _ => return None,
    };
    match witness.as_inner() {
        WshInner::SortedMulti(multi) => Some((kind, multi.k(), multi.pks())),
        _ => None,
    }
}
