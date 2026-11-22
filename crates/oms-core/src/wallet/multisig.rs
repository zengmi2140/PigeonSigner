use std::collections::BTreeSet;

use miniscript::descriptor::{ShInner, Wildcard, WshInner, checksum::desc_checksum};

use super::*;

pub(crate) const MAX_POLICY_BYTES: usize = 2048;

impl CurrentWallet {
    /// Returns the canonical public policy for review. Does not activate it.
    pub fn preview_multisig(&self, text: &str) -> Result<String, WalletError> {
        Ok(self.parse_multisig(text)?.to_string())
    }

    /// Parses and verifies a BCR-2020-010 `ur:crypto-output` CBOR payload.
    pub fn preview_multisig_ur_output(&self, cbor: &[u8]) -> Result<String, WalletError> {
        if !self.account_type.is_multisig() {
            return Err(WalletError::InvalidPolicy);
        }
        let descriptor = crypto_output::to_descriptor(cbor, self.network)?;
        Ok(self.validate_multisig_descriptor(descriptor)?.to_string())
    }

    /// Call only after the user confirms the displayed complete policy.
    pub fn confirm_multisig(&mut self, text: &str) -> Result<(), WalletError> {
        self.descriptor = Some(self.parse_multisig(text)?);
        Ok(())
    }

    fn parse_multisig(&self, text: &str) -> Result<Descriptor<DescriptorPublicKey>, WalletError> {
        if !self.account_type.is_multisig() {
            return Err(WalletError::InvalidPolicy);
        }
        self.validate_multisig_descriptor(parse_policy(text, self.network)?)
    }

    fn validate_multisig_descriptor(
        &self,
        descriptor: Descriptor<DescriptorPublicKey>,
    ) -> Result<Descriptor<DescriptorPublicKey>, WalletError> {
        let invalid = WalletError::InvalidPolicy;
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

/// Public, untrusted cosigner data. A caller must match a confirmed backend account.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PolicyCosigner {
    pub path: String,
    pub fingerprint: String,
    pub xpub: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ImportedMultisig {
    pub descriptor: String,
    pub threshold: u32,
    pub account_number: u32,
    pub cosigners: Vec<PolicyCosigner>,
    pub first_address: String,
}

pub fn inspect_multisig_any_network(
    text: &str,
    ur_output: &[u8],
) -> Result<(Network, ImportedMultisig), WalletError> {
    for network in [Network::Bitcoin, Network::Signet] {
        if let Ok(policy) = inspect_multisig(network, text, ur_output) {
            return Ok((network, policy));
        }
    }
    Err(WalletError::InvalidPolicy)
}

pub fn inspect_multisig(
    network: Network,
    text: &str,
    ur_output: &[u8],
) -> Result<ImportedMultisig, WalletError> {
    let descriptor = match (text.is_empty(), ur_output.is_empty()) {
        (false, true) => parse_policy(text, network)?,
        (true, false) => crypto_output::to_descriptor(ur_output, network)?,
        _ => return Err(WalletError::InvalidPolicy),
    };
    let Some((AccountType::P2wsh, threshold, keys)) = policy_parts(&descriptor) else {
        return Err(WalletError::InvalidPolicy);
    };
    let cosigners = keys
        .iter()
        .map(|key| {
            let DescriptorPublicKey::MultiXPub(key) = key else {
                return Err(WalletError::InvalidPolicy);
            };
            let (fingerprint, path) = key.origin.as_ref().ok_or(WalletError::InvalidPolicy)?;
            Ok(PolicyCosigner {
                path: format!("m/{path}").replace('\'', "h"),
                fingerprint: fingerprint.to_string().to_ascii_uppercase(),
                xpub: key.xkey.to_string(),
            })
        })
        .collect::<Result<Vec<_>, _>>()?;
    let first = cosigners.first().ok_or(WalletError::InvalidPolicy)?;
    let descriptor = descriptor.to_string();
    // Validate all paths, branches and keys using an asserted origin only for structural inspection.
    let wallet = CurrentWallet::from_public_account(
        network,
        AccountType::P2wsh,
        &first.path,
        &first.fingerprint,
        &first.xpub,
        Some(&descriptor),
    )?;
    Ok(ImportedMultisig {
        descriptor,
        threshold: u32::try_from(threshold).map_err(|_| WalletError::InvalidPolicy)?,
        account_number: wallet.account_number(),
        cosigners,
        first_address: wallet.address(Chain::Receive, 0)?.to_string(),
    })
}

fn parse_policy(
    text: &str,
    network: Network,
) -> Result<Descriptor<DescriptorPublicKey>, WalletError> {
    let invalid = WalletError::InvalidPolicy;
    if text.len() > MAX_POLICY_BYTES || !text.is_ascii() {
        return Err(invalid);
    }
    let normalized = text.replace("\r\n", "\n");
    let trimmed = normalized.trim();
    if trimmed.starts_with("BSMS ") {
        return parse_bsms(trimmed, network);
    }
    let mut lines = trimmed.lines();
    let first = checked_body(lines.next().ok_or(WalletError::InvalidPolicy)?)?;
    let combined;
    let body = if let Some(second) = lines.next() {
        let second = checked_body(second)?;
        if lines.next().is_some() || first.contains("/<") || first.replace("/0/*", "/1/*") != second
        {
            return Err(invalid);
        }
        combined = first.replace("/0/*", "/<0;1>/*");
        &combined
    } else {
        first
    };
    Descriptor::<DescriptorPublicKey>::from_str(body).map_err(|_| invalid)
}

fn parse_bsms(
    text: &str,
    network: Network,
) -> Result<Descriptor<DescriptorPublicKey>, WalletError> {
    let lines: Vec<&str> = text.lines().collect();
    if lines.len() != 4 || lines[0] != "BSMS 1.0" {
        return Err(WalletError::InvalidPolicy);
    }
    let raw_body = if lines[1].contains('#') {
        checked_body(lines[1])?
    } else {
        lines[1]
    };
    let expanded;
    let body = if raw_body.contains("/**") {
        if raw_body.contains("/<") {
            return Err(WalletError::InvalidPolicy);
        }
        expanded = raw_body.replace("/**", "/<0;1>/*");
        &expanded
    } else {
        raw_body
    };
    let restriction = lines[2].trim();
    let allowed_restriction = restriction == "No path restrictions"
        || restriction
            .split(',')
            .map(str::trim)
            .eq(["/0/*", "/1/*"].iter().copied());
    if !allowed_restriction {
        return Err(WalletError::InvalidPolicy);
    }
    let first_address = lines[3].trim();
    Address::from_str(first_address)
        .map_err(|_| WalletError::InvalidPolicy)?
        .require_network(network.to_bitcoin())
        .map_err(|_| WalletError::InvalidPolicy)?;
    let descriptor = Descriptor::<DescriptorPublicKey>::from_str(body)
        .map_err(|_| WalletError::InvalidPolicy)?;
    let derived = descriptor
        .clone()
        .into_single_descriptors()
        .map_err(|_| WalletError::InvalidPolicy)?
        .into_iter()
        .next()
        .ok_or(WalletError::InvalidPolicy)?
        .at_derivation_index(0)
        .map_err(|_| WalletError::InvalidPolicy)?
        .address(network.to_bitcoin())
        .map_err(|_| WalletError::InvalidPolicy)?;
    if derived.to_string() != first_address {
        return Err(WalletError::InvalidPolicy);
    }
    Ok(descriptor)
}

pub(crate) fn validate_ur_crypto_output_shape(bytes: &[u8]) -> Result<(), WalletError> {
    crypto_output::validate_shape(bytes)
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
