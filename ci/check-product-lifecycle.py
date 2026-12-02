#!/usr/bin/env python3
"""Observe real lifecycle actions, target PID death, and a fresh unseeded process."""
import argparse
import os
import re
import subprocess
import threading
import time
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
from android_device_config import application_ids, instrumentation_component

application_id, _ = application_ids()
component = instrumentation_component()

parser=argparse.ArgumentParser()
parser.add_argument('--phase',type=int,choices=range(8),required=True)
parser.add_argument('--operation',choices=['retain','permissions','entry','quick-return','home','shade','recents','screen-off','recreate','kill','sign-cancel','sign-background','card-pending'],required=True)
args=parser.parse_args()
if args.operation == 'permissions' and args.phase != 0:
    parser.error('permissions requires phase 0')
# USB by default; OMS_ADB_SERIAL selects an emulator or a specific device.
serial=os.environ.get('OMS_ADB_SERIAL')
adb=['adb']+(['-s',serial] if serial else ['-d'])
subprocess.run(adb+['shell','cmd','statusbar','collapse'],check=True)
subprocess.run(adb+['shell','am','force-stop',application_id],check=True)
if args.operation == 'permissions':
    camera = [application_id, 'android.permission.CAMERA']
    try:
        subprocess.run(adb + ['shell', 'pm', 'revoke'] + camera, check=True)
        subprocess.run(adb + ['shell', 'pm', 'clear-permission-flags'] + camera + ['user-set', 'user-fixed'], check=True)
        scanner = subprocess.run(adb + ['shell', 'am', 'instrument', '-w', '-e', 'suite', 'signing',
                                       '-e', 'scan_permissions', 'true', component],
                                 capture_output=True, text=True, check=True, timeout=90)
        print(scanner.stdout, scanner.stderr, sep='', end='', flush=True)
        assert 'INSTRUMENTATION_STATUS: scan_permissions=PASS:' in scanner.stdout
        assert 'INSTRUMENTATION_RESULT: result=PASS:' in scanner.stdout and 'INSTRUMENTATION_CODE: -1' in scanner.stdout
    finally:
        subprocess.run(adb + ['shell', 'am', 'force-stop', application_id], check=True)
        subprocess.run(adb + ['shell', 'pm', 'grant'] + camera, check=True)
process=subprocess.Popen(adb+['shell','am','instrument','-w','-e','suite','lifecycle','-e','phase',str(args.phase),
    '-e','operation',args.operation,component],stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True)
timer=threading.Timer(180,process.kill)
timer.start()
lines=[];pid=None;ready=None;killed=False
try:
    for line in process.stdout:
        print(line,end='',flush=True);lines.append(line)
        match=re.match(r'INSTRUMENTATION_STATUS: pid=(\d+)',line)
        if match:pid=int(match[1])
        if line.strip()=='INSTRUMENTATION_STATUS: ready=lifecycle':ready=time.monotonic()
        if args.operation=='kill' and pid is not None and ready is not None and not killed:
            subprocess.run(adb+['shell','am','force-stop',application_id],check=True);killed=True
    process.wait(timeout=5)
    assert pid is not None and ready is not None,'test did not reach expected lifecycle action'
    assert not any('result=FAIL' in line or 'watchdog' in line for line in lines),'lifecycle failed'
    remaining=subprocess.run(adb+['shell','pidof',application_id],capture_output=True,text=True)
    assert not remaining.stdout.strip(),'target PID survived or restarted'
    crash=subprocess.check_output(adb+['logcat','-d','-b','crash','--pid='+str(pid)],text=True)
    assert 'FATAL EXCEPTION' not in crash and 'Fatal signal' not in crash,'target crashed'
    elapsed=time.monotonic()-ready
    assert elapsed<10,f'shutdown exceeded bound: {elapsed:.2f}'
    if args.operation in ('retain', 'permissions'):
        assert any('lifecycle_checks=PASS' in line for line in lines)
    subprocess.run(adb+['shell','input','keyevent','KEYCODE_WAKEUP'],check=True)
    subprocess.run(adb+['shell','wm','dismiss-keyguard'],check=True)
    subprocess.run(adb+['shell','cmd','statusbar','collapse'],check=True)
    if args.operation == 'screen-off':
        deadline = time.monotonic() + 180
        announced = False
        while 'mIsShowing=true' in subprocess.check_output(adb+['shell','dumpsys','window','policy'],text=True):
            if not announced:
                print('ACTION_REQUIRED: unlock the phone to verify the fresh empty process',flush=True)
                announced = True
            assert time.monotonic() < deadline, 'owner unlock required; process exit passed, cold state unverified'
            time.sleep(1)
    cold=subprocess.run(adb+['shell','am','instrument','-w','-e','suite','cold',
        component],capture_output=True,text=True,check=True,timeout=30)
    print(cold.stdout,flush=True)
    assert 'result=PASS: fresh process' in cold.stdout and 'result=FAIL' not in cold.stdout,'cold state survived restart'
    print(f'PASS: phase={args.phase}; operation={args.operation}; pid={pid} absent without crash/restart; elapsed={elapsed:.2f}s; cold state empty')
finally:
    timer.cancel()
    if process.poll() is None:process.kill();process.wait(timeout=5)
    subprocess.run(adb+['shell','am','force-stop',application_id],check=True)
    subprocess.run(adb+['shell','input','keyevent','KEYCODE_WAKEUP'],check=True)
    subprocess.run(adb+['shell','wm','dismiss-keyguard'],check=True)
