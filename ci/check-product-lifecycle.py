#!/usr/bin/env python3
"""Observe real lifecycle actions, target PID death, and a fresh unseeded process."""
import argparse
import re
import subprocess
import threading
import time

parser=argparse.ArgumentParser()
parser.add_argument('--phase',type=int,choices=range(5),required=True)
parser.add_argument('--operation',choices=['retain','timeout','kill','sign-cancel','sign-background','card-pending'],required=True)
args=parser.parse_args()
assert not (args.phase==3 and args.operation=="timeout"), "active signing expires immediately via sign-background"
adb=['adb','-d']
subprocess.run(adb+['shell','am','force-stop','org.oms.signer'],check=True)
process=subprocess.Popen(adb+['shell','am','instrument','-w','-e','suite','lifecycle','-e','phase',str(args.phase),
    '-e','operation',args.operation,'org.oms.signer.test/org.oms.signer.BindingInstrumentation'],stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True)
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
            subprocess.run(adb+['shell','am','force-stop','org.oms.signer'],check=True);killed=True
    process.wait(timeout=5)
    assert pid is not None and ready is not None,'test did not reach expected lifecycle action'
    assert not any('result=FAIL' in line or 'watchdog' in line for line in lines),'lifecycle failed'
    remaining=subprocess.run(adb+['shell','pidof','org.oms.signer'],capture_output=True,text=True)
    assert not remaining.stdout.strip(),'target PID survived or restarted'
    crash=subprocess.check_output(adb+['logcat','-d','-b','crash','--pid='+str(pid)],text=True)
    assert 'FATAL EXCEPTION' not in crash and 'Fatal signal' not in crash,'target crashed'
    elapsed=time.monotonic()-ready
    if args.operation=='timeout':assert 29<=elapsed<45,f'wrong background expiry: {elapsed:.2f}'
    else:assert elapsed<10,f'shutdown exceeded bound: {elapsed:.2f}'
    if args.operation=='retain':assert any('lifecycle_checks=PASS' in line for line in lines)
    cold=subprocess.run(adb+['shell','am','instrument','-w','-e','suite','cold',
        'org.oms.signer.test/org.oms.signer.BindingInstrumentation'],capture_output=True,text=True,check=True,timeout=30)
    print(cold.stdout,flush=True)
    assert 'result=PASS: fresh process' in cold.stdout and 'result=FAIL' not in cold.stdout,'cold state survived restart'
    print(f'PASS: phase={args.phase}; operation={args.operation}; pid={pid} absent without crash/restart; elapsed={elapsed:.2f}s; cold state empty')
finally:
    timer.cancel()
    if process.poll() is None:process.kill();process.wait(timeout=5)
    subprocess.run(adb+['shell','am','force-stop','org.oms.signer'],check=True)
    subprocess.run(adb+['shell','input','keyevent','KEYCODE_WAKEUP'],check=True)
    subprocess.run(adb+['shell','wm','dismiss-keyguard'],check=True)
