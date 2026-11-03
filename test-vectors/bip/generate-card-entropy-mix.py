#!/usr/bin/env python3
"""Generate public phone+card entropy-mixing vectors (docs/04 section 5.9.5).

Mixed entropy comes from CPython hashlib; words and seed from the pinned
python-mnemonic and CPython PBKDF2; every case is cross-checked with the
hash-pinned offline Ian Coleman bundle (jsbip39 + bitcoinjs). No project code runs.
"""

import hashlib
import json
import os
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
TOOLS = Path(os.environ.get("OMS_DEV_TOOLS", Path.home() / ".local/share/oms-dev"))
REF = TOOLS / "references/python-mnemonic"
COMMIT = "b57a5ad77a981e743f4167ab2f7927a55c1e82a8"
WORDLIST_SHA256 = "2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda"
COLEMAN = TOOLS / "bip39-0.5.6/bip39-standalone.html"
COLEMAN_SHA256 = "129b03505824879b8a4429576e3de6951c8599644c1afcaae80840f79237695a"
ORACLE = HERE.parent / "ian-coleman/card-entropy-oracle.cjs"
LABEL = b"PigeonSigner/bip39-entropy/phone+card/v1"

assert subprocess.check_output(["git", "-C", str(REF), "rev-parse", "HEAD"], text=True).strip() == COMMIT
sys.path.insert(0, str(REF / "src"))
from mnemonic import Mnemonic  # noqa: E402

words = (REF / "src/mnemonic/wordlist/english.txt").read_text().splitlines()
assert hashlib.sha256(("\n".join(words) + "\n").encode()).hexdigest() == WORDLIST_SHA256
assert hashlib.sha256(COLEMAN.read_bytes()).hexdigest() == COLEMAN_SHA256


def sample(kind, index):
    # Public, reproducible stand-ins for random 32-byte inputs.
    return hashlib.sha256(f"PigeonSigner/test-vector/{kind}/{index}".encode()).digest()


inputs = [
    ("all_zero", bytes(32), bytes(32)),
    ("all_ff", b"\xff" * 32, b"\xff" * 32),
    ("increasing", bytes(range(32)), bytes(range(32, 64))),
    ("increasing_swapped", bytes(range(32, 64)), bytes(range(32))),
] + [(f"sample_{i}", sample("phone", i), sample("card", i)) for i in range(1, 5)] + [
    # Regeneration keeps the card input and draws fresh phone bytes.
    ("fixed_card_fresh_phone_a", sample("phone", 5), sample("card", 1)),
    ("fixed_card_fresh_phone_b", sample("phone", 6), sample("card", 1)),
    # Constant or hostile card input with a fresh phone input.
    ("zero_card_sample_phone", sample("phone", 7), bytes(32)),
    ("repeat_of_sample_1", sample("phone", 1), sample("card", 1)),
]

mixed = [hashlib.sha256(LABEL + phone + card).digest() for _, phone, card in inputs]
coleman = json.loads(subprocess.check_output(
    ["node", str(ORACLE), str(COLEMAN), COLEMAN_SHA256],
    input=json.dumps([entropy.hex() for entropy in mixed]), text=True))
assert len(coleman) == len(inputs)

cases = []
for (case_id, phone, card), entropy, external in zip(inputs, mixed, coleman):
    phrase = Mnemonic("english").to_mnemonic(entropy)
    phrase_words = phrase.split()
    assert len(phrase_words) == 24
    seed = Mnemonic.to_seed(phrase, "").hex()
    assert seed == hashlib.pbkdf2_hmac("sha512", phrase.encode(), b"mnemonic", 2048).hex()
    assert external["words"] == phrase_words, case_id
    assert external["seed_hex"] == seed, case_id
    cases.append({
        "id": case_id,
        "phone_hex": phone.hex(),
        "card_hex": card.hex(),
        "mixed_entropy_hex": entropy.hex(),
        "word_indices": [words.index(word) for word in phrase_words],
        "seed_hex_empty_passphrase": seed,
        "coleman_signet_account": {key: external[key] for key in (
            "master_fingerprint", "account_tpub", "child_0_0_public_key", "child_0_0_address")},
    })

by_id = {case["id"]: case for case in cases}
assert by_id["repeat_of_sample_1"]["mixed_entropy_hex"] == by_id["sample_1"]["mixed_entropy_hex"]
assert by_id["fixed_card_fresh_phone_a"]["mixed_entropy_hex"] != by_id["fixed_card_fresh_phone_b"]["mixed_entropy_hex"]
assert by_id["increasing"]["mixed_entropy_hex"] != by_id["increasing_swapped"]["mixed_entropy_hex"]
assert len({case["mixed_entropy_hex"] for case in cases}) == len(cases) - 1

output = {
    "schema": "oms-card-entropy-mix-v1",
    "scope": "Public test inputs only; never fund these keys. Not evidence of card randomness quality.",
    "contract": "docs/04-接口与规范.md section 5.9.5",
    "algorithm": "entropy32 = SHA-256(domain_label || phone32 || card32); mnemonic = BIP39 English(entropy32), 24 words",
    "domain_label_ascii": LABEL.decode("ascii"),
    "domain_label_hex": LABEL.hex(),
    "input_note": "sample_N inputs are SHA-256 of public labels, standing in for random bytes; they are not secret",
    "oracles": {
        "mix": "CPython hashlib SHA-256",
        "mnemonic_and_seed": "python-mnemonic " + COMMIT + " (wordlist sha256 " + WORDLIST_SHA256 + ") and CPython PBKDF2-HMAC-SHA512",
        "independent_check": "Offline Ian Coleman 0.5.6 bundle sha256 " + COLEMAN_SHA256 + ": jsbip39 entropy to words and seed, bitcoinjs Signet m/84'/1'/0' account, in a Node VM without network APIs",
    },
    "boundaries": {
        "same_inputs_same_result": ["sample_1", "repeat_of_sample_1"],
        "fixed_card_fresh_phone_differs": ["fixed_card_fresh_phone_a", "fixed_card_fresh_phone_b"],
        "input_order_matters": ["increasing", "increasing_swapped"],
    },
    "cases": cases,
}
target = Path(sys.argv[1]) if len(sys.argv) > 1 else HERE / "card-entropy-mix.json"
target.write_text(json.dumps(output, indent=2) + "\n")
