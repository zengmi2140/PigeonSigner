//! Bounded zero-dependency BCR-2020-010 (`ur:crypto-output`) CBOR parser.

use bitcoin::bip32::{ChainCode, ChildNumber as Bip32Child, Fingerprint, Xpub};
use bitcoin::secp256k1::PublicKey;
use miniscript::descriptor::{Descriptor, DescriptorPublicKey};

use super::{AccountType, Network, WalletError};

const MAX_CBOR_BYTES: usize = 4096;
const MAX_CBOR_ITEMS: usize = 512;
const MAX_CBOR_DEPTH: usize = 12;
const MAX_TEXT_BYTES: usize = 256;

const TAG_CRYPTO_HDKEY: u64 = 303;
const TAG_CRYPTO_KEYPATH: u64 = 304;
const TAG_CRYPTO_COININFO: u64 = 305;
const TAG_SH: u64 = 400;
const TAG_WSH: u64 = 401;
const TAG_SORTED_MULTISIG: u64 = 407;

#[derive(Debug, Clone)]
pub(crate) struct ParsedCryptoOutput {
    kind: AccountType,
    threshold: usize,
    keys: Vec<ParsedHdKey>,
}

#[derive(Debug, Clone)]
struct ParsedHdKey {
    public_key: PublicKey,
    chain_code: ChainCode,
    network_coin: Option<u64>,
    origin_fp: Fingerprint,
    origin_path: Vec<Bip32Child>,
    parent_fp: Option<Fingerprint>,
}

pub(crate) fn validate_shape(bytes: &[u8]) -> Result<(), WalletError> {
    parse(bytes).map(|_| ())
}

pub(crate) fn to_descriptor(
    bytes: &[u8],
    network: Network,
) -> Result<Descriptor<DescriptorPublicKey>, WalletError> {
    let parsed = parse(bytes)?;
    let expected_coin = u64::from(network.coin_type());
    let mut exprs = Vec::with_capacity(parsed.keys.len());
    for key in parsed.keys {
        if key.network_coin.is_some_and(|coin| coin != expected_coin) {
            return Err(WalletError::InvalidPolicy);
        }
        let (&last, _) = key
            .origin_path
            .split_last()
            .ok_or(WalletError::InvalidPolicy)?;
        let depth = u8::try_from(key.origin_path.len()).map_err(|_| WalletError::InvalidPolicy)?;
        let xpub = Xpub {
            network: network.kind(),
            depth,
            parent_fingerprint: key.parent_fp.unwrap_or_default(),
            child_number: last,
            public_key: key.public_key,
            chain_code: key.chain_code,
        };
        let path_str: String = key
            .origin_path
            .iter()
            .map(|c| match c {
                Bip32Child::Hardened { index } => format!("{index}h"),
                Bip32Child::Normal { index } => index.to_string(),
            })
            .collect::<Vec<_>>()
            .join("/");
        exprs.push(format!("[{}/{path_str}]{xpub}/<0;1>/*", key.origin_fp));
    }
    let body = exprs.join(",");
    let text = match parsed.kind {
        AccountType::P2shMultisig => format!("sh(sortedmulti({},{}))", parsed.threshold, body),
        AccountType::P2shP2wsh => format!("sh(wsh(sortedmulti({},{})))", parsed.threshold, body),
        AccountType::P2wsh => format!("wsh(sortedmulti({},{}))", parsed.threshold, body),
        _ => return Err(WalletError::InvalidPolicy),
    };
    text.parse().map_err(|_| WalletError::InvalidPolicy)
}

