#!/usr/bin/env python3
"""Regenerate the fixed Keycard CHANGE_PIN / UNBLOCK_PIN vector from pinned sources."""
import argparse
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "ci"))
import keycard_fixture_sources as fixed_sources

OLD_PIN = "123456"
NEW_PIN = "654321"
PUK = "987654321098"
CONFLICTING_NEW_PIN = PUK[:6]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "output",
        nargs="?",
        type=Path,
        default=Path(__file__).with_name("pin-manage-vectors.json"),
    )
    parser.add_argument(
        "--cache-dir",
        type=Path,
        default=ROOT / fixed_sources.DEFAULT_CACHE,
    )
    args = parser.parse_args()
    fixed_sources.verify_all(args.cache_dir, repo_root=ROOT)

    for version in ("4.0", "4.0.1"):
        applet = (
            args.cache_dir
            / f"status-keycard-{version}/src/main/java/im/status/keycard/KeycardApplet.java"
        ).read_text()
        assert "static final byte INS_CHANGE_PIN = (byte) 0x21;" in applet
        assert "static final byte INS_UNBLOCK_PIN = (byte) 0x22;" in applet
        assert "static final byte CHANGE_PIN_P1_USER_PIN = 0x00;" in applet
        assert "static final byte PIN_LENGTH = 6;" in applet
        assert "static final byte PUK_LENGTH = 12;" in applet

        change_fn = applet.split("private void changePIN(APDU apdu)", 1)[1].split(
            "private void unblockPIN(APDU apdu)", 1
        )[0]
        assert "if (!pin.isValidated())" in change_fn
        assert "ISOException.throwIt(ISO7816.SW_CONDITIONS_NOT_SATISFIED);" in change_fn
        assert "case CHANGE_PIN_P1_USER_PIN:" in change_fn
        assert "if (!(len == PIN_LENGTH && allDigits(apduBuffer, ISO7816.OFFSET_CDATA, len)))" in change_fn
        assert "pin.update(apduBuffer, ISO7816.OFFSET_CDATA, len);" in change_fn
        assert "pin.check(apduBuffer, ISO7816.OFFSET_CDATA, len);" in change_fn

        unblock_fn = applet.split("private void unblockPIN(APDU apdu)", 1)[1].split(
            "private void loadKey(APDU apdu)", 1
        )[0]
        assert "if (pin.getTriesRemaining() != 0)" in unblock_fn
        assert "ISOException.throwIt(ISO7816.SW_CONDITIONS_NOT_SATISFIED);" in unblock_fn
        assert "if (!(len == (PUK_LENGTH + PIN_LENGTH) && allDigits(apduBuffer, ISO7816.OFFSET_CDATA, len)))" in unblock_fn
        assert "if (!puk.check(apduBuffer, ISO7816.OFFSET_CDATA, PUK_LENGTH))" in unblock_fn
        assert "ISOException.throwIt((short)((short) 0x63c0 | (short) puk.getTriesRemaining()));" in unblock_fn
        assert "pin.resetAndUnblock();" in unblock_fn
        assert "pin.update(apduBuffer, (short)(ISO7816.OFFSET_CDATA + PUK_LENGTH), PIN_LENGTH);" in unblock_fn
        assert "puk.reset();" in unblock_fn

    constants_go = (args.cache_dir / "keycard-go-v4.0.2/constants.go").read_text()
    commands_go = (args.cache_dir / "keycard-go-v4.0.2/commands.go").read_text()
    command_set_go = (args.cache_dir / "keycard-go-v4.0.2/command_set.go").read_text()
    assert "InsChangePIN            = 0x21" in constants_go
    assert "InsUnblockPIN           = 0x22" in constants_go
    assert "P1ChangePinPIN" in commands_go
    assert "func NewCommandChangePIN(pin string)" in commands_go
    assert "func NewCommandUnblockPIN(puk string, newPIN string)" in commands_go
    assert "[]byte(puk+newPIN)" in commands_go
    assert "func (cs *CommandSet) ChangePIN(pin string)" in command_set_go
    assert "func (cs *CommandSet) UnblockPIN(puk string, newPIN string) error" in command_set_go

    change_pin_data = NEW_PIN.encode("ascii")
    unblock_pin_data = (PUK + NEW_PIN).encode("ascii")
    assert len(change_pin_data) == 6
    assert len(unblock_pin_data) == 18

    change_apdu = bytes([0x80, 0x21, 0x00, 0x00, len(change_pin_data)]) + change_pin_data
    unblock_apdu = bytes([0x80, 0x22, 0x00, 0x00, len(unblock_pin_data)]) + unblock_pin_data

    encoded = {
        "source": "status-keycard 4.0 / 4.0.1 and keycard-go v4.0.2 b08c0f5f516e03c15671038426f3c700504454ba",
        "pin_length": 6,
        "puk_length": 12,
        "old_pin": OLD_PIN,
        "new_pin": NEW_PIN,
        "puk": PUK,
        "conflicting_new_pin": CONFLICTING_NEW_PIN,
        "change_pin": {
            "cla": "80",
            "ins": "21",
            "p1": "00",
            "p2": "00",
            "requires_verified_pin": True,
            "inner_apdu": change_apdu.hex(),
            "payload": change_pin_data.hex(),
            "response": "",
        },
        "unblock_pin": {
            "cla": "80",
            "ins": "22",
            "p1": "00",
            "p2": "00",
            "requires_pin_blocked": True,
            "inner_apdu": unblock_apdu.hex(),
            "payload": unblock_pin_data.hex(),
            "response": "",
        },
        "status_words": {
            "ok": "9000",
            "wrong_puk_2_left": "63c2",
            "wrong_puk_0_left": "63c0",
            "blocked": "6983",
            "conditions_not_satisfied": "6985",
            "wrong_data": "6a80",
            "incorrect_p1p2": "6a86",
        },
    }
    args.output.write_text(json.dumps(encoded, indent=2) + "\n")
    print(f"wrote {args.output}")


if __name__ == "__main__":
    main()
