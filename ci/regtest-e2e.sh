#!/bin/sh
# Automated regtest round trip (docs/en/development/testing.md regtest closed-loop): an offline bitcoind
# watches the test seed's account, funds a PSBT, oms-cli signs it (with an
# injected interruption and in-session resume), and Bitcoin Core finalizes the
# result and accepts it into a test mempool. Nothing connects to any network.
set -eu
cd "$(dirname "$0")/.."

for tool in bitcoind bitcoin-cli python3; do
    command -v "$tool" >/dev/null 2>&1 || {
        printf 'FAIL: %s not found in PATH (see docs/en/development/quick-start.md)\n' "$tool" >&2
        exit 1
    }
done

cargo build --locked -q -p oms-cli
exec python3 - "$PWD/target/debug/oms-cli" <<'PY'
import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import time

CLI = sys.argv[1]
WORK = tempfile.mkdtemp(prefix="oms-regtest-e2e-")
DATA = os.path.join(WORK, "bitcoind")
os.mkdir(DATA)


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


PORT = free_port()
BASE = ["bitcoin-cli", "-regtest", f"-datadir={DATA}", f"-rpcport={PORT}"]


def rpc(*args, wallet=None):
    command = BASE + ([f"-rpcwallet={wallet}"] if wallet else []) + ["-named"] + list(args)
    out = subprocess.run(command, check=True, capture_output=True, text=True).stdout.strip()
    try:
        return json.loads(out)
    except json.JSONDecodeError:
        return out


def oms(*args, expect_ok=True):
    result = subprocess.run([CLI] + list(args), capture_output=True, text=True)
    if (result.returncode == 0) != expect_ok:
        sys.exit(f"FAIL: oms-cli {' '.join(args)} exited {result.returncode}\n{result.stdout}{result.stderr}")
    return result.stdout


def check(condition, message):
    if not condition:
        sys.exit(f"FAIL: {message}")
    print(f"ok: {message}")


node = subprocess.Popen(
    ["bitcoind", "-regtest", f"-datadir={DATA}", f"-rpcport={PORT}", "-rpcbind=127.0.0.1",
     "-rpcallowip=127.0.0.1", "-server=1", "-networkactive=0", "-listen=0", "-dnsseed=0",
     "-discover=0", "-fixedseeds=0"],
    stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True)
try:
    for _ in range(150):
        try:
            info = rpc("getnetworkinfo")
            break
        except subprocess.CalledProcessError:
            time.sleep(0.2)
        if node.poll() is not None:
            sys.exit(f"FAIL: bitcoind exited: {node.stderr.read()}")
    else:
        sys.exit("FAIL: bitcoind did not start")
    check(info["networkactive"] is False and info["connections"] == 0, "bitcoind is offline")

    account = oms("account", "--network", "regtest", "--path", "m/84h/1h/0h", "--test-seed")
    descriptor = next(line.split(": ", 1)[1] for line in account.splitlines()
                      if line.startswith("descriptor: "))
    body = descriptor.split("#")[0]
    check(body.endswith("/<0;1>/*)"), "oms-cli exports a multipath wpkh descriptor")
    requests = []
    for chain, internal in (("0", False), ("1", True)):
        single = rpc("getdescriptorinfo", f"descriptor={body.replace('/<0;1>/*', f'/{chain}/*')}")
        requests.append({"desc": single["descriptor"], "active": True, "internal": internal,
                         "timestamp": "now", "range": [0, 200]})
    rpc("createwallet", "wallet_name=watch", "disable_private_keys=true", "blank=true")
    imported = rpc("importdescriptors", f"requests={json.dumps(requests)}", wallet="watch")
    check(all(entry["success"] for entry in imported), "watch-only wallet imports the descriptor")

    rpc("createwallet", "wallet_name=miner")
    miner = rpc("getnewaddress", wallet="miner")
    for _ in range(3):
        rpc("generatetoaddress", "nblocks=1", f"address={rpc('getnewaddress', wallet='watch')}")
    rpc("generatetoaddress", "nblocks=100", f"address={miner}")
    balance = rpc("getbalances", wallet="watch")["mine"]["trusted"]
    check(balance == 150, f"watch wallet holds 3 mature coinbase outputs ({balance} BTC)")

    funded = rpc("walletcreatefundedpsbt", "inputs=[]", f'outputs={json.dumps([{miner: 120}])}',
                 f'options={json.dumps({"fee_rate": 2})}', wallet="watch")
    unsigned = os.path.join(WORK, "unsigned.psbt")
    signed = os.path.join(WORK, "signed.psbt")
    with open(unsigned, "w") as f:
        f.write(funded["psbt"] + "\n")
    inputs = len(rpc("decodepsbt", f"psbt={funded['psbt']}")["inputs"])
    check(inputs == 3, "PSBT spends 3 inputs")

    base = ["sign", "--psbt", unsigned, "--out", signed, "--test-seed", "--network", "regtest"]
    oms(*base, "--fail-at", "1", expect_ok=False)
    check(not os.path.exists(signed), "interrupted signing without --resume writes nothing")
    output = oms(*base, "--fail-at", "1", "--resume")
    check("resumed in the same session" in output and "signed 3 input(s)" in output,
          "oms-cli resumes after the injected interruption and signs every input")
    check("verified by the wallet descriptor" in output, "change is proven by the descriptor")
    print("".join(f"  | {line}\n" for line in output.splitlines()), end="")
    estimated = int(output.split("(estimated ")[1].split(" vB")[0])

    with open(signed) as f:
        signatures = f.read().strip()
    decoded = rpc("decodepsbt", f"psbt={signatures}")
    sigs = [entry.get("partial_signatures", {}) for entry in decoded["inputs"]]
    check(all(len(entry) == 1 for entry in sigs), "signed file carries one partial signature per input")
    check(all(sig.endswith("01") for entry in sigs for sig in entry.values()),
          "partial signatures end in SIGHASH_ALL")
    check(all("witness_utxo" not in entry and "final_scriptwitness" not in entry
              for entry in decoded["inputs"]), "signed file is trimmed and not finalized")

    combined = rpc("combinepsbt", f'txs={json.dumps([funded["psbt"], signatures])}')
    final = rpc("finalizepsbt", f"psbt={combined}")
    check(final["complete"] is True, "Bitcoin Core finalizepsbt completes the combined PSBT")
    accepted = rpc("testmempoolaccept", f'rawtxs={json.dumps([final["hex"]])}')
    check(accepted[0]["allowed"] is True, f"testmempoolaccept allows the transaction {accepted[0]}")
    actual = accepted[0]["vsize"]
    check(actual <= estimated <= actual + inputs,
          f"oms-core size estimate {estimated} vB is at most 1 vB per input above Core's {actual} vB")
    print("regtest e2e passed")
finally:
    try:
        rpc("stop")
        node.wait(timeout=30)
    except Exception:
        node.terminate()
        node.wait(timeout=30)
    shutil.rmtree(WORK, ignore_errors=True)
PY
