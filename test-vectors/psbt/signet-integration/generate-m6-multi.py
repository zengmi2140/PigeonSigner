#!/usr/bin/env python3
"""Create an offline, two-input M6 PSBT from the public Signet test account."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import socket
import subprocess
import tempfile
import time


ROOT = Path(__file__).resolve().parents[3]
FIXTURES = Path(__file__).resolve().parent
CORE_RESULTS = FIXTURES / "core-results.json"
SPARROW_ACCOUNT = FIXTURES / "sparrow-observer.json"


class RpcError(Exception):
    pass


def load_judge_versions():
    try:
        return json.loads((ROOT / "ci/toolchain.json").read_text())["judges"]
    except (OSError, KeyError, json.JSONDecodeError) as exc:
        raise SystemExit(f"invalid judge toolchain configuration: {exc}") from exc


def require_compatible_version(actual, expected, label):
    pattern = re.compile(r"(?<![A-Za-z0-9_.+-])v?((?:0|[1-9]\d*)(?:\.(?:0|[1-9]\d*)){1,2})(?![A-Za-z0-9_.+-])")
    actual_tokens = pattern.findall(actual)
    expected_tokens = pattern.findall(expected)
    if len(actual_tokens) != 1 or len(expected_tokens) != 1:
        raise SystemExit(f"{label} version must be a complete release version: {actual!r}")

    def normalized(token):
        values = [int(part) for part in token.split(".")]
        while len(values) > 2 and values[-1] == 0:
            values.pop()
        return tuple(values)

    if normalized(actual_tokens[0]) != normalized(expected_tokens[0]):
        raise SystemExit(f"{label} version mismatch: expected {expected!r}, found {actual!r}")
    return actual_tokens[0]


def free_port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def sats(amount):
    return int(round(float(amount) * 100_000_000))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, default=FIXTURES,
                        help="directory for the unsigned PSBT and Core metadata")
    args = parser.parse_args()
    output = args.out.resolve()

    bitcoind = shutil.which("bitcoind")
    bitcoin_cli = shutil.which("bitcoin-cli")
    if not bitcoind or not bitcoin_cli:
        raise SystemExit("bitcoind and bitcoin-cli are required; load the approved local dev environment")
    expected_core = load_judge_versions()["bitcoin_core"]
    core_version = subprocess.check_output(
        [bitcoind, "-nosettings", "-version"], text=True).splitlines()[0]
    require_compatible_version(core_version, expected_core, "Bitcoin Core")
    output.mkdir(parents=True, exist_ok=True)

    core_fixture = json.loads(CORE_RESULTS.read_text())
    account = core_fixture["unsigned"]["global_xpubs"][0]
    sparrow = json.loads(SPARROW_ACCOUNT.read_text())
    fingerprint = account["master_fingerprint"]
    account_path = account["path"]
    xpub = account["xpub"]
    if (fingerprint, account_path, xpub) != (
            sparrow["fingerprint"], "m/84h/1h/0h", sparrow["xpub"]):
        raise SystemExit("public Sparrow and Core account references do not match")

    work = Path(tempfile.mkdtemp(prefix="oms-m6-psbt-"))
    datadir = work / "bitcoind"
    datadir.mkdir()
    port = free_port()
    base = [bitcoin_cli, "-regtest", f"-datadir={datadir}", f"-rpcport={port}"]

    def rpc(method, wallet=None, **kwargs):
        command = base + ([f"-rpcwallet={wallet}"] if wallet else []) + ["-named", method]
        command += [f"{key}={json.dumps(value, separators=(',', ':')) if isinstance(value, (dict, list, bool)) else value}"
                    for key, value in kwargs.items()]
        result = subprocess.run(command, capture_output=True, text=True)
        if result.returncode != 0:
            raise RpcError(f"Bitcoin Core RPC {method} failed: {result.stderr.strip()}")
        text = result.stdout.strip()
        try:
            return json.loads(text)
        except json.JSONDecodeError:
            return text

    node = subprocess.Popen(
        [bitcoind, "-regtest", f"-datadir={datadir}", f"-rpcport={port}",
         "-rpcbind=127.0.0.1", "-rpcallowip=127.0.0.1", "-server=1",
         "-networkactive=0", "-listen=0", "-dnsseed=0", "-discover=0", "-fixedseeds=0",
         "-fallbackfee=0.0002"],
        stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True)
    try:
        for _ in range(150):
            try:
                node_info = rpc("getnetworkinfo")
                break
            except RpcError:
                if node.poll() is not None:
                    raise SystemExit(f"bitcoind exited: {node.stderr.read()}")
                time.sleep(0.2)
        else:
            raise SystemExit("bitcoind did not start")
        if node_info["networkactive"] or node_info["connections"] != 0:
            raise SystemExit("regtest must remain offline")
        require_compatible_version(node_info["subversion"], expected_core, "Bitcoin Core")

        requests = []
        descriptors = {}
        origin = f"[{fingerprint}/84h/1h/0h]{xpub}"
        for branch, internal in ((0, False), (1, True)):
            body = f"wpkh({origin}/{branch}/*)"
            info = rpc("getdescriptorinfo", descriptor=body)
            descriptors[branch] = info["descriptor"]
            requests.append({"desc": info["descriptor"], "active": True, "internal": internal,
                             "timestamp": "now", "range": [0, 2]})

        rpc("createwallet", wallet_name="watch", disable_private_keys=True, blank=True, descriptors=True)
        imported = rpc("importdescriptors", wallet="watch", requests=requests)
        if not all(item["success"] for item in imported):
            raise SystemExit("Bitcoin Core refused the public watch-only descriptor")

        receive_regtest = rpc("deriveaddresses", descriptor=descriptors[0], range=[0, 2])
        change_regtest = rpc("deriveaddresses", descriptor=descriptors[1], range=[0, 0])[0]
        rpc("createwallet", wallet_name="miner")
        miner_address = rpc("getnewaddress", wallet="miner")
        rpc("generatetoaddress", nblocks=101, address=miner_address)
        rpc("sendtoaddress", wallet="miner", address=receive_regtest[0], amount="0.00100000")
        rpc("sendtoaddress", wallet="miner", address=receive_regtest[1], amount="0.00200000")
        rpc("generatetoaddress", nblocks=1, address=miner_address)

        watched = rpc("listunspent", wallet="watch", minconf=1, maxconf=9999999)
        by_address = {coin["address"]: coin for coin in watched}
        if set(receive_regtest[:2]) - by_address.keys():
            raise SystemExit("watch-only wallet did not find both funded public-account outputs")
        inputs = [{"txid": by_address[address]["txid"], "vout": by_address[address]["vout"]}
                  for address in receive_regtest[:2]]
        if len({item["txid"] + ":" + str(item["vout"]) for item in inputs}) != 2:
            raise SystemExit("the two test inputs must be distinct outpoints")

        funded = rpc(
            "walletcreatefundedpsbt", wallet="watch", inputs=inputs,
            outputs=[{receive_regtest[2]: 0.00100000}], locktime=0,
            options={"add_inputs": False, "includeWatching": True, "fee_rate": 2,
                     "changeAddress": change_regtest, "changePosition": 1},
            bip32derivs=True)
        psbt_bytes = (funded["psbt"] + "\n").encode("ascii")
        psbt_path = output / "m6-two-input-unsigned.psbt"
        psbt_path.write_bytes(psbt_bytes)
        decoded = rpc("decodepsbt", psbt=funded["psbt"])
        analysis = rpc("analyzepsbt", psbt=funded["psbt"])
        unsigned_finalization = rpc("finalizepsbt", psbt=funded["psbt"])

        expected_input_paths = ["m/84h/1h/0h/0/0", "m/84h/1h/0h/0/1"]
        input_paths = [item["bip32_derivs"][0]["path"] for item in decoded["inputs"]]
        output_paths = [item["bip32_derivs"][0]["path"] for item in decoded["outputs"]]
        if (len(decoded["inputs"]) != 2 or input_paths != expected_input_paths
                or output_paths != ["m/84h/1h/0h/0/2", "m/84h/1h/0h/1/0"]
                or not all(item.get("witness_utxo") for item in decoded["inputs"])):
            raise SystemExit("Core PSBT does not match the two-input M6 wallet contract")
        if unsigned_finalization.get("complete") is not False:
            raise SystemExit("an unsigned PSBT must not finalize")

        address_map = {
            "receive": [{"index": index, "signet": sparrow["receive"][index],
                          "regtest_script_address": address}
                         for index, address in enumerate(receive_regtest)],
            "change": [{"index": index, "signet": sparrow["change"][index],
                        "regtest_script_address": address}
                       for index, address in enumerate([change_regtest])],
        }
        summary = {
            "tool": node_info["subversion"],
            "network": "regtest",
            "networkactive": node_info["networkactive"],
            "connections": node_info["connections"],
            "purpose": "offline M6 signature exercise; synthetic regtest outpoints are not broadcastable",
            "account": {"fingerprint": fingerprint, "path": account_path, "xpub": xpub},
            "addresses": address_map,
            "unsigned_txid": decoded["tx"]["txid"],
            "inputs": [{"txid": tx["txid"], "vout": tx["vout"],
                        "amount_sat": sats(psbt_input["witness_utxo"]["amount"]),
                        "path": psbt_input["bip32_derivs"][0]["path"],
                        "signet_address": sparrow["receive"][index]}
                       for index, (tx, psbt_input) in enumerate(zip(inputs, decoded["inputs"]))],
            "outputs": decoded["tx"]["vout"],
            "fee_sat": sats(funded["fee"]),
            "analysis": analysis,
            "unsigned_finalize_complete": unsigned_finalization["complete"],
            "unsigned_psbt_sha256": hashlib.sha256(psbt_bytes).hexdigest(),
        }
        (output / "m6-two-input-core-results.json").write_text(json.dumps(summary, indent=2) + "\n")
        print("Offline Bitcoin Core created two-input M6 PSBT:")
        print("  account " + fingerprint + " " + account_path)
        print("  inputs " + ", ".join(input_paths))
        print("  unsigned PSBT SHA-256 " + summary["unsigned_psbt_sha256"])
        print("  networkactive=false; synthetic regtest inputs; do not broadcast")
    finally:
        try:
            if node.poll() is None:
                rpc("stop")
                node.wait(timeout=30)
        except BaseException:
            if node.poll() is None:
                node.terminate()
                node.wait(timeout=30)
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    main()
