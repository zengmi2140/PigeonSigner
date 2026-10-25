#!/usr/bin/env python3
"""Public account goldens from pinned external tools, never OMS."""
import hashlib,json,os,subprocess,sys
from pathlib import Path
root=Path(__file__).resolve().parents[2]
refs=Path(os.environ.get('OMS_DEV_TOOLS',Path.home()/'.local/share/oms-dev'))
source=refs/'references/python-mnemonic'
commit='b57a5ad77a981e743f4167ab2f7927a55c1e82a8'
assert subprocess.check_output(['git','-C',str(source),'rev-parse','HEAD'],text=True).strip()==commit
sys.path.insert(0,str(source/'src'))
from mnemonic import Mnemonic
html=refs/'bip39-0.5.6/bip39-standalone.html'
sha='129b03505824879b8a4429576e3de6951c8599644c1afcaae80840f79237695a'
assert hashlib.sha256(html.read_bytes()).hexdigest()==sha
official=json.loads((root/'test-vectors/bip/bip39.json').read_text())['positive']
phrase=next(c for c in official if c['id']=='trezor-english-0')['mnemonic']
seed=Mnemonic.to_seed(phrase,'').hex()
cases=json.loads(subprocess.check_output(['node',str(Path(__file__).with_name('account-oracle.cjs')),str(html),sha],input=json.dumps({'seed':seed}),text=True))
alphabet='123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz'
for case in cases:
 value=0
 for character in case['xpub']:value=value*58+alphabet.index(character)
 raw=value.to_bytes(82,'big')
 assert hashlib.sha256(hashlib.sha256(raw[:-4]).digest()).digest()[:4]==raw[-4:]
 assert raw[4]==3 and raw[9:13]==(0x80000000+case['account']).to_bytes(4,'big')
 case.update(parent_fingerprint=raw[5:9].hex(),chain_code=raw[13:45].hex(),public_key=raw[45:78].hex())
bip84=json.loads((root/'test-vectors/bip/bip84.json').read_text())
assert cases[0]['receive'][0]==bip84['addresses'][0]['address']
assert all(c['fingerprint']=='73c5da0a' for c in cases)
output={'source':'Pinned Ian Coleman 0.5.6 bitcoinjs module, offline library execution; python-mnemonic '+commit,'html_sha256':sha,'mnemonic_source':'BIP39 trezor-english-0, empty passphrase; public test fixture only','cases':cases}
Path(__file__).with_name('native-accounts.json').write_text(json.dumps(output,indent=2)+'\n')
print('PASS: 4 external BIP84 account exports; 24 addresses; official BIP84 first address agrees')
