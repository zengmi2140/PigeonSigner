#!/usr/bin/env python3
"""Independently cross-check public account goldens with isolated offline Core."""
import json,re,socket,subprocess,tempfile
from pathlib import Path
root=Path(__file__).resolve().parents[2]


def load_judge_versions():
    try:
        return json.loads((root/'ci/toolchain.json').read_text())['judges']
    except (OSError,KeyError,json.JSONDecodeError) as exc:
        raise SystemExit(f'invalid judge toolchain configuration: {exc}') from exc


def require_compatible_version(actual, expected, label):
    pattern=re.compile(r'(?<![A-Za-z0-9_.+-])v?((?:0|[1-9]\d*)(?:\.(?:0|[1-9]\d*)){1,2})(?![A-Za-z0-9_.+-])')
    actual_tokens=pattern.findall(actual)
    expected_tokens=pattern.findall(expected)
    if len(actual_tokens)!=1 or len(expected_tokens)!=1:
        raise SystemExit(f'{label} version must be a complete release version: {actual!r}')
    def normalized(token):
        values=[int(part) for part in token.split('.')]
        while len(values)>2 and values[-1]==0: values.pop()
        return tuple(values)
    if normalized(actual_tokens[0])!=normalized(expected_tokens[0]):
        raise SystemExit(f'{label} version mismatch: expected {expected!r}, found {actual!r}')
    return actual_tokens[0]


expected_core=load_judge_versions()['bitcoin_core']
core_version=subprocess.check_output(['bitcoind','-nosettings','--version'],text=True).splitlines()[0]
require_compatible_version(core_version,expected_core,'Bitcoin Core')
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
            info=rpc('getnetworkinfo')
            assert info['networkactive'] is False
            require_compatible_version(info['subversion'],expected_core,'Bitcoin Core')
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
print(json.dumps({'core':core_version,'networkactive':False,'results':results,'status':'PASS: 24 independent addresses agree with offline Core'},indent=2))
