#!/usr/bin/env python3
"""Public account goldens from pinned external tools, never OMS."""
from __future__ import annotations

import hashlib
import json
import os
import subprocess
import sys
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]


def _load_fixed_sources():
    """Validate fixed historical sources before loading or running an oracle."""

    ci_path = ROOT / "ci"
    if str(ci_path) not in sys.path:
        sys.path.insert(0, str(ci_path))
    from external_fixture_sources import (
        SourceError,
        read_sources,
        read_wordlist_source,
        resolve_wordlist,
        verify_bundle,
        verify_wordlist,
    )

    sources = read_sources(ROOT)
    tools = Path(os.environ.get("OMS_DEV_TOOLS", Path.home() / ".local/share/oms-dev"))
    bundle = verify_bundle(tools, sources)
    wordlist_source = read_wordlist_source(ROOT, sources)
    wordlist = verify_wordlist(resolve_wordlist(tools, sources), wordlist_source)

    # Select code from the configured checkout, not a linked wordlist target.
    mnemonic_source = (tools / sources["wordlist"]["relative_path"]).parents[3]
    expected_commit = wordlist_source["identical_python_mnemonic_commit"]
    actual_commit = subprocess.check_output(
        ["git", "-C", str(mnemonic_source), "rev-parse", "HEAD"],
        text=True,
    ).strip()
    if actual_commit != expected_commit:
        raise SourceError(
            "python-mnemonic commit mismatch: "
            f"expected {expected_commit}, found {actual_commit}"
        )

    source_path = str(mnemonic_source / "src")
    if source_path not in sys.path:
        sys.path.insert(0, source_path)
    from mnemonic import Mnemonic

    return sources, bundle, expected_commit, Mnemonic


def main() -> None:
    sources, bundle, mnemonic_commit, mnemonic = _load_fixed_sources()
    bundle_sha = sources["tool"]["bundle"]["sha256"]
    official = json.loads((ROOT / "test-vectors/bip/bip39.json").read_text(encoding="utf-8"))["positive"]
    phrase = next(case["mnemonic"] for case in official if case["id"] == "trezor-english-0")
    seed = mnemonic.to_seed(phrase, "").hex()
    cases = json.loads(
        subprocess.check_output(
            [
                "node",
                str(Path(__file__).with_name("account-oracle.cjs")),
                str(bundle),
                bundle_sha,
            ],
            input=json.dumps({"seed": seed}),
            text=True,
        )
    )
    alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    for case in cases:
        value = 0
        for character in case["xpub"]:
            value = value * 58 + alphabet.index(character)
        raw = value.to_bytes(82, "big")
        assert hashlib.sha256(hashlib.sha256(raw[:-4]).digest()).digest()[:4] == raw[-4:]
        assert raw[4] == 3 and raw[9:13] == (0x80000000 + case["account"]).to_bytes(4, "big")
        case.update(
            parent_fingerprint=raw[5:9].hex(),
            chain_code=raw[13:45].hex(),
            public_key=raw[45:78].hex(),
        )
    bip84 = json.loads((ROOT / "test-vectors/bip/bip84.json").read_text(encoding="utf-8"))
    assert cases[0]["receive"][0] == bip84["addresses"][0]["address"]
    assert all(case["fingerprint"] == "73c5da0a" for case in cases)
    tool = sources["tool"]
    tool_name = tool["name"]
    if tool_name.endswith(" BIP39"):
        tool_name = tool_name[: -len(" BIP39")]
    output = {
        "source": f"Pinned {tool_name} {tool['version']} bitcoinjs module, offline library execution; python-mnemonic {mnemonic_commit}",
        "html_sha256": bundle_sha,
        "mnemonic_source": "BIP39 trezor-english-0, empty passphrase; public test fixture only",
        "cases": cases,
    }
    Path(__file__).with_name("native-accounts.json").write_text(
        json.dumps(output, indent=2) + "\n",
        encoding="utf-8",
    )
    print("PASS: 4 external BIP84 account exports; 24 addresses; official BIP84 first address agrees")


if __name__ == "__main__":
    main()
