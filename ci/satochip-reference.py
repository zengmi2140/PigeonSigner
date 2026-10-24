#!/usr/bin/env python3
"""External pysatochip judge; invoked only by the ignored Rust hardware test.

Use the pinned pysatochip v0.12.6 runtime via PYTHONPATH. The reference tool
necessarily handles the test PIN in Python; this is outside the product's
Rust secret boundary and does not claim complete upstream memory erasure.
PIN is accepted only over a private pipe, never arguments, environment or logs.
"""
import hashlib
import logging
import sys
import time

logging.disable(logging.CRITICAL)
from pysatochip.CardConnector import CardConnector
from pysatochip.CardDataParser import CardDataParser
from pysatochip.ecc import ECPubkey
from ecdsa import SECP256k1, VerifyingKey
from ecdsa.util import sigdecode_der


def main():
    trusted = bytes.fromhex(sys.argv[1])
    expected_fingerprint, expected_xpub = sys.argv[2:4]
    original_init = CardDataParser.__init__

    def trusted_parser(self, *args, **kwargs):
        original_init(self, *args, **kwargs)
        self.authentikey = ECPubkey(trusted)
        self.authentikey_from_storage = self.authentikey
        self.authentikey_coordx = list(trusted[1:])

    def refuse_automatic_pin(self):
        raise RuntimeError("automatic PIN retry disabled")

    CardDataParser.__init__ = trusted_parser
    CardConnector.card_verify_PIN = refuse_automatic_pin
    pin = bytearray(sys.stdin.buffer.readline(18))
    if pin.endswith(b"\n"):
        del pin[-1:]
    cc = None
    try:
        cc = CardConnector(loglevel=logging.CRITICAL)
        for _ in range(100):
            if cc.sc is not None and cc.sc.initialized_secure_channel:
                break
            time.sleep(0.1)
        else:
            raise RuntimeError("reference channel not ready")
        cc.card_verify_PIN_simple(bytes(pin))
        master, _ = cc.card_bip32_get_extendedkey("m")
        fingerprint = hashlib.new("ripemd160", hashlib.sha256(
            master.get_public_key_bytes(compressed=True)).digest()).digest()[:4].hex()
        if fingerprint != expected_fingerprint:
            raise RuntimeError("reference master fingerprint differs")
        xpub = cc.card_bip32_get_xpub("m/84'/1'/0'", "standard", False)
        if xpub != expected_xpub:
            raise RuntimeError("reference account differs")
        digest = hashlib.sha256(b"Open Mobile Signer stage 4 shared digest").digest()
        results = []
        for path in ("m/84'/1'/0'/0/0", "m/84'/1'/0'/0/1", "m/84'/1'/0'/1/2"):
            key, chain = cc.card_bip32_get_extendedkey(path)
            signature, sw1, sw2 = cc.card_sign_transaction_hash(0xFF, list(digest), None)
            if (sw1, sw2) != (0x90, 0):
                raise RuntimeError("reference signing rejected")
            verifying_key = VerifyingKey.from_string(
                key.get_public_key_bytes(compressed=False)[1:], curve=SECP256k1)
            if not verifying_key.verify_digest(bytes(signature), digest, sigdecode=sigdecode_der):
                raise RuntimeError("reference signature invalid")
            results.append(" ".join((path, key.get_public_key_bytes(compressed=True).hex(),
                                    bytes(chain).hex(), bytes(signature).hex())))
        print("REFERENCE_ACCOUNT_AND_SIGNATURE_PASS")
        print("\n".join(results))
    finally:
        pin[:] = bytes(len(pin))
        if cc is not None:
            cc.cardmonitor.deleteObserver(cc.cardobserver)
            cc.card_disconnect()


if __name__ == "__main__":
    try:
        main()
    except Exception:
        sys.exit(1)
