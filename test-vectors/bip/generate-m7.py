#!/usr/bin/env python3
"""Generate public M7 BIP39 vectors using the pinned python-mnemonic oracle."""

import hashlib
import json
import os
import subprocess
import sys
import unicodedata
from pathlib import Path

HERE = Path(__file__).resolve().parent
REF = Path(os.environ.get("OMS_DEV_TOOLS", Path.home() / ".local/share/oms-dev")) / "references/python-mnemonic"
COMMIT = "b57a5ad77a981e743f4167ab2f7927a55c1e82a8"
assert subprocess.check_output(["git", "-C", str(REF), "rev-parse", "HEAD"], text=True).strip() == COMMIT
sys.path.insert(0, str(REF / "src"))
from mnemonic import Mnemonic  # noqa: E402

words = (REF / "src/mnemonic/wordlist/english.txt").read_text().splitlines()
assert hashlib.sha256(("\n".join(words) + "\n").encode()).hexdigest() == "2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda"
official = json.loads((HERE / "bip39.json").read_text())["positive"]
cases = []
for vector in official:
    phrase = vector["mnemonic"]
    entropy = vector["entropy_hex"]
    assert Mnemonic("english").to_mnemonic(bytes.fromhex(entropy)) == phrase
    assert Mnemonic.to_seed(phrase, "TREZOR").hex() == vector["seed_hex"]
    cases.append({
        "id": vector["id"], "entropy_hex": entropy,
        "word_indices": [words.index(word) for word in phrase.split()],
        "passphrase": "TREZOR", "seed_hex": vector["seed_hex"],
    })
    if vector["id"] in ("trezor-english-1", "trezor-english-9"):
        for suffix, passphrase in (("composed", "é"), ("decomposed", "e\u0301")):
            salt = "mnemonic" + unicodedata.normalize("NFKD", passphrase)
            independent = hashlib.pbkdf2_hmac("sha512", unicodedata.normalize("NFKD", phrase).encode(), salt.encode(), 2048).hex()
            assert Mnemonic.to_seed(phrase, passphrase).hex() == independent
            cases.append({
                "id": vector["id"] + "-" + suffix, "entropy_hex": entropy,
                "word_indices": [words.index(word) for word in phrase.split()],
                "passphrase": passphrase, "seed_hex": independent,
            })

output = {
    "scope": "Public test inputs only; never fund these keys",
    "source": "https://github.com/trezor/python-mnemonic/tree/" + COMMIT,
    "official_vectors": "bip39.json",
    "wordlist_sha256": "2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda",
    "unicode_oracle": "python-mnemonic cross-checked with CPython NFKD and PBKDF2-HMAC-SHA512",
    "cases": cases,
}
target = Path(sys.argv[1]) if len(sys.argv) > 1 else HERE / "m7-bip39.json"
target.write_text(json.dumps(output, indent=2, ensure_ascii=False) + "\n")
