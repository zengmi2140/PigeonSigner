#!/usr/bin/env python3
"""Recreate approved public UTF-8 oracle bytes with CPython's independent codec."""
import hashlib
import json
from pathlib import Path
import struct

root = Path(__file__).resolve().parent
contract = json.loads((root / 'sources.json').read_text())['utf8']
payload = b''
for point in contract['codepoints']:
    encoded = chr(point).encode('utf-8')
    payload += struct.pack('>IB', point, len(encoded)) + encoded
assert hashlib.sha256(payload).hexdigest() == contract['sha256']
(root / 'utf8.bin').write_bytes(payload)
print(f"PASS: {len(contract['codepoints'])} approved UTF-8 records reproduced")
