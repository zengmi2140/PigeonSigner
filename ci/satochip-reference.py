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
import inspect
import logging
import subprocess
import sys
import time

logging.disable(logging.CRITICAL)


def create_satochip_connector(connector_type):
    """Create the pinned client without passing options absent from old releases."""
    parameters = inspect.signature(connector_type).parameters
    options = {"loglevel": logging.CRITICAL}
    if "card_filter" in parameters:
        options["card_filter"] = "satochip"
    return connector_type(**options)


def select_source(profile):
    root = Path(__file__).resolve().parent.parent
    manifest = (root / "test-vectors/satochip/v0.16/sources.json"
                if profile == "0.16" else root / "test-vectors/satochip/sources.json")
    sources = [s for s in json.loads(manifest.read_text())["sources"] if s["project"] == "pysatochip"]
    if len(sources) != 1:
        raise RuntimeError(f"expected one pysatochip source for profile {profile}")
    return sources[0]


def select_runtime(profile):
    root = Path(__file__).resolve().parent.parent
    source = select_source(profile)
    if "cache_subdir" in source:
        cache = Path(os.environ.get("OMS_UPSTREAM_SRC_DIR", root / "build/upstream-src"))
        runtime_root = cache / source["cache_subdir"]
        if not runtime_root.is_dir():
            raise RuntimeError(f"pinned {profile} runtime cache not found: {runtime_root}")
        sys.path.insert(0, str(runtime_root))
    package = importlib.machinery.PathFinder.find_spec("pysatochip", sys.path)
    if package is None or not package.submodule_search_locations:
        raise RuntimeError("pinned pysatochip runtime not found")
    directory = Path(next(iter(package.submodule_search_locations))).parent
    if "cache_subdir" in source and directory.resolve() != runtime_root.resolve():
        raise RuntimeError(f"pysatochip profile selected the wrong cache: {directory}")
    git_dir = directory / ".git"
    if not git_dir.exists():
        raise RuntimeError("pinned pysatochip source metadata not found")
    commit = subprocess.check_output(
        ["git", "-C", str(directory), "rev-parse", "HEAD"], text=True).strip()
    if commit != source["commit"]:
        raise RuntimeError("pysatochip source commit mismatch")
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


def wait_for_channel(cc, profile="0.16"):
    # 0.18.5 selects and reads status in its monitor thread, but opens the
    # secure channel lazily. Finish that read-only bootstrap before the PIN
    # guard forbids channel recovery. 0.12.6 may already have opened it.
    for _ in range(100):
        if profile == "0.12":
            # The old monitor opens its own channel: never race its handshake.
            if cc.sc is not None and cc.sc.initialized_secure_channel:
                return
        elif cc.card_present and cc.needs_secure_channel is not None:
            if cc.sc is None or not cc.sc.initialized_secure_channel:
                cc.card_initiate_secure_channel()
            return
        time.sleep(0.1)
    raise RuntimeError("reference card not ready")


def reset_once(cc, trusted):
    # Bind this irreversible command to the card used by the Rust judge.
    # Never recover/replay even the identity read after channel loss.
    def refuse_recovery(*args, **kwargs):
        raise RuntimeError("reset channel recovery disabled")
    cc.card_initiate_secure_channel = refuse_recovery
    actual = cc.card_export_authentikey().get_public_key_bytes(compressed=True)
    if actual != trusted:
        raise RuntimeError("cleanup card identity mismatch; nothing erased")
    _, sw1, sw2 = cc.card_reset_factory_v3()
    if (sw1, sw2) != (0x90, 0):
        raise RuntimeError("reset result unknown; do not resend")
    _, sw1, sw2, status = cc.card_get_status()
    if (sw1, sw2) != (0x90, 0) or status["setup_done"] or status["is_seeded"]:
        raise RuntimeError("blank state not confirmed; do not resend")


def reset_public_test_card(trusted):
    if os.environ.get("OMS_P8_PHYSICAL_CARD") != "initialize-public-fixture-and-reset":
        raise RuntimeError("explicit test-card reset consent required")
    from smartcard.System import readers
    if len(readers()) != 1 or "ACR39U" not in str(readers()[0]):
        raise RuntimeError("exactly one ACR39U reader required")
    from pysatochip.CardConnector import CardConnector
    from pysatochip.ecc import ECPubkey
    if len(trusted) != 33:
        raise RuntimeError("expected test-card identity required")
    guard_pin_entry(CardConnector)
    cc = create_satochip_connector(CardConnector)
    try:
        cc.parser.authentikey = ECPubkey(trusted)
        cc.parser.authentikey_from_storage = cc.parser.authentikey
        cc.parser.authentikey_coordx = list(trusted[1:])
        wait_for_channel(cc)
        _, sw1, sw2, status = cc.card_get_status()
        if (sw1, sw2) != (0x90, 0) or tuple(status[k] for k in (
                "protocol_major_version", "protocol_minor_version", "applet_major_version", "applet_minor_version")) != (0, 16, 0, 1):
            raise RuntimeError("reset profile mismatch")
        reset_once(cc, trusted)
        print("REFERENCE_RESET_ONCE_AND_BLANK_READBACK_PASS")
    finally:
        cc.cardmonitor.deleteObserver(cc.cardobserver)
        cc.card_disconnect()


