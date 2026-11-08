#!/usr/bin/env python3
"""Single-sig external Core judge. Isolated offline regtest, public test seed only."""
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import socket
import subprocess
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parent.parent
CI_DIR = Path(__file__).resolve().parent
if str(CI_DIR) not in sys.path:
    sys.path.insert(0, str(CI_DIR))
from external_fixture_sources import check_current_policy, read_sources, verify_bundle

TOOLS = Path(os.environ.get('OMS_DEV_TOOLS', Path.home() / '.local/share/oms-dev'))
SEED = '5eb00bbddcf069084889a8ab9155568165f5c453ccb85e70811aaed6f6da5fc19a5ac40b389cd370d086206dec8aa6c43daea6690f20ad3d8d48b2d2ce9e38e4'
TYPES = {44: 'p2pkh', 49: 'p2sh-p2wpkh', 84: 'p2wpkh', 86: 'p2tr'}
WRAP = {44: 'pkh({})', 49: 'sh(wpkh({}))', 84: 'wpkh({})', 86: 'tr({})'}
CLI = ROOT / 'target/debug/oms-cli'
OUT = ROOT / 'test-vectors/psbt/single-sig-core.json'
ACCOUNTS = ROOT / 'test-vectors/bip/single-sig-accounts.json'


def load_external_source():
    sources = read_sources(ROOT)
    check_current_policy(ROOT, sources)
    bundle = verify_bundle(TOOLS, sources)
    tool = sources['tool']
    bundle_source = tool['bundle']
    return tool['version'], bundle_source['sha256'], bundle


def load_judge_versions():
    try:
        return json.loads((ROOT / 'ci/toolchain.json').read_text())['judges']
    except (OSError, KeyError, json.JSONDecodeError) as exc:
        raise SystemExit(f'invalid judge toolchain configuration: {exc}') from exc


def require_compatible_version(actual, expected, label):
    pattern = re.compile(r'(?<![A-Za-z0-9_.+-])v?((?:0|[1-9]\d*)(?:\.(?:0|[1-9]\d*)){1,2})(?![A-Za-z0-9_.+-])')
    actual_tokens = pattern.findall(actual)
    expected_tokens = pattern.findall(expected)
    if len(actual_tokens) != 1 or len(expected_tokens) != 1:
        raise SystemExit(f'{label} version must be a complete release version: {actual!r}')

    def normalized(token):
        values = [int(part) for part in token.split('.')]
        while len(values) > 2 and values[-1] == 0:
            values.pop()
        return tuple(values)

    if normalized(actual_tokens[0]) != normalized(expected_tokens[0]):
        raise SystemExit(f'{label} version mismatch: expected {expected!r}, found {actual!r}')
    return actual_tokens[0]


def run(*args):
    return subprocess.check_output([str(a) for a in args], text=True).strip()


