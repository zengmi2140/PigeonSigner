#!/usr/bin/env python3
"""Use offline Bitcoin Core to judge an M6 Sparrow-returned PSBT."""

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


ROOT = Path(__file__).resolve().parents[3]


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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--unsigned", required=True, type=Path)
    parser.add_argument("--signed", required=True, type=Path)
    parser.add_argument("--out", required=True, type=Path,
                        help="JSON result path; must not overwrite either input")
    args = parser.parse_args()
    unsigned_path = args.unsigned.resolve()
    signed_path = args.signed.resolve()
    output_path = args.out.resolve()
    if output_path in (unsigned_path, signed_path):
        raise SystemExit("result JSON must not overwrite either PSBT input")

    bitcoin_cli = shutil.which("bitcoin-cli")
    bitcoind = shutil.which("bitcoind")
    if not bitcoin_cli or not bitcoind:
        raise SystemExit("bitcoind and bitcoin-cli are required")
    expected_core = load_judge_versions()["bitcoin_core"]
    core_version = subprocess.check_output(
        [bitcoind, "-nosettings", "-version"], text=True).splitlines()[0]
    require_compatible_version(core_version, expected_core, "Bitcoin Core")

    unsigned_bytes = unsigned_path.read_bytes()
    signed_bytes = signed_path.read_bytes()
    unsigned = unsigned_bytes.decode("ascii").strip()
    signed = signed_bytes.decode("ascii").strip()
    base64.b64decode(unsigned, validate=True)
    base64.b64decode(signed, validate=True)

    work = Path(tempfile.mkdtemp(prefix="oms-m6-core-judge-"))
    port = free_port()
    base = [bitcoin_cli, "-regtest", f"-datadir={work}", f"-rpcport={port}"]

    def rpc(method, **kwargs):
        command = base + ["-named", method]
        command += [f"{key}={json.dumps(value, separators=(',', ':')) if isinstance(value, (dict, list, bool)) else value}"
                    for key, value in kwargs.items()]
        result = subprocess.run(command, capture_output=True, text=True)
        if result.returncode != 0:
            raise RuntimeError(f"Bitcoin Core RPC {method} failed: {result.stderr.strip()}")
        text = result.stdout.strip()
        try:
            return json.loads(text)
        except json.JSONDecodeError:
            return text

    node = subprocess.Popen(
        [bitcoind, "-regtest", f"-datadir={work}", f"-rpcport={port}",
         "-rpcbind=127.0.0.1", "-rpcallowip=127.0.0.1", "-server=1",
         "-networkactive=0", "-listen=0", "-dnsseed=0", "-discover=0", "-fixedseeds=0"],
        stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True)
    try:
        for _ in range(150):
            try:
                info = rpc("getnetworkinfo")
                break
            except RuntimeError:
                if node.poll() is not None:
                    raise SystemExit(f"bitcoind exited: {node.stderr.read()}")
                time.sleep(0.2)
        else:
            raise SystemExit("bitcoind did not start")
        if info["networkactive"] or info["connections"] != 0:
            raise SystemExit("Core judge must remain offline")
        actual_core = require_compatible_version(info["subversion"], expected_core, "Bitcoin Core")

        original_decoded = rpc("decodepsbt", psbt=unsigned)
        signed_decoded = rpc("decodepsbt", psbt=signed)
        if original_decoded["tx"] != signed_decoded["tx"]:
            raise SystemExit("returned PSBT changed the reviewed transaction")
        if not original_decoded["inputs"]:
            raise SystemExit("PSBT has no inputs")
        if len(original_decoded["inputs"]) != len(signed_decoded["inputs"]):
            raise SystemExit("returned PSBT changed the input count")

        combined = rpc("combinepsbt", txs=[unsigned, signed])
        combined_decoded = rpc("decodepsbt", psbt=combined)
        if combined_decoded["tx"] != original_decoded["tx"]:
            raise SystemExit("Core combinepsbt changed the reviewed transaction")
        for index, item in enumerate(combined_decoded["inputs"]):
            has_signature = bool(item.get("partial_signatures")) or bool(item.get("final_scriptwitness")) or bool(item.get("final_scriptsig"))
            if not has_signature:
                raise SystemExit(f"input {index} has no partial or final signature")

        analysis = rpc("analyzepsbt", psbt=combined)
        finalized = rpc("finalizepsbt", psbt=combined)
        if finalized.get("complete") is not True or not finalized.get("hex"):
            raise SystemExit("Bitcoin Core did not finalize every input")
        raw = rpc("decoderawtransaction", hexstring=finalized["hex"])
        expected_txid = original_decoded["tx"]["txid"]
        if raw["txid"] != expected_txid:
            raise SystemExit("final transaction txid differs from the reviewed unsigned transaction")

        output_path.parent.mkdir(parents=True, exist_ok=True)
        report = {
            "tool": info["subversion"],
            "networkactive": info["networkactive"],
            "connections": info["connections"],
            "unsigned_psbt": str(args.unsigned),
            "signed_psbt": str(args.signed),
            "unsigned_psbt_sha256": hashlib.sha256(unsigned_bytes).hexdigest(),
            "signed_psbt_sha256": hashlib.sha256(signed_bytes).hexdigest(),
            "input_count": len(original_decoded["inputs"]),
            "unsigned_txid": expected_txid,
            "finalized": finalized["complete"],
            "vsize": raw["vsize"],
            "raw_tx_sha256": hashlib.sha256(bytes.fromhex(finalized["hex"])).hexdigest(),
            "analysis": analysis,
            "outputs": raw["vout"],
        }
        output_path.write_text(json.dumps(report, indent=2) + "\n")
        print(f"PASS: Bitcoin Core {actual_core} finalized {report['input_count']} input(s) offline; txid={expected_txid}")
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
