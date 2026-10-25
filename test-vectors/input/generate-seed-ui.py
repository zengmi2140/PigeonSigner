#!/usr/bin/env python3
"""Regenerate public goldens using pinned external implementations, never OMS."""
import hashlib,json,os,subprocess,sys
from pathlib import Path
root=Path(__file__).resolve().parents[2]
refs=Path(os.environ.get('OMS_DEV_TOOLS',Path.home()/'.local/share/oms-dev'))
source=refs/'references/python-mnemonic'
assert subprocess.check_output(['git','-C',str(source),'rev-parse','HEAD'],text=True).strip()=='b57a5ad77a981e743f4167ab2f7927a55c1e82a8'
sys.path.insert(0,str(source/'src'))
from mnemonic import Mnemonic
html=refs/'bip39-0.5.6/bip39-standalone.html'
sha='129b03505824879b8a4429576e3de6951c8599644c1afcaae80840f79237695a'
assert hashlib.sha256(html.read_bytes()).hexdigest()==sha
official=json.loads((root/'test-vectors/bip/bip39.json').read_text())['positive']
short=next(c for c in official if c['id']=='trezor-english-0')
long=next(c for c in official if c['id']=='trezor-english-8')
wordlist_path=root/'app-android/src/main/assets/bip39-english.txt'
assert hashlib.sha256(wordlist_path.read_bytes()).hexdigest()=='2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda'
wordlist=wordlist_path.read_text().splitlines()
cases=[]; inputs=[]
for name,base,points in [('12-none',short,[]),('12-ascii',short,list(map(ord,'TREZOR'))),('24-ascii',long,list(map(ord,'TREZOR'))),('24-none',long,[]),('12-composed',short,[233]),('12-decomposed',short,[101,769]),('12-mixed',short,[97,65,55,33,32,0x1f600,0])]:
 phrase=base['mnemonic']; password=''.join(map(chr,points))
 seed=Mnemonic.to_seed(phrase,password).hex()
 inputs.append({'seed':seed,'root':base['root_xprv'] if password=='TREZOR' else None})
 cases.append({'id':name,'word_indices':[wordlist.index(w) for w in phrase.split()], 'passphrase_codepoints':points})
expected=json.loads(subprocess.check_output(['node',str(Path(__file__).with_name('oracle.cjs')),str(html),sha],input=json.dumps(inputs),text=True))
for case,value in zip(cases,expected): case.update(value)
bip84=json.loads((root/'test-vectors/bip/bip84.json').read_text())
assert cases[0]['address']==bip84['addresses'][0]['address']
assert cases[4]['fingerprint']==cases[5]['fingerprint'] and cases[4]['address']==cases[5]['address']
assert cases[0]['fingerprint']!=cases[4]['fingerprint']
output={'source':'https://github.com/iancoleman/bip39/releases/tag/0.5.6','html_sha256':sha,'mnemonic_commit':'b57a5ad77a981e743f4167ab2f7927a55c1e82a8','scope':'Public fixtures only. External library execution, not browser UI verification. See A-024.','network':'bitcoin','account_path':'m/84h/0h/0h','receive_index':0,'cases':cases}
Path(__file__).with_name('seed-ui.json').write_text(json.dumps(output,indent=2)+'\n')
import struct
data=struct.pack('>I',len(cases))
for c in cases:
 data+=struct.pack('>I',len(c['word_indices']))+b''.join(struct.pack('>H',w) for w in c['word_indices'])
 data+=struct.pack('>I',len(c['passphrase_codepoints']))+b''.join(struct.pack('>I',w) for w in c['passphrase_codepoints'])
 for key in ('id','fingerprint','address'):
  value=c[key].encode('ascii'); data+=struct.pack('>H',len(value))+value
Path(__file__).with_name('seed-ui.bin').write_bytes(data)
print('PASS: 7 external public fingerprint/address goldens; official BIP39 roots and BIP84 address agree; NFKD equivalent')
