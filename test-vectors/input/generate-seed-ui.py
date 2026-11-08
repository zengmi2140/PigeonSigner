#!/usr/bin/env python3
"""Regenerate public goldens using pinned external implementations, never OMS."""
import json
import os
import subprocess
import sys
from pathlib import Path

root = Path(__file__).resolve().parents[2]
ci = root / "ci"
sys.path.insert(0, str(ci))
from external_fixture_sources import (  # noqa: E402
    read_sources,
    read_wordlist_source,
    resolve_wordlist,
    verify_bundle,
    verify_wordlist,
)

refs = Path(os.environ.get("OMS_DEV_TOOLS", Path.home() / ".local/share/oms-dev"))
sources = read_sources(root)
bundle = verify_bundle(refs, sources)
wordlist_source = read_wordlist_source(root, sources)
verify_wordlist(resolve_wordlist(refs, sources), wordlist_source)
wordlist_path = root / "app-android/src/main/assets/bip39-english.txt"
verify_wordlist(wordlist_path, wordlist_source)

source = refs / "references/python-mnemonic"
expected_commit = wordlist_source["identical_python_mnemonic_commit"]
actual_commit = subprocess.check_output(
    ["git", "-C", str(source), "rev-parse", "HEAD"], text=True
).strip()
if actual_commit != expected_commit:
    raise RuntimeError(
        f"python-mnemonic commit mismatch: expected {expected_commit}, found {actual_commit}"
    )
sys.path.insert(0, str(source / "src"))
from mnemonic import Mnemonic  # noqa: E402

official = json.loads((root / "test-vectors/bip/bip39.json").read_text())["positive"]
short = next(c for c in official if c["id"] == "trezor-english-0")
long = next(c for c in official if c["id"] == "trezor-english-8")
wordlist = wordlist_path.read_text().splitlines()
cases = []
inputs = []
for name, base, points in [
    ("12-none", short, []),
    ("12-ascii", short, list(map(ord, "TREZOR"))),
    ("24-ascii", long, list(map(ord, "TREZOR"))),
    ("24-none", long, []),
    ("12-composed", short, [233]),
    ("12-decomposed", short, [101, 769]),
    ("12-mixed", short, [97, 65, 55, 33, 32, 0x1F600, 0]),
]:
    phrase = base["mnemonic"]
    password = "".join(map(chr, points))
    seed = Mnemonic.to_seed(phrase, password).hex()
    inputs.append({"seed": seed, "root": base["root_xprv"] if password == "TREZOR" else None})
    cases.append(
        {
            "id": name,
            "word_indices": [wordlist.index(w) for w in phrase.split()],
            "passphrase_codepoints": points,
        }
    )
expected = json.loads(
    subprocess.check_output(
        ["node", str(Path(__file__).with_name("oracle.cjs")), str(bundle), sources["tool"]["bundle"]["sha256"]],
        input=json.dumps(inputs),
        text=True,
    )
)
for case, value in zip(cases, expected):
    case.update(value)
bip84 = json.loads((root / "test-vectors/bip/bip84.json").read_text())
assert cases[0]["address"] == bip84["addresses"][0]["address"]
assert cases[4]["fingerprint"] == cases[5]["fingerprint"] and cases[4]["address"] == cases[5]["address"]
assert cases[0]["fingerprint"] != cases[4]["fingerprint"]
output = {
    "source": sources["tool"]["source"],
    "html_sha256": sources["tool"]["bundle"]["sha256"],
    "mnemonic_commit": wordlist_source["identical_python_mnemonic_commit"],
    "scope": "Public fixtures only. External library execution, not browser UI verification. See A-024.",
    "network": "bitcoin",
    "account_path": "m/84h/0h/0h",
    "receive_index": 0,
    "cases": cases,
}
Path(__file__).with_name("seed-ui.json").write_text(json.dumps(output, indent=2) + "\n")
import struct

data = struct.pack(">I", len(cases))
for case in cases:
    data += struct.pack(">I", len(case["word_indices"])) + b"".join(
        struct.pack(">H", word) for word in case["word_indices"]
    )
    data += struct.pack(">I", len(case["passphrase_codepoints"])) + b"".join(
        struct.pack(">I", codepoint) for codepoint in case["passphrase_codepoints"]
    )
    for key in ("id", "fingerprint", "address"):
        value = case[key].encode("ascii")
        data += struct.pack(">H", len(value)) + value
Path(__file__).with_name("seed-ui.bin").write_bytes(data)
print("PASS: 7 external public fingerprint/address goldens; official BIP39 roots and BIP84 address agree; NFKD equivalent")
