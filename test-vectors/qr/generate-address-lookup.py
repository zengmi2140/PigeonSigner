#!/usr/bin/env python3
"""Address lookup goldens (docs/04 section 3 item 6) from pinned external tools, never OMS."""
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
# Current wallet: signet, account 0. Lookup range is receive and change index 0..199.
found=[(c,i) for c in (0,1) for i in (0,17,150,199)]
queries=[dict(coin=1,account=0,chain=c,index=i) for c,i in found]
queries+=[dict(coin=1,account=0,chain=0,index=200),dict(coin=1,account=0,chain=1,index=200),
          dict(coin=1,account=1,chain=0,index=0),dict(coin=0,account=0,chain=0,index=0)]
derived=json.loads(subprocess.check_output(['node',str(Path(__file__).with_name('address-lookup-oracle.cjs')),str(html),sha],
    input=json.dumps({'seed':seed,'queries':queries}),text=True))
native=json.loads((root/'test-vectors/qr/native-accounts.json').read_text())['cases']
signet0=next(c for c in native if c['network']=='signet' and c['account']==0)
assert derived[0]['address']==signet0['receive'][0] and derived[4]['address']==signet0['change'][0]
chain_name={0:'receive',1:'change'}
positive=[{'chain':chain_name[q['chain']],'index':q['index'],'path':"m/84h/1h/0h/%d/%d"%(q['chain'],q['index']),'scanned':q['address']} for q in derived[:8]]
positive.append(dict(positive[1],scanned='bitcoin:'+positive[1]['scanned']+'?amount=0.001&label=oms'))
positive.append(dict(positive[5],scanned=positive[5]['scanned'].upper()))
reasons=['receive index 200 is outside the lookup range','change index 200 is outside the lookup range',
         'address of signet account 1, not the current account','same key path on mainnet, other network']
negative=[{'reason':r,'scanned':q['address']} for r,q in zip(reasons,derived[8:])]
output={'source':'Pinned Ian Coleman 0.5.6 bitcoinjs module, offline library execution; python-mnemonic '+commit,
        'html_sha256':sha,'mnemonic_source':'BIP39 trezor-english-0, empty passphrase; public test fixture only',
        'wallet':{'network':'signet','account':0,'fingerprint':'73c5da0a'},'range':{'chains':['receive','change'],'first':0,'last':199},
        'found':positive,'not_found':negative,'invalid':['not an address','bitcoin:','tb1qinvalidchecksum0000000000000000000000']}
Path(__file__).with_name('address-lookup.json').write_text(json.dumps(output,indent=2)+'\n')
print('PASS: %d found, %d not found; index 0 agrees with native-accounts'%(len(positive),len(negative)))
