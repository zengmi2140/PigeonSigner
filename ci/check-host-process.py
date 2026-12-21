#!/usr/bin/env python3
"""Verify the installed independent host test actually loses its target PID."""
import os
import re
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from android_device_config import application_ids, instrumentation_component, test_language_checkpoint

application_id, _ = application_ids()
component = instrumentation_component()

mode = sys.argv[1]
suites = ('camera', 'account', 'review', 'signing', 'singlesig', 'multisig', 'cardinit', 'cardreset',
    'keycardregistry', 'keycardsetup', 'keycardcredentials', 'keycardwallet', 'keycardunknown',
    'keycardmanage', 'keycardentropy')
assert mode in ('exit', 'background', 'typed', 'matrix') + suites
# USB by default; OMS_ADB_SERIAL selects an emulator or a specific device.
serial = os.environ.get('OMS_ADB_SERIAL')
adb = ['adb'] + (['-s', serial] if serial else ['-d'])
start_case = sys.argv[2] if len(sys.argv) > 2 else '0'
assert start_case in tuple(str(i) for i in range(7))
subprocess.run(adb + ['shell', 'am', 'force-stop', application_id], check=True)


def check_host_process(checkpoint=None):
    started = time.monotonic()
    # The public fixture suites that render synthetic states save Debug-only screenshots on purpose.
    capture = ['-e', 'capture_ui', 'true'] if mode in ('keycardunknown', 'keycardentropy') else []
    checkpoint_args = ['-e', 'language_checkpoint', checkpoint] if checkpoint is not None else []
    process = subprocess.Popen(adb + ['shell', 'am', 'instrument', '-w', '-e', 'suite', mode if mode in suites else 'host',
        '-e', 'mode', mode, '-e', 'start_case', start_case] + capture + checkpoint_args + [component],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    lines = []
    pid = None
    ready = None
    for line in process.stdout:
        print(line, end='', flush=True)
        lines.append(line)
        match = re.match(r'INSTRUMENTATION_STATUS: pid=(\d+)', line)
        if match:
            pid = int(match[1])
        if line.strip() == 'INSTRUMENTATION_STATUS: ready=' + mode:
            ready = time.monotonic()
    code = process.wait(timeout=5)
    if mode in ('signing', 'singlesig'):
        assert not any(line.startswith('INSTRUMENTATION_STATUS: signed_') for line in lines), \
            'UI-only checks must not publish signed export fields'
    assert pid is not None and ready is not None, 'test did not reach the real termination action'
    assert not any('host watchdog' in line or 'result=FAIL' in line for line in lines), 'host test failed'
    # The entry process can outlive the instrumentation result for a moment while it shuts down.
    shutdown_deadline = time.monotonic() + 8
    while True:
        check = subprocess.run(adb + ['shell', 'pidof', application_id], capture_output=True, text=True)
        if not check.stdout.strip() or time.monotonic() > shutdown_deadline:
            break
        time.sleep(0.5)
    assert not check.stdout.strip(), 'app process survived or restarted: ' + check.stdout
    if mode in ('exit', 'background'):
        session = subprocess.run(adb + ['shell', 'pidof', application_id + ':session'], capture_output=True, text=True)
        assert not session.stdout.strip(), 'session survived or restarted: ' + session.stdout
    crash = subprocess.run(adb + ['logcat', '-d', '-b', 'crash', '--pid=' + str(pid)], capture_output=True, text=True, check=True)
    assert 'FATAL EXCEPTION' not in crash.stdout and 'Fatal signal' not in crash.stdout, 'app crashed during termination'
    elapsed = time.monotonic() - ready
    assert elapsed < 10, f'shutdown took {elapsed:.2f}s'
    print(f'PASS: mode={mode}; pid={pid} absent; no restart/crash; elapsed_after_ready={elapsed:.2f}s; adb_exit={code}; total={time.monotonic()-started:.2f}s')


with test_language_checkpoint(adb, application_id, component) as checkpoint:
    check_host_process(checkpoint)
