#!/usr/bin/env python3
"""Positive and negative vectors for ci/check-localization.py."""

from __future__ import annotations

import importlib.util
import sys
import tempfile
import unittest
from pathlib import Path


SCRIPT = Path(__file__).with_name("check-localization.py")
SPEC = importlib.util.spec_from_file_location("check_localization", SCRIPT)
assert SPEC is not None and SPEC.loader is not None
CHECK = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = CHECK
SPEC.loader.exec_module(CHECK)


class LocalizationResourceChecks(unittest.TestCase):
    def setUp(self) -> None:
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name)
        self.english = self.root / "values"
        self.chinese = self.root / "values-b+zh+Hans"
        self.english.mkdir()
        self.chinese.mkdir()

    def tearDown(self) -> None:
        self.temporary.cleanup()

    def write_pair(self, english: str, chinese: str) -> None:
        (self.english / "strings.xml").write_text(
            f'<resources>{english}</resources>', encoding="utf-8"
        )
        (self.chinese / "strings.xml").write_text(
            f'<resources>{chinese}</resources>', encoding="utf-8"
        )

    def test_matching_resources_and_reordered_arguments_pass(self) -> None:
        self.write_pair(
            '<string name="count">%1$s has %2$d cards</string>'
            '<string name="app_name" translatable="false">Pigeon Signer</string>'
            '<plurals name="attempts"><item quantity="one">%1$d try</item>'
            '<item quantity="other">%1$d tries</item></plurals>',
            '<string name="count">%2$d 张卡片属于 %1$s</string>'
            '<string name="app_name" translatable="false">Pigeon Signer</string>'
            '<plurals name="attempts"><item quantity="one">还剩 %1$d 次</item>'
            '<item quantity="other">还剩 %1$d 次</item></plurals>',
        )
        self.assertEqual([], CHECK.validate_resources(self.root))

    def test_missing_translation_is_rejected(self) -> None:
        self.write_pair('<string name="title">Wallet</string>', "")
        self.assertIn("missing translation for title", "\n".join(CHECK.validate_resources(self.root)))

    def test_missing_english_default_is_rejected(self) -> None:
        self.write_pair("", '<string name="title">钱包</string>')
        self.assertIn("no English default", "\n".join(CHECK.validate_resources(self.root)))

    def test_placeholder_position_and_type_must_match(self) -> None:
        self.write_pair(
            '<string name="count">%1$s: %2$d</string>',
            '<string name="count">%1$d: %2$s</string>',
        )
        self.assertIn("format arguments", "\n".join(CHECK.validate_resources(self.root)))

    def test_plural_requires_other_for_both_locales(self) -> None:
        self.write_pair(
            '<plurals name="count"><item quantity="one">%d card</item></plurals>',
            '<plurals name="count"><item quantity="one">%d 张卡</item></plurals>',
        )
        problems = "\n".join(CHECK.validate_resources(self.root))
        self.assertIn('missing quantity="other"', problems)
        self.assertEqual(2, problems.count('missing quantity="other"'))

    def test_empty_translation_is_rejected(self) -> None:
        self.write_pair('<string name="title">Wallet</string>', '<string name="title"> </string>')
        self.assertIn("empty translation", "\n".join(CHECK.validate_resources(self.root)))

    def test_plural_format_matches_fallback_category(self) -> None:
        self.write_pair(
            '<plurals name="count"><item quantity="one">%1$s card</item>'
            '<item quantity="other">%1$d cards</item></plurals>',
            '<plurals name="count"><item quantity="other">%1$d 张卡</item></plurals>',
        )
        self.assertIn("format arguments", "\n".join(CHECK.validate_resources(self.root)))

    def test_resource_kind_must_match(self) -> None:
        self.write_pair('<string name="count">%d card</string>', '<plurals name="count"><item quantity="other">%d 张卡</item></plurals>')
        self.assertIn("expected string", "\n".join(CHECK.validate_resources(self.root)))


class HardcodedCopyChecks(unittest.TestCase):
    def test_visible_copy_is_rejected(self) -> None:
        self.assertEqual(["Scan failed"], CHECK.hardcoded_copy_in_line('Text("Scan failed")'))
        self.assertEqual(["Unlock wallet"], CHECK.hardcoded_copy_in_line('contentDescription = "Unlock wallet"'))
        self.assertEqual(["Camera unavailable"], CHECK.hardcoded_copy_in_line('Toast.makeText(this, "Camera unavailable", duration)'))

    def test_protocol_values_and_resource_calls_pass(self) -> None:
        self.assertEqual([], CHECK.hardcoded_copy_in_line('Text("P2WSH")'))
        self.assertEqual([], CHECK.hardcoded_copy_in_line('Text(stringResource(R.string.wallet_title))'))
        self.assertEqual([], CHECK.hardcoded_copy_in_line('QrCodecBridge(setOf("crypto-psbt", "bytes"))'))
        self.assertEqual([], CHECK.hardcoded_copy_in_line('Text("Keycard 4.0")'))

    def test_plain_uppercase_copy_is_not_treated_as_a_protocol(self) -> None:
        self.assertEqual(["UNKNOWN"], CHECK.hardcoded_copy_in_line('Text("UNKNOWN")'))

    def test_multiline_call_and_chinese_text_are_detected(self) -> None:
        source = 'Text(\n    text = "请重新贴卡"\n)'
        self.assertEqual(["请重新贴卡"], CHECK.hardcoded_copy_in_line(source))

    def test_state_branch_copy_is_rejected(self) -> None:
        self.assertEqual(["核对状态"], CHECK.hardcoded_copy_in_line('State.PENDING -> "核对状态"'))

    def test_changed_multiline_region_keeps_context(self) -> None:
        current = 'Text(\n    text = "完成"\n)'
        self.assertEqual(["完成"], CHECK.hardcoded_copy_in_line(current))

    def test_language_self_names_are_allowed_only_in_language_registry(self) -> None:
        self.assertEqual([], CHECK.hardcoded_copy_in_line('Text("简体中文")', "AppLanguage.kt"))
        self.assertEqual(["English"], CHECK.hardcoded_copy_in_line('Text("English")', "SettingsScreen.kt"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
