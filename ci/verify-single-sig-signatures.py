#!/usr/bin/env python3
"""Independent signature judge: pinned BIP340 reference and Python ecdsa."""
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import sys
import ecdsa

path = Path(os.environ.get('OMS_DEV_TOOLS', Path.home() / '.local/share/oms-dev')) / 'references/bips/bip-0340/reference.py'
assert hashlib.sha256(path.read_bytes()).hexdigest() == '4b1d4ad9e60820df4a6d239733d52b014bc03e4c47afd757a2fe4d3b586d892c'
spec = importlib.util.spec_from_file_location('bip340', path)
bip340 = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bip340)
for item in json.load(sys.stdin):
    key, digest, signature = (bytes.fromhex(item[k]) for k in ('public_key', 'sighash', 'signature'))
    if item['algorithm'] == 'schnorr':
        verify = lambda msg: bip340.schnorr_verify(msg, key, signature)
    else:
        public = ecdsa.VerifyingKey.from_string(key, curve=ecdsa.SECP256k1)
        def verify(msg):
            try: return public.verify_digest(signature, msg, sigdecode=ecdsa.util.sigdecode_der)
            except ecdsa.BadSignatureError: return False
    assert verify(digest)
    assert not verify(bytes([digest[0] ^ 1]) + digest[1:])
print('PASS independent signatures and changed-digest rejection')
