#!/usr/bin/env python3
"""Exercise source guardrails in a disposable source-tree copy."""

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
    secret = "crates/oms-signer-seed/src/secret.rs"
    redacted = 'const REDACTED: &str = "<redacted>";\n'
    derive_denied = "derives Clone/Copy/Debug on a secret type"
    check("allowed multiline derive", {secret: redacted + "#[derive(\n    PartialEq,\n    Eq,\n)]\nstruct Probe;\n"})
    for trait in ("Clone", "Copy", "Debug"):
        check(f"single-line {trait} derive rejected", {secret: redacted + f"#[derive({trait})]\nstruct Probe;\n"}, derive_denied)
        check(f"multiline {trait} derive rejected", {secret: redacted + f"#[derive(\n    PartialEq,\n    {trait},\n)]\nstruct Probe;\n"}, derive_denied)
    label = '"PigeonSigner/bip39-entropy/phone+card/v1"'
    label_denied = "card entropy domain label outside seed entropy or secret"
    construction_denied = "direct ExternalEntropy construction outside seed entropy or secret"
    check("card entropy label allowed in entropy", {entropy: f"const LABEL: &str = {label};\n"})
    check("card entropy label allowed in secret", {secret: f'const LABEL: &str = {label};\nconst REDACTED: &str = "<redacted>";\n'})
    check("card entropy label rejected in seed sibling", {"crates/oms-signer-seed/src/other.rs": f"const LABEL: &str = {label};\n"}, label_denied)
    check("card entropy label rejected in tests", {"crates/oms-signer-seed/tests/other.rs": f"const LABEL: &str = {label};\n"}, label_denied)
    check("card entropy label rejected in core", {"crates/oms-core/src/other.rs": f"const LABEL: &str = {label};\n"}, label_denied)
    check("external entropy tuple allowed in entropy", {entropy: "let value = ExternalEntropy(bytes);\n"})
    check("external entropy tuple allowed in secret", {secret: 'struct ExternalEntropy(Bytes);\nconst REDACTED: &str = "<redacted>";\n'})
    check("external entropy factory call allowed in ffi", {"crates/oms-ffi/src/entropy_probe.rs": "let value = ExternalEntropy::new(bytes);\n"})
    factory_denied = "ExternalEntropy factory outside ffi or seed entropy tests"
    check("external entropy factory call allowed in seed generation tests", {"crates/oms-signer-seed/src/generation_tests.rs": "let value = ExternalEntropy::new(bytes);\n"})
    check("external entropy factory rejected in seed sibling", {"crates/oms-signer-seed/src/entropy_probe.rs": "let value = ExternalEntropy::new(bytes);\n"}, factory_denied)
    check("external entropy factory rejected in core", {"crates/oms-core/src/entropy_probe.rs": "let value = ExternalEntropy::new(bytes);\n"}, factory_denied)
    check("external entropy factory rejected in other tests", {"crates/oms-signer-seed/tests/entropy_probe.rs": "let value = ExternalEntropy::new(bytes);\n"}, factory_denied)
    check("external entropy tuple rejected in ffi", {"crates/oms-ffi/src/entropy_probe.rs": "let value = ExternalEntropy(bytes);\n"}, construction_denied)
    check("external entropy literal rejected in core", {"crates/oms-core/src/entropy_probe.rs": "let value = ExternalEntropy { bytes };\n"}, construction_denied)
    check("external entropy constructor rejected in seed tests", {"crates/oms-signer-seed/tests/entropy_probe.rs": "let value = ExternalEntropy(bytes);\n"}, construction_denied)
    check("card seed transfer in ffi allowed", {"crates/oms-ffi/src/seed_transfer_probe.rs": "fn check(v: T) { v.into_card_initialization_seed(); }\n"})
    check("card seed transfer in core rejected", {"crates/oms-core/src/seed_transfer_probe.rs": "fn check(v: T) { v.into_card_initialization_seed(); }\n"}, "card initialization seed transfer outside oms-ffi")
    check("qualified card seed transfer in core rejected", {"crates/oms-core/src/seed_transfer_probe.rs": "fn check(v: T) { T::into_card_initialization_seed(v); }\n"}, "card initialization seed transfer outside oms-ffi")
    check("card seed transfer reference in seed rejected", {"crates/oms-signer-seed/src/seed_transfer_probe.rs": "let callback = T::into_card_initialization_seed;\n"}, "card initialization seed transfer outside oms-ffi")
