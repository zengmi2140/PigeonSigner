#!/usr/bin/env python3
import subprocess,time,xml.etree.ElementTree as E,re,json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from android_device_config import application_ids

a=['adb','-d']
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
 click('我已了解，继续使用')
import argparse
parser=argparse.ArgumentParser(description="Public UI initialization cancellation and process handoff check; no card commands.")
parser.add_argument("--profile",type=int,choices=(0,1),required=True)
parser.add_argument("--package",default=application_id,help="Installed application ID")
args=parser.parse_args()
profile=args.profile
application_id=args.package
sh('shell','am','force-stop',application_id)
sh('shell','am','start','-W','-n',application_id+'/'+MAIN_ACTIVITY)
if find(snap(),'用前须知') is not None: ack()
click('卡片钱包，贴卡签名，私钥不离开卡片')
click('Satochip，多种单签账户与卡内密钥隔离')
click('Satochip 0.16，Applet 0.1 · ECDSA 与 Taproot 单签' if profile else 'Satochip 0.12，Applet 0.5 · 三种 ECDSA 单签账户')
main=pid(application_id)
click('初始化卡片')
for _ in range(40):
 old=pid(application_id+':session')
 if old:break
 time.sleep(.25)
else:raise Exception('session process missing')
click('退出本次使用')
click('结束并返回')
for _ in range(40):
 if not pid(application_id+':session'):break
 time.sleep(.25)
else:raise Exception('session process survived')
assert pid(application_id)==main,'home process changed'
r=snap()
assert find(r,'卡片钱包，贴卡签名，私钥不离开卡片') is not None,texts(r)
assert find(r,'用前须知') is None
click('卡片钱包，贴卡签名，私钥不离开卡片')
click('Satochip，多种单签账户与卡内密钥隔离')
click('Satochip 0.16，Applet 0.1 · ECDSA 与 Taproot 单签' if profile else 'Satochip 0.12，Applet 0.5 · 三种 ECDSA 单签账户')
click('签名交易，进入钱包，核对并签署交易')
r=snap()
assert (find(r,'Taproot') is not None) == bool(profile),texts(r)
click('返回')
for _ in range(3): click('返回')
r=snap()
assert find(r,'用前须知') is None,texts(r)
assert find(r,'卡片钱包，贴卡签名，私钥不离开卡片') is not None,texts(r)
print(json.dumps(dict(profile=profile,session_pid=old,main_pid=main,result='PASS session exit, home return, card version and navigation'),ensure_ascii=False))
