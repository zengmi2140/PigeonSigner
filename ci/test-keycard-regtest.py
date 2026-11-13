#!/usr/bin/env python3
"""Preflight regressions for the Keycard hardware judge."""
import importlib.util
import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

path = Path(__file__).with_name("keycard-regtest-e2e.py")
spec = importlib.util.spec_from_file_location("keycard_regtest", path)
judge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(judge)


class PreflightTests(unittest.TestCase):
    def test_missing_sparrow_stops_before_reading_card(self):
        with tempfile.TemporaryDirectory() as directory:
            out = Path(directory) / "out"
            with patch.object(judge, "SPARROW_APP", Path(directory) / "missing"), \
                    patch.object(judge, "card_facts") as card, \
                    patch.object(sys, "argv", ["judge", "--case", "p2tr", "--out", str(out)]):
                with self.assertRaisesRegex(RuntimeError, "Sparrow is required"):
                    judge.main()
                card.assert_not_called()
                self.assertFalse(out.exists())

    def test_sparrow_version_mismatch_stops_before_reading_card(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            config = root / "Contents/app/Sparrow.cfg"
            config.parent.mkdir(parents=True)
            config.write_text("app-version=1.0.0\n")
            with patch.object(judge, "SPARROW_APP", root), \
                    patch.object(judge, "card_facts") as card, \
                    patch.object(sys, "argv", ["judge", "--out", str(root / "out")]):
                with self.assertRaisesRegex(SystemExit, "Sparrow version mismatch"):
                    judge.main()
                card.assert_not_called()

    def test_core_version_mismatch_stops_before_reading_card(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            config = root / "Contents/app/Sparrow.cfg"
            config.parent.mkdir(parents=True)
            versions = json.loads((judge.ROOT / "ci/toolchain.json").read_text())["judges"]
            config.write_text(f"app-version={versions['sparrow']}\n")
            with patch.object(judge, "SPARROW_APP", root), \
                    patch.object(judge, "card_facts") as card, \
                    patch.object(judge.shutil, "which", return_value="/fake/bitcoind"), \
                    patch.object(judge.subprocess, "check_output", return_value="Bitcoin Core version v1.0.0\n"), \
                    patch.object(sys, "argv", ["judge", "--out", str(root / "out")]):
                with self.assertRaisesRegex(SystemExit, "bitcoind version mismatch"):
                    judge.main()
                card.assert_not_called()


if __name__ == "__main__":
    unittest.main()
