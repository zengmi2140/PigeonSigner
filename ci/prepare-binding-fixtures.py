#!/usr/bin/env python3
"""Copy only approved public test fields into the separate instrumentation assets."""
import base64
import json
from pathlib import Path

root = Path(__file__).resolve().parent.parent
vectors = json.loads((root / "test-vectors/psbt/seedsigner.json").read_text())
output = root / "app-android/build/generated/binding-fixtures"
output.mkdir(parents=True, exist_ok=True)
for name, case_id in [("review", "payment-and-change"), ("multi", "two-inputs")]:
    case = next(c for c in vectors["cases"] if c["id"] == case_id)
    wallet = vectors["wallets"][case["wallet"]]
    payload = base64.b64decode(case["psbt_base64"], validate=True)
    assert payload.startswith(b"psbt\xff")
    words = wallet["word_indices"]
    assert len(words) == 12 and all(0 <= word < 2048 for word in words)
    (output / f"{name}.psbt").write_bytes(payload)
    (output / f"{name}-words.bin").write_bytes(b"".join(word.to_bytes(2, "big") for word in words))
    (output / f"{name}-expected.json").write_text(json.dumps(case["expected"], sort_keys=True) + "\n")

# Approved external public seed UI matrix remains in the independent test APK only.
(output / "seed-ui.bin").write_bytes((root / "test-vectors/input/seed-ui.bin").read_bytes())

# Reuse A-012 public external cases for the product review UI, never main assets.
import io
import struct
matrix = io.BytesIO()
def number(value):
    matrix.write(struct.pack('>i', value))
def text(value):
    raw = value.encode('utf-8')
    assert len(raw) <= 65535
    matrix.write(struct.pack('>H', len(raw)))
    matrix.write(raw)
shield = json.loads((root / 'test-vectors/psbt/shieldsigner.json').read_text())
number(len(vectors['cases']) + len(shield['cases']))
for source, cases in [(vectors, vectors['cases']), (shield, shield['cases'])]:
    for case in cases:
        text(case['id'])
        if source is vectors:
            indices = source['wallets'][case['wallet']]['word_indices']
            text('signet')
        else:
            indices = [0] * 11 + [3]
            text('bitcoin')
        number(len(indices))
        for index in indices:
            matrix.write(struct.pack('>H', index))
        payload = base64.b64decode(case['psbt_base64'], validate=True)
        number(len(payload)); matrix.write(payload)
        expected = case['expected']
        text(expected['result'])
        text(expected.get('reason', ''))
        matrix.write(struct.pack('>q', expected.get('fee_sat', -1)))
        number(expected.get('payment_count', -1))
        number(expected.get('change_count', -1))
        matrix.write(struct.pack('>q', expected.get('lock_time', -1)))
        warnings = expected.get('warnings', [])
        number(len(warnings))
        for warning in warnings:
            text(warning)
(output / 'reviews.bin').write_bytes(matrix.getvalue())

# A-120 Core-produced PSBT v0 fixtures, never product assets.
for case in json.loads((root / "test-vectors/psbt/single-sig-core.json").read_text())["cases"]:
    if not case["mixed"]:
        payload = base64.b64decode(case["psbt"], validate=True)
        assert payload.startswith(b"psbt\xff")
        (output / f'single-sig-{case["type"]}-{case["inputs"]}-{case["sighash"]}.psbt').write_bytes(payload)
