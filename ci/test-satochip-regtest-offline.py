#!/usr/bin/env python3
"""Offline tests for regtest selection and Core signature fields; no card access."""
import importlib.util
import os
from pathlib import Path
import tempfile
import unittest

spec = importlib.util.spec_from_file_location("runner", Path(__file__).with_name("satochip-regtest-e2e.py"))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


class RunnerTest(unittest.TestCase):
    def test_profile_selection(self):
        with tempfile.TemporaryDirectory() as tmp:
            legacy = Path(tmp) / "legacy.md"
            legacy.write_text("fixture")
            other = Path(tmp) / "other.md"
            other.write_text("fixture")
            alias = Path(tmp) / "alias.md"
            os.link(legacy, alias)
            old = runner.LEGACY_CARD
            runner.LEGACY_CARD = legacy
            try:
                self.assertEqual(runner.options([]).card_file, legacy.resolve())
                self.assertEqual(runner.options(["--profile", "0.16", "--card-file", str(other), "--account-type", "p2tr"]).card_file, other.resolve())
                for args in (["--profile", "0.16"], ["--profile", "0.16", "--card-file", str(alias)], ["--account-type", "p2tr"]):
                    with self.assertRaises(SystemExit):
                        runner.options(args)
            finally:
                runner.LEGACY_CARD = old

    def test_signature_fields(self):
        self.assertEqual(runner.signature_for_input({"partial_signatures": {"key": "0102"}}, "p2wpkh"), b"\x01\x02")
        self.assertEqual(runner.signature_for_input({"taproot_key_path_sig": "0304"}, "p2tr"), b"\x03\x04")
        for item, kind in (({}, "p2tr"), ({"partial_signatures": {"key": "01"}}, "p2tr"), ({"taproot_key_path_sig": "01"}, "p2wpkh"), ({"partial_signatures": {"a": "01", "b": "02"}}, "p2wpkh")):
            with self.assertRaises(RuntimeError):
                runner.signature_for_input(item, kind)


if __name__ == "__main__":
    unittest.main()
