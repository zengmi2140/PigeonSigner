#!/usr/bin/env python3
"""Regenerate the fixed Keycard Schnorr vector from the pinned sources.

The protocol facts come from the pinned applet and SDK; the account and signature
expectations come from the official BIP86 and BIP341 test vectors. The BIP39 seed is
derived here with hashlib, independently of the Rust product code.
"""
import argparse
import hashlib
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "ci"))
import keycard_fixture_sources as fixed_sources


def applet_assertions(applet: str, secp: str) -> None:
    assert "static final byte SIGN_P1_DERIVE = 0x01;" in applet
    assert "static final byte SIGN_BIP340_SCHNORR = 0x03;" in secp
    assert (
        "short signDataLen = (algo == SECP256k1.SIGN_BIP340_SCHNORR) ? "
        "(short) (MessageDigest.LENGTH_SHA_256 * 2) : MessageDigest.LENGTH_SHA_256;"
        in applet
    )
    assert "if (len < signDataLen) {" in applet
    assert "short pathLen = (short) (len - signDataLen);" in applet
    assert "updateDerivationPath(apduBuffer, signDataLen, pathLen);" in applet
    assert (
        "signHash(algo, crypto, secp256k1.tmpECPrivateKey, apduBuffer, SIGN_HASH_OFF, apduBuffer, sigOff);"
        in applet
    )
    # The signature template wraps the untweaked derived public key and the raw signature.
    assert "apduBuffer[OFFSET_CDATA] = TLV_SIGNATURE_TEMPLATE;" in applet
    assert "apduBuffer[(short)(OFFSET_CDATA + 3)] = TLV_PUB_KEY;" in applet
    assert "apduBuffer[(short)(OFFSET_CDATA + 1)] = (byte) 0x81;" in applet
    # BIP340 signs hash || tweak: the tweak follows the 32-byte digest.
    assert (
        "schnorrSign(crypto, key, data, dataOff, data, (short)(dataOff + MessageDigest.LENGTH_SHA_256), out, outOff);"
        in secp
    )
    assert "static final byte TLV_RAW_SIGNATURE = (byte) 0x88;" in secp
    assert "out[outOff] = TLV_RAW_SIGNATURE;" in secp
    assert "out[(short)(outOff + 1)] = (byte) 64;" in secp
    # BIP340 key normalization: negate the private key while its public key has odd Y.
    assert "if ((crypto.scratch[(short)(SCHNORR_PUB_OFF + 64)] & (byte) 0x01) == (byte) 1) {" in secp
    assert (
        "crypto.bigMath.modSub(crypto.scratch, (short) (SCHNORR_PUB_OFF + 33), (short) 32, key, keyOff, (short) 32, SECP256K1_R, (short) 0, (short) 32);"
        in secp
    )
    assert "crypto.bigMath.modAdd(crypto.scratch, SCHNORR_SK_OFF, (short) 32, tweak, tweakOff, (short) 32, SECP256K1_R, (short) 0, (short) 32);" in secp


