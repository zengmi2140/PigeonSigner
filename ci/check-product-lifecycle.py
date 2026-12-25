#!/usr/bin/env python3
"""Check the retained or terminated session after a real Android lifecycle action."""
import argparse
import json
import os
import re
import subprocess
import tempfile
import threading
import time

from android_device_config import ROOT, application_ids, instrumentation_component, test_language_checkpoint
from android_sim_card import disposable_card, simulator_classpath


def expects_retention(phase, operation):
    # Activity recreation destroys the current session even when ordinary backgrounding retains it.
    if operation == "sign-background":
        return True
    if operation == "quick-return":
        return phase in (1, 2, 4)
    return phase in (1, 2, 4, 6) and operation in ("home", "shade", "recents", "screen-off")


def process_ids(adb, process_name):
    result = subprocess.run(adb + ["shell", "pidof", process_name], capture_output=True, text=True)
    if result.returncode == 1 and not result.stdout.strip() and not result.stderr:
        return set()
    result.check_returncode()
    assert re.fullmatch(r"(?:\d+(?:\s+\d+)*)?\s*", result.stdout), result.stdout
    return {int(pid) for pid in result.stdout.split()}


def wake_device(adb, *, wait_for_unlock=False):
    subprocess.run(adb + ["shell", "input", "keyevent", "KEYCODE_WAKEUP"], check=True)
    subprocess.run(adb + ["shell", "wm", "dismiss-keyguard"], check=True)
    subprocess.run(adb + ["shell", "cmd", "statusbar", "collapse"], check=True)
    if wait_for_unlock:
        deadline = time.monotonic() + 180
        announced = False
        while "mIsShowing=true" in subprocess.check_output(adb + ["shell", "dumpsys", "window", "policy"], text=True):
            if not announced:
                print("ACTION_REQUIRED: unlock the test phone to verify the lifecycle outcome", flush=True)
                announced = True
            assert time.monotonic() < deadline, "owner unlock required; lifecycle outcome unverified"
            time.sleep(1)


def check_permissions(adb, application_id, component):
    camera = [application_id, "android.permission.CAMERA"]
    with test_language_checkpoint(adb, application_id, component) as checkpoint:
        try:
            subprocess.run(adb + ["shell", "pm", "revoke"] + camera, check=True)
            subprocess.run(adb + ["shell", "pm", "clear-permission-flags"] + camera + ["user-set", "user-fixed"], check=True)
            scanner = subprocess.run(adb + ["shell", "am", "instrument", "-w", "-e", "suite", "signing",
                                           "-e", "scan_permissions", "true", "-e", "language_checkpoint", checkpoint, component],
                                     capture_output=True, text=True, check=True, timeout=90)
            print(scanner.stdout, scanner.stderr, sep="", end="", flush=True)
            assert "INSTRUMENTATION_STATUS: scan_permissions=PASS:" in scanner.stdout
            assert "INSTRUMENTATION_RESULT: result=PASS:" in scanner.stdout and "INSTRUMENTATION_CODE: -1" in scanner.stdout
        finally:
            subprocess.run(adb + ["shell", "am", "force-stop", application_id], check=True)
            subprocess.run(adb + ["shell", "pm", "grant"] + camera, check=True)


def check_lifecycle(adb, application_id, component, phase, operation, card_args=()):
    with test_language_checkpoint(adb, application_id, component) as checkpoint:
        run_lifecycle(adb, application_id, component, phase, operation, card_args, checkpoint)


def interrupt_connectivity(adb, process_name, pid):
    # The device-side kill fixture waits for an external event after one verified signature.
    command = adb + ["shell", "cmd", "connectivity", "airplane-mode"]
    setting = adb + ["shell", "settings", "get", "global", "airplane_mode_on"]
    try:
        subprocess.run(command + ["disable"], check=True)
        assert subprocess.check_output(setting, text=True).strip() == "0", "airplane mode did not turn off"
        deadline = time.monotonic() + 8
        while pid in process_ids(adb, process_name):
            if time.monotonic() >= deadline:
                raise AssertionError("session survived offline loss")
            time.sleep(0.1)
    finally:
        subprocess.run(command + ["enable"], check=True)
        assert subprocess.check_output(setting, text=True).strip() == "1", "airplane mode not restored"


