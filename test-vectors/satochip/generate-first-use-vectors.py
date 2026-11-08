#!/usr/bin/env python3
"""Generate synthetic first-use Satochip vectors with the OpenSSL CLI.

Test-only values. The fresh negative Authentikey private key is created in a
temporary directory and discarded; it is not written to the vector file.
"""
import json
import pathlib
import subprocess
import tempfile

HERE = pathlib.Path(__file__).resolve().parent
OPENSSL = "openssl"


def run(args, data=None):
    return subprocess.run([OPENSSL, *args], input=data, check=True, capture_output=True).stdout


def openssl_version():
    return subprocess.run([OPENSSL, "version"], check=True, capture_output=True, text=True).stdout.strip()


def encrypt(key_hex, iv_hex, plaintext_hex):
    ciphertext = run(["enc", "-aes-128-cbc", "-K", key_hex, "-iv", iv_hex], bytes.fromhex(plaintext_hex))
    return iv_hex + len(ciphertext).to_bytes(2, "big").hex() + ciphertext.hex()


def iv_for(counter):
    return "a0a1a2a3a4a5a6a7a8a9aaab" + counter.to_bytes(4, "big").hex()


def fresh_authentikey_response():
    with tempfile.TemporaryDirectory() as tmp:
        tmp = pathlib.Path(tmp)
        key = tmp / "key.pem"
        run(["ecparam", "-name", "secp256k1", "-genkey", "-noout", "-out", str(key)])
        public_der = run(["ec", "-in", str(key), "-pubout", "-conv_form", "compressed", "-outform", "DER"])
        compressed = public_der[-33:]
        message = bytes.fromhex("0020") + compressed[1:]
        msg_path = tmp / "msg"
        msg_path.write_bytes(message)
        signature = run(["dgst", "-sha256", "-sign", str(key), str(msg_path)])
    plaintext = message + len(signature).to_bytes(2, "big") + signature
    return compressed.hex(), plaintext.hex()


def main():
    version = openssl_version()
    crypto = json.loads((HERE / "crypto-vectors.json").read_text())
    signer = json.loads((HERE / "signer-vectors.json").read_text())
    key = crypto["key_agreement_and_kdf"]["session_key"]
    accounts = signer["accounts"]

    approved = [
        (4, accounts["root"]["response_plaintext_test_only"], accounts["root"]["encrypted_response_counter_4"]),
        (4, signer["identity"]["authentikey_response_plaintext"], signer["identity"]["encrypted_authentikey_response_counter_4"]),
        (10, signer["signing"]["input_key_response_plaintext_test_only"], signer["signing"]["input_key_encrypted_response_counter_10"]),
        (12, signer["signing"]["signature_der"], signer["signing"]["signature_encrypted_response_counter_12"]),
    ]
    for counter, plaintext, expected in approved:
        if encrypt(key, iv_for(counter), plaintext) != expected:
            raise SystemExit("generator does not reproduce an approved signer-vectors.json response")

    other_key, other_plaintext = fresh_authentikey_response()
    if other_key == signer["identity"]["authentikey_public_key_compressed"]:
        raise SystemExit("fresh negative Authentikey collided with the approved identity")

    vectors = {
        "schema": "oms-satochip-first-use-v1",
        "source": {
            "generator": f"test-vectors/satochip/generate-first-use-vectors.py using {version} enc/ecparam/dgst",
            "reproduction_check": "Before emitting new values, the generator re-encrypts the approved root, Authentikey, input-key and signature responses and requires byte equality with signer-vectors.json.",
            "scope": "Synthetic responses for the session first-use channel after VERIFY_PIN (counter 1) and BIP32_GET_AUTHENTIKEY (counter 3/4). Not a BIP32 derivation or real-card oracle.",
            "negative_authentikey": "Fresh OpenSSL secp256k1 key; the private key was discarded after signing its X-only Authentikey response."
        },
        "counter_layout": [
            "VERIFY_PIN request 1, no encrypted response",
            "BIP32_GET_AUTHENTIKEY request 3, response 4 (signer-vectors identity)",
            "root extended key request 5, response 6",
            "account extended key request 7, response 8",
            "parent extended key request 9, response 10",
            "signing input key request 11, response 12",
            "SIGN_TRANSACTION_HASH request 13, response 14"
        ],
        "account_read": {
            "root_encrypted_response_counter_6": encrypt(key, iv_for(6), accounts["root"]["response_plaintext_test_only"]),
            "account_encrypted_response_counter_8": encrypt(key, iv_for(8), accounts["account"]["response_plaintext_test_only"]),
            "parent_encrypted_response_counter_10": encrypt(key, iv_for(10), accounts["parent"]["response_plaintext_test_only"])
        },
        "signing": {
            "input_key_encrypted_response_counter_12": encrypt(key, iv_for(12), signer["signing"]["input_key_response_plaintext_test_only"]),
            "signature_encrypted_response_counter_14": encrypt(key, iv_for(14), signer["signing"]["signature_der"])
        },
        "mismatched_identity": {
            "purpose": "A validly self-signed Authentikey that did not sign the handshake in crypto-vectors.json; first-use binding must reject it and close.",
            "authentikey_public_key_compressed": other_key,
            "authentikey_response_plaintext": other_plaintext,
            "encrypted_authentikey_response_counter_4": encrypt(key, iv_for(4), other_plaintext)
        }
    }
    (HERE / "first-use-vectors.json").write_text(json.dumps(vectors, indent=2) + "\n")


if __name__ == "__main__":
    main()
