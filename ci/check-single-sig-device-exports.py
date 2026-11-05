#!/usr/bin/env python3
"""Judge single-sig USB exports with installed Sparrow 2.5.2 and offline Core 31.1.

Reads only public fixture exports. Sparrow's bundled JVM is launched through JNI
because jpackage does not ship a java executable; no app UI or wallet is opened.
"""
import argparse
import base64
import hashlib
import json
from pathlib import Path
import re
import socket
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parent.parent


def run(*args):
    return subprocess.check_output([str(a) for a in args], text=True, stderr=subprocess.STDOUT).strip()


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--out',type=Path,required=True)
    parser.add_argument('--sparrow-app',type=Path,default=Path('/Applications/Sparrow.app'))
    parser.add_argument('logs',type=Path,nargs='+')
    args=parser.parse_args();args.out.mkdir(parents=True,exist_ok=True)
    fixtures=json.loads((ROOT/'test-vectors/psbt/single-sig-core.json').read_text())['cases']
    goldens=json.loads((ROOT/'test-vectors/bip/single-sig-accounts.json').read_text())['cases']
    cases=[]
    for log in args.logs:
        text=log.read_text()
        assert 'single_sig_checks=PASS:' in text and 'result=FAIL' not in text, log
        case=re.findall(r'^INSTRUMENTATION_STATUS: single_sig_case=(\S+)$',text,re.M)
        sig=re.findall(r'^INSTRUMENTATION_STATUS: signed_single_sig=(\S+)$',text,re.M)
        cbor=re.findall(r'^INSTRUMENTATION_STATUS: account_cbor=(\S+)$',text,re.M)
        account=re.findall(r'^INSTRUMENTATION_STATUS: account_text=(\S+)$',text,re.M)
        assert len(case)==len(sig)==len(cbor)==len(account)==1,log
        kind,sighash=case[0].rsplit('-',1)
        original=next(c for c in fixtures if c['type']==kind and c['inputs']==3 and not c['mixed'] and c['sighash']==sighash)
        purpose={'p2pkh':44,'p2sh-p2wpkh':49,'p2wpkh':84,'p2tr':86}[kind]
        golden=next(c for c in goldens if c['network']=='signet' and c['account']==0 and c['purpose']==purpose)
        assert account[0]==golden['text_qr']
        cases.append((log,kind,sighash,sig[0],cbor[0],original,golden))
    runtime=args.sparrow_app/'Contents/runtime/Contents/Home'
    assert 'app-version=2.5.2' in (args.sparrow_app/'Contents/app/Sparrow.cfg').read_text()
    modules=runtime/'lib/modules'
    report={'sparrow':'2.5.2','sparrow_modules_sha256':hashlib.sha256(modules.read_bytes()).hexdigest(),'core':run('bitcoind','-nosettings','-version').splitlines()[0],'exports':[]}
    assert 'v31.1' in report['core']
    with tempfile.TemporaryDirectory(prefix='oms69-device-judge-') as tmp:
        work=Path(tmp);sources=ROOT/'ci/sparrow-single-sig'
        java_home=Path(run('/usr/libexec/java_home','-v','17'))
        run('clang','-I'+str(java_home/'include'),'-I'+str(java_home/'include/darwin'),sources/'JvmLauncher.c','-o',work/'jvm')
        run(java_home/'bin/javac','-d',work,sources/'SingleSigSparrowJudge.java',sources/'SingleSigAccountJudge.java')
        def sparrow(cls,*files):
            return run(work/'jvm',runtime/'lib/server/libjvm.dylib','-Djava.class.path='+str(work),cls,*files)
        with socket.socket() as sock:sock.bind(('127.0.0.1',0));port=sock.getsockname()[1]
        node_dir=work/'node';node_dir.mkdir()
        base=['bitcoin-cli','-regtest',f'-datadir={node_dir}',f'-rpcport={port}']
        def rpc(method,*values):
            result=run(*base,method,*values)
            try:return json.loads(result)
            except json.JSONDecodeError:return result
        node=subprocess.Popen(['bitcoind','-regtest',f'-datadir={node_dir}',f'-rpcport={port}','-server=1','-rpcbind=127.0.0.1','-rpcallowip=127.0.0.1','-networkactive=0','-listen=0','-dnsseed=0','-discover=0','-fixedseeds=0'],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        try:
            for _ in range(150):
                try:info=rpc('getnetworkinfo');break
                except subprocess.CalledProcessError:time.sleep(.1)
            else:raise RuntimeError('offline Core did not start')
            assert info['connections']==0 and info['networkactive'] is False
            for number,(log,kind,sighash,sig,cbor,original,golden) in enumerate(cases):
                raw=base64.b64decode(sig,validate=True);encoded=base64.b64decode(cbor,validate=True)
                source=work/'original.psbt';signed=work/'signed.psbt';account=work/'account.cbor';expected=work/'account.properties'
                source.write_bytes(base64.b64decode(original['psbt'],validate=True));signed.write_bytes(raw);account.write_bytes(encoded)
                expressions={'p2pkh':'[PUBLIC_KEY_HASH]','p2sh-p2wpkh':'[SCRIPT_HASH, WITNESS_PUBLIC_KEY_HASH]','p2wpkh':'[WITNESS_PUBLIC_KEY_HASH]','p2tr':'[TAPROOT]'}[kind]
                expected.write_text('\n'.join([f'path={golden["purpose"]}\'/1\'/0\'',f'scripts={expressions}',f'key={golden["public_key"]}',f'chain={golden["chain_code"]}',f'parent={golden["parent_fingerprint"]}'])+'\n')
                signature_judge=sparrow('SingleSigSparrowJudge',source,signed)
                account_judge=sparrow('SingleSigAccountJudge',account,expected)
                unsigned=rpc('decodepsbt',original['psbt']);decoded=rpc('decodepsbt',sig)
                assert decoded['tx']==unsigned['tx']
                assert len(decoded['inputs'])==3
                for item in decoded['inputs']:
                    populated={key for key,value in item.items() if value}
                    if kind=='p2tr':
                        assert populated=={'taproot_key_path_sig'}, item
                        signature=item['taproot_key_path_sig']
                        assert len(signature)==(128 if sighash=='DEFAULT' else 130)
                        assert sighash=='DEFAULT' or signature.endswith('01')
                    else:
                        assert populated=={'partial_signatures'}, item
                        assert len(item['partial_signatures'])==1 and next(iter(item['partial_signatures'].values())).endswith('01')
                assert all(not any(item.values()) for item in decoded['outputs'])
                combined=rpc('combinepsbt',json.dumps([original['psbt'],sig]));final=rpc('finalizepsbt',combined)
                assert final['complete'] is True
                (args.out/f'{number}-{kind}-{sighash}-signed.psbt').write_bytes(raw)
                record={'log':str(log),'type':kind,'sighash':sighash,'sha256':hashlib.sha256(raw).hexdigest(),'sparrow_signatures':signature_judge,'sparrow_account':account_judge,'core_finalized':final,'decoded':decoded}
                report['exports'].append(record)
                print('PASS USB export:',log,kind,sighash,flush=True)
        finally:
            subprocess.run(base+['stop'],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
            try:node.wait(timeout=15)
            except subprocess.TimeoutExpired:node.terminate();node.wait(timeout=10)
    report['passed']=True
    (args.out/'summary.json').write_text(json.dumps(report,indent=2)+'\n')

if __name__=='__main__':main()
