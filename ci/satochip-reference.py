#!/usr/bin/env python3
"""External pysatochip judge; invoked only by the ignored Rust hardware test.

Select --profile 0.12 (pysatochip v0.12.6 via PYTHONPATH) or
--profile 0.16 (v0.18.5 in the verified upstream cache). The reference tool
necessarily handles the test PIN in Python; this is outside the product's
Rust secret boundary and does not claim complete upstream memory erasure.
PIN is accepted only over a private pipe, never arguments, environment or logs.
"""
import argparse
import importlib.machinery
import json
import os
from pathlib import Path

import hashlib
import logging
import sys
import time

logging.disable(logging.CRITICAL)


def select_runtime(profile):
    root = Path(__file__).resolve().parent.parent
    if profile == "0.16":
        manifest = root / "test-vectors/satochip/v0.16/sources.json"
        cache = Path(os.environ.get("OMS_UPSTREAM_SRC_DIR", root / "build/upstream-src"))
        sys.path.insert(0, str(cache / "pysatochip-49d1100"))
    else:
        manifest = root / "test-vectors/satochip/sources.json"
    source = next(s for s in json.loads(manifest.read_text())["sources"] if s["project"] == "pysatochip")
    package = importlib.machinery.PathFinder.find_spec("pysatochip", sys.path)
    if package is None or not package.submodule_search_locations:
        raise RuntimeError("pinned pysatochip runtime not found")
    directory = Path(next(iter(package.submodule_search_locations))).parent
    for entry in source["files"]:
        if hashlib.sha256((directory / entry["path"]).read_bytes()).hexdigest() != entry["sha256"]:
            raise RuntimeError("pysatochip source digest mismatch")
    return source["tag"]


def guard_pin_entry(connector):
    original = connector.card_verify_PIN_simple

    def refuse_automatic_pin(*args, **kwargs):
        raise RuntimeError("automatic PIN or channel retry disabled")

    def once(self, pin=None):
        if pin is None or getattr(self, "oms_pin_sent", False):
            refuse_automatic_pin()
        self.oms_pin_sent = True
        # Both reference versions may retry after channel loss. Stop before a second PIN.
        self.card_initiate_secure_channel = refuse_automatic_pin
        return original(self, pin)

    connector.card_verify_PIN = refuse_automatic_pin
    connector.card_verify_PIN_simple = once


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--profile", choices=("0.12", "0.16"), default="0.12")
    parser.add_argument("--check-runtime", action="store_true", help="verify pinned runtime files without importing or accessing a card")
    parser.add_argument("trusted", nargs="?")
    parser.add_argument("fingerprint", nargs="?")
    parser.add_argument("xpub", nargs="?")
    args = parser.parse_args()
    version = select_runtime(args.profile)
    if args.check_runtime:
        print(f"REFERENCE_RUNTIME_PASS {args.profile} {version}")
        return
    if not all((args.trusted, args.fingerprint, args.xpub)):
        parser.error("trusted, fingerprint and xpub are required for the card judge")
    from pysatochip.CardConnector import CardConnector
    from pysatochip.CardDataParser import CardDataParser
    from pysatochip.ecc import ECPubkey
    from ecdsa import SECP256k1, VerifyingKey
    from ecdsa.util import sigdecode_der

    trusted = bytes.fromhex(args.trusted)
    expected_fingerprint, expected_xpub = args.fingerprint, args.xpub
    original_init = CardDataParser.__init__

    def trusted_parser(self, *args, **kwargs):
        original_init(self, *args, **kwargs)
        self.authentikey = ECPubkey(trusted)
        self.authentikey_from_storage = self.authentikey
        self.authentikey_coordx = list(trusted[1:])

    CardDataParser.__init__ = trusted_parser
    guard_pin_entry(CardConnector)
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
        _, sw1, sw2, status = cc.card_get_status()
        expected = (0, 12, 0, 5) if args.profile == "0.12" else (0, 16, 0, 1)
        actual = tuple(status[key] for key in ("protocol_major_version", "protocol_minor_version", "applet_major_version", "applet_minor_version"))
        if (sw1, sw2) != (0x90, 0) or actual != expected:
            raise RuntimeError("reference card profile mismatch")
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
