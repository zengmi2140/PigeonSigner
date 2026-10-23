#!/usr/bin/env python3
"""Independently cross-check public account goldens with isolated offline Core."""
import json,socket,subprocess,tempfile
from pathlib import Path
root=Path(__file__).resolve().parents[2]
cases=json.loads((root/'test-vectors/qr/native-accounts.json').read_text())['cases']
results=[]
for network in ('bitcoin','signet'):
    with tempfile.TemporaryDirectory(prefix='oms-account-core-') as directory:
        with socket.socket() as sock:
            sock.bind(('127.0.0.1',0));port=sock.getsockname()[1]
        flags=[f'-datadir={directory}',f'-rpcport={port}']+(['-signet'] if network=='signet' else [])
        process=subprocess.Popen(['bitcoind',*flags,'-server=1','-listen=0','-networkactive=0','-dnsseed=0','-fixedseeds=0','-printtoconsole=0'],stdout=subprocess.DEVNULL,stderr=subprocess.PIPE)
        def rpc(*args):
            output=subprocess.check_output(['bitcoin-cli',*flags,'-rpcwait','-rpcwaittimeout=20',*args],text=True)
            return json.loads(output)
        try:
            assert rpc('getnetworkinfo')['networkactive'] is False
            for case in cases:
                if case['network']!=network:continue
                for chain,name in [(0,'receive'),(1,'change')]:
                    desc=f"wpkh([{case['fingerprint']}/84h/{case['coin_type']}h/{case['account']}h]{case['xpub']}/{chain}/*)"
                    canonical=rpc('getdescriptorinfo',desc)['descriptor']
                    actual=rpc('deriveaddresses',canonical,'[0,2]')
                    assert actual==case[name],(network,case['account'],chain)
                    results.append({'network':network,'account':case['account'],'chain':chain,'descriptor':canonical,'addresses':actual})
        finally:
            try:subprocess.run(['bitcoin-cli',*flags,'stop'],check=True,capture_output=True)
            finally:
                try:process.wait(timeout=20)
                except subprocess.TimeoutExpired:process.terminate();process.wait(timeout=10)
print(json.dumps({'core':subprocess.check_output(['bitcoind','--version'],text=True).splitlines()[0],'networkactive':False,'results':results,'status':'PASS: 24 independent addresses agree with offline Core'},indent=2))
