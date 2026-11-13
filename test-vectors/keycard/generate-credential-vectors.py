#!/usr/bin/env python3
"""Regenerate the fixed PIN/PUK INIT vector from the pinned Keycard sources."""
import argparse
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "ci"))
import keycard_fixture_sources as fixed_sources

PIN = "123456"
PUK = "987654321098"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("output", nargs="?", type=Path, default=Path(__file__).with_name("credentials-vectors.json"))
    parser.add_argument("--cache-dir", type=Path, default=ROOT / fixed_sources.DEFAULT_CACHE)
    args = parser.parse_args()
    fixed_sources.verify_all(args.cache_dir, repo_root=ROOT)
    for version in ("4.0", "4.0.1"):
        applet = (args.cache_dir / f"status-keycard-{version}/src/main/java/im/status/keycard/KeycardApplet.java").read_text()
        assert "static final byte PUK_LENGTH = 12;" in applet
        assert "static final byte PIN_LENGTH = 6;" in applet
        assert "static final byte DEFAULT_PIN_MAX_RETRIES = 3;" in applet
        assert "static final byte DEFAULT_PUK_MAX_RETRIES = 5;" in applet
        process = applet.split("private void processInit(APDU apdu)", 1)[1].split("private boolean shouldRespond", 1)[0]
        assert "defaultLimitsLen = (byte)(PIN_LENGTH + PUK_LENGTH)" in process
        assert "len != defaultLimitsLen" in process
        assert "mainPIN.update(apduBuffer, OFFSET_CDATA, PIN_LENGTH)" in process
        assert "puk.update(apduBuffer, (short)(OFFSET_CDATA + PIN_LENGTH), PUK_LENGTH)" in process
        # Without an explicit duress PIN the applet takes the PUK's first six digits.
        assert "short altPinOff = (short)(OFFSET_CDATA + PIN_LENGTH);" in process
        assert "altPIN.update(apduBuffer, altPinOff, PIN_LENGTH)" in process
        assert "ISO7816.SW_WRONG_DATA" in process
    sdk = (args.cache_dir / "keycard-go-v4.0.2/command_set.go").read_text()
    build = sdk.split("func (cs *CommandSet) buildInitData(", 1)[1].split("return initData", 1)[0]
    assert build.index("[]byte(pin)...") < build.index("[]byte(puk)...") < build.index("sharedSecret...")
    assert "func (cs *CommandSet) InitV2(pin, puk string) error" in sdk
    assert "cs.initWithSecret(pin, nil, puk, []byte{}, 0, 0)" in sdk
    assert "cs.sendProtected(InsInit, 0, 0, initData)" in sdk
    payload = (PIN + PUK).encode()
    assert len(payload) == 18
    assert PUK[:6] != PIN
    encoded = {
        "source": "status-keycard 4.0 / 4.0.1 and keycard-go v4.0.2 b08c0f5f516e03c15671038426f3c700504454ba",
        "pin": PIN,
        "puk": PUK,
        "duress_pin": PUK[:6].encode().hex(),
        "conflicting_puk": PIN + PIN,
        "init_payload": payload.hex(),
        "pin_length": 6,
        "puk_length": 12,
        "default_pin_tries": 3,
        "default_puk_tries": 5,
        "sw_bad_data": "6a80",
        "sw_already_initialized": "6d00",
    }
    import json
    args.output.write_text(json.dumps(encoded, indent=2) + "\n")
    print(f"wrote {args.output}")


if __name__ == "__main__":
    main()