def main():
    source_version, bundle_hash, bundle = load_external_source()
    expected_core = load_judge_versions()['bitcoin_core']
    version = run('bitcoind', '-nosettings', '-version').splitlines()[0]
    require_compatible_version(version, expected_core, 'Bitcoin Core')
    subprocess.run(['cargo', 'build', '--locked', '-q', '-p', 'oms-cli'], cwd=ROOT, check=True)
    external = json.loads(subprocess.check_output(['node', str(ROOT / 'test-vectors/bip/single-sig-oracle.cjs'),
        str(bundle), bundle_hash], input=json.dumps({'seed': SEED}), text=True))
    with tempfile.TemporaryDirectory(prefix='oms-single-sig-') as work:
        with socket.socket() as sock:
            sock.bind(('127.0.0.1', 0)); port = sock.getsockname()[1]
        base = ['bitcoin-cli', '-regtest', f'-datadir={work}', f'-rpcport={port}']
        oracle_main = False
        oracle_test = False
        test_base = ['bitcoin-cli', '-signet', f'-datadir={work}/test', f'-rpcport={port+2}']
        main_base = ['bitcoin-cli', f'-datadir={work}/main', f'-rpcport={port+1}']
        def rpc(method, wallet=None, **kwargs):
            args = (main_base if oracle_main else test_base if oracle_test else base) + ([f'-rpcwallet={wallet}'] if wallet else []) + ['-named', method]
            args += [f'{k}={json.dumps(v) if not isinstance(v,str) else v}' for k,v in kwargs.items()]
            result = run(*args)
            try: return json.loads(result)
            except json.JSONDecodeError: return result
        node = subprocess.Popen(['bitcoind', '-regtest', f'-datadir={work}', f'-rpcport={port}', '-server=1',
            '-rpcbind=127.0.0.1', '-rpcallowip=127.0.0.1', '-networkactive=0', '-listen=0', '-dnsseed=0', '-discover=0', '-fixedseeds=0'], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        Path(work, 'test').mkdir()
        test_node = subprocess.Popen(['bitcoind', '-signet', f'-datadir={work}/test', f'-rpcport={port+2}', '-server=1', '-networkactive=0', '-listen=0', '-dnsseed=0', '-discover=0', '-fixedseeds=0'], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        Path(work, 'main').mkdir()
        main_node = subprocess.Popen(['bitcoind', f'-datadir={work}/main', f'-rpcport={port+1}', '-server=1', '-networkactive=0', '-listen=0', '-dnsseed=0', '-discover=0', '-fixedseeds=0'], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            for _ in range(150):
                try: info = rpc('getnetworkinfo'); break
                except subprocess.CalledProcessError: time.sleep(.2)
            else: raise RuntimeError('Core failed to start')
            assert info['networkactive'] is False and info['connections'] == 0
            require_compatible_version(info['subversion'], expected_core, 'Bitcoin Core')
            for case in external:
                value=0
                for char in case['xpub']: value=value*58+'123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz'.index(char)
                raw=value.to_bytes(82,'big')
                assert hashlib.sha256(hashlib.sha256(raw[:-4]).digest()).digest()[:4]==raw[-4:]
                case['parent_fingerprint']=raw[5:9].hex()
                assert case['chain_code']==raw[13:45].hex() and case['public_key']==raw[45:78].hex()
                oracle_main = case['network'] == 'bitcoin'
                oracle_test = not oracle_main
                key = f'[{case["fingerprint"]}/{case["purpose"]}h/{case["coin_type"]}h/{case["account"]}h]{case["xpub"]}'
                for chain, label in [(0,'receive'),(1,'change')]:
                    desc = rpc('getdescriptorinfo', descriptor=WRAP[case['purpose']].format(key+f'/{chain}/*'))['descriptor']
                    case[label] = rpc('deriveaddresses', descriptor=desc, range=[0,2])
                actual = run(CLI, 'account', '--network', case['network'], '--path', f'm/{case["purpose"]}h/{case["coin_type"]}h/{case["account"]}h', '--test-seed')
                assert f'account export: {case["text_qr"]}' in actual or case['xpub'] in actual
                for label in ['receive','change']:
                    for i, address in enumerate(case[label][:3 if label=='receive' else 1]):
                        assert address in actual, (case['purpose'], case['network'], label, i)
            oracle_main = False
            oracle_test = False
            ACCOUNTS.write_text(json.dumps({'source': version, 'account_source': f'Ian Coleman {source_version} bitcoinjs, SHA-256 {bundle_hash}', 'cases': external}, indent=2)+'\n')
            rpc('createwallet', wallet_name='miner'); miner = rpc('getnewaddress', wallet='miner')
            rpc('generatetoaddress', nblocks=101, address=miner)
            cases = []
            for purpose, kind in TYPES.items():
                account = next(c for c in external if c['purpose']==purpose and c['network']=='signet' and c['account']==0)
                name = str(purpose)
                rpc('createwallet', wallet_name=name, disable_private_keys=True, blank=True)
                key = f'[{account["fingerprint"]}/{purpose}h/1h/0h]{account["xpub"]}'
                requests=[]
                for chain in [0,1]:
                    desc=rpc('getdescriptorinfo', descriptor=WRAP[purpose].format(key+f'/{chain}/*'))['descriptor']
                    requests.append(dict(desc=desc, active=True, internal=chain==1, timestamp='now', range=[0,20]))
                assert all(x['success'] for x in rpc('importdescriptors', wallet=name, requests=requests))
                addresses=rpc('deriveaddresses', descriptor=requests[0]['desc'], range=[0,2])
                for i, amount in enumerate([1,2,3]): rpc('sendtoaddress', wallet='miner', address=addresses[i], amount=amount, fee_rate=1)
                rpc('generatetoaddress', nblocks=1, address=miner)
                utxos=rpc('listunspent', wallet=name)
                assert len(utxos)==3
                for count in [1,3,"mixed"]:
                    selected=utxos[:count] if isinstance(count,int) else utxos[:1] + rpc("listunspent", wallet="miner", minconf=101)[:1]
                    value=sum(u['amount'] for u in selected)
                    change=rpc('deriveaddresses', descriptor=requests[1]['desc'], range=[0,0])[0]
                    unsigned=rpc('createpsbt', inputs=[dict(txid=u['txid'],vout=u['vout']) for u in selected], outputs=[{miner:round(value-.11,8)},{change:.1}])
                    for sighash in (['DEFAULT','ALL'] if purpose==86 else ['ALL']):
                        psbt=rpc('walletprocesspsbt', wallet=name, psbt=unsigned, sign=False, sighashtype=sighash, bip32derivs=True)['psbt']
                        if count == 'mixed':
                            psbt=rpc('walletprocesspsbt', wallet='miner', psbt=psbt, sign=True, sighashtype='ALL', bip32derivs=True)['psbt']
                        source=Path(work)/'input.psbt';signed=Path(work)/'signed.psbt';source.write_text(psbt)
                        args=[CLI,'sign','--network','regtest','--type',kind,'--test-seed','--psbt',source,'--out',signed]
                        if count==3:args += ['--fail-at','1','--resume']
                        output=run(*args)
                        combined=rpc('combinepsbt', txs=[psbt,signed.read_text().strip()])
                        final=rpc('finalizepsbt', psbt=combined)
                        assert final['complete'], (kind,count,sighash)
                        accepted=rpc('testmempoolaccept', rawtxs=[final['hex']])[0]
                        assert accepted['allowed'], (kind,count,sighash,accepted)
                        cases.append(dict(type=kind,inputs=len(selected),owned_inputs=count if isinstance(count,int) else 1,mixed=count=="mixed",sighash=sighash,psbt=psbt,signed=signed.read_text().strip(),finalize=final,accept=accepted))
                        print(f'Core passed {kind} {count} inputs {sighash}',flush=True)
            OUT.write_text(json.dumps({'source':version,'networkactive':False,'cases':cases},indent=2)+'\n')
        finally:
            oracle_main = False
            oracle_test = False
            test_node.terminate(); test_node.wait(timeout=30)
            main_node.terminate(); main_node.wait(timeout=30)
            try: rpc('stop'); node.wait(timeout=30)
            except Exception: node.terminate(); node.wait(timeout=30)

if __name__ == '__main__': main()
