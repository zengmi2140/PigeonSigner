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
from typing import List, Optional

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parents[1]
CI = REPO_ROOT / "ci"
if str(CI) not in sys.path:
    sys.path.insert(0, str(CI))

from external_fixture_sources import (  # noqa: E402
    SourceError,
    read_sources,
    read_wordlist_source,
    resolve_wordlist,
    verify_bundle,
    verify_wordlist,
)

LABEL = b"PigeonSigner/bip39-entropy/phone+card/v1"
ORACLE = HERE.parent / "ian-coleman/card-entropy-oracle.cjs"


def _tool_root() -> Path:
    return Path(os.environ.get("OMS_DEV_TOOLS", Path.home() / ".local/share/oms-dev"))


def _verify_reference_commit(reference_root: Path, expected: str) -> None:
    actual = subprocess.check_output(
        ["git", "-C", str(reference_root), "rev-parse", "HEAD"], text=True
    ).strip()
    if actual != expected:
        raise SourceError(
            "python-mnemonic commit mismatch: "
            f"expected {expected}, found {actual}"
        )


def _sample(kind: str, index: int) -> bytes:
    # Public, reproducible stand-ins for random 32-byte inputs.
    return hashlib.sha256(f"PigeonSigner/test-vector/{kind}/{index}".encode()).digest()


def _inputs() -> list[tuple[str, bytes, bytes]]:
    return [
        ("all_zero", bytes(32), bytes(32)),
        ("all_ff", b"\xff" * 32, b"\xff" * 32),
        ("increasing", bytes(range(32)), bytes(range(32, 64))),
        ("increasing_swapped", bytes(range(32, 64)), bytes(range(32))),
    ] + [(f"sample_{i}", _sample("phone", i), _sample("card", i)) for i in range(1, 5)] + [
        # Regeneration keeps the card input and draws fresh phone bytes.
        ("fixed_card_fresh_phone_a", _sample("phone", 5), _sample("card", 1)),
        ("fixed_card_fresh_phone_b", _sample("phone", 6), _sample("card", 1)),
        # Constant or hostile card input with a fresh phone input.
        ("zero_card_sample_phone", _sample("phone", 7), bytes(32)),
        ("repeat_of_sample_1", _sample("phone", 1), _sample("card", 1)),
    ]


def generate(target: Path, tools: Path) -> None:
    sources = read_sources(REPO_ROOT)
    bundle = verify_bundle(tools, sources)
    wordlist_source = read_wordlist_source(REPO_ROOT, sources)
    wordlist_path = verify_wordlist(resolve_wordlist(tools, sources), wordlist_source)

    reference_root = tools / "references/python-mnemonic"
    commit = wordlist_source["identical_python_mnemonic_commit"]
    wordlist_sha256 = wordlist_source["sha256"]
    bundle_sha256 = sources["tool"]["bundle"]["sha256"]
    tool_version = sources["tool"]["version"]
    _verify_reference_commit(reference_root, commit)

    reference_src = reference_root / "src"
    if str(reference_src) not in sys.path:
        sys.path.insert(0, str(reference_src))
    from mnemonic import Mnemonic  # noqa: E402, PLC0415

    words = wordlist_path.read_text(encoding="utf-8").splitlines()
    assert hashlib.sha256(("\n".join(words) + "\n").encode()).hexdigest() == wordlist_sha256

    inputs = _inputs()
    mixed = [hashlib.sha256(LABEL + phone + card).digest() for _, phone, card in inputs]
    coleman = json.loads(
        subprocess.check_output(
            ["node", str(ORACLE), str(bundle), bundle_sha256],
            input=json.dumps([entropy.hex() for entropy in mixed]),
            text=True,
        )
    )
    assert len(coleman) == len(inputs)

    cases = []
    for (case_id, phone, card), entropy, external in zip(inputs, mixed, coleman):
        phrase = Mnemonic("english").to_mnemonic(entropy)
        phrase_words = phrase.split()
        assert len(phrase_words) == 24
        seed = Mnemonic.to_seed(phrase, "").hex()
        assert seed == hashlib.pbkdf2_hmac(
            "sha512", phrase.encode(), b"mnemonic", 2048
        ).hex()
        assert external["words"] == phrase_words, case_id
        assert external["seed_hex"] == seed, case_id
        cases.append(
            {
                "id": case_id,
                "phone_hex": phone.hex(),
                "card_hex": card.hex(),
                "mixed_entropy_hex": entropy.hex(),
                "word_indices": [words.index(word) for word in phrase_words],
                "seed_hex_empty_passphrase": seed,
                "coleman_signet_account": {
                    key: external[key]
                    for key in (
                        "master_fingerprint",
                        "account_tpub",
                        "child_0_0_public_key",
                        "child_0_0_address",
                    )
                },
            }
        )

    by_id = {case["id"]: case for case in cases}
    assert by_id["repeat_of_sample_1"]["mixed_entropy_hex"] == by_id["sample_1"][
        "mixed_entropy_hex"
    ]
    assert by_id["fixed_card_fresh_phone_a"]["mixed_entropy_hex"] != by_id[
        "fixed_card_fresh_phone_b"
    ]["mixed_entropy_hex"]
    assert by_id["increasing"]["mixed_entropy_hex"] != by_id["increasing_swapped"][
        "mixed_entropy_hex"
    ]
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
            "mnemonic_and_seed": (
                "python-mnemonic "
                + commit
                + " (wordlist sha256 "
                + wordlist_sha256
                + ") and CPython PBKDF2-HMAC-SHA512"
            ),
            "independent_check": (
                "Offline Ian Coleman "
                + tool_version
                + " bundle sha256 "
                + bundle_sha256
                + ": jsbip39 entropy to words and seed, bitcoinjs Signet m/84'/1'/0' account, in a Node VM without network APIs"
            ),
        },
        "boundaries": {
            "same_inputs_same_result": ["sample_1", "repeat_of_sample_1"],
            "fixed_card_fresh_phone_differs": [
                "fixed_card_fresh_phone_a",
                "fixed_card_fresh_phone_b",
            ],
            "input_order_matters": ["increasing", "increasing_swapped"],
        },
        "cases": cases,
    }
    target.write_text(json.dumps(output, indent=2) + "\n")


def main(argv: Optional[List[str]] = None) -> None:
    args = sys.argv[1:] if argv is None else argv
    target = Path(args[0]) if args else HERE / "card-entropy-mix.json"
    generate(target, _tool_root())


if __name__ == "__main__":
    main()
