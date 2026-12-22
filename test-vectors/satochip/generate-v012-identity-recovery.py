#!/usr/bin/env python3
"""Generate Satochip 0.12 zero-PIN identity recovery vectors.

The first handshake is the approved payload in crypto-vectors.json. Later
handshakes use card ephemeral keys derived from public labels and OpenSSL
deterministic ECDSA (RFC 6979), so two runs are byte-identical. Recovery
candidates come from the secp256k1 arithmetic below and every candidate is
checked with OpenSSL. No project code runs. All values are public test data.

usage: generate-v012-identity-recovery.py [output_file]
"""

import hashlib
import json
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
P = 2**256 - 2**32 - 977
N = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141
G = (0x79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798,
     0x483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8)
LABEL = "PigeonSigner/test-vector/satochip-v0.12-identity-recovery/"
SPKI_PREFIX = bytes.fromhex("3036301006072a8648ce3d020106052b8104000a032200")


def openssl(args):
    return subprocess.run(["openssl", *args], check=True, capture_output=True).stdout


def add(a, b):
    if a is None:
        return b
    if b is None:
        return a
    if a[0] == b[0]:
        if (a[1] + b[1]) % P == 0:
            return None
        slope = 3 * a[0] * a[0] * pow(2 * a[1], -1, P)
    else:
        slope = (b[1] - a[1]) * pow(b[0] - a[0], -1, P)
    x = (slope * slope - a[0] - b[0]) % P
    return x, (slope * (a[0] - x) - a[1]) % P


def multiply(scalar, point):
    result = None
    while scalar:
        if scalar & 1:
            result = add(result, point)
        point = add(point, point)
        scalar >>= 1
    return result


def compress(point):
    return bytes([2 + (point[1] & 1)]) + point[0].to_bytes(32, "big")


def scalar_for(label):
    return int.from_bytes(hashlib.sha256((LABEL + label).encode()).digest(), "big") % (N - 1) + 1


def lv(data):
    return len(data).to_bytes(2, "big") + data