fn parse(bytes: &[u8]) -> Result<ParsedCryptoOutput, WalletError> {
    if bytes.is_empty() || bytes.len() > MAX_CBOR_BYTES {
        return Err(WalletError::InvalidPolicy);
    }
    let mut reader = CborReader::new(bytes);
    let mut tags = Vec::new();
    while let Some(tag) = reader.peek_tag()? {
        if tags.len() >= 4 {
            return Err(WalletError::InvalidPolicy);
        }
        tags.push(tag);
    }
    let kind = match tags.as_slice() {
        [TAG_SH, TAG_SORTED_MULTISIG] => AccountType::P2shMultisig,
        [TAG_SH, TAG_WSH, TAG_SORTED_MULTISIG] => AccountType::P2shP2wsh,
        [TAG_WSH, TAG_SORTED_MULTISIG] => AccountType::P2wsh,
        _ => return Err(WalletError::InvalidPolicy),
    };
    let mut threshold = None;
    let mut keys = None;
    reader.read_map(|r, key, seen| {
        if !seen.insert(key) {
            return Err(WalletError::InvalidPolicy);
        }
        match key {
            1 => threshold = Some(r.read_uint()?),
            2 => keys = Some(read_hdkeys(r)?),
            _ => return Err(WalletError::InvalidPolicy),
        }
        Ok(())
    })?;
    if !reader.is_empty() {
        return Err(WalletError::InvalidPolicy);
    }
    let threshold = usize::try_from(threshold.ok_or(WalletError::InvalidPolicy)?)
        .map_err(|_| WalletError::InvalidPolicy)?;
    let keys = keys.ok_or(WalletError::InvalidPolicy)?;
    if !(2..=5).contains(&keys.len()) || !(1..=keys.len()).contains(&threshold) {
        return Err(WalletError::InvalidPolicy);
    }
    Ok(ParsedCryptoOutput {
        kind,
        threshold,
        keys,
    })
}

fn read_hdkeys(r: &mut CborReader<'_>) -> Result<Vec<ParsedHdKey>, WalletError> {
    let count = r.read_array_len()?;
    if !(2..=5).contains(&count) {
        return Err(WalletError::InvalidPolicy);
    }
    let mut list = Vec::with_capacity(count);
    for _ in 0..count {
        if r.read_tag()? != TAG_CRYPTO_HDKEY {
            return Err(WalletError::InvalidPolicy);
        }
        list.push(read_hdkey(r)?);
    }
    Ok(list)
}

fn read_hdkey(r: &mut CborReader<'_>) -> Result<ParsedHdKey, WalletError> {
    let mut key_data = None;
    let mut chain_code = None;
    let mut network_coin = None;
    let mut origin = None;
    let mut parent_fp = None;

    r.read_map(|r, key, seen| {
        if !seen.insert(key) {
            return Err(WalletError::InvalidPolicy);
        }
        match key {
            1 | 2 => {
                if r.read_bool()? {
                    return Err(WalletError::InvalidPolicy);
                }
            }
            3 => {
                let slice = r.read_bytes(33)?;
                let pk = PublicKey::from_slice(slice).map_err(|_| WalletError::InvalidPolicy)?;
                key_data = Some(pk);
            }
            4 => {
                let slice: [u8; 32] = r
                    .read_bytes(32)?
                    .try_into()
                    .map_err(|_| WalletError::InvalidPolicy)?;
                chain_code = Some(ChainCode::from(slice));
            }
            5 => network_coin = Some(read_coin_info(r)?),
            6 => origin = Some(read_origin_keypath(r)?),
            7 => check_multipath_children(r)?,
            8 => parent_fp = Some(Fingerprint::from(read_u32_be(r)?)),
            9 | 10 => {
                r.skip_text(MAX_TEXT_BYTES)?;
            }
            _ => return Err(WalletError::InvalidPolicy),
        }
        Ok(())
    })?;

    let (origin_fp, origin_path) = origin.ok_or(WalletError::InvalidPolicy)?;
    Ok(ParsedHdKey {
        public_key: key_data.ok_or(WalletError::InvalidPolicy)?,
        chain_code: chain_code.ok_or(WalletError::InvalidPolicy)?,
        network_coin,
        origin_fp,
        origin_path,
        parent_fp,
    })
}

fn read_coin_info(r: &mut CborReader<'_>) -> Result<u64, WalletError> {
    let _ = r.optional_tag(TAG_CRYPTO_COININFO)?;
    let mut coin_type = 0u64;
    let mut network = 0u64;
    r.read_map(|r, key, seen| {
        if !seen.insert(key) {
            return Err(WalletError::InvalidPolicy);
        }
        match key {
            1 => coin_type = r.read_uint()?,
            2 => network = r.read_uint()?,
            _ => return Err(WalletError::InvalidPolicy),
        }
        Ok(())
    })?;
    if coin_type != 0 || (network != 0 && network != 1) {
        return Err(WalletError::InvalidPolicy);
    }
    Ok(network)
}

