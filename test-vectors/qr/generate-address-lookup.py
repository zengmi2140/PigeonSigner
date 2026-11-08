#!/usr/bin/env python3
"""Address lookup goldens (docs/04 section 3 item 6) from pinned external tools, never OMS."""
from __future__ import annotations

import json
import os
import subprocess
import sys
from pathlib import Path
from typing import Any


_SCRIPT_PATH = Path(__file__)
_ROOT = _SCRIPT_PATH.resolve().parents[2]
_CI_PATH = _ROOT / "ci"
if not sys.path or sys.path[0] != str(_CI_PATH):
    sys.path.insert(0, str(_CI_PATH))

from external_fixture_sources import (  # noqa: E402
    SourceError,
    read_sources,
    read_wordlist_source,
    resolve_wordlist,
    verify_bundle,
    verify_wordlist,
)


def _tool_root() -> Path:
    return Path(os.environ.get("OMS_DEV_TOOLS", str(Path.home() / ".local/share/oms-dev")))


def _checkout_root(refs: Path, sources: dict[str, Any]) -> Path:
    relative_path = sources["wordlist"].get("relative_path")
    if not isinstance(relative_path, str) or not relative_path:
        raise SourceError("wordlist source relative_path is missing")
    parts = tuple(relative_path.split("/"))
    try:
        source_index = parts.index("src")
    except ValueError as exc:
        raise SourceError("wordlist source relative_path has no source directory") from exc
    if source_index == 0:
        raise SourceError("wordlist source relative_path has no checkout root")
    return refs.joinpath(*parts[:source_index])


def _verify_checkout_commit(source: Path, expected: str) -> str:
    try:
        actual = subprocess.check_output(
            ["git", "-C", str(source), "rev-parse", "HEAD"],
            text=True,
            stderr=subprocess.PIPE,
        ).strip()
    except (OSError, subprocess.CalledProcessError) as exc:
        raise SourceError(f"cannot read python-mnemonic commit: {source}") from exc
    if actual != expected:
        raise SourceError(
            f"python-mnemonic commit mismatch: expected {expected}, found {actual}"
        )
    return actual


def _load_mnemonic(source: Path) -> Any:
    sys.path.insert(0, str(source / "src"))
    try:
        from mnemonic import Mnemonic
    except ImportError as exc:
        raise SourceError(f"cannot import python-mnemonic from: {source}") from exc
    return Mnemonic


def main() -> int:
    sources = read_sources(_ROOT)
    refs = _tool_root()
    bundle = verify_bundle(refs, sources)
    wordlist_source = read_wordlist_source(_ROOT, sources)
    verify_wordlist(resolve_wordlist(refs, sources), wordlist_source)
    source = _checkout_root(refs, sources)
    commit = wordlist_source["identical_python_mnemonic_commit"]
    _verify_checkout_commit(source, commit)
    Mnemonic = _load_mnemonic(source)

    official = json.loads((_ROOT / "test-vectors/bip/bip39.json").read_text())["positive"]
    phrase = next(c for c in official if c["id"] == "trezor-english-0")["mnemonic"]
    seed = Mnemonic.to_seed(phrase, "").hex()
    # Current wallet: signet, account 0. Lookup range is receive and change index 0..199.
    found = [(c, i) for c in (0, 1) for i in (0, 17, 150, 199)]
    queries = [dict(coin=1, account=0, chain=c, index=i) for c, i in found]
    queries += [
        dict(coin=1, account=0, chain=0, index=200),
        dict(coin=1, account=0, chain=1, index=200),
        dict(coin=1, account=1, chain=0, index=0),
        dict(coin=0, account=0, chain=0, index=0),
    ]
    derived = json.loads(
        subprocess.check_output(
            ["node", str(_SCRIPT_PATH.with_name("address-lookup-oracle.cjs")), str(bundle), sources["tool"]["bundle"]["sha256"]],
            input=json.dumps({"seed": seed, "queries": queries}),
            text=True,
        )
    )
    native = json.loads((_ROOT / "test-vectors/qr/native-accounts.json").read_text())["cases"]
    signet0 = next(c for c in native if c["network"] == "signet" and c["account"] == 0)
    assert derived[0]["address"] == signet0["receive"][0]
    assert derived[4]["address"] == signet0["change"][0]
    chain_name = {0: "receive", 1: "change"}
    positive = [
        {
            "chain": chain_name[q["chain"]],
            "index": q["index"],
            "path": "m/84h/1h/0h/%d/%d" % (q["chain"], q["index"]),
            "scanned": q["address"],
        }
        for q in derived[:8]
    ]
    positive.append(
        dict(
            positive[1],
            scanned="bitcoin:" + positive[1]["scanned"] + "?amount=0.001&label=oms",
        )
    )
    positive.append(dict(positive[5], scanned=positive[5]["scanned"].upper()))
    reasons = [
        "receive index 200 is outside the lookup range",
        "change index 200 is outside the lookup range",
        "address of signet account 1, not the current account",
        "same key path on mainnet, other network",
    ]
    negative = [{"reason": r, "scanned": q["address"]} for r, q in zip(reasons, derived[8:])]
    output = {
        "source": f"Pinned Ian Coleman {sources['tool']['version']} bitcoinjs module, offline library execution; python-mnemonic {commit}",
        "html_sha256": sources["tool"]["bundle"]["sha256"],
        "mnemonic_source": "BIP39 trezor-english-0, empty passphrase; public test fixture only",
        "wallet": {"network": "signet", "account": 0, "fingerprint": "73c5da0a"},
        "range": {"chains": ["receive", "change"], "first": 0, "last": 199},
        "found": positive,
        "not_found": negative,
        "invalid": [
            "not an address",
            "bitcoin:",
            "tb1qinvalidchecksum0000000000000000000000",
        ],
    }
    _SCRIPT_PATH.with_name("address-lookup.json").write_text(
        json.dumps(output, indent=2) + "\n"
    )
    print("PASS: %d found, %d not found; index 0 agrees with native-accounts" % (len(positive), len(negative)))
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except SourceError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
