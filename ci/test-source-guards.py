#!/usr/bin/env python3
"""Exercise randomness source guardrails in a disposable source-tree copy."""

import shutil
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

with tempfile.TemporaryDirectory(prefix="pigeon-source-guards-") as temp:
    root = Path(temp)
    (root / "ci").mkdir()
    shutil.copy2(ROOT / "ci/check-source.sh", root / "ci/check-source.sh")
    for crate in (ROOT / "crates").iterdir():
        if not crate.is_dir():
            continue
        for directory in ("src", "tests"):
            source = crate / directory
            if source.exists():
                shutil.copytree(source, root / "crates" / crate.name / directory)

    def check(name, changes, expected_error=None):
        originals = {}
        for path, contents in changes.items():
            target = root / path
            target.parent.mkdir(parents=True, exist_ok=True)
            originals[path] = target.read_bytes() if target.exists() else None
            target.write_text(contents)
        result = subprocess.run(["sh", str(root / "ci/check-source.sh")], capture_output=True, text=True)
        for path, original in originals.items():
            target = root / path
            if original is None:
                target.unlink()
            else:
                target.write_bytes(original)
        output = result.stdout + result.stderr
        if (result.returncode == 0) != (expected_error is None) or (expected_error and expected_error not in output):
            raise SystemExit(f"{name}: unexpected exit {result.returncode}\n{result.stdout}{result.stderr}")
        print(f"PASS {name}")

    entropy = "crates/oms-signer-seed/src/entropy.rs"
    denied = "getrandom outside oms-signer-satochip and the seed entropy entry point"
    check("approved entropy file", {entropy: "use getrandom;\n"})
    check("seed sibling rejected", {"crates/oms-signer-seed/src/unapproved_random.rs": "use getrandom;\n"}, denied)
    check("same filename in core rejected", {"crates/oms-core/src/entropy.rs": "use getrandom;\n"}, denied)
    check("seed tests rejected", {"crates/oms-signer-seed/tests/unapproved_random.rs": "use getrandom;\n"}, denied)
    check("rand rejected even in entropy", {entropy: "use rand::random;\n"}, "unapproved random number source")
    check("card seed transfer in ffi allowed", {"crates/oms-ffi/src/seed_transfer_probe.rs": "fn check(v: T) { v.into_card_initialization_seed(); }\n"})
    check("card seed transfer in core rejected", {"crates/oms-core/src/seed_transfer_probe.rs": "fn check(v: T) { v.into_card_initialization_seed(); }\n"}, "card initialization seed transfer outside oms-ffi")
    check("qualified card seed transfer in core rejected", {"crates/oms-core/src/seed_transfer_probe.rs": "fn check(v: T) { T::into_card_initialization_seed(v); }\n"}, "card initialization seed transfer outside oms-ffi")
    check("card seed transfer reference in seed rejected", {"crates/oms-signer-seed/src/seed_transfer_probe.rs": "let callback = T::into_card_initialization_seed;\n"}, "card initialization seed transfer outside oms-ffi")
