#!/usr/bin/env python3
import os,subprocess,time,xml.etree.ElementTree as E,re,json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from android_device_config import application_ids

serial=os.environ.get('OMS_ADB_SERIAL')
a=['adb','-s',serial] if serial else ['adb','-d']
application_id, _ = application_ids()
MAIN_ACTIVITY = 'org.oms.signer.MainActivity'
def sh(*args):return subprocess.check_output(a+list(args),text=True)
def snap():
 sh('shell','uiautomator','dump','/sdcard/pigeon-return-ui.xml')
 return E.fromstring(sh('shell','cat','/sdcard/pigeon-return-ui.xml'))
def texts(r):return [n.attrib.get('text') or n.attrib.get('content-desc') for n in r.iter('node')]
def find(r,label):
 return next((n for n in r.iter('node') if label in [n.attrib.get('text'),n.attrib.get('content-desc')]),None)
def click(label):
 deadline=time.monotonic()+20
 while True:
  r=snap();n=find(r,label)
  if n is not None:break
  if time.monotonic()>=deadline:raise Exception('missing '+label+' '+str(texts(r)))
  time.sleep(.25)
 b=list(map(int,re.findall(r'\d+',n.attrib['bounds'])))
 sh('shell','input','tap',str((b[0]+b[2])//2),str((b[1]+b[3])//2))
def pid(name):
 return subprocess.run(a+['shell','pidof',name],capture_output=True,text=True).stdout.strip()
def ack():
 for _ in range(10):
  r=snap()
  if find(r,'用前须知') is None:raise Exception('notice missing')
  if find(r,'请向下滑动，阅读完整内容') is None:break
  sh('shell','input','swipe','540','1500','540','600','300')
 else:raise Exception('scroll gate not reached')
 click('开始使用')
def wait_for(predicate,message):
 deadline=time.monotonic()+20
 while True:
  r=snap()
  if predicate(r):return r
  if time.monotonic()>=deadline:raise Exception(message+' '+str(texts(r)))
  time.sleep(.25)
import argparse
parser=argparse.ArgumentParser(description="Public UI initialization cancellation and process handoff check; no card commands.")
parser.add_argument("--package",default=application_id,help="Installed application ID")
args=parser.parse_args()
application_id=args.package
sh('shell','am','force-stop',application_id)
sh('shell','am','start','-W','-n',application_id+'/'+MAIN_ACTIVITY)
if find(snap(),'用前须知') is not None: ack()
click('卡片工具，管理已存卡片、初始化新卡与重置卡片')
click('初始化新卡')
click('Satochip，0.12 / 0.16，开源比特币智能卡，支持 0.12 与 0.16 固件')
main=pid(application_id)
for _ in range(40):
 old=pid(application_id+':session')
 if old:break
 time.sleep(.25)
else:raise Exception('session process missing')
click('返回')
for _ in range(40):
 if not pid(application_id+':session'):break
 time.sleep(.25)
else:raise Exception('session process survived')
assert pid(application_id)==main,'home process changed'
time.sleep(1)
r=wait_for(lambda r:find(r,'卡片工具') is not None and find(r,'初始化新卡') is not None,'did not return to card tools')
assert find(r,'用前须知') is None
assert not any(any(message in (t or '') for message in ('本次会话已结束', '会话已中断', '本次操作已中断')) for t in texts(r)), 'normal cancellation must be silent'
click('初始化新卡')
click('Satochip，0.12 / 0.16，开源比特币智能卡，支持 0.12 与 0.16 固件')
r=wait_for(lambda r:find(r,'初始化卡片') is not None,'missing card init after reentry')
click('返回')
for _ in range(40):
 if not pid(application_id+':session'):break
 time.sleep(.25)
else:raise Exception('second session process survived')
wait_for(lambda r:find(r,'卡片工具') is not None,'did not return to card tools after second init')
click('返回')
r=wait_for(lambda r:find(r,'我的钱包') is not None,'did not return to home')
assert find(r,'用前须知') is None,texts(r)
click('添加钱包')
wait_for(lambda r:find(r,'选择硬件签名卡') is not None,'add wallet did not open')
click('返回')
for _ in range(40):
 if not pid(application_id+':session'):break
 time.sleep(.25)
else:raise Exception('add-wallet session process survived')
time.sleep(1)
r=wait_for(lambda r:find(r,'我的钱包') is not None,'add wallet did not return home')
assert not any(any(message in (t or '') for message in ('本次会话已结束', '会话已中断', '本次操作已中断')) for t in texts(r)), 'add-wallet cancellation must be silent'
print(json.dumps(dict(session_pid=old,main_pid=main,result='PASS session exit, card-tools return and navigation'),ensure_ascii=False))