def sdk_assertions(command_set: str, constants: str, signature: str) -> None:
    assert "P2SignBIP340Schnorr  = 0x03" in constants
    assert "P1SignDerive              = 0x01" in constants
    taproot = command_set.split("func (cs *CommandSet) SignBIP341Schnorr(", 1)[1].split("\n}\n", 1)[0]
    assert "if len(hash) != 32 {" in taproot
    assert "if len(tweak) != 32 {" in taproot
    assert "data = append(data, hash...)" in taproot
    assert "data = append(data, tweak...)" in taproot
    assert "return cs.SignWithPathAndAlgo(data, path, P2SignBIP340Schnorr)" in taproot
    path = command_set.split("func (cs *CommandSet) SignWithPathAndAlgo(", 1)[1].split("\n}\n", 1)[0]
    assert "if len(data) == 32 {" in path
    assert "data = append(data, make([]byte, 32)...)" in path
    assert "cmdData = append(cmdData, data...)" in path
    assert "cmdData = append(cmdData, kp.Data()...)" in path
    assert "p1 := uint8(kp.Source()) | P1SignDerive" in path
    assert "r.NextTagIs(tlv.TLV_SIGNATURE_TEMPLATE)" in signature
    assert "r.NextTagIs(TagSchnorrSignature)" in signature
    assert "isSchnorr := r.NextTagIs(TagSchnorrSignature)" in signature


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("output", nargs="?", type=Path, default=Path(__file__).with_name("schnorr-vectors.json"))
    parser.add_argument("--cache-dir", type=Path, default=ROOT / fixed_sources.DEFAULT_CACHE)
    args = parser.parse_args()
    fixed_sources.verify_all(args.cache_dir, repo_root=ROOT)

    for version in ("4.0", "4.0.1"):
        applet = (args.cache_dir / f"status-keycard-{version}/src/main/java/im/status/keycard/KeycardApplet.java").read_text()
        secp = (args.cache_dir / f"status-keycard-{version}/src/main/java/im/status/keycard/Secp256k1.java").read_text()
        applet_assertions(applet, secp)

    sdk = args.cache_dir / "keycard-go-v4.0.2"
    sdk_assertions(
        (sdk / "command_set.go").read_text(),
        (sdk / "constants.go").read_text(),
        (sdk / "types/signature.go").read_text(),
    )

    bip86 = json.loads((ROOT / "test-vectors/bip/bip86.json").read_text())
    first = next(a for a in bip86["addresses"] if a["path"] == "m/86h/0h/0h/0/0")
    seed = hashlib.pbkdf2_hmac("sha512", bip86["mnemonic"].encode(), b"mnemonic", 2048, 64)
    assert len(seed) == 64

    bip341 = json.loads((ROOT / "test-vectors/psbt/bip341.json").read_text())
    case = bip341["keyPathSpending"][0]["inputSpending"][0]
    internal = case["intermediary"]["internalPubkey"]
    public = next(
        entry
        for entry in bip341["scriptPubKey"]
        if entry["given"].get("internalPubkey") == internal and entry["given"].get("scriptTree") is None
    )
    encoded = {
        "schema": "oms-keycard-schnorr-v1",
        "source": "BIP86 and BIP341 test vectors; status-keycard 4.0 / 4.0.1; keycard-go v4.0.2 b08c0f5f516e03c15671038426f3c700504454ba",
        "scope": "Public official vectors only; never fund these keys",
        "bip86": {
            "mnemonic": bip86["mnemonic"],
            "passphrase": bip86["passphrase"],
            "seed_hex": seed.hex(),
            "account_path": bip86["account_path"],
            "child_path": first["path"],
            "internal_key": first["internal_key_hex"],
            "output_key": first["output_key_hex"],
            "address": first["address"],
        },
        "bip341": {
            "internal_key": internal,
            "tweak": case["intermediary"]["tweak"],
            "tweaked_private_key": case["intermediary"]["tweakedPrivkey"],
            "sighash": case["intermediary"]["sigHash"],
            "signature": case["expected"]["witness"][0][:128],
            "sighash_type": case["expected"]["witness"][0][128:],
            "output_key": public["intermediary"]["tweakedPubkey"],
            "script_pub_key": public["expected"]["scriptPubKey"],
            "address": public["expected"]["bip350Address"],
        },
        "commands": {
            "sign": {
                "header": "00c00103",
                "sighash_length": 32,
                "tweak_length": 32,
                "data_layout": "32-byte sighash, 32-byte TapTweak, then path components",
                "max_path_depth": 10,
            },
            "response": {
                "template_tag": "0xa0",
                "length_form": "0x81",
                "public_key_tag": "0x80",
                "public_key_length": 65,
                "public_key": "untweaked derived key",
                "signature_tag": "0x88",
                "signature_length": 64,
                "signature": "BIP340 R||S",
            },
        },
        "applet": {
            "schnorr_p2": "03",
            "data_length": "64 + 4 * path depth",
            "normalization": "negate the private key while its public key has odd Y, add the tweak, then normalize again",
            "sw_conditions_not_satisfied": "6985",
            "sw_wrong_data": "6a80",
            "sw_wrong_p1p2": "6a86",
        },
    }
    args.output.write_text(json.dumps(encoded, indent=2) + "\n")
    print(f"wrote {args.output}")


if __name__ == "__main__":
    main()
