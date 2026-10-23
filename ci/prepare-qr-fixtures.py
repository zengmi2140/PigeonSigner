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
