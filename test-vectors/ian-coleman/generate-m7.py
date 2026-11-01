#!/usr/bin/env python3
"""Compare pinned offline Coleman bitcoinjs with archived Sparrow public results."""
import hashlib
import json
import os
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
TOOLS = Path(os.environ.get("OMS_DEV_TOOLS", Path.home() / ".local/share/oms-dev"))
HTML = TOOLS / "bip39-0.5.6/bip39-standalone.html"
SHA = "129b03505824879b8a4429576e3de6951c8599644c1afcaae80840f79237695a"
WORDLIST = TOOLS / "references/python-mnemonic/src/mnemonic/wordlist/english.txt"
assert hashlib.sha256(WORDLIST.read_bytes()).hexdigest() == "2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda"
words = WORDLIST.read_text().splitlines()
# Public fixture A-014, also declared in oms-signer-seed-testing.
indices = [75, 1208, 900, 1383, 1207, 1086, 929, 714, 513, 370, 1602, 1788]
phrase = " ".join(words[index] for index in indices)
seed = hashlib.pbkdf2_hmac("sha512", phrase.encode(), b"mnemonic", 2048).hex()
coleman = json.loads(subprocess.check_output(["node", str(HERE / "m7-oracle.cjs"), str(HTML), SHA], input=seed, text=True))
observer = json.loads((ROOT / "test-vectors/psbt/signet-integration/sparrow-observer.json").read_text())
core = json.loads((ROOT / "test-vectors/psbt/signet-integration/core-results.json").read_text())
derivations = core["unsigned"]["inputs"][0]["bip32_derivs"]
assert len(derivations) == 1
assert coleman["master_fingerprint"] == observer["fingerprint"] == derivations[0]["master_fingerprint"]
assert coleman["account_tpub"] == observer["xpub"]
assert coleman["child_0_0_public_key"] == derivations[0]["pubkey"]
assert coleman["child_0_0_address"] == observer["receive"][0]
output = {
    "scope": "Public A-014 fixture; never use for funds",
    "input_word_indices": indices, "passphrase": "", "network": "signet", "account_path": "m/84h/1h/0h",
    "coleman_tool_sha256": SHA, "coleman_execution": "Pinned bundled bitcoinjs in Node VM without network APIs; CPython BIP39 PBKDF2",
    "coleman_result": coleman,
    "sparrow_account_evidence": "test-vectors/psbt/signet-integration/sparrow-observer.json",
    "sparrow_child_pubkey_evidence": "test-vectors/psbt/signet-integration/core-results.json decoded Sparrow-exported PSBT input bip32_derivs",
    "note": "Sparrow account was an archived watch-only observation; this is not a new Sparrow mnemonic import or UI run."
}
target = Path(sys.argv[1]) if len(sys.argv) > 1 else HERE / "m7-account.json"
target.write_text(json.dumps(output, indent=2) + "\n")
