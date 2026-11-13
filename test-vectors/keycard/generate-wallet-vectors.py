#!/usr/bin/env python3
"""Regenerate the fixed BIP39 wallet vector from the pinned Keycard sources.

The account expectations come from the official BIP84 test vectors. The seed is derived
here with hashlib's PBKDF2-HMAC-SHA512, independently of the Rust product code; the Rust
tests then require the approved bitcoin crate and the scripted card to reproduce exactly
these public fields.
"""
import argparse
import hashlib
import json
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "ci"))
import keycard_fixture_sources as fixed_sources

B58_ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
ZPUB_VERSION = bytes.fromhex("04b24746")
XPUB_VERSION = bytes.fromhex("0488b21e")


def base58check_decode(text):
    number = 0
    for char in text:
        number = number * 58 + B58_ALPHABET.index(char)
    raw = number.to_bytes(82, "big")
    payload, checksum = raw[:78], raw[78:]
    assert hashlib.sha256(hashlib.sha256(payload).digest()).digest()[:4] == checksum, text
    assert payload[:4] == ZPUB_VERSION, text
    return payload


def base58check_encode(payload):
    checksum = hashlib.sha256(hashlib.sha256(payload).digest()).digest()[:4]
    number = int.from_bytes(payload + checksum, "big")
    text = ""
    while number:
        number, digit = divmod(number, 58)
        text = B58_ALPHABET[digit] + text
    padding = len(payload + checksum) - len((payload + checksum).lstrip(b"\x00"))
    return "1" * padding + text


def standard_xpub(text):
    payload = base58check_decode(text)
    assert payload[:4] == ZPUB_VERSION
    return base58check_encode(XPUB_VERSION + payload[4:])


def payload_fields(text):
    payload = base58check_decode(text)
    return {
        "public_key": payload[45:78].hex(),
        "chain_code": payload[13:45].hex(),
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("output", nargs="?", type=Path, default=Path(__file__).with_name("wallet-vectors.json"))
    parser.add_argument("--cache-dir", type=Path, default=ROOT / fixed_sources.DEFAULT_CACHE)
    args = parser.parse_args()
    fixed_sources.verify_all(args.cache_dir, repo_root=ROOT)

    for version in ("4.0", "4.0.1"):
        applet = (args.cache_dir / f"status-keycard-{version}/src/main/java/im/status/keycard/KeycardApplet.java").read_text()
        assert "static final byte INS_LOAD_KEY = (byte) 0xD0;" in applet
        assert "static final byte LOAD_KEY_P1_SEED = 0x03;" in applet
        assert "static final short CHAIN_CODE_SIZE = 32;" in applet
        assert "static final short KEY_UID_LENGTH = 32;" in applet
        assert "static final short BIP39_SEED_SIZE = CHAIN_CODE_SIZE * 2;" in applet
        assert "static final short BIP32_MIN_SEED_SIZE = 16;" in applet
        assert "static final short BIP32_MAX_SEED_SIZE = BIP39_SEED_SIZE;" in applet
        load_key = applet.split("private void loadKey(APDU apdu)", 1)[1].split("private void generateKeyUIDAndPrepareResponse", 1)[0]
        assert "if (!pin.isValidated())" in load_key
        assert "ISO7816.SW_CONDITIONS_NOT_SATISFIED" in load_key
        assert "case LOAD_KEY_P1_SEED:" in load_key
        assert "loadSeed(apduBuffer, SEED_BIP32);" in load_key
        assert "ISO7816.SW_INCORRECT_P1P2" in load_key
        assert "secureChannel.respond(apdu, KEY_UID_LENGTH, ISO7816.SW_NO_ERROR);" in load_key
        seed = applet.split("private void loadSeed(byte[] apduBuffer, byte seedType)", 1)[1].split("private void updateDerivationPath", 1)[0]
        assert "(seedLen < BIP32_MIN_SEED_SIZE) || (seedLen > BIP32_MAX_SEED_SIZE)" in seed
        assert "ISO7816.SW_WRONG_DATA" in seed
        assert "crypto.bip32MasterFromSeed(Crypto.KEY_BITCOIN_SEED" in seed
        uid = applet.split("private void generateKeyUIDAndPrepareResponse", 1)[1].split("private void loadKeyPair", 1)[0]
        assert "crypto.sha256.doFinal(apduBuffer, (short) 0, pubLen, keyUID, (short) 0);" in uid
        assert "Util.arrayCopy(keyUID, (short) 0, apduBuffer, OFFSET_CDATA, KEY_UID_LENGTH);" in uid

    sdk = (args.cache_dir / "keycard-go-v4.0.2/command_set.go").read_text()
    load_seed = sdk.split("func (cs *CommandSet) LoadSeed(", 1)[1].split("\n}\n", 1)[0]
    assert "cs.sendProtected(InsLoadKey, P1LoadKeySeed, 0, seed)" in load_seed
    assert "return resp.Data, nil" in load_seed
    constants = (args.cache_dir / "keycard-go-v4.0.2/constants.go").read_text()
    assert "InsLoadKey              = 0xD0" in constants
    assert "P1LoadKeySeed       = 0x03" in constants

    bip84 = json.loads((ROOT / "test-vectors/bip/bip84.json").read_text())
    assert bip84["passphrase"] == ""
    assert bip84["account_path"] == "m/84h/0h/0h"
    root = payload_fields(bip84["root_zpub"])
    account = payload_fields(bip84["account_zpub"])
    child = next(a for a in bip84["addresses"] if a["path"] == "m/84h/0h/0h/0/0")

    seed = hashlib.pbkdf2_hmac("sha512", bip84["mnemonic"].encode(), b"mnemonic", 2048, 64)
    assert len(seed) == 64
    compressed = bytes.fromhex(root["public_key"])
    der = bytes.fromhex("3036301006072a8648ce3d020106052b8104000a032200") + compressed
    public_der = subprocess.run(
        ["openssl", "ec", "-pubin", "-inform", "DER", "-outform", "DER", "-conv_form", "uncompressed"],
        input=der, capture_output=True, check=True,
    ).stdout
    uncompressed = public_der[-65:]
    assert len(uncompressed) == 65 and uncompressed[0] == 4
    key_uid = hashlib.sha256(uncompressed).hexdigest()

    encoded = {
        "schema": "oms-keycard-wallet-v1",
        "source": "BIP84 test vectors; status-keycard 4.0 / 4.0.1; keycard-go v4.0.2 b08c0f5f516e03c15671038426f3c700504454ba",
        "scope": "Public official vectors only; never fund these keys",
        "mnemonic": bip84["mnemonic"],
        "passphrase": bip84["passphrase"],
        "seed_hex": seed.hex(),
        "root": root,
        "account": {"path": bip84["account_path"], **account, "xpub": standard_xpub(bip84["account_zpub"])},
        "child": {"path": child["path"], "public_key": child["pubkey_hex"]},
        "key_uid": key_uid,
        "commands": {
            "load_key": {"cla": "80", "ins": "d0", "p1": "03", "p2": "00", "data": seed.hex()},
            "status": {"cla": "80", "ins": "f2", "p1": "00", "p2": "00"},
        },
        "applet": {
            "min_seed": 16,
            "max_seed": 64,
            "key_uid_len": 32,
            "sw_conditions_not_satisfied": "6985",
            "sw_wrong_data": "6a80",
            "sw_incorrect_p1p2": "6a86",
        },
    }
    args.output.write_text(json.dumps(encoded, indent=2) + "\n")
    print(f"wrote {args.output}")


if __name__ == "__main__":
    main()
