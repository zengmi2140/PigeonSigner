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

    check("unmodified tree passes", {})

    entropy = "crates/oms-card-provisioning/src/entropy.rs"
    denied = "getrandom outside oms-signer-satochip, the provisioning entropy entry point and the keycard random source"
    check("approved entropy file", {entropy: "use getrandom;\n"})
    check("provisioning sibling rejected", {"crates/oms-card-provisioning/src/unapproved_random.rs": "use getrandom;\n"}, denied)
    check("same filename in core rejected", {"crates/oms-core/src/entropy.rs": "use getrandom;\n"}, denied)
    check("provisioning tests rejected", {"crates/oms-card-provisioning/tests/unapproved_random.rs": "use getrandom;\n"}, denied)
    check("rand rejected even in entropy", {entropy: "use rand::random;\n"}, "unapproved random number source")
    keycard_random = "crates/oms-signer-keycard/src/random.rs"
    check("keycard random source allowed", {keycard_random: "use getrandom;\n"})
    check("keycard session module rejected", {"crates/oms-signer-keycard/src/secure_channel.rs": "use getrandom;\n"}, denied)
    check("keycard random sibling rejected", {"crates/oms-signer-keycard/src/random_probe.rs": "use getrandom;\n"}, denied)
    check("keycard tests rejected", {"crates/oms-signer-keycard/tests/random_probe.rs": "use getrandom;\n"}, denied)
    check("keycard same filename in core rejected", {"crates/oms-core/src/random.rs": "use getrandom;\n"}, denied)
    check("keycard rand crate rejected", {keycard_random: "use rand::random;\n"}, "unapproved random number source")
    check("keycard os rng rejected", {keycard_random: "let rng = OsRng;\n"}, "unapproved random number source")
    check(
        "keycard platform access rejected",
        {"crates/oms-signer-keycard/src/platform_probe.rs": "use std::fs;\n"},
        "std::net / std::fs / std::process / std::env outside oms-cli",
    )
    check(
        "keycard printing rejected",
        {"crates/oms-signer-keycard/src/print_probe.rs": "fn probe() { println!(\"x\"); }\n"},
        "printing or logging in a library crate",
    )
    check(
        "keycard without forbid unsafe rejected",
        {"crates/oms-signer-keycard/src/lib.rs": "// probe\n"},
        "lacks #![forbid(unsafe_code)]",
    )
    check(
        "test mnemonic in keycard rejected",
        {"crates/oms-signer-keycard/src/mnemonic_probe.rs": 'const WORD: &str = "abandon";\n'},
        "test mnemonic outside oms-signer-seed-testing",
    )
    secret = "crates/oms-card-provisioning/src/secret.rs"
    redacted = 'const REDACTED: &str = "<redacted>";\n'
    derive_denied = "derives Clone/Copy/Debug on a secret type"
    keycard_secret = "crates/oms-signer-keycard/src/secret.rs"
    check("keycard secret without redaction rejected", {keycard_secret: "pub struct Probe;\n"}, "has no redacted Debug output")
    check(
        "keycard secret derive rejected",
        {keycard_secret: redacted + "#[derive(Clone)]\nstruct Probe;\n"},
        derive_denied,
    )
    check("allowed multiline derive", {secret: redacted + "#[derive(\n    PartialEq,\n    Eq,\n)]\nstruct Probe;\n"})
    for trait in ("Clone", "Copy", "Debug"):
        check(f"single-line {trait} derive rejected", {secret: redacted + f"#[derive({trait})]\nstruct Probe;\n"}, derive_denied)
        check(f"multiline {trait} derive rejected", {secret: redacted + f"#[derive(\n    PartialEq,\n    {trait},\n)]\nstruct Probe;\n"}, derive_denied)
    display_denied = "implements Clone/Display or calls to_string on secrets"
    check("display impl outside secret module allowed", {"crates/oms-core/src/display_probe.rs": "impl std::fmt::Display for Probe {}\nfn probe(v: String) -> String { v.to_string() }\n"})
    check("display impl in secret rejected", {secret: redacted + "impl std::fmt::Display for Probe {}\n"}, display_denied)
    check("clone impl in secret rejected", {secret: redacted + "impl Clone for Probe {}\n"}, display_denied)
    check("to_string call in secret rejected", {secret: redacted + "fn probe(v: &Probe) -> String { v.to_string() }\n"}, display_denied)
    check("multiline display impl in secret rejected", {secret: redacted + "impl std::fmt::Display\n    for Probe {}\n"}, display_denied)
    check("multiline clone impl in secret rejected", {secret: redacted + "impl Clone\n    for Probe {}\n"}, display_denied)
    check("secret without redacted rejected", {secret: "pub struct Probe { value: Vec<u8> }\n"}, "has no redacted Debug output")
    label = '"PigeonSigner/bip39-entropy/phone+card/v1"'
    label_denied = "card entropy domain label outside provisioning entropy or secret"
    construction_denied = "direct ExternalEntropy construction outside provisioning entropy or secret"
    check("card entropy label allowed in entropy", {entropy: f"const LABEL: &str = {label};\n"})
    check("card entropy label allowed in secret", {secret: f'const LABEL: &str = {label};\nconst REDACTED: &str = "<redacted>";\n'})
    check("card entropy label rejected in provisioning sibling", {"crates/oms-card-provisioning/src/other.rs": f"const LABEL: &str = {label};\n"}, label_denied)
    check("card entropy label rejected in tests", {"crates/oms-card-provisioning/tests/other.rs": f"const LABEL: &str = {label};\n"}, label_denied)
    check("card entropy label rejected in core", {"crates/oms-core/src/other.rs": f"const LABEL: &str = {label};\n"}, label_denied)
    check("external entropy tuple allowed in entropy", {entropy: "let value = ExternalEntropy(bytes);\n"})
    check("external entropy tuple allowed in secret", {secret: 'struct ExternalEntropy(Bytes);\nconst REDACTED: &str = "<redacted>";\n'})
    check("external entropy factory call allowed in ffi", {"crates/oms-ffi/src/entropy_probe.rs": "let value = ExternalEntropy::new(bytes);\n"})
    factory_denied = "ExternalEntropy factory outside ffi or provisioning entropy tests"
    check("external entropy factory call allowed in provisioning generation tests", {"crates/oms-card-provisioning/src/generation_tests.rs": "let value = ExternalEntropy::new(bytes);\n"})
    check("external entropy factory rejected in provisioning sibling", {"crates/oms-card-provisioning/src/entropy_probe.rs": "let value = ExternalEntropy::new(bytes);\n"}, factory_denied)
    check("external entropy factory rejected in core", {"crates/oms-core/src/entropy_probe.rs": "let value = ExternalEntropy::new(bytes);\n"}, factory_denied)
    check("external entropy factory rejected in other tests", {"crates/oms-card-provisioning/tests/entropy_probe.rs": "let value = ExternalEntropy::new(bytes);\n"}, factory_denied)
    check("external entropy tuple rejected in ffi", {"crates/oms-ffi/src/entropy_probe.rs": "let value = ExternalEntropy(bytes);\n"}, construction_denied)
    check("external entropy literal rejected in core", {"crates/oms-core/src/entropy_probe.rs": "let value = ExternalEntropy { bytes };\n"}, construction_denied)
    check("external entropy constructor rejected in provisioning tests", {"crates/oms-card-provisioning/tests/entropy_probe.rs": "let value = ExternalEntropy(bytes);\n"}, construction_denied)
    check("card seed transfer in ffi allowed", {"crates/oms-ffi/src/seed_transfer_probe.rs": "fn check(v: T) { v.into_card_initialization_seed(); }\n"})
    check("card seed transfer in core rejected", {"crates/oms-core/src/seed_transfer_probe.rs": "fn check(v: T) { v.into_card_initialization_seed(); }\n"}, "card initialization seed transfer outside oms-ffi")
    check("qualified card seed transfer in core rejected", {"crates/oms-core/src/seed_transfer_probe.rs": "fn check(v: T) { T::into_card_initialization_seed(v); }\n"}, "card initialization seed transfer outside oms-ffi")
    check("card seed transfer reference in provisioning rejected", {"crates/oms-card-provisioning/src/seed_transfer_probe.rs": "let callback = T::into_card_initialization_seed;\n"}, "card initialization seed transfer outside oms-ffi")

    mnemonic_denied = "test mnemonic outside oms-signer-seed-testing"
    fault_denied = "fault injection outside oms-signer-seed-testing"
    check("test mnemonic in product src rejected", {"crates/oms-core/src/mnemonic_probe.rs": 'const WORD: &str = "abandon";\n'}, mnemonic_denied)
    check("capitalized test mnemonic rejected", {"crates/oms-core/src/mnemonic_probe.rs": 'const WORD: &str = "Abandon";\n'}, mnemonic_denied)
    check("fault type in product src rejected", {"crates/oms-core/src/fault_probe.rs": "struct FaultProbe;\n"}, fault_denied)
    check("fail_at in product src rejected", {"crates/oms-core/src/fault_probe.rs": "fn fail_at() {}\n"}, fault_denied)
    check("test mnemonic allowed in seed testing src", {"crates/oms-signer-seed-testing/src/mnemonic_probe.rs": 'const WORD: &str = "abandon";\n'})
    check("fault injection allowed in seed testing src", {"crates/oms-signer-seed-testing/src/fault_probe.rs": "struct FaultProbe;\nfn fail_at() {}\n"})
    check("test mnemonic allowed in oms-cli src", {"crates/oms-cli/src/mnemonic_probe.rs": 'const WORD: &str = "abandon";\n'})
    check("test mnemonic allowed in crate tests", {"crates/oms-core/tests/mnemonic_probe.rs": 'const WORD: &str = "abandon";\n'})
    check(
        "software Signer impl in oms-card-provisioning rejected",
        {"crates/oms-card-provisioning/src/signer_probe.rs": "impl Signer for Probe {}\n"},
        "software Signer or SeedSigner in oms-card-provisioning",
    )
    check(
        "SeedSigner in oms-card-provisioning rejected",
        {"crates/oms-card-provisioning/src/signer_probe.rs": "pub struct SeedSigner;\n"},
        "software Signer or SeedSigner in oms-card-provisioning",
    )
    check(
        "SeedEntry in oms-ffi rejected",
        {"crates/oms-ffi/src/seed_probe.rs": "pub struct SeedEntry;\n"},
        "removed seed-signing FFI surface in oms-ffi",
    )
    check(
        "SessionBackend::Seed in oms-ffi rejected",
        {"crates/oms-ffi/src/seed_probe.rs": "fn probe() { let _ = SessionBackend::Seed; }\n"},
        "removed seed-signing FFI surface in oms-ffi",
    )
    check(
        "SeedQR in product Kotlin rejected",
        {"app-android/src/main/java/Probe.kt": 'const val X = "SeedQR 临时种子"\n'},
        "removed temporary-seed or SeedQR symbol/copy in product Kotlin",
    )
