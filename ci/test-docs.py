#!/usr/bin/env python3
"""Exercise documentation discovery and validation in an isolated Git repository."""

from contextlib import redirect_stderr, redirect_stdout
import importlib.util
from io import StringIO
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch


class DocumentationChecks(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        environ = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
        environ.update(GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1")
        env = patch.dict(os.environ, environ, clear=True)
        env.start()
        self.addCleanup(env.stop)
        self.git("init", "-q")
        self.git("config", "core.quotePath", "true")
        spec = importlib.util.spec_from_file_location("check_docs", Path(__file__).with_name("check-docs.py"))
        self.docs = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.docs)
        self.docs.ROOT = self.root
        # Product facts are checked separately against the real repository.
        self.docs.check_key_facts = lambda errors: 0
        self.guide = self.root / "开发 指南.md"
        self.guide.write_text("# 快速开始\n[入口](README.md#home)\n", encoding="utf-8")
        self.git("add", "-f", self.guide.name)
        (self.root / "README.md").write_text("# Home\n[指南](开发%20指南.md#快速开始)\n", encoding="utf-8")

    def git(self, *args):
        subprocess.run(["git", *args], cwd=self.root, check=True)

    def check(self, expected):
        output = StringIO()
        with redirect_stdout(output), redirect_stderr(output):
            status = self.docs.main()
        self.assertEqual(status, expected, output.getvalue())
        return output.getvalue()

    def test_readme_requires_warning_and_navigation(self):
        links = " ".join(f"[link]({target})" for target in self.docs.PUBLIC_LINKS)
        for name, phrases in self.docs.WARNINGS.items():
            warning = "> " + " ".join(phrases)
            errors = []
            self.docs.check_readme(name, warning + "\n" + links, errors)
            self.assertEqual(errors, [])
            self.docs.check_readme(name, warning.replace(phrases[0], "") + "\n" + links, errors)
            self.assertTrue(any("warning" in e for e in errors))
            errors.clear()
            self.docs.check_readme(name, warning + "\n" + links.replace("TERMS.md", "bad.md"), errors)
            self.assertTrue(any("TERMS.md" in e for e in errors))

    def test_policy_resources_require_both_sections(self):
        xml = '<resources><string name="help_terms_risk">risk</string></resources>'
        errors = []
        self.docs.check_policy("help.xml", xml, errors)
        self.assertTrue(any("help_privacy_collection" in e for e in errors))
        errors.clear()
        xml = xml.replace("</resources>", '<string name="help_privacy_collection">data</string></resources>')
        self.docs.check_policy("help.xml", xml, errors)
        self.assertEqual(errors, [])

    def test_evidence_only_checks_labeled_commits_with_history(self):
        self.git("-c", "user.name=Test", "-c", "user.email=test@example.invalid", "commit", "-qm", "test")
        commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=self.root, text=True).strip()
        errors = []
        self.docs.check_evidence(f"基线 `{commit}` 账户 `73c5da0a`", errors)
        self.assertEqual(errors, [])
        self.docs.check_evidence("提交 `deadbeef`", errors)
        self.assertTrue(any("deadbeef" in e for e in errors))
        errors.clear()
        (self.root / ".git/shallow").write_text(commit + "\n", encoding="ascii")
        self.docs.check_evidence("提交 `deadbeef`", errors)
        self.assertEqual(errors, [])
        self.docs.check_evidence("提交 `bad-id`", errors)
        self.assertTrue(errors)

    def test_apk_table_matches_gradle(self):
        gradle = 'versionName = if (special) "1-special" else "1"\nversionNameSuffix = "-test"'
        table = "`debug/App-debug.apk` `release/App-release-unsigned.apk` `App-release.apk` `1-special` `1-test`"
        errors = []
        self.docs.check_apks("App", gradle, table, errors)
        self.assertEqual(errors, [])
        self.docs.check_apks("App", gradle, table.replace("1-test", "1-old"), errors)
        self.assertTrue(any("1-test" in e for e in errors))

    def test_tracked_and_untracked_paths_are_independent_of_git_quoting(self):
        (self.root / ".gitignore").write_text("ignored.md\n", encoding="utf-8")
        (self.root / "ignored.md").write_text("[bad](gone.md)", encoding="utf-8")
        result = self.check(0)
        self.assertIn("2 discovered, 2 checked", result)
        self.assertIn("2 local links", result)
        self.git("config", "core.quotePath", "false")
        self.assertEqual(self.check(0), result)

    def test_broken_link_and_anchor_in_chinese_file(self):
        self.guide.write_text("# 快速开始\n[x](gone.md) [y](README.md#missing)", encoding="utf-8")
        result = self.check(1)
        self.assertIn("开发 指南.md:2: broken path", result)
        self.assertIn("开发 指南.md:2: broken anchor", result)

    def test_angle_brackets_preserve_spaces_in_link_destinations(self):
        readme = self.root / "README.md"
        readme.write_text("# Home\n[指南](<开发 指南.md#快速开始>)", encoding="utf-8")
        self.check(0)
        readme.write_text("# Home\n[指南](<开发 指南.md#missing>)", encoding="utf-8")
        self.assertIn("README.md:2: broken anchor", self.check(1))

    def test_script_references_in_fenced_commands(self):
        (self.root / "ci").mkdir()
        (self.root / "ci/check.sh").touch()
        self.guide.write_text("# 快速开始\n```sh\n./ci/check.sh\n./scripts/gone.py\n```", encoding="utf-8")
        result = self.check(1)
        self.assertIn("missing script path `scripts/gone.py`", result)
        self.assertIn("2 script references", result)

    def test_missing_tracked_file_fails_even_without_incoming_links(self):
        (self.root / "README.md").write_text("# Home", encoding="utf-8")
        self.guide.unlink()
        result = self.check(1)
        self.assertIn("开发 指南.md", result)
        self.assertIn("2 discovered, 1 checked", result)

    def test_invalid_utf8_fails_with_filename(self):
        self.guide.write_bytes(b"\xff")
        self.assertIn("开发 指南.md: cannot read", self.check(1))


if __name__ == "__main__":
    unittest.main()
