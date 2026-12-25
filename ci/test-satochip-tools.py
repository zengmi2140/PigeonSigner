#!/usr/bin/env python3
"""Opt-in desktop tool regression against pinned source/status fixtures; no card I/O."""
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parent.parent


class Tools(unittest.TestCase):
    @staticmethod
    def source_for(profile):
        manifest = ROOT / ("test-vectors/satochip/v0.16/sources.json"
                           if profile == "0.16" else "test-vectors/satochip/sources.json")
        sources = [s for s in json.loads(manifest.read_text())["sources"] if s["project"] == "pysatochip"]
        if len(sources) != 1:
            raise AssertionError(f"expected one pysatochip source for {profile}")
        return sources[0]

    def test_public_account_file_and_invalid_inputs(self):
        spec = importlib.util.spec_from_file_location("reference", ROOT / "ci/satochip-reference.py")
        reference = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(reference)
        account = {
            "authentikey": "02" + "11" * 32,
            "master_fingerprint": "12345678",
            "path": "m/84h/1h/0h",
            "tpub": "tpub1234",
        }
        with tempfile.TemporaryDirectory() as scratch:
            path = Path(scratch) / "account.json"
            path.write_text(json.dumps(account))
            self.assertEqual(reference.load_public_account(path),
                             (account["authentikey"], account["master_fingerprint"], account["tpub"]))
            for key, value in (("path", "m/86h/1h/0h"), ("authentikey", "zz"),
                               ("authentikey", "04" + "11" * 32),
                               ("master_fingerprint", "1234"), ("tpub", "xpub123"),
                               ("tpub", None)):
                path.write_text(json.dumps({**account, key: value}))
                with self.subTest(key=key, value=value), self.assertRaises(ValueError):
                    reference.load_public_account(path)
            path.write_text("{")
            with self.assertRaises(ValueError):
                reference.load_public_account(path)
            script = ROOT / "ci/satochip-reference.py"
            for options in (("--reset-public-test-card",), ("--check-runtime",),
                            ("--verify-signatures",), ("positional",)):
                result = subprocess.run([sys.executable, str(script), "--account-file", str(path), *options],
                                        capture_output=True, text=True)
                self.assertNotEqual(result.returncode, 0)
                self.assertNotIn("tpub1234", result.stdout + result.stderr)

    def test_cleanup_binds_identity_and_never_replays_unknown_reset(self):
        spec = importlib.util.spec_from_file_location("reference", ROOT / "ci/satochip-reference.py")
        reference = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(reference)
        expected = bytes.fromhex("0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")
        class Key:
            def get_public_key_bytes(self, compressed=True):
                return expected
        class Connector:
            resets = 0
            unknown = False
            def card_export_authentikey(self):
                return Key()
            def card_reset_factory_v3(self):
                self.resets += 1
                return [], 0x90 if not self.unknown else 0x6f, 0
            def card_get_status(self):
                return [], 0x90, 0, {"setup_done": False, "is_seeded": False}
        cc = Connector()
        with self.assertRaises(RuntimeError):
            reference.reset_once(cc, b"wrong card")
        self.assertEqual(cc.resets, 0)
        reference.reset_once(cc, expected)
        self.assertEqual(cc.resets, 1)
        with self.assertRaises(RuntimeError):
            cc.card_initiate_secure_channel()
        cc = Connector()
        cc.unknown = True
        with self.assertRaises(RuntimeError):
            reference.reset_once(cc, expected)
        self.assertEqual(cc.resets, 1)

    def test_connector_options_match_both_pinned_client_generations(self):
        spec = importlib.util.spec_from_file_location("reference", ROOT / "ci/satochip-reference.py")
        reference = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(reference)

        class LegacyConnector:
            def __init__(self, client=None, loglevel=None):
                self.client = client
                self.loglevel = loglevel

        class CurrentConnector:
            def __init__(self, client=None, loglevel=None, card_filter=None):
                self.client = client
                self.loglevel = loglevel
                self.card_filter = card_filter

        legacy = reference.create_satochip_connector(LegacyConnector)
        current = reference.create_satochip_connector(CurrentConnector)
        self.assertEqual(legacy.loglevel, reference.logging.CRITICAL)
        self.assertEqual(current.loglevel, reference.logging.CRITICAL)
        self.assertFalse(hasattr(legacy, "card_filter"))
        self.assertEqual(current.card_filter, "satochip")

    def test_lazy_and_eager_channel_bootstrap_before_pin(self):
        spec = importlib.util.spec_from_file_location("reference", ROOT / "ci/satochip-reference.py")
        reference = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(reference)
        class Channel:
            initialized_secure_channel = True
        class Connector:
            card_present = True
            needs_secure_channel = True
            sc = None
            opened = 0
            def card_initiate_secure_channel(self):
                self.opened += 1
                self.sc = Channel()
        cc = Connector()
        reference.wait_for_channel(cc)
        self.assertEqual(cc.opened, 1)
        reference.wait_for_channel(cc)
        self.assertEqual(cc.opened, 1)
        cc = Connector()
        with patch.object(reference.time, "sleep", side_effect=lambda _: setattr(cc, "sc", Channel())):
            reference.wait_for_channel(cc, "0.12")
        self.assertEqual(cc.opened, 0)

    def test_runtime_selection_and_digest_rejection(self):
        script = ROOT / "ci/satochip-reference.py"
        for profile in ("0.12", "0.16"):
            tag = self.source_for(profile)["tag"]
            result = subprocess.run([sys.executable, str(script), "--profile", profile, "--check-runtime"], capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), f"REFERENCE_RUNTIME_PASS {profile} {tag}")
        with tempfile.TemporaryDirectory() as scratch:
            cache = Path(os.environ.get("OMS_UPSTREAM_SRC_DIR", ROOT / "build/upstream-src"))
            modern = self.source_for("0.16")
            target = Path(scratch) / modern["cache_subdir"]
            shutil.copytree(cache / modern["cache_subdir"], target)
            with (target / "pysatochip/CardConnector.py").open("a") as stream:
                stream.write("\n# digest rejection test\n")
            result = subprocess.run([sys.executable, str(script), "--profile", "0.16", "--check-runtime"], env={**os.environ, "OMS_UPSTREAM_SRC_DIR": scratch}, capture_output=True)
            self.assertEqual(result.returncode, 1)
            self.assertNotIn(b"REFERENCE_RUNTIME_PASS", result.stdout)
        legacy = self.source_for("0.12")
        modern_path = cache / modern["cache_subdir"] / "pysatochip"
        result = subprocess.run(
            [sys.executable, str(script), "--profile", "0.12", "--check-runtime"],
            env={**os.environ, "PYTHONPATH": str(modern_path.parent)},
            capture_output=True,
        )
        self.assertEqual(result.returncode, 1, legacy["commit"])

    def test_reference_pin_is_explicit_once_and_channel_loss_never_retries(self):
        sys.dont_write_bytecode = True
        spec = importlib.util.spec_from_file_location("reference", ROOT / "ci/satochip-reference.py")
        reference = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(reference)
        class Connector:
            sent = 0
            recover = False
            def card_verify_PIN_simple(self, pin=None):
                self.sent += 1
                if self.recover:
                    self.card_initiate_secure_channel()
                    self.sent += 1
            def card_initiate_secure_channel(self):
                raise AssertionError("channel retry should have been blocked")
        reference.guard_pin_entry(Connector)
        cc = Connector()
        with self.assertRaises(RuntimeError):
            cc.card_verify_PIN_simple()
        self.assertEqual(cc.sent, 0)
        cc.card_verify_PIN_simple(bytes([1, 2, 3, 4]))
        with self.assertRaises(RuntimeError):
            cc.card_verify_PIN_simple(bytes([1, 2, 3, 4]))
        with self.assertRaises(RuntimeError):
            cc.card_verify_PIN()
        self.assertEqual(cc.sent, 1)
        cc = Connector()
        cc.recover = True
        with self.assertRaises(RuntimeError):
            cc.card_verify_PIN_simple(bytes([1, 2, 3, 4]))
        self.assertEqual(cc.sent, 1)

    def test_java_probe_replays_external_status_cases(self):
        modern = json.loads((ROOT / "test-vectors/satochip/v0.16/protocol-facts.json").read_text())
        legacy = json.loads((ROOT / "test-vectors/satochip/signer-vectors.json").read_text())["status"]["response_data_supported_profile"]
        with tempfile.TemporaryDirectory() as scratch:
            source = Path(scratch) / "InspectSatochipStatus.java"
            shutil.copyfile(ROOT / "ci/inspect-satochip-status.java", source)
            subprocess.run(["javac", "-d", scratch, str(source)], check=True, capture_output=True)
            def check(selected, status, accepted, profile="0.16 / 0.1"):
                result = subprocess.run(["java", "-cp", scratch, "InspectSatochipStatus", "--check-status", selected, status], capture_output=True, text=True)
                self.assertEqual(result.returncode == 0, accepted, (selected, status, result.stderr))
                if accepted:
                    self.assertEqual(result.stdout.strip(), profile)
            check("", legacy, True, "0.12 / 0.5")
            check(legacy, legacy, False)
            for case in modern["status"]["cases"]:
                # A contact read-only probe reports 2FA/NFC policy; it grants no signing permission.
                accepted = case["expect"].startswith("accept") or case["id"] in ("two_factor", "nfc_disabled_contact_read")
                check(case["response_hex"], case["response_hex"], accepted)
            check("", modern["status"]["cases"][0]["response_hex"], False)


if __name__ == "__main__":
    unittest.main()
