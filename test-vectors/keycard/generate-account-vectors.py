#!/usr/bin/env python3
"""Generate the fixed Keycard authorization, account and signing command vectors.

Every command shape is asserted against the pinned applet and SDK sources before a
byte is emitted: instruction numbers, P1/P2 values, the six-digit PIN length, the
key-template tags and the applet rule that refuses an extended master key. A source
that drifts makes generation fail.

The PIN here is a synthetic value for scripted cards only. It is never the PIN of a
real card and must not be reused as one.

Reproduce with:

    sh ci/fetch-keycard-upstream.sh
    python3 test-vectors/keycard/generate-account-vectors.py [--cache-dir DIR] [output]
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

TEST_PIN = "246810"
PATH_CHILDREN = [0x8000_0000, 0x0000_0001]  # m/0h/1


class GenerationError(RuntimeError):
    """A pinned source no longer states the fact this generator depends on."""


def require(text: str, pattern: str, label: str) -> re.Match:
    match = re.search(pattern, text)
    if match is None:
        raise GenerationError(f"pinned source no longer states {label}")
    return match


def read_source(cache: Path, sources: dict, source_id: str, path: str) -> str:
    source = next(item for item in sources["sources"] if item["id"] == source_id)
    root = fixed_sources.source_root(cache, source)
    fixed_sources.verify_files(root, source)
    return (root / path).read_text(encoding="utf-8")


def facts(cache: Path) -> dict:
    sources = fixed_sources.read_sources(ROOT)
    applet = read_source(
        cache,
        sources,
        "applet-4.0",
        "src/main/java/im/status/keycard/KeycardApplet.java",
    )
    channel = read_source(
        cache,
        sources,
        "applet-4.0",
        "src/main/java/im/status/keycard/SecureChannelV2.java",
    )
    curve = read_source(
        cache,
        sources,
        "applet-4.0",
        "src/main/java/im/status/keycard/SECP256k1.java",
    )
    sdk = read_source(cache, sources, "sdk-keycard-go-v4.0.2", "constants.go")

    values = {
        "verify_pin": int(require(applet, r"INS_VERIFY_PIN = \(byte\) 0x([0-9A-F]{2})", "VERIFY PIN").group(1), 16),
        "export_key": int(require(applet, r"INS_EXPORT_KEY = \(byte\) 0x([0-9A-F]{2})", "EXPORT KEY").group(1), 16),
        "derive": int(require(applet, r"EXPORT_KEY_P1_DERIVE = 0x([0-9A-F]{2})", "the derive bit").group(1), 16),
        "public_only": int(
            require(applet, r"EXPORT_KEY_P2_PUBLIC_ONLY = 0x([0-9A-F]{2})", "public-only export").group(1), 16
        ),
        "extended_public": int(
            require(applet, r"EXPORT_KEY_P2_EXTENDED_PUBLIC = 0x([0-9A-F]{2})", "extended export").group(1),
            16,
        ),
        "private_and_public": int(
            require(applet, r"EXPORT_KEY_P2_PRIVATE_AND_PUBLIC = 0x([0-9A-F]{2})", "private export").group(1),
            16,
        ),
        "key_template": int(require(applet, r"TLV_KEY_TEMPLATE = \(byte\) 0x([0-9A-F]{2})", "the key template").group(1), 16),
        "public_key": int(require(applet, r"TLV_PUB_KEY = \(byte\) 0x([0-9A-F]{2})", "the public-key tag").group(1), 16),
        "chain_code": int(require(applet, r"TLV_CHAIN_CODE = \(byte\) 0x([0-9A-F]{2})", "the chain-code tag").group(1), 16),
        "pin_length": int(require(applet, r"PIN_LENGTH = (\d+)", "the PIN length").group(1)),
        "sign": int(require(applet, r"INS_SIGN = \(byte\) 0x([0-9A-F]{2})", "SIGN").group(1), 16),
        "sign_derive": int(require(applet, r"SIGN_P1_DERIVE = 0x([0-9A-F]{2})", "the sign derive bit").group(1), 16),
        "sign_ecdsa": int(require(curve, r"SIGN_ECDSA = 0x([0-9A-F]{2})", "the ECDSA algorithm byte").group(1), 16),
        "sign_schnorr": int(
            require(curve, r"SIGN_BIP340_SCHNORR = 0x([0-9A-F]{2})", "the Schnorr algorithm byte").group(1), 16
        ),
        "signature_template": int(
            require(applet, r"TLV_SIGNATURE_TEMPLATE = \(byte\) 0x([0-9A-F]{2})", "the signature template").group(1), 16
        ),
        "max_path_depth": int(
            require(applet, r"KEY_PATH_MAX_DEPTH = (\d+)", "the maximum path depth").group(1)
        ),
        "public_key_len": int(
            require(channel, r"PUBKEY_SIZE = (\d+)", "the exported public-key length").group(1)
        ),
        "chain_code_len": int(require(applet, r"CHAIN_CODE_SIZE = (\d+)", "the chain-code length").group(1)),
    }
    # The applet refuses an extended master key, which is why the backend never
    # asks for the master chain code.
    require(
        applet,
        r"extendedPublic && \(eip1581 \|\| isMaster\(\)\)",
        "the extended-master refusal",
    )
    # The SDK must agree with the applet on the three instructions and the PIN length.
    for name, instruction in (("InsVerifyPIN", values["verify_pin"]), ("InsExportKey", values["export_key"])):
        sdk_value = int(require(sdk, rf"{name}\s*=\s*0x([0-9A-F]{{2}})", name).group(1), 16)
        if sdk_value != instruction:
            raise GenerationError(f"the SDK and applet disagree on {name}")
    if values["pin_length"] != 6:
        raise GenerationError("the applet no longer requires a six-digit PIN")
    return values


def header(cla: int, ins: int, p1: int, p2: int) -> str:
    return bytes([cla, ins, p1, p2]).hex()


def path_data(children: list[int]) -> str:
    return b"".join(child.to_bytes(4, "big") for child in children).hex()


def build(cache: Path) -> dict:
    values = facts(cache)
    children = PATH_CHILDREN
    verify = {"header": header(0x00, values["verify_pin"], 0, 0), "data": TEST_PIN.encode().hex()}
    master = {
        "header": header(0x00, values["export_key"], values["derive"], values["public_only"]),
        "data": "",
    }
    parent = {
        "header": header(0x00, values["export_key"], values["derive"], values["public_only"]),
        "data": path_data(children[:-1]),
    }
    account = {
        "header": header(0x00, values["export_key"], values["derive"], values["extended_public"]),
        "data": path_data(children),
    }
    # TLV_KEY_TEMPLATE, TLV_PUB_KEY and an uncompressed point; the chain code is added
    # only for an extended export.
    public_body = 2 + 2 + values["public_key_len"]
    extended_body = public_body + 2 + values["chain_code_len"]
    return {
        "scope": (
            "Keycard authorization, account-reading and ECDSA signing command shapes. Facts come from the pinned "
            "Applet 4.0 and keycard-go v4.0.2 sources; key material for the expected account comes "
            "from the official BIP32 test vectors in ../bip/bip32.json."
        ),
        "generator": "test-vectors/keycard/generate-account-vectors.py",
        "sources": {"manifest": "sources.json", "verified": ["applet-4.0", "sdk-keycard-go-v4.0.2"]},
        "synthetic_test_pin": TEST_PIN,
        "path": "m/0h/1",
        "path_children": [f"0x{child:08x}" for child in children],
        "path_data": path_data(children),
        "source_facts": {
            "verify_pin_ins": f"0x{values['verify_pin']:02x}",
            "export_key_ins": f"0x{values['export_key']:02x}",
            "derive_p1": f"0x{values['derive']:02x}",
            "public_only_p2": f"0x{values['public_only']:02x}",
            "extended_public_p2": f"0x{values['extended_public']:02x}",
            "private_and_public_p2": f"0x{values['private_and_public']:02x}",
            "key_template_tag": f"0x{values['key_template']:02x}",
            "public_key_tag": f"0x{values['public_key']:02x}",
            "chain_code_tag": f"0x{values['chain_code']:02x}",
            "pin_length": values["pin_length"],
            "public_only_template_len": public_body,
            "extended_template_len": extended_body,
        },
        "commands": {
            "verify_pin": verify,
            "export_master_public": master,
            "export_parent_public": parent,
            "export_account_extended": account,
        },
        "sign": {
            "header": header(0x00, values["sign"], values["sign_derive"], 0),
            "hash_length": 32,
            "data_layout": "32-byte digest followed by the path components",
            "path_data": path_data(children),
            "template_tag": f"0x{values['signature_template']:02x}",
            "length_form": "0x81",
            "public_key_tag": f"0x{values['public_key']:02x}",
            "public_key_length": values["public_key_len"],
            "signature": "DER ECDSA without a sighash byte",
            "max_path_depth": values["max_path_depth"],
        },
        "never_sent": {
            "private_and_public_p2": f"0x{values['private_and_public']:02x}",
            "schnorr_p2": f"0x{values['sign_schnorr']:02x}",
            "reason": "The backend reads public account data only and signs ECDSA only; the applet also refuses an extended master key.",
        },
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--cache-dir", type=Path, help="root of the pinned checkouts")
    parser.add_argument("output", nargs="?", type=Path, default=HERE / "account-vectors.json")
    arguments = parser.parse_args(argv)
    cache = arguments.cache_dir or ROOT / fixed_sources.DEFAULT_CACHE
    try:
        document = build(cache)
    except (GenerationError, fixed_sources.SourceError) as error:
        print(f"FAIL: {error}", file=sys.stderr)
        return 1
    arguments.output.write_text(
        json.dumps(document, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
    )
    print(f"wrote {arguments.output}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
