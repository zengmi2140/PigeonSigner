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
