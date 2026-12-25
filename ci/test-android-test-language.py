#!/usr/bin/env python3
"""Exercise host cleanup and language checkpoints without a connected device."""
import importlib.util
from io import StringIO
from pathlib import Path
import runpy
import subprocess
import sys
import unittest
from contextlib import redirect_stderr
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import android_device_config as config

spec = importlib.util.spec_from_file_location("product_lifecycle", Path(__file__).with_name("check-product-lifecycle.py"))
lifecycle = importlib.util.module_from_spec(spec)
spec.loader.exec_module(lifecycle)


class FakeDevice:
    def __init__(self):
        self.language = "zh-Hans,en-US"
        self.checkpoints = {}
        self.events = []
        self.fail_restore = False
        self.permission_failure = None
        self.permission_start_failure = False

    def run(self, command, **kwargs):
        self.events.append(command)
        if "revoke" in command and self.permission_start_failure:
            raise RuntimeError("permission setup failed")
        if "instrument" in command:
            suite = command[command.index("suite") + 1]
            token = command[command.index("language_checkpoint") + 1]
            if suite == "restorelanguage":
                if self.fail_restore:
                    raise subprocess.CalledProcessError(1, command)
                if token in self.checkpoints:
                    self.language = self.checkpoints.pop(token)
                    result = "PASS: restored application language"
                else:
                    result = "PASS: no application language checkpoint"
                return subprocess.CompletedProcess(command, 0, "INSTRUMENTATION_RESULT: result=" + result +
                                                   "\nINSTRUMENTATION_CODE: -1\n", "")
            if suite == "signing":
                self.checkpoints[token] = self.language
                self.language = "en"
                if self.permission_failure:
                    raise self.permission_failure
                return subprocess.CompletedProcess(command, 0,
                    "INSTRUMENTATION_STATUS: scan_permissions=PASS: ok\n"
                    "INSTRUMENTATION_RESULT: result=PASS: ok\nINSTRUMENTATION_CODE: -1\n", "")
        return subprocess.CompletedProcess(command, 0, "", "")


class OfflineLossChecks(unittest.TestCase):
    def test_restores_airplane_mode_on_failure_and_success(self):
        for initial in ("0", "1"):
            with self.subTest(initial=initial), patch.object(subprocess, "run") as run, \
                    patch.object(subprocess, "check_output", side_effect=[initial, "1"]), \
                    patch.object(lifecycle, "process_ids", return_value=set()):
                if initial == "0":
                    lifecycle.interrupt_connectivity(["adb"], "session", 123)
                else:
                    with self.assertRaisesRegex(AssertionError, "did not turn off"):
                        lifecycle.interrupt_connectivity(["adb"], "session", 123)
                self.assertEqual([call.args[0][-1] for call in run.call_args_list], ["disable", "enable"])


