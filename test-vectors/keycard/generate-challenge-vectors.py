#!/usr/bin/env python3
"""Regenerate the fixed GET CHALLENGE vector from the pinned Keycard sources.

The vector records protocol facts only: the inner command the applet accepts, the byte
counts it allows and the status word it answers for a bad length. It says nothing about
the quality of the card's random number generator.
"""
import argparse
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "ci"))
import keycard_fixture_sources as fixed_sources

CHALLENGE_LEN = 32


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("output", nargs="?", type=Path, default=Path(__file__).with_name("challenge-vectors.json"))
    parser.add_argument("--cache-dir", type=Path, default=ROOT / fixed_sources.DEFAULT_CACHE)
    args = parser.parse_args()
    fixed_sources.verify_all(args.cache_dir, repo_root=ROOT)

    for version in ("4.0", "4.0.1"):
        root = args.cache_dir / f"status-keycard-{version}/src/main/java/im/status/keycard"
        applet = (root / "KeycardApplet.java").read_text()
        channel = (root / "SecureChannelV2.java").read_text()
        assert "static final byte INS_GET_CHALLENGE = (byte) 0x84;" in applet
        assert "static final short SC_MAX_PLAIN_LENGTH = 247;" in channel
        assert "static final short SC_MAX_RESPONSE_LENGTH = SC_MAX_PLAIN_LENGTH - 2;" in channel
        get_challenge = applet.split("private void getChallenge(APDU apdu)", 1)[1].split("private void", 1)[0]
        assert "short len = (short)(apduBuffer[ISO7816.OFFSET_P1] & 0xFF);" in get_challenge
        assert "if (len == 0)" in get_challenge
        assert "if (len > SecureChannelV2.SC_MAX_RESPONSE_LENGTH)" in get_challenge
        assert "ISO7816.SW_INCORRECT_P1P2" in get_challenge
        assert "crypto.random.generateData(apduBuffer, OFFSET_CDATA, len);" in get_challenge
        assert "secureChannel.respond(apdu, len, ISO7816.SW_NO_ERROR);" in get_challenge
        secured = applet.split("private void processSecured(APDU apdu)", 1)[1].split("private void", 1)[0]
        before_pin = secured.split("switch (apduBuffer[ISO7816.OFFSET_INS])", 1)[0]
        assert "if (pin == null)" in before_pin
        assert "INS_GET_CHALLENGE" in before_pin and "getChallenge(apdu);" in before_pin
        after_pin = secured.split("switch (apduBuffer[ISO7816.OFFSET_INS])", 1)[1]
        assert "case INS_GET_CHALLENGE:" in after_pin

    constants = (args.cache_dir / "keycard-go-v4.0.2/constants.go").read_text()
    assert "InsGetChallenge         = 0x84" in constants
    platform = (args.cache_dir / "keycard-go-v4.0.2/globalplatform/commands.go").read_text()
    assert "ClaGp      = 0x80" in platform
    commands = (args.cache_dir / "keycard-go-v4.0.2/commands.go").read_text()
    builder = commands.split("func NewCommandGetChallenge(length uint8) *apdu.Command {", 1)[1].split("\n}", 1)[0]
    assert "globalplatform.ClaGp," in builder
    assert "InsGetChallenge," in builder
    assert "length," in builder
    assert "[]byte{}," in builder
    sdk = (args.cache_dir / "keycard-go-v4.0.2/command_set.go").read_text()
    get_challenge = sdk.split("func (cs *CommandSet) GetChallenge(length uint8) ([]byte, error) {", 1)[1].split("\n}\n", 1)[0]
    assert "cs.sendProtected(InsGetChallenge, length, 0, nil)" in get_challenge
    assert "return resp.Data, nil" in get_challenge

    inner = bytes([0x80, 0x84, CHALLENGE_LEN, 0x00, 0x00])
    encoded = {
        "schema": "oms-keycard-challenge-v1",
        "source": "status-keycard 4.0 / 4.0.1; keycard-go v4.0.2 b08c0f5f516e03c15671038426f3c700504454ba",
        "scope": "Command shape and applet facts only; no claim about the card's randomness",
        "command": {
            "cla": "80",
            "ins": "84",
            "p1": f"{CHALLENGE_LEN:02x}",
            "p2": "00",
            "lc": "00",
            "data": "",
            "inner_apdu": inner.hex(),
        },
        "response": {"length": CHALLENGE_LEN},
        "length": {"min": 1, "max": 245, "applet_max_plain": 247, "status_word": "6a86"},
        "behaviour": {
            "requires_secure_channel": True,
            "requires_pin": False,
            "available_before_init": True,
        },
    }
    args.output.write_text(json.dumps(encoded, indent=2) + "\n")
    print(f"wrote {args.output}")


if __name__ == "__main__":
    main()