fn read_origin_keypath(
    r: &mut CborReader<'_>,
) -> Result<(Fingerprint, Vec<Bip32Child>), WalletError> {
    let _ = r.optional_tag(TAG_CRYPTO_KEYPATH)?;
    let mut path = None;
    let mut source_fp = None;
    let mut depth = None;
    r.read_map(|r, key, seen| {
        if !seen.insert(key) {
            return Err(WalletError::InvalidPolicy);
        }
        match key {
            1 => path = Some(read_origin_components(r)?),
            2 => source_fp = Some(Fingerprint::from(read_u32_be(r)?)),
            3 => depth = Some(r.read_uint()?),
            _ => return Err(WalletError::InvalidPolicy),
        }
        Ok(())
    })?;
    let path = path.ok_or(WalletError::InvalidPolicy)?;
    let source_fp = source_fp.ok_or(WalletError::InvalidPolicy)?;
    if depth.is_some_and(|d| d != path.len() as u64) || path.is_empty() {
        return Err(WalletError::InvalidPolicy);
    }
    Ok((source_fp, path))
}

fn read_origin_components(r: &mut CborReader<'_>) -> Result<Vec<Bip32Child>, WalletError> {
    let count = r.read_array_len()?;
    if count == 0 || count % 2 != 0 || count > 20 {
        return Err(WalletError::InvalidPolicy);
    }
    let mut out = Vec::with_capacity(count / 2);
    for _ in 0..(count / 2) {
        let idx = u32::try_from(r.read_uint()?).map_err(|_| WalletError::InvalidPolicy)?;
        let hardened = r.read_bool()?;
        let child = if hardened {
            Bip32Child::from_hardened_idx(idx)
        } else {
            Bip32Child::from_normal_idx(idx)
        }
        .map_err(|_| WalletError::InvalidPolicy)?;
        out.push(child);
    }
    Ok(out)
}

fn check_multipath_children(r: &mut CborReader<'_>) -> Result<(), WalletError> {
    let _ = r.optional_tag(TAG_CRYPTO_KEYPATH)?;
    let mut components_seen = false;
    let mut depth = None;
    r.read_map(|r, key, seen| {
        if !seen.insert(key) {
            return Err(WalletError::InvalidPolicy);
        }
        match key {
            1 => {
                components_seen = true;
                // Only standard `/<0;1>/*` multipath PairPathComponent + WildcardPathComponent:
                // `[ [0, false, 1, false], [], false ]`.
                if r.read_array_len()? != 3 || r.read_array_len()? != 4 {
                    return Err(WalletError::InvalidPolicy);
                }
                if r.read_uint()? != 0 || r.read_bool()? || r.read_uint()? != 1 || r.read_bool()? {
                    return Err(WalletError::InvalidPolicy);
                }
                if r.read_array_len()? != 0 || r.read_bool()? {
                    return Err(WalletError::InvalidPolicy);
                }
            }
            3 => depth = Some(r.read_uint()?),
            _ => return Err(WalletError::InvalidPolicy),
        }
        Ok(())
    })?;
    if !components_seen || depth.is_some_and(|d| d != 2) {
        return Err(WalletError::InvalidPolicy);
    }
    Ok(())
}

fn read_u32_be(r: &mut CborReader<'_>) -> Result<[u8; 4], WalletError> {
    let raw = u32::try_from(r.read_uint()?).map_err(|_| WalletError::InvalidPolicy)?;
    Ok(raw.to_be_bytes())
}

struct CborReader<'a> {
    bytes: &'a [u8],
    pos: usize,
    items: usize,
    depth: usize,
}

impl<'a> CborReader<'a> {
    fn new(bytes: &'a [u8]) -> Self {
        Self {
            bytes,
            pos: 0,
            items: 0,
            depth: 0,
        }
    }

    fn is_empty(&self) -> bool {
        self.pos == self.bytes.len()
    }

    fn peek_tag(&mut self) -> Result<Option<u64>, WalletError> {
        let Some(&byte) = self.bytes.get(self.pos) else {
            return Err(WalletError::InvalidPolicy);
        };
        if byte >> 5 == 6 {
            Ok(Some(self.read_tag()?))
        } else {
            Ok(None)
        }
    }

    fn optional_tag(&mut self, expected: u64) -> Result<bool, WalletError> {
        let Some(&byte) = self.bytes.get(self.pos) else {
            return Err(WalletError::InvalidPolicy);
        };
        if byte >> 5 == 6 {
            if self.read_tag()? != expected {
                return Err(WalletError::InvalidPolicy);
            }
            Ok(true)
        } else {
            Ok(false)
        }
    }

