#!/usr/bin/env python3
"""Emit independent synthetic readback responses with pinned Coleman bitcoinjs."""
import argparse
import hashlib
import json
import os
import subprocess
from pathlib import Path

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("output", nargs="?")
parser.add_argument("--mainnet", action="store_true")
args = parser.parse_args()

HERE = Path(__file__).resolve().parent
COLEMAN = HERE.parent / "ian-coleman"
TOOLS = Path(os.environ.get("OMS_DEV_TOOLS", Path.home() / ".local/share/oms-dev"))
source = json.loads((COLEMAN / "m7-account.json").read_text())
wordlist = TOOLS / "references/python-mnemonic/src/mnemonic/wordlist/english.txt"
assert hashlib.sha256(wordlist.read_bytes()).hexdigest() == "2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda"
phrase = " ".join(wordlist.read_text().splitlines()[i] for i in source["input_word_indices"])
seed = hashlib.pbkdf2_hmac("sha512", phrase.encode(), b"mnemonic", 2048).hex()
# Reuse the existing hash-pinned bundle loader, then execute only external APIs.
loader = (COLEMAN / "m7-oracle.cjs").read_text().split("const seed =")[0]
script = loader + r'''
const seed = fs.readFileSync(0, 'utf8').trim();
const root = bitcoin.HDNode.fromSeedHex(seed, bitcoin.networks.testnet);
const account = root.derivePath("m/84'/1'/0'");
const parent = root.derivePath("m/84'/1'");
const child = account.derive(0).derive(0);
const B = root.keyPair.getPublicKeyBuffer().constructor;
const auth = new bitcoin.ECPair(root.keyPair.d.constructor.ONE, null, {compressed:true});
function signed(key, chainCode) {
  const x = key.getPublicKeyBuffer().slice(1);
  const message = B.concat([...(chainCode ? [chainCode] : []), B.from([0,32]), x]);
  const signature = key.sign(bitcoin.crypto.sha256(message)).toDER();
  const first = B.concat([message, B.from([0,signature.length]), signature]);
  if (!chainCode) return first.toString('hex');
  const binding = auth.sign(bitcoin.crypto.sha256(first)).toDER();
  return B.concat([first, B.from([0,binding.length]), binding]).toString('hex');
}
process.stdout.write(JSON.stringify({
  seed_hex: seed,
  account_tpub: account.neutered().toBase58(),
  child_0_0_public_key: child.keyPair.getPublicKeyBuffer().toString('hex'),
  master_fingerprint: root.getFingerprint().toString('hex'),
  import_response: signed(auth),
  account_response: signed(account.keyPair, account.chainCode),
  parent_response: signed(parent.keyPair, parent.chainCode),
  child_response: signed(child.keyPair, child.chainCode)
}));
'''
if args.mainnet:
    script = script.replace("bitcoin.networks.testnet", "bitcoin.networks.bitcoin")
    script = script.replace("m/84'/1'", "m/84'/0'")
    script = script.replace("account_tpub:", "account_xpub:")
# node -e uses argv[1] as the first argument, unlike the reused file loader.
script = script.replace("process.argv[2]", "process.argv[1]").replace("process.argv[3]", "process.argv[2]")
result = json.loads(subprocess.check_output([
    "node", "-e", script, str(TOOLS / "bip39-0.5.6/bip39-standalone.html"), source["coleman_tool_sha256"]
], input=seed, text=True))
if not args.mainnet:
    for field in ("account_tpub", "child_0_0_public_key", "master_fingerprint"):
        assert result[field] == source["coleman_result"][field]
result = {
    "schema": "oms-satochip-m7-readback-v1",
    "source": "A-071: pinned Coleman bitcoinjs from m7-account.json; CPython PBKDF2; synthetic protocol envelopes per sources.json",
    "scope": "Public A-014 wallet with synthetic Authentikey scalar 1; never use for funds. Not a real card oracle.",
    "coleman_tool_sha256": source["coleman_tool_sha256"],
    **result,
}
if args.mainnet:
    result.update(source="A-093: pinned offline Coleman bitcoinjs; CPython PBKDF2; synthetic protocol envelopes per sources.json",
                  network="bitcoin", account_path="m/84h/0h/0h", input_word_indices=source["input_word_indices"])
target = Path(args.output) if args.output else HERE / ("m7-readback-mainnet.json" if args.mainnet else "m7-readback.json")
target.write_text(json.dumps(result, indent=2) + "\n")
