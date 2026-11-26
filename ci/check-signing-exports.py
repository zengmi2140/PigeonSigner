#!/usr/bin/env python3
"""Judge public product exports using a temporary, network-disabled Bitcoin Core."""
import argparse
import base64
import hashlib
import json
from pathlib import Path
import re
import shutil
import socket
import subprocess
import tempfile
import time

parser = argparse.ArgumentParser()
parser.add_argument('--out', required=True, type=Path)
parser.add_argument('logs', nargs='+', type=Path)
args = parser.parse_args()
root = Path(__file__).resolve().parent.parent
vectors = json.loads((root / 'test-vectors/psbt/seedsigner.json').read_text())
originals = {name: next(c['psbt_base64'] for c in vectors['cases'] if c['id'] == case)
             for name, case in [('review', 'payment-and-change'), ('multi', 'two-inputs')]}
exports = []
for log in args.logs:
    content = log.read_text()
    found = re.findall(r'^INSTRUMENTATION_STATUS: signed_(review|multi)=([A-Za-z0-9+/=]+)$', content, re.M)
    assert len(found) == 1, f'expected one public export per device run: {log}'
    card_pass = (f'INSTRUMENTATION_RESULT: result=PASS: cardexport {found[0][0]}' in content.splitlines()
                 and 'INSTRUMENTATION_CODE: -1' in content.splitlines())
    assert (card_pass or 'PASS: mode=signing;' in content) and 'result=FAIL' not in content, log
    exports.append((str(log), found[0][0], found[0][1]))
assert {name for _, name, _ in exports} == {'review', 'multi'}
work = Path(tempfile.mkdtemp(prefix='oms-product-signing-'))
with socket.socket() as sock:
    sock.bind(('127.0.0.1', 0))
    port = sock.getsockname()[1]
base = ['bitcoin-cli', '-regtest', f'-datadir={work}', f'-rpcport={port}']
def rpc(method, *arguments):
    result = subprocess.run(base + [method] + list(arguments), capture_output=True, text=True, check=True)
    try:
        return json.loads(result.stdout)
    except json.JSONDecodeError:
        return result.stdout.strip()
node = subprocess.Popen(['bitcoind', '-regtest', f'-datadir={work}', f'-rpcport={port}',
    '-rpcbind=127.0.0.1', '-rpcallowip=127.0.0.1', '-server=1', '-networkactive=0',
    '-listen=0', '-dnsseed=0', '-discover=0', '-fixedseeds=0'], stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
try:
    deadline = time.monotonic() + 20
    while True:
        try:
            info = rpc('getnetworkinfo')
            break
        except subprocess.CalledProcessError:
            assert node.poll() is None and time.monotonic() < deadline, 'temporary Core did not start'
            time.sleep(.1)
    assert info['networkactive'] is False and info['connections'] == 0
    report = {'tool': info['subversion'], 'networkactive': False, 'connections': 0, 'exports': []}
    for log, name, signed in exports:
        raw = base64.b64decode(signed, validate=True)
        decoded = rpc('decodepsbt', signed)
        unsigned = rpc('decodepsbt', originals[name])
        assert decoded['tx'] == unsigned['tx'], 'export changed the frozen transaction'
        signatures = [item.get('partial_signatures', {}) for item in decoded['inputs']]
        assert len(signatures) == (1 if name == 'review' else 2)
        assert all(len(item) == 1 and next(iter(item.values())).endswith('01') for item in signatures), 'missing or invalid partial signature'
        assert all({key for key, value in item.items() if value} == {'partial_signatures'} for item in decoded['inputs'])
        assert all(not any(item.values()) for item in decoded['outputs'])
        assert not decoded.get('global_xpubs') and not decoded.get('proprietary') and not decoded.get('unknown')
        combined = rpc('combinepsbt', json.dumps([originals[name], signed]))
        analysis = rpc('analyzepsbt', combined)
        final = rpc('finalizepsbt', combined)
        assert final['complete'] is True
        signature = bytes.fromhex(next(iter(signatures[0].values())))
        assert raw.count(signature) == 1
        bad_signature = bytearray(signature)
        bad_signature[-2] ^= 1
        bad = base64.b64encode(raw.replace(signature, bytes(bad_signature), 1)).decode()
        bad_combined = rpc('combinepsbt', json.dumps([originals[name], bad]))
        rejected = rpc('finalizepsbt', bad_combined)
        assert rejected['complete'] is False, 'independent judge accepted a corrupted partial signature'
        report['exports'].append({'log': log, 'fixture': name, 'sha256': hashlib.sha256(raw).hexdigest(),
            'decoded': decoded, 'analysis': analysis, 'finalized': final,
            'corrupted_signature_complete': rejected['complete']})
    args.out.write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    print(f"PASS: {len(exports)} native product exports; 1/2 signatures; trimmed unchanged transaction; Core combine/analyze/finalize; corrupted partial signature rejected; no network")
finally:
    try:
        rpc('stop')
    except (subprocess.CalledProcessError, OSError):
        pass
    try:
        node.wait(timeout=10)
    except subprocess.TimeoutExpired:
        node.terminate()
        node.wait(timeout=5)
    shutil.rmtree(work)
