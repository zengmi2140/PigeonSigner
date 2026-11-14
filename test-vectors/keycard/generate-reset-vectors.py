#!/usr/bin/env python3
"""Generate the fixed Keycard factory-reset vectors from the pinned sources.

Every fact is asserted against the pinned Java applet and the official Go SDK
before a byte is emitted: the plaintext command shape, the magic P1/P2, the
capability bit, the identity gate that refuses a card without a certificate, the
fields the reset clears and the fact that it leaves the identity alone. A source
that drifts makes generation fail instead of silently producing new expectations.

Reproduce with:

    sh ci/fetch-keycard-upstream.sh
    python3 test-vectors/keycard/generate-reset-vectors.py [--cache-dir DIR] [output]

Two runs must be byte identical. This generator does not run project Rust code.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
sys.path.insert(0, str(ROOT / "ci"))

import keycard_fixture_sources as fixed_sources


class GenerationError(RuntimeError):
    """A pinned source no longer states the fact this generator depends on."""


def require(pattern: str, text: str, label: str, flags: int = re.S) -> re.Match:
    match = re.search(pattern, text, flags)
    if not match:
        raise GenerationError(f"pinned source no longer states {label}")
    return match


def method_body(text: str, signature: str, label: str) -> str:
    start = text.index(signature)
    depth = 0
    for index in range(start, len(text)):
        if text[index] == "{":
            depth += 1
        elif text[index] == "}":
            depth -= 1
            if depth == 0:
                return text[start : index + 1]
    raise GenerationError(f"cannot read the body of {label}")


def applet_facts(root: Path, source: dict) -> dict:
    java = fixed_sources.source_root(root, source).joinpath(
        "src/main/java/im/status/keycard"
    )
    applet = (java / "KeycardApplet.java").read_text(encoding="utf-8")
    ident = (java / "IdentApplet.java").read_text(encoding="utf-8")
    shared = (java / "SharedMemory.java").read_text(encoding="utf-8")

    ins = require(
        r"INS_FACTORY_RESET\s*=\s*\(byte\)\s*0x([0-9A-Fa-f]{2});", applet, "the reset INS"
    ).group(1)
    p1 = require(
        r"FACTORY_RESET_P1_MAGIC\s*=\s*\(byte\)\s*0x([0-9A-Fa-f]{2});",
        applet,
        "the reset P1 magic",
    ).group(1)
    p2 = require(
        r"FACTORY_RESET_P2_MAGIC\s*=\s*0x([0-9A-Fa-f]{2});", applet, "the reset P2 magic"
    ).group(1)
    capability = require(
        r"CAPABILITY_FACTORY_RESET\s*=\s*\(byte\)\s*0x([0-9A-Fa-f]{2});",
        applet,
        "the reset capability bit",
    ).group(1)
    certificate_len = int(
        require(r"CERT_LEN\s*=\s*(\d+);", shared, "the certificate length").group(1)
    )

    require(
        r"if \(SharedMemory\.idCert\[0\] != IdentApplet\.CERT_VALID\)\s*\{\s*"
        r"ISOException\.throwIt\(ISO7816\.SW_CONDITIONS_NOT_SATISFIED\);",
        applet,
        "the identity gate that refuses every command without a certificate",
    )
    secured = applet.index("private void processSecured")
    dispatch = require(
        r"case INS_FACTORY_RESET:\s*factoryReset\(apdu\);\s*return;",
        applet,
        "the plaintext factory-reset dispatch",
    )
    if applet.index(dispatch.group(0)) > secured:
        raise GenerationError("factory reset is no longer dispatched outside the secure channel")

    reset = method_body(applet, "private void factoryReset(APDU apdu)", "factoryReset")
    for label, pattern in (
        ("the P1 magic check", r"OFFSET_P1\] != FACTORY_RESET_P1_MAGIC"),
        ("the P2 magic check", r"OFFSET_P2\] != FACTORY_RESET_P2_MAGIC"),
        ("the wrong-P1P2 status", r"ISO7816\.SW_INCORRECT_P1P2"),
        ("the key removal", r"clearKeys\(\);"),
        ("the PIN clearing", r"pin = null;"),
        ("the PUK clearing", r"puk = null;"),
        ("the channel reset", r"secureChannel\.reset\(\);"),
        ("the data clearing", r"arrayFillNonAtomic\(data"),
    ):
        require(pattern, reset, label)
    if "idCert" in reset:
        raise GenerationError("factory reset now touches the identity certificate")

    require(
        r"private boolean shouldRespond\(APDU apdu\) \{\s*return secureChannel\.isOpen\(\)",
        applet,
        "the rule that no encrypted response follows the reset",
    )

    ident_select = method_body(ident, "private void processSelect(APDU apdu)", "IdentApplet.processSelect")
    if "CERT_VALID" not in ident_select or "throwIt" in ident_select:
        raise GenerationError("the IdentApplet no longer answers an empty SELECT without a certificate")

    return {
        "ins_factory_reset": ins.lower(),
        "p1_magic": p1.lower(),
        "p2_magic": p2.lower(),
        "capability_factory_reset": capability.lower(),
        "certificate_len": certificate_len,
        "plaintext": True,
        "requires_pin": False,
        "clears_identity": False,
        "identity_gate_status": "6985",
        "wrong_p1p2_status": "6a86",
        "success_status": "9000",
    }


def sdk_facts(root: Path, source: dict) -> dict:
    checkout = fixed_sources.source_root(root, source)
    constants = (checkout / "constants.go").read_text(encoding="utf-8")
    commands = (checkout / "commands.go").read_text(encoding="utf-8")
    command_set = (checkout / "command_set.go").read_text(encoding="utf-8")
    globalplatform = (checkout / "globalplatform/commands.go").read_text(encoding="utf-8")
    apdu = (checkout / "apdu/command.go").read_text(encoding="utf-8")
    identifiers = (checkout / "identifiers/identifiers.go").read_text(encoding="utf-8")

    ins = require(r"InsFactoryReset\s*=\s*0x([0-9A-Fa-f]{2})", constants, "the SDK reset INS").group(1)
    p1 = require(r"P1FactoryResetMagic\s*=\s*0x([0-9A-Fa-f]{2})", constants, "the SDK P1 magic").group(1)
    p2 = require(r"P2FactoryResetMagic\s*=\s*0x([0-9A-Fa-f]{2})", constants, "the SDK P2 magic").group(1)
    cla = require(r"ClaGp\s*=\s*0x([0-9A-Fa-f]{2})", globalplatform, "the GlobalPlatform CLA").group(1)
    require(r"ClaGp\s*=\s*globalplatform\.ClaGp", constants, "the SDK CLA alias")
    require(
        r"func NewCommandFactoryReset\(\) \*apdu\.Command \{\s*return apdu\.NewCommand\(\s*"
        r"globalplatform\.ClaGp,\s*InsFactoryReset,\s*P1FactoryResetMagic,\s*P2FactoryResetMagic,\s*"
        r"\[\]byte\{\},\s*\)",
        commands,
        "the SDK reset command shape",
    )
    require(
        r"// FactoryReset sends the FACTORY RESET command \(unencrypted\)\.\s*"
        r"func \(cs \*CommandSet\) FactoryReset\(\) error \{\s*cmd := NewCommandFactoryReset\(\)\s*"
        r"resp, err := cs\.c\.Send\(cmd\)\s*return apdu\.CheckOK\(resp, err\)",
        command_set,
        "the unencrypted SDK send",
    )
    require(r"if len\(c\.Data\) > 0 \{", apdu, "the Lc rule for empty data")
    require(r"if c\.requiresLe \{", apdu, "the optional Le rule")

    keycard_aid = require(
        r"KeycardAID\s*=\s*\[\]byte\{([^}]*)\}", identifiers, "the Keycard instance AID"
    ).group(1)
    default_index = require(
        r"KeycardDefaultInstanceIndex\s*=\s*(\d+)", identifiers, "the default instance index"
    ).group(1)
    ident_aid = require(
        r"IdentInstanceAID\s*=\s*\[\]byte\{([^}]*)\}", identifiers, "the IdentApplet AID"
    ).group(1)

    def aid_bytes(text: str) -> str:
        values = re.findall(r"0x([0-9A-Fa-f]{2})", text)
        return "".join(value.lower() for value in values)

    return {
        "cla_gp": cla.lower(),
        "ins_factory_reset": ins.lower(),
        "p1_magic": p1.lower(),
        "p2_magic": p2.lower(),
        "keycard_instance_aid": aid_bytes(keycard_aid) + f"{int(default_index):02x}",
        "ident_instance_aid": aid_bytes(ident_aid),
    }


def cli_facts(root: Path, source: dict) -> dict:
    lifecycle = (
        fixed_sources.source_root(root, source) / "cmd/lifecycle.go"
    ).read_text(encoding="utf-8")
    require(r"if !info\.HasFactoryResetCapability\(\)", lifecycle, "the CLI capability gate")
    require(r"kc\.FactoryReset\(\)", lifecycle, "the CLI reset call")
    require(r"runCard\(cmd, AuthNone,", lifecycle, "the CLI unauthenticated entry")
    return {"requires_pin": False}


def build(cache: Path) -> dict:
    sources = fixed_sources.read_sources(ROOT)
    by_id = {source["id"]: source for source in sources["sources"]}
    applet_versions = []
    applet = None
    for source_id in ("applet-4.0", "applet-4.0.1"):
        source = by_id[source_id]
        fixed_sources.verify_files(fixed_sources.source_root(cache, source), source)
        facts = applet_facts(cache, source)
        if applet is not None and facts != applet:
            raise GenerationError(f"{source_id} states different reset facts")
        applet = facts
        applet_versions.append(
            {"id": source_id, "commit": source["commit"], "release": source["release"]}
        )
    sdk_source = by_id["sdk-keycard-go-v4.0.2"]
    fixed_sources.verify_files(fixed_sources.source_root(cache, sdk_source), sdk_source)
    sdk = sdk_facts(cache, sdk_source)
    cli_source = by_id["cli-keycard-cli-v4.0.1"]
    fixed_sources.verify_files(fixed_sources.source_root(cache, cli_source), cli_source)
    cli = cli_facts(cache, cli_source)

    for key in ("ins_factory_reset", "p1_magic", "p2_magic", "capability_factory_reset"):
        if key in sdk and applet[key] != sdk[key]:
            raise GenerationError(f"applet and SDK disagree on {key}")

    command = sdk["cla_gp"] + sdk["ins_factory_reset"] + sdk["p1_magic"] + sdk["p2_magic"]
    return {
        "scope": (
            "Keycard 4.0 / 4.0.1 factory reset: the plaintext command, its magic P1/P2, "
            "the capability bit, the identity gate and the state the card reports after it."
        ),
        "generator": "test-vectors/keycard/generate-reset-vectors.py",
        "sources": {
            "applets": applet_versions,
            "sdk": {"id": sdk_source["id"], "commit": sdk_source["commit"]},
            "cli": {"id": cli_source["id"], "commit": cli_source["commit"]},
        },
        "facts": {**applet, **sdk, "cli_requires_pin": cli["requires_pin"]},
        "command": command,
        "response": applet["success_status"],
        "post_reset": {
            "pin_set": False,
            "key_uid_empty": True,
            "identity_present": True,
        },
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache-dir", type=Path, help="root of the pinned checkouts")
    parser.add_argument("output", nargs="?", type=Path, default=HERE / "reset-vectors.json")
    arguments = parser.parse_args(argv)
    cache = arguments.cache_dir or ROOT / fixed_sources.DEFAULT_CACHE
    try:
        document = build(cache)
    except (GenerationError, fixed_sources.SourceError) as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 1
    arguments.output.write_text(
        json.dumps(document, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
    )
    print(f"wrote {arguments.output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
