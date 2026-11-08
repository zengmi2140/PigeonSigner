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

# Resolve the repository helper from this file, not from the caller's cwd.
sys.path.insert(0, str(ROOT / "ci"))
from external_fixture_sources import (  # noqa: E402
    read_sources,
    read_wordlist_source,
    resolve_wordlist,
    verify_bundle,
    verify_wordlist,
)


def main(argv=None):
    args = sys.argv[1:] if argv is None else list(argv)
    tools = Path(os.environ.get("OMS_DEV_TOOLS", Path.home() / ".local/share/oms-dev"))
    sources = read_sources(ROOT)
    bundle = verify_bundle(tools, sources)
    wordlist_source = read_wordlist_source(ROOT, sources)
    wordlist = verify_wordlist(resolve_wordlist(tools, sources), wordlist_source)

    words = wordlist.read_text(encoding="utf-8").splitlines()
    # Public fixture A-014, also declared in oms-signer-seed-testing.
    indices = [75, 1208, 900, 1383, 1207, 1086, 929, 714, 513, 370, 1602, 1788]
    phrase = " ".join(words[index] for index in indices)
    seed = hashlib.pbkdf2_hmac("sha512", phrase.encode(), b"mnemonic", 2048).hex()
    coleman = json.loads(
        subprocess.check_output(
            ["node", str(HERE / "m7-oracle.cjs"), str(bundle), sources["tool"]["bundle"]["sha256"]],
            input=seed,
            text=True,
        )
    )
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
        "coleman_tool_sha256": sources["tool"]["bundle"]["sha256"], "coleman_execution": "Pinned bundled bitcoinjs in Node VM without network APIs; CPython BIP39 PBKDF2",
        "coleman_result": coleman,
        "sparrow_account_evidence": "test-vectors/psbt/signet-integration/sparrow-observer.json",
        "sparrow_child_pubkey_evidence": "test-vectors/psbt/signet-integration/core-results.json decoded Sparrow-exported PSBT input bip32_derivs",
        "note": "Sparrow account was an archived watch-only observation; this is not a new Sparrow mnemonic import or UI run."
    }
    target = Path(args[0]) if args else HERE / "m7-account.json"
    target.write_text(json.dumps(output, indent=2) + "\n")


if __name__ == "__main__":
    main()
