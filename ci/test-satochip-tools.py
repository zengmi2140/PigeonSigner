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

ROOT = Path(__file__).resolve().parent.parent


class Tools(unittest.TestCase):
    def test_runtime_selection_and_digest_rejection(self):
        script = ROOT / "ci/satochip-reference.py"
        for profile, tag in [("0.12", "v0.12.6"), ("0.16", "v0.18.5")]:
            result = subprocess.run([sys.executable, str(script), "--profile", profile, "--check-runtime"], capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), f"REFERENCE_RUNTIME_PASS {profile} {tag}")
        with tempfile.TemporaryDirectory() as scratch:
            cache = Path(os.environ.get("OMS_UPSTREAM_SRC_DIR", ROOT / "build/upstream-src"))
            target = Path(scratch) / "pysatochip-49d1100"
            shutil.copytree(cache / "pysatochip-49d1100" / "pysatochip", target / "pysatochip")
            with (target / "pysatochip/CardConnector.py").open("a") as stream:
                stream.write("\n# digest rejection test\n")
            result = subprocess.run([sys.executable, str(script), "--profile", "0.16", "--check-runtime"], env={**os.environ, "OMS_UPSTREAM_SRC_DIR": scratch}, capture_output=True)
            self.assertEqual(result.returncode, 1)
            self.assertNotIn(b"REFERENCE_RUNTIME_PASS", result.stdout)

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
