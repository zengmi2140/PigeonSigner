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