def der_int(value):
    data = value.to_bytes(value.bit_length() // 8 + 1, "big")
    return b"\x02" + bytes([len(data)]) + data


def der(r, s):
    body = der_int(r) + der_int(s)
    return b"\x30" + bytes([len(body)]) + body


def parse_der(signature):
    r_len = signature[3]
    r = int.from_bytes(signature[4:4 + r_len], "big")
    s = int.from_bytes(signature[6 + r_len:], "big")
    if der(r, s) != signature:
        raise SystemExit("signature is not strict DER")
    return r, s


def sign(tmp, scalar, message):
    key, digest = tmp / "key", tmp / "digest"
    key.write_bytes(bytes.fromhex("302e0201010420") + scalar.to_bytes(32, "big")
                    + bytes.fromhex("a00706052b8104000a"))
    digest.write_bytes(hashlib.sha256(message).digest())
    return parse_der(openssl(["pkeyutl", "-sign", "-keyform", "DER", "-inkey", str(key),
                              "-in", str(digest), "-pkeyopt", "digest:sha256",
                              "-pkeyopt", "nonce-type:1"]))


def verify(tmp, public_key, message, signature):
    key, digest, sig = tmp / "pub", tmp / "digest", tmp / "sig"
    key.write_bytes(SPKI_PREFIX + public_key)
    digest.write_bytes(hashlib.sha256(message).digest())
    sig.write_bytes(signature)
    openssl(["pkeyutl", "-verify", "-pubin", "-keyform", "DER", "-inkey", str(key),
             "-in", str(digest), "-sigfile", str(sig), "-pkeyopt", "digest:sha256"])


def split(response):
    fields, cursor = [], 0
    while cursor < len(response):
        end = cursor + 2 + int.from_bytes(response[cursor:cursor + 2], "big")
        fields.append((response[cursor + 2:end], end))
        cursor = end
    (_, _), (_, signed_end), (signature, _) = fields
    return response[:signed_end], signature


def candidates(tmp, response):
    message, signature = split(response)
    r, s = parse_der(signature)
    z = int.from_bytes(hashlib.sha256(message).digest(), "big")
    found = set()
    for x in (r, r + N):
        if x >= P:
            continue
        square = (pow(x, 3, P) + 7) % P
        y = pow(square, (P + 1) // 4, P)
        if y * y % P != square:
            continue
        for nonce_point in ((x, y), (x, P - y)):
            inverse = pow(r, -1, N)
            point = add(multiply(s * inverse % N, nonce_point),
                        multiply(-z * inverse % N, G))
            if point is not None:
                found.add(compress(point))
    for key in found:
        verify(tmp, key, message, signature)
    return found


def handshake(tmp, name, authentikey, high_s):
    card = scalar_for(name)
    head = lv(multiply(card, G)[0].to_bytes(32, "big"))
    signed = head + lv(der(*sign(tmp, card, head)))
    r, s = sign(tmp, authentikey, signed)
    if (s > N // 2) != high_s:
        s = N - s
    return signed + lv(der(r, s))


def main():
    output = Path(sys.argv[1]) if len(sys.argv) > 1 else HERE / "v012-identity-recovery.json"
    first = bytes.fromhex(json.loads((HERE / "crypto-vectors.json").read_text())["handshake"]["response_payload"])
    identity = json.loads((HERE / "signer-vectors.json").read_text())["identity"]["authentikey_public_key_compressed"]
    if compress(G).hex() != identity:
        raise SystemExit("approved identity is not the public key of test scalar 1")
    other = scalar_for("other-authentikey")
    with tempfile.TemporaryDirectory() as directory:
        tmp = Path(directory)
        responses = {
            "first": first,
            "second_low_s": handshake(tmp, "second", 1, False),
            "second_high_s": handshake(tmp, "second", 1, True),
            "other_card": handshake(tmp, "other-card", other, False),
        }
        keys = {name: candidates(tmp, value) for name, value in responses.items()}
    for name in ("second_low_s", "second_high_s"):
        if keys["first"] & keys[name] != {bytes.fromhex(identity)}:
            raise SystemExit(f"{name} does not isolate the approved identity")
    if keys["first"] & keys["other_card"]:
        raise SystemExit("different cards share a candidate")
    if len(keys["first"]) < 2:
        raise SystemExit("replaying the first handshake would not be ambiguous")
    version = openssl(["version"]).decode().strip()
    document = {
        "schema": "oms-satochip-v012-identity-recovery-v1",
        "source": {
            "generator": f"test-vectors/satochip/generate-v012-identity-recovery.py using {version} and CPython secp256k1 arithmetic",
            "first_handshake": "crypto-vectors.json handshake.response_payload",
            "scope": "Synthetic INIT_SECURE_CHANNEL responses for one connection. Not simulator or physical-card output.",
        },
        "authentikey_public_key_compressed": identity,
        "other_authentikey_public_key_compressed": compress(multiply(other, G)).hex(),
        "handshakes": {
            name: {"response_payload": value.hex(),
                   "candidates": sorted(key.hex() for key in keys[name])}
            for name, value in responses.items()
        },
        "cases": [
            {"name": "unique_low_s", "responses": ["first", "second_low_s"], "recovered": identity},
            {"name": "unique_high_s", "responses": ["first", "second_high_s"], "recovered": identity},
            {"name": "replayed_handshake_is_ambiguous", "responses": ["first", "first"], "recovered": None},
            {"name": "same_signature_with_flipped_s_is_ambiguous", "responses": ["second_low_s", "second_high_s"], "recovered": None},
            {"name": "card_changed_between_handshakes", "responses": ["first", "other_card"], "recovered": None},
        ],
    }
    for case in document["cases"]:
        left, right = (keys[name] for name in case["responses"])
        shared = left & right
        unique = next(iter(shared)).hex() if len(shared) == 1 else None
        if unique != case["recovered"]:
            raise SystemExit(f"{case['name']} does not match its contract")
    output.write_text(json.dumps(document, indent=2) + "\n")


if __name__ == "__main__":
    main()