def load_public_account(path):
    """Read the independent public account used by the card judge."""
    with Path(path).open(encoding="utf-8") as stream:
        account = json.load(stream)
    if not isinstance(account, dict) or account.get("path") not in ("m/84'/1'/0'", "m/84h/1h/0h"):
        raise ValueError("invalid public account")
    trusted = account.get("authentikey")
    fingerprint = account.get("master_fingerprint")
    xpub = account.get("tpub")
    if not all(isinstance(value, str) for value in (trusted, fingerprint, xpub)):
        raise ValueError("invalid public account")
    try:
        key_bytes = bytes.fromhex(trusted)
        fingerprint_bytes = bytes.fromhex(fingerprint)
    except ValueError:
        raise ValueError("invalid public account") from None
    if (len(key_bytes) != 33 or key_bytes[0] not in (2, 3)
            or len(fingerprint_bytes) != 4 or not xpub.startswith("tpub")
            or not xpub.isascii() or not xpub.isalnum()):
        raise ValueError("invalid public account")
    return trusted, fingerprint, xpub


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--profile", choices=("0.12", "0.16"), default="0.12")
    parser.add_argument("--check-runtime", action="store_true", help="verify pinned runtime files without importing or accessing a card")
    parser.add_argument("--verify-signatures", action="store_true", help="independently verify public Rust signature records from stdin; no card access")
    account_or_reset = parser.add_mutually_exclusive_group()
    account_or_reset.add_argument("--account-file", help="read the independent public account JSON for the card judge")
    account_or_reset.add_argument("--reset-public-test-card", action="store_true", help="DESTRUCTIVE: owner-authorized 0.16 ACR39U test-card cleanup, requires OMS_P8_PHYSICAL_CARD consent")
    parser.add_argument("trusted", nargs="?")
    parser.add_argument("fingerprint", nargs="?")
    parser.add_argument("xpub", nargs="?")
    args = parser.parse_args()
    if args.account_file:
        if args.check_runtime or args.verify_signatures or any((args.trusted, args.fingerprint, args.xpub)):
            parser.error("--account-file is only valid for the card judge without positional account values")
        args.trusted, args.fingerprint, args.xpub = load_public_account(args.account_file)
    version = select_runtime(args.profile)
    if args.check_runtime:
        print(f"REFERENCE_RUNTIME_PASS {args.profile} {version}")
        return
    if args.verify_signatures:
        verify_signature_records(json.load(sys.stdin))
        return
    if args.reset_public_test_card:
        if args.profile != "0.16":
            raise RuntimeError("only the 0.16 test card may be reset")
        if args.trusted is None:
            parser.error("expected test-card Authentikey is required for cleanup")
        reset_public_test_card(bytes.fromhex(args.trusted))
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
        cc = create_satochip_connector(CardConnector)
        wait_for_channel(cc, args.profile)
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


def verify_signature_records(records):
    from ecdsa import SECP256k1, VerifyingKey, BadSignatureError
    from ecdsa.util import sigdecode_der
    digest = hashlib.sha256(b"Open Mobile Signer stage 4 shared digest").digest()
    if len(records) != 3:
        raise RuntimeError("expected three public signature records")
    for record in records:
        key = VerifyingKey.from_string(bytes.fromhex(record["public_key"]), curve=SECP256k1)
        signature = bytes.fromhex(record["signature"])
        if not key.verify_digest(signature, digest, sigdecode=sigdecode_der):
            raise RuntimeError("Rust signature invalid")
        damaged = bytearray(digest)
        damaged[0] ^= 1
        try:
            key.verify_digest(signature, bytes(damaged), sigdecode=sigdecode_der)
        except BadSignatureError:
            continue
        raise RuntimeError("negative signature judge accepted a changed digest")
    print("RUST_SIGNATURES_INDEPENDENTLY_VERIFIED 3; CHANGED_DIGEST_REJECTED 3")


if __name__ == "__main__":
    try:
        main()
    except Exception:
        sys.exit(1)
