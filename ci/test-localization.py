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


def write_locale_project(project: Path, locales: list[str]) -> None:
    app = project / "app-android"
    resources = app / "src/main/res"
    resources.mkdir(parents=True)
    filters = ", ".join(f'"{CHECK.locale_filter_for_tag(tag)}"' for tag in locales)
    (app / "build.gradle.kts").write_text(
        "android { androidResources { generateLocaleConfig = true; "
        f"localeFilters += listOf({filters}) }}\n",
        encoding="utf-8",
    )
    (resources / "resources.properties").write_text("unqualifiedResLocale=en\n", encoding="utf-8")
    (app / "src/main/AndroidManifest.xml").write_text(
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application/></manifest>',
        encoding="utf-8",
    )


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

    def write_locale(self, folder: str, resources: str) -> Path:
        locale_dir = self.root / folder
        locale_dir.mkdir(exist_ok=True)
        path = locale_dir / "strings.xml"
        path.write_text(f"<resources>{resources}</resources>", encoding="utf-8")
        return path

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

    def test_registered_third_locale_fixture_is_complete_and_not_product_enabled(self) -> None:
        self.write_pair(
            '<string name="title">Wallet</string><string name="safety">Keep the card private.</string>',
            '<string name="title">钱包</string><string name="safety">请妥善保管卡片。</string>',
        )
        self.write_locale(
            "values-fr",
            '<string name="title">Portefeuille</string><string name="safety">Gardez la carte en lieu sûr.</string>',
        )
        source = self.root / "AppLanguage.kt"
        source.write_text(
            'enum class AppLanguage {\n'
            '    ENGLISH("en", "English"),\n'
            '    SIMPLIFIED_CHINESE("zh-Hans", "简体中文"),\n'
            '    FRENCH_FIXTURE("fr", "Français"),\n'
            '}\n',
            encoding="utf-8",
        )
        registered = CHECK.registered_app_locales(source)
        self.assertEqual(["en", "zh-Hans", "fr"], registered)
        self.assertEqual([], CHECK.validate_resources(self.root, registered))
        self.assertEqual([], CHECK.validate_product_locale_registry(["en", "zh-Hans"]))
        self.assertTrue(CHECK.validate_product_locale_registry(registered))
        project = self.root / "third-language-project"
        write_locale_project(project, registered)
        self.assertEqual([], CHECK.validate_android_locale_configuration(project, registered))
        # This fixture lives under TemporaryDirectory; it never enters app-android/src/main/res.

    def test_registered_third_locale_selects_its_resource_and_missing_copy_falls_back_to_english(self) -> None:
        self.write_pair(
            '<string name="title">Wallet</string><string name="safety">Keep the card private.</string>',
            '<string name="title">钱包</string><string name="safety">请妥善保管卡片。</string>',
        )
        locale = self.write_locale("values-fr", '<string name="title">Portefeuille</string>')
        english_missing_fallback = "Keep the card private."

        def resolve_fixture(locale_tag: str, name: str) -> str:
            catalogs = CHECK._resource_files(self.root)
            selected = catalogs.get(CHECK.locale_folder_for_tag(locale_tag), {})
            default = catalogs["values"]
            selected_resource = selected.get(name)
            resource = selected_resource or default[name]
            return resource.values["string"]

        self.assertEqual("Portefeuille", resolve_fixture("fr", "title"))
        self.assertEqual(english_missing_fallback, resolve_fixture("fr", "safety"))
        problems = CHECK.validate_resources(self.root, ["en", "zh-Hans", "fr"])
        self.assertIn("values-fr: missing translation for safety", "\n".join(problems))
        self.assertTrue(locale.is_relative_to(self.root))

    def test_registered_locale_requires_resource_directory_and_rejects_unregistered_directory(self) -> None:
        self.write_pair('<string name="title">Wallet</string>', '<string name="title">钱包</string>')
        missing = CHECK.validate_resources(self.root, ["en", "zh-Hans", "fr"])
        self.assertIn("registered locale fr has no resources", "\n".join(missing))
        self.write_locale("values-fr", '<string name="title">Portefeuille</string>')
        extra = CHECK.validate_resources(self.root, ["en", "zh-Hans"])
        self.assertIn("locale fr has resources but is not registered", "\n".join(extra))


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

    def test_comments_and_data_only_templates_do_not_count_as_hardcoded_copy(self) -> None:
        self.assertEqual([], CHECK.hardcoded_copy_in_line('/** "状态示例" */\nText("${count}/$total")'))
        self.assertEqual([], CHECK.hardcoded_copy_in_line('Text("$amount sats")'))
        self.assertEqual([], CHECK.hardcoded_copy_in_line('Text("Pigeon Signer")'))

    def test_full_source_scan_rejects_old_and_new_hardcoded_copy_without_git_baseline(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            source = root / "app-android/src/main/java/org/oms/signer/ui/Example.kt"
            source.parent.mkdir(parents=True)
            source.write_text('Text("Translation missing")\nText("可见文案")\n', encoding="utf-8")
            problems = CHECK.validate_hardcoded_copy(root)
            self.assertTrue(any("Translation missing" in problem for problem in problems))
            self.assertTrue(any("可见文案" in problem for problem in problems))


class GeneratedLocaleConfigurationChecks(unittest.TestCase):
    def setUp(self) -> None:
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name)
        self.project = self.root / "project"

    def tearDown(self) -> None:
        self.temporary.cleanup()

    def write_configuration(
        self,
        filters: list[str] | None = None,
        generate: str | None = "true",
        default: str | None = "en",
        manifest_locale_config: bool = False,
        static_locale_config: bool = False,
        extra_properties: str = "",
    ) -> None:
        locales = ["en", "zh-Hans"]
        filters = [CHECK.locale_filter_for_tag(tag) for tag in locales] if filters is None else filters
        app = self.project / "app-android"
        resource_dir = app / "src/main/res"
        main = app / "src/main"
        resource_dir.mkdir(parents=True, exist_ok=True)
        generation = f"generateLocaleConfig = {generate}\n" if generate is not None else ""
        quoted_filters = ", ".join(f'"{locale}"' for locale in filters)
        (app / "build.gradle.kts").write_text(
            "android {\n    androidResources {\n"
            f"        {generation}        localeFilters += listOf({quoted_filters})\n"
            "    }\n}\n",
            encoding="utf-8",
        )
        properties = "" if default is None else f"unqualifiedResLocale={default}\n"
        (resource_dir / "resources.properties").write_text(properties + extra_properties, encoding="utf-8")
        attr = ' android:localeConfig="@xml/locales_config"' if manifest_locale_config else ""
        (main / "AndroidManifest.xml").write_text(
            '<manifest xmlns:android="http://schemas.android.com/apk/res/android">'
            f'<application{attr}/></manifest>', encoding="utf-8",
        )
        if static_locale_config:
            xml_dir = resource_dir / "xml"
            xml_dir.mkdir()
            (xml_dir / "locales_config.xml").write_text(
                '<locale-config xmlns:android="http://schemas.android.com/apk/res/android">'
                '<locale android:name="en"/><locale android:name="zh-Hans"/></locale-config>',
                encoding="utf-8",
            )

    def test_agp_generated_registration_matches_registry(self) -> None:
        self.write_configuration()
        self.assertEqual([], CHECK.validate_android_locale_configuration(self.project, ["en", "zh-Hans"]))

    def test_locale_filters_reject_missing_extra_and_wrong_tags(self) -> None:
        for filters, expected in [
            (["en"], "expected ['en', 'b+zh+Hans'], found ['en']"),
            (["en", "b+zh+Hans", "fr"], "found ['en', 'b+zh+Hans', 'fr']"),
            (["en", "zh-Hans"], "found ['en', 'zh-Hans']"),
        ]:
            with self.subTest(filters=filters):
                self.write_configuration(filters=filters)
                problems = "\n".join(CHECK.validate_android_locale_configuration(self.project, ["en", "zh-Hans"]))
                self.assertIn("localeFilters must match AppLanguage", problems)
                self.assertIn(expected, problems)

    def test_locale_filters_are_derived_for_any_registered_language(self) -> None:
        locales = ["en", "zh-Hans", "fr"]
        project = self.root / "fr-project"
        self.project = project
        self.write_configuration(filters=["en", "b+zh+Hans", "fr"])
        self.assertEqual([], CHECK.validate_android_locale_configuration(project, locales))

    def test_locale_config_generation_must_be_enabled_once(self) -> None:
        self.write_configuration(generate="false")
        self.assertIn(
            "generateLocaleConfig must be set to true",
            "\n".join(CHECK.validate_android_locale_configuration(self.project, ["en", "zh-Hans"])),
        )
        self.write_configuration(generate=None)
        self.assertIn(
            "generateLocaleConfig must be set to true",
            "\n".join(CHECK.validate_android_locale_configuration(self.project, ["en", "zh-Hans"])),
        )

    def test_default_resource_language_must_be_english_once(self) -> None:
        self.write_configuration(default=None)
        self.assertIn(
            "unqualifiedResLocale must be en exactly once",
            "\n".join(CHECK.validate_android_locale_configuration(self.project, ["en", "zh-Hans"])),
        )
        self.write_configuration(default="zh")
        self.assertIn(
            "unqualifiedResLocale must be en exactly once",
            "\n".join(CHECK.validate_android_locale_configuration(self.project, ["en", "zh-Hans"])),
        )
        self.write_configuration(extra_properties="unqualifiedResLocale=fr\n")
        self.assertIn(
            "unqualifiedResLocale must be en exactly once",
            "\n".join(CHECK.validate_android_locale_configuration(self.project, ["en", "zh-Hans"])),
        )

    def test_hand_authored_manifest_attribute_and_locale_config_are_rejected(self) -> None:
        self.write_configuration(manifest_locale_config=True)
        self.assertIn(
            "localeConfig must be generated by AGP",
            "\n".join(CHECK.validate_android_locale_configuration(self.project, ["en", "zh-Hans"])),
        )
        self.write_configuration(static_locale_config=True)
        self.assertIn(
            "hand-authored <locale-config> is forbidden",
            "\n".join(CHECK.validate_android_locale_configuration(self.project, ["en", "zh-Hans"])),
        )


if __name__ == "__main__":
    unittest.main(verbosity=2)
