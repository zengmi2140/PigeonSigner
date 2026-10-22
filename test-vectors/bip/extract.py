#!/usr/bin/env python3
"""Extracts official BIP32 / BIP39 / BIP84 test vectors into JSON.

Usage: extract.py <bips-checkout> <python-mnemonic-checkout> [output-dir]

Source files are pinned by SHA-256; the script stops if they differ. Output is
deterministic. Only the standard library is used.
"""

import hashlib
import json
import re
import sys
from pathlib import Path

SOURCES = {
    "bip-0032.mediawiki": "e5e00a8289db2f681052cf24a745320afc225e66b25d1e489a7c884d2fc7f11f",
    "bip-0084.mediawiki": "1900feec6cafca65b8c09906ca0658d2d742b4c9b44cb15678996985b6bfe627",
    "vectors.json": "fa3b937b7cff9c9b8ecd3aa011faeb8d6dd67993174b72326e83f4de8fdb30f8",
}
BIPS_COMMIT = "c0c5aea41e6a334d34db4ca87ae53bbfd7f268d1"
MNEMONIC_COMMIT = "b57a5ad77a981e743f4167ab2f7927a55c1e82a8"
STATUS = "approved by AI under docs/05 section 2.1; see docs/reports/审批记录.md A-008"
SCOPE = "Public official vectors only; never fund these keys"


def read_pinned(path):
    data = path.read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    if digest != SOURCES[path.name]:
        sys.exit(f"{path}: sha256 {digest} does not match the pinned source")
    return data.decode("utf-8")


def chain_to_path(chain):
    path = chain.replace("<sub>H</sub>", "h").replace("<sub>h</sub>", "h")
    if not re.fullmatch(r"m(/\d+h?)*", path):
        sys.exit(f"unexpected BIP32 chain notation: {chain}")
    return path


def bip32(text):
    vectors = []
    for number, body in re.findall(r"===Test vector (\d)===\n(.*?)(?====|\Z)", text, re.S):
        if number == "5":
            continue
        seed = re.search(r"Seed \(hex\): ([0-9a-f]+)", body).group(1)
        chains = re.findall(
            r"\* Chain (\S+)\n\*\* ext pub: (\w+)\n\*\* ext prv: (\w+)", body
        )
        if not chains:
            sys.exit(f"BIP32 vector {number}: no chains found")
        vectors.append(
            {
                "id": f"bip32-vector{number}",
                "seed_hex": seed,
                "chains": [
                    {"path": chain_to_path(c), "xpub": pub, "xprv": prv}
                    for c, pub, prv in chains
                ],
            }
        )
    if [v["id"] for v in vectors] != [f"bip32-vector{n}" for n in range(1, 5)]:
        sys.exit("BIP32 vectors 1-4 not all found")
    return {
        "status": STATUS,
        "source": "https://github.com/bitcoin/bips/blob/master/bip-0032.mediawiki (Test vectors 1-4)",
        "source_commit": BIPS_COMMIT,
        "source_sha256": SOURCES["bip-0032.mediawiki"],
        "scope": SCOPE,
        "not_applicable": "Test vector 5 lists invalid serialized extended keys; the product never parses extended keys from outside (docs/04 section 3.3).",
        "vectors": vectors,
    }


def bip39(raw):
    english = json.loads(raw)["english"]
    positive, negative = [], []
    for i, (entropy, mnemonic, seed, xprv) in enumerate(english):
        words = mnemonic.split(" ")
        case = {
            "id": f"trezor-english-{i}",
            "entropy_hex": entropy,
            "mnemonic": mnemonic,
            "passphrase": "TREZOR",
            "seed_hex": seed,
            "root_xprv": xprv,
        }
        if len(words) in (12, 24):
            positive.append(case)
        else:
            case["expected"] = "reject"
            case["reason"] = "only 12 or 24 words are supported (docs/04 section 3 item 9)"
            negative.append(case)
    return {
        "status": STATUS,
        "source": "https://github.com/trezor/python-mnemonic/blob/master/vectors.json (english), referenced by BIP39 'Test vectors'",
        "source_commit": MNEMONIC_COMMIT,
        "source_sha256": SOURCES["vectors.json"],
        "scope": SCOPE,
        "positive": positive,
        "negative": negative,
    }


def bip84(text):
    block = re.search(r"==Test vectors==\n\n<pre>\n(.*?)</pre>", text, re.S).group(1)

    def field(name, start=0):
        match = re.compile(rf"^\s*{name}\s*=\s*(.+?)\s*$", re.M).search(block, start)
        return match

    mnemonic = field("mnemonic").group(1)
    addresses = []
    for match in re.finditer(r"// Account 0, (\w+ \w+) address = (\S+)", block):
        pubkey = field("pubkey", match.end())
        address = field("address", match.end())
        addresses.append(
            {
                "label": match.group(1),
                "path": match.group(2).replace("'", "h"),
                "pubkey_hex": pubkey.group(1),
                "address": address.group(1),
            }
        )
    if len(addresses) != 3:
        sys.exit("BIP84: expected three addresses")
    return {
        "status": STATUS,
        "source": "https://github.com/bitcoin/bips/blob/master/bip-0084.mediawiki (Test vectors)",
        "source_commit": BIPS_COMMIT,
        "source_sha256": SOURCES["bip-0084.mediawiki"],
        "scope": SCOPE,
        "network": "bitcoin",
        "mnemonic": mnemonic,
        "passphrase": "",
        "root_zpub": field("rootpub").group(1),
        "account_path": "m/84h/0h/0h",
        "account_zpub": field("xpub").group(1),
        "addresses": addresses,
    }


def main():
    if len(sys.argv) not in (3, 4):
        sys.exit(__doc__)
    bips, mnemonic = Path(sys.argv[1]), Path(sys.argv[2])
    out = Path(sys.argv[3]) if len(sys.argv) == 4 else Path(__file__).parent
    files = {
        "bip32.json": bip32(read_pinned(bips / "bip-0032.mediawiki")),
        "bip39.json": bip39(read_pinned(mnemonic / "vectors.json")),
        "bip84.json": bip84(read_pinned(bips / "bip-0084.mediawiki")),
    }
    for name, content in files.items():
        (out / name).write_text(json.dumps(content, indent=2, ensure_ascii=False) + "\n")


if __name__ == "__main__":
    main()