def run_lifecycle(adb, application_id, component, phase, operation, card_args, checkpoint):
    retain = expects_retention(phase, operation)
    process_name = application_id if operation == "entry" else application_id + ":session"
    command = adb + ["shell", "am", "instrument", "-w", "-e", "suite", "lifecycle",
                     "-e", "phase", str(phase), "-e", "operation", "kill" if operation == "offline-loss" else operation,
                     "-e", "language_checkpoint", checkpoint, *card_args, component]
    with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True) as process:
        timer = threading.Timer(390 if operation == "screen-off" else 180, process.kill)
        timer.start()
        lines = []
        pid = retained_pid = ready = cleanup_started = None
        interrupted = woke = False
        try:
            for line in process.stdout:
                print(line, end="", flush=True)
                status = line.strip().removeprefix("INSTRUMENTATION_STATUS: ")
                lines.append(status)
                if re.fullmatch(r"pid=\d+", status):
                    pid = int(status.split("=")[1])
                if status == "ready=lifecycle":
                    ready = time.monotonic()
                if re.fullmatch(r"retained_pid=\d+", status):
                    assert retained_pid is None, "unexpected duplicate retention result"
                    retained_pid = int(status.split("=")[1])
                    cleanup_started = time.monotonic()
                if retain and operation == "screen-off" and status == "lifecycle_screen_off=READY" and not woke:
                    wake_device(adb, wait_for_unlock=True)
                    woke = True
                if operation in ("kill", "offline-loss") and pid is not None and ready is not None and not interrupted:
                    assert pid in process_ids(adb, process_name), "the requested target was not alive before interruption"
                    if operation == "offline-loss":
                        interrupt_connectivity(adb, process_name, pid)
                    else:
                        subprocess.run(adb + ["shell", "am", "force-stop", application_id], check=True)
                    interrupted = True
            process.wait(timeout=5)
            assert not timer.finished.is_set(), "instrumentation reached the host timeout"
        finally:
            timer.cancel()
            if process.poll() is None:
                process.kill()
                process.wait(timeout=5)
    assert pid is not None and ready is not None, "test did not reach the expected lifecycle action"
    assert not any("result=FAIL" in line or "watchdog" in line for line in lines), "lifecycle failed"
    if retain:
        assert retained_pid == pid and cleanup_started is not None, "original session retention was not verified"
        assert operation != "screen-off" or woke, "screen-off transition was not observed"
    else:
        assert retained_pid is None, "session unexpectedly retained"
        assert operation not in ("kill", "offline-loss") or interrupted, "interruption did not run"
        cleanup_started = ready
    if retain or operation in ("retain", "permissions", "entry", "sign-cancel", "sign-recreate"):
        assert any(line.startswith("lifecycle_checks=PASS:") for line in lines), "missing device assertions"
    deadline = cleanup_started + 10
    remaining = process_ids(adb, process_name)
    while pid in remaining and time.monotonic() < deadline:
        time.sleep(0.1)
        remaining = process_ids(adb, process_name)
    assert not remaining, f"{process_name} survived or restarted after cleanup: {sorted(remaining)}"
    crash = subprocess.check_output(adb + ["logcat", "-d", "-b", "crash", "--pid=" + str(pid)], text=True)
    assert "FATAL EXCEPTION" not in crash and "Fatal signal" not in crash, "target crashed"
    elapsed = time.monotonic() - cleanup_started
    assert elapsed < 10, f"shutdown exceeded bound: {elapsed:.2f}"
    wake_device(adb, wait_for_unlock=operation == "screen-off" and not woke)
    cold = subprocess.run(adb + ["shell", "am", "instrument", "-w", "-e", "suite", "cold", component],
                          capture_output=True, text=True, check=True, timeout=30)
    print(cold.stdout, flush=True)
    assert "result=PASS: fresh process" in cold.stdout and "result=FAIL" not in cold.stdout, "cold state survived restart"
    outcome = "retained then explicitly ended" if retain else "absent without crash/restart"
    print(f"PASS: phase={phase}; operation={operation}; pid={pid} {outcome}; cleanup={elapsed:.2f}s; cold state empty")


def signing_fixture_mnemonic():
    fixtures = json.loads((ROOT / "test-vectors/psbt/seedsigner.json").read_text())
    case = next(case for case in fixtures["cases"] if case["id"] == "two-inputs")
    return fixtures["wallets"][case["wallet"]]["mnemonic"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--phase", type=int, choices=range(8), required=True)
    parser.add_argument("--operation", choices=("retain", "permissions", "entry", "quick-return", "home", "shade",
                                                "recents", "screen-off", "recreate", "kill", "sign-cancel",
                                                "offline-loss", "sign-background", "sign-recreate", "card-pending"), required=True)
    args = parser.parse_args()
    if args.operation in ("permissions", "card-pending") and args.phase != 0:
        parser.error(f"{args.operation} requires phase 0")
    if args.operation in ("sign-cancel", "offline-loss", "sign-background", "sign-recreate") and args.phase != 3:
        parser.error("signing interruption requires phase 3")
    application_id, _ = application_ids()
    component = instrumentation_component()
    serial = os.environ.get("OMS_ADB_SERIAL")
    adb = ["adb", "-s", serial] if serial else ["adb", "-d"]
    if args.operation == "offline-loss":
        if not re.fullmatch(r"emulator-[0-9]+", serial or "") or subprocess.check_output(
                adb + ["shell", "getprop", "ro.kernel.qemu"], text=True).strip() != "1":
            parser.error("offline-loss requires an explicitly selected disposable emulator")
        if subprocess.check_output(adb + ["shell", "settings", "get", "global", "airplane_mode_on"], text=True).strip() != "1":
            parser.error("enable airplane mode first")
    subprocess.run(adb + ["shell", "cmd", "statusbar", "collapse"], check=True)
    subprocess.run(adb + ["shell", "am", "force-stop", application_id], check=True)
    try:
        if args.operation == "permissions":
            check_permissions(adb, application_id, component)
        signing = args.phase == 3 and args.operation in ("kill", "sign-cancel", "offline-loss", "sign-background", "sign-recreate")
        if signing:
            mnemonic = signing_fixture_mnemonic()
            with tempfile.TemporaryFile(mode="w+") as diagnostics, simulator_classpath() as classpath:
                with disposable_card(adb, classpath, mnemonic, diagnostics) as (endpoint, identity, _):
                    card_args = ("-e", "lifecycle_card_endpoint", endpoint, "-e", "lifecycle_card_identity", identity)
                    check_lifecycle(adb, application_id, component, args.phase, args.operation, card_args)
        else:
            check_lifecycle(adb, application_id, component, args.phase, args.operation)
    finally:
        subprocess.run(adb + ["shell", "am", "force-stop", application_id], check=True)
        wake_device(adb)


if __name__ == "__main__":
    main()
