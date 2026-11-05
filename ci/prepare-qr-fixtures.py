#!/usr/bin/env python3
"""Package approved public QR fixtures for JVM/device tests, never main assets."""
import base64
import hashlib
import json
from pathlib import Path
import struct
ROOT = Path(__file__).resolve().parent.parent
records = []
index = json.loads((ROOT / 'test-vectors/qr/sources.json').read_text())
for source in index['sources'][:2]:
    path = ROOT / 'test-vectors' / source['path']
    assert hashlib.sha256(path.read_bytes()).hexdigest() == source['sha256']
    for case in json.loads(path.read_text())['cases']:
        records.append(case)
output = bytearray(struct.pack('>I', len(records)))
def text(value):
    data = value.encode('ascii')
    return struct.pack('>H', len(data)) + data
for case in records:
    data = base64.b64decode(case['expected_psbt_base64'], validate=True)
    assert len(data) == case['expected_size']
    assert hashlib.sha256(data).hexdigest() == case['expected_sha256']
    output += text(case['id']) + struct.pack('>I', len(data)) + data
    output += struct.pack('>I', len(case['frames']))
    for frame in case['frames']:
        output += text(frame)
path = ROOT / 'app-android/build/generated/qr-fixtures/cases.bin'
path.parent.mkdir(parents=True, exist_ok=True)
path.write_bytes(output)
print(f'checked and packaged {len(records)} external public QR fixtures')

# Account bytes were already accepted by Sparrow in stage 0.5 (A-025).
for name in ('qr/account-case.json', 'qr/account-ur-frames.txt'):
    source = next(item for item in index['sources'] if item['path'] == name)
    path = ROOT / 'test-vectors' / name
    assert hashlib.sha256(path.read_bytes()).hexdigest() == source['sha256']
account = json.loads((ROOT / 'test-vectors/qr/account-case.json').read_text())
frames = (ROOT / 'test-vectors/qr/account-ur-frames.txt').read_text().splitlines()
assert len(frames) == 2
output = bytearray(text(account['fingerprint']) + text(account['text_qr']))
for chain in ('receive', 'change'):
    addresses = account['core_expected'][chain]['addresses']
    assert len(addresses) == 3
    for address in addresses:
        output += text(address)
output += struct.pack('>I', len(frames))
for frame in frames:
    output += text(frame)
path = ROOT / 'app-android/build/generated/qr-fixtures/account.bin'
path.write_bytes(output)
print('checked and packaged external account, six Core addresses and Sparrow-accepted UR frames')
source = next(item for item in index['sources'] if item['path'] == 'qr/native-accounts.json')
path = ROOT / 'test-vectors' / source['path']
assert hashlib.sha256(path.read_bytes()).hexdigest() == source['sha256']
native = json.loads(path.read_text())['cases']
assert len(native) == 4
output = bytearray(struct.pack('>I', len(native)))
for case in native:
    output += text(case['network']) + struct.pack('>I', case['account'])
    for key in ('fingerprint', 'text_qr', 'parent_fingerprint', 'chain_code', 'public_key'):
        output += text(case[key])
    for chain in ('receive', 'change'):
        for address in case[chain]:
            output += text(address)
(ROOT / 'app-android/build/generated/qr-fixtures/native-accounts.bin').write_bytes(output)
print('checked and packaged four independently derived native account goldens')

# Externally derived single-sig four-type accounts; public test data only.
source_path = ROOT / 'test-vectors/bip/single-sig-accounts.json'
source_index = json.loads((ROOT / 'test-vectors/bip/single-sig-sources.json').read_text())
assert hashlib.sha256(source_path.read_bytes()).hexdigest() == source_index['accounts_sha256']
cases = json.loads(source_path.read_text())['cases']
assert len(cases) == 16
output = bytearray(struct.pack('>I', len(cases)))
for case in cases:
    output += text(case['network']) + struct.pack('>II', case['purpose'], case['account'])
    for key in ('fingerprint', 'text_qr', 'parent_fingerprint', 'chain_code', 'public_key'):
        output += text(case[key])
    for chain in ('receive', 'change'):
        for address in case[chain]: output += text(address)
(ROOT / 'app-android/build/generated/qr-fixtures/single-sig-accounts.bin').write_bytes(output)
print('checked and packaged sixteen external single-signature account goldens')


# The legacy fixture uses the same test-network address encoding on Signet and regtest.
psbt_vectors = ROOT / 'test-vectors/psbt'
multisig = json.loads((psbt_vectors / 'multisig-sparrow.json').read_text())['cases'][0]
core = json.loads((psbt_vectors / 'multisig-core.json').read_text())['cases'][0]
assert multisig['type'] == core['type'] == 'p2sh-multisig'
assert multisig['receive'] == core['receive'][0] and multisig['change'] == core['change'][0]
output = b''.join(text(value) for value in (
    multisig['policy'], multisig['receive'], multisig['change'], core['cosigner']))
(ROOT / 'app-android/build/generated/qr-fixtures/multisig-account.bin').write_bytes(output)


# The native P2WSH test uses the regtest PSBT on Signet and checks change by index.
native = json.loads((psbt_vectors / 'multisig-core.json').read_text())['cases'][2]
assert native['type'] == 'p2wsh' and native['account'] == 0
output = b''.join(text(native[key]) for key in ('policy', 'cosigner', 'psbt'))
(ROOT / 'app-android/build/generated/qr-fixtures/multisig-native.bin').write_bytes(output)