    fn read_tag(&mut self) -> Result<u64, WalletError> {
        let (major, val) = self.read_head()?;
        if major != 6 {
            return Err(WalletError::InvalidPolicy);
        }
        Ok(val)
    }

    fn read_uint(&mut self) -> Result<u64, WalletError> {
        let (major, val) = self.read_head()?;
        if major != 0 {
            return Err(WalletError::InvalidPolicy);
        }
        Ok(val)
    }

    fn read_bool(&mut self) -> Result<bool, WalletError> {
        self.bump_item()?;
        let byte = *self.bytes.get(self.pos).ok_or(WalletError::InvalidPolicy)?;
        self.pos += 1;
        match byte {
            0xf4 => Ok(false),
            0xf5 => Ok(true),
            _ => Err(WalletError::InvalidPolicy),
        }
    }

    fn read_bytes(&mut self, expected_len: usize) -> Result<&'a [u8], WalletError> {
        let (major, len) = self.read_head()?;
        if major != 2 || len != expected_len as u64 {
            return Err(WalletError::InvalidPolicy);
        }
        let end = self
            .pos
            .checked_add(expected_len)
            .ok_or(WalletError::InvalidPolicy)?;
        let slice = self
            .bytes
            .get(self.pos..end)
            .ok_or(WalletError::InvalidPolicy)?;
        self.pos = end;
        Ok(slice)
    }

    fn skip_text(&mut self, max_len: usize) -> Result<(), WalletError> {
        let (major, len) = self.read_head()?;
        let len = usize::try_from(len).map_err(|_| WalletError::InvalidPolicy)?;
        if major != 3 || len > max_len {
            return Err(WalletError::InvalidPolicy);
        }
        let end = self
            .pos
            .checked_add(len)
            .ok_or(WalletError::InvalidPolicy)?;
        let slice = self
            .bytes
            .get(self.pos..end)
            .ok_or(WalletError::InvalidPolicy)?;
        std::str::from_utf8(slice).map_err(|_| WalletError::InvalidPolicy)?;
        self.pos = end;
        Ok(())
    }

    fn read_array_len(&mut self) -> Result<usize, WalletError> {
        let (major, len) = self.read_head()?;
        if major != 4 {
            return Err(WalletError::InvalidPolicy);
        }
        usize::try_from(len).map_err(|_| WalletError::InvalidPolicy)
    }

    fn read_map<F>(&mut self, mut visit: F) -> Result<(), WalletError>
    where
        F: FnMut(&mut Self, u64, &mut std::collections::BTreeSet<u64>) -> Result<(), WalletError>,
    {
        if self.depth >= MAX_CBOR_DEPTH {
            return Err(WalletError::InvalidPolicy);
        }
        let (major, len) = self.read_head()?;
        let count = usize::try_from(len).map_err(|_| WalletError::InvalidPolicy)?;
        if major != 5 || count > 32 {
            return Err(WalletError::InvalidPolicy);
        }
        self.depth += 1;
        let mut seen = std::collections::BTreeSet::new();
        for _ in 0..count {
            let key = self.read_uint()?;
            visit(self, key, &mut seen)?;
        }
        self.depth -= 1;
        Ok(())
    }

    fn read_head(&mut self) -> Result<(u8, u64), WalletError> {
        self.bump_item()?;
        let head = *self.bytes.get(self.pos).ok_or(WalletError::InvalidPolicy)?;
        self.pos += 1;
        let major = head >> 5;
        let info = head & 31;
        let val = match info {
            0..=23 => u64::from(info),
            24..=27 => {
                let count = 1usize << (info - 24);
                let end = self
                    .pos
                    .checked_add(count)
                    .ok_or(WalletError::InvalidPolicy)?;
                let slice = self
                    .bytes
                    .get(self.pos..end)
                    .ok_or(WalletError::InvalidPolicy)?;
                self.pos = end;
                let value = slice.iter().fold(0u64, |acc, &b| (acc << 8) | u64::from(b));
                if value < [24, 256, 65536, 4294967296][usize::from(info - 24)] {
                    return Err(WalletError::InvalidPolicy);
                }
                value
            }
            _ => return Err(WalletError::InvalidPolicy),
        };
        Ok((major, val))
    }

    fn bump_item(&mut self) -> Result<(), WalletError> {
        self.items += 1;
        if self.items > MAX_CBOR_ITEMS {
            return Err(WalletError::InvalidPolicy);
        }
        Ok(())
    }
}