class LanguageCheckpointChecks(unittest.TestCase):
    def setUp(self):
        self.device = FakeDevice()
        self.adb = ["adb", "-s", "fixture"]
        self.component = "org.oms.signer.test/org.oms.signer.BindingInstrumentation"
        self.application = "org.oms.signer"
        self.runner = patch.object(config.subprocess, "run", side_effect=self.device.run)
        self.runner.start()
        self.addCleanup(self.runner.stop)

    def test_missing_current_checkpoint_does_not_restore_old_checkpoint(self):
        stale = "a" * 32
        self.device.checkpoints[stale] = "en"
        with config.test_language_checkpoint(self.adb, self.application, self.component) as token:
            self.assertNotEqual(token, stale)
        self.assertEqual(self.device.language, "zh-Hans,en-US")
        self.assertEqual(self.device.checkpoints, {stale: "en"})
        self.assertIn("force-stop", self.device.events[-2])
        self.assertIn(token, self.device.events[-1])

    def test_permission_timeout_restores_original_before_error_is_propagated(self):
        self.device.permission_failure = subprocess.TimeoutExpired("instrument", 90)
        with self.assertRaises(subprocess.TimeoutExpired):
            lifecycle.check_permissions(self.adb, self.application, self.component)
        self.assertEqual(self.device.language, "zh-Hans,en-US")
        self.assertEqual(self.device.checkpoints, {})
        stop = next(i for i, event in enumerate(self.device.events) if "force-stop" in event)
        restore = next(i for i, event in enumerate(self.device.events) if "restorelanguage" in event)
        self.assertLess(stop, restore)

    def test_permission_assertion_failure_restores_original(self):
        self.device.permission_failure = RuntimeError("permission test failed")
        with self.assertRaisesRegex(RuntimeError, "permission test failed"):
            lifecycle.check_permissions(self.adb, self.application, self.component)
        self.assertEqual(self.device.language, "zh-Hans,en-US")

    def test_permission_failure_before_instrumentation_does_not_use_old_checkpoint(self):
        stale = "a" * 32
        self.device.checkpoints[stale] = "en"
        self.device.permission_start_failure = True
        with self.assertRaisesRegex(RuntimeError, "permission setup failed"):
            lifecycle.check_permissions(self.adb, self.application, self.component)
        self.assertEqual(self.device.language, "zh-Hans,en-US")
        self.assertEqual(self.device.checkpoints, {stale: "en"})

    def test_successful_permission_check_restores_original(self):
        lifecycle.check_permissions(self.adb, self.application, self.component)
        self.assertEqual(self.device.language, "zh-Hans,en-US")
        self.assertEqual(self.device.checkpoints, {})

    def test_host_instrumentation_start_failure_preserves_original_and_stale_checkpoint(self):
        stale = "b" * 32
        self.device.checkpoints[stale] = "en"
        host = Path(__file__).with_name("check-host-process.py")
        with patch.object(sys, "argv", [str(host), "exit"]), \
                patch.object(subprocess, "Popen", side_effect=OSError("adb could not start")):
            with self.assertRaisesRegex(OSError, "adb could not start"):
                runpy.run_path(str(host), run_name="__main__")
        self.assertEqual(self.device.language, "zh-Hans,en-US")
        self.assertEqual(self.device.checkpoints, {stale: "en"})

    def test_host_session_suite_crash_restores_original_language(self):
        host = Path(__file__).with_name("check-host-process.py")

        class CrashedProcess:
            def __init__(self, command):
                token = command[command.index("language_checkpoint") + 1]
                self.device_token = token
                self.stdout = iter(["INSTRUMENTATION_RESULT: shortMsg=Process crashed.\n", "INSTRUMENTATION_CODE: 0\n"])

            def wait(self, timeout=None):
                return 0

        def fake_popen(command, **kwargs):
            token = command[command.index("language_checkpoint") + 1]
            self.device.checkpoints[token] = self.device.language
            self.device.language = "en"
            return CrashedProcess(command)

        with patch.object(sys, "argv", [str(host), "camera", "0"]), \
                patch.object(subprocess, "Popen", side_effect=fake_popen):
            with self.assertRaises(AssertionError):
                runpy.run_path(str(host), run_name="__main__")
        self.assertEqual(self.device.language, "zh-Hans,en-US")
        self.assertEqual(self.device.checkpoints, {})

    def test_restore_failure_does_not_replace_original_error(self):
        self.device.fail_restore = True
        errors = StringIO()
        with redirect_stderr(errors):
            with self.assertRaisesRegex(ValueError, "original failure"):
                with config.test_language_checkpoint(self.adb, self.application, self.component):
                    raise ValueError("original failure")
        self.assertIn("language restoration", errors.getvalue())

    def test_restore_failure_after_success_fails_test(self):
        self.device.fail_restore = True
        with self.assertRaises(subprocess.CalledProcessError):
            with config.test_language_checkpoint(self.adb, self.application, self.component):
                pass

    def test_lifecycle_forwards_a_fresh_checkpoint(self):
        with patch.object(lifecycle, "run_lifecycle", side_effect=RuntimeError("lifecycle failure")) as run:
            with self.assertRaisesRegex(RuntimeError, "lifecycle failure"):
                lifecycle.check_lifecycle(self.adb, self.application, self.component, 0, "kill")
        token = run.call_args.args[-1]
        self.assertRegex(token, r"^[a-f0-9]{32}$")
        self.assertIn(token, self.device.events[-1])


if __name__ == "__main__":
    unittest.main(verbosity=2)
