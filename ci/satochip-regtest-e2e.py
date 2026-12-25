#!/usr/bin/env python3
"""Manual dedicated-card CLI/Core judge. PIN handling stays in ignored Rust tests.

Run with an owner-authorized test-card file. The default is the legacy 0.12
file; 0.16 requires --card-file. Requires macOS script, Core, and the ACR39U.
No card initialization, network peers, real assets, or secret command arguments.
"""
import argparse
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parent.parent
LEGACY_CARD = ROOT / "docs/local/stage4-test-card.md"


def options(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--profile", choices=("0.12", "0.16"), default="0.12")
    parser.add_argument("--card-file", type=Path)
    parser.add_argument("--account-type", choices=("p2wpkh", "p2tr"), default="p2wpkh")
    args = parser.parse_args(argv)
    if args.profile == "0.16" and args.card_file is None:
        parser.error("0.16 requires an independent --card-file")
    if args.profile == "0.12" and args.account_type != "p2wpkh":
        parser.error("0.12 supports only p2wpkh in this runner")
    args.card_file = (args.card_file or LEGACY_CARD).resolve(strict=True)
    if args.profile == "0.16" and (args.card_file == LEGACY_CARD.resolve()
                                   or (LEGACY_CARD.exists() and args.card_file.samefile(LEGACY_CARD))):
        parser.error("0.16 cannot use the legacy 0.12 card file")
    return args


def signature_for_input(item, account_type):
    if account_type == "p2tr":
        value = item.get("taproot_key_path_sig")
        if not value or item.get("partial_signatures"):
            raise RuntimeError("expected one Taproot key-path signature")
        return bytes.fromhex(value)
    values = item.get("partial_signatures", {})
    if len(values) != 1 or item.get("taproot_key_path_sig"):
        raise RuntimeError("expected one ECDSA signature")
    return bytes.fromhex(next(iter(values.values())))


def check(condition, message):
    if not condition:
        raise RuntimeError(message)
    print("ok: " + message, flush=True)


def main():
    args = options()
    subprocess.run(["cargo", "build", "--locked", "-q", "-p", "oms-cli"], cwd=ROOT, check=True)
    with tempfile.TemporaryDirectory(prefix="oms-card-regtest-") as work:
        # Detect changes without reading or copying the PIN in Python.
        original = args.card_file.stat()
        identity = (original.st_dev, original.st_ino, original.st_size, original.st_mtime_ns)
        data = Path(work) / "node"
        data.mkdir()
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
        base = ["bitcoin-cli", "-regtest", f"-datadir={data}", f"-rpcport={port}"]

        def rpc(*args, wallet=None):
            command = base + ([f"-rpcwallet={wallet}"] if wallet else []) + ["-named"] + list(args)
            result = subprocess.run(command, capture_output=True, text=True, check=True)
            try:
                return json.loads(result.stdout)
            except json.JSONDecodeError:
                return result.stdout.strip()

        def card_test(name, **extra):
            log = Path(work) / (name + ".txt")
            current = args.card_file.stat()
            check((current.st_dev, current.st_ino, current.st_size, current.st_mtime_ns) == identity,
                  "test card file unchanged")
            env = dict(os.environ, OMS_CARD_CLI_OUTPUT=str(log),
                       OMS_CARD_FILE=str(args.card_file), OMS_CARD_PROFILE=args.profile,
                       OMS_CARD_FILE_SIZE=str(original.st_size),
                       OMS_CARD_FILE_MTIME_NS=str(original.st_mtime_ns),
                       OMS_CARD_FILE_DEVICE=str(original.st_dev),
                       OMS_CARD_FILE_INODE=str(original.st_ino),
                       OMS_CARD_ACCOUNT_TYPE=args.account_type, **extra)
            result = subprocess.run(
                ["cargo", "test", "--locked", "-p", "oms-cli", "--test", "satochip_hardware",
                 name, "--", "--ignored", "--exact"], cwd=ROOT, env=env,
                capture_output=True, timeout=180)
            check(result.returncode == 0, name + " succeeded (wallet output withheld)")
            current = args.card_file.stat()
            check((current.st_dev, current.st_ino, current.st_size, current.st_mtime_ns) == identity,
                  "test card file remained unchanged")
            return log.read_text()

        node = subprocess.Popen(
            ["bitcoind", "-regtest", f"-datadir={data}", f"-rpcport={port}",
             "-server=1", "-rpcbind=127.0.0.1", "-rpcallowip=127.0.0.1",
             "-networkactive=0", "-listen=0", "-dnsseed=0", "-discover=0", "-fixedseeds=0"],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            for _ in range(150):
                try:
                    info = rpc("getnetworkinfo")
                    break
                except subprocess.CalledProcessError:
                    time.sleep(0.2)
            else:
                raise RuntimeError("offline Core did not start")
            check(not info["networkactive"] and info["connections"] == 0, "Core has no network peers")
            account = card_test("satochip_cli_account_for_regtest")
            descriptor = next(line.split(": ", 1)[1] for line in account.splitlines()
                              if line.startswith("descriptor: "))
            body = descriptor.split("#")[0]
            prefix = "tr(" if args.account_type == "p2tr" else "wpkh("
            check(body.startswith(prefix) and body.endswith("/<0;1>/*)"),
                  "CLI returns expected multipath descriptor")
            rpc("createwallet", "wallet_name=watch", "disable_private_keys=true", "blank=true")
            requests = []
            for chain, internal in (("0", False), ("1", True)):
                single = rpc("getdescriptorinfo", "descriptor=" + body.replace("/<0;1>/*", f"/{chain}/*"))
                count, label = (1, "change") if internal else (3, "receive")
                addresses = rpc("deriveaddresses", "descriptor=" + single["descriptor"],
                                "range=" + json.dumps([0, count - 1]))
                for index, address in enumerate(addresses):
                    line = next(line for line in account.splitlines()
                                if line.startswith(f"{label} {index}: "))
                    check(line.split()[3] == address,
                          f"Core and Rust agree on {label} address {index}")
                requests.append(dict(desc=single["descriptor"], active=True, internal=internal,
                                     timestamp="now", range=[0, 20]))
            imported = rpc("importdescriptors", "requests=" + json.dumps(requests), wallet="watch")
            check(all(item["success"] for item in imported), "Core imports card watch-only descriptor")
            rpc("createwallet", "wallet_name=miner")
            miner = rpc("getnewaddress", wallet="miner")
            for _ in range(3):
                address = rpc("getnewaddress", wallet="watch")
                rpc("generatetoaddress", "nblocks=1", "address=" + address)
            rpc("generatetoaddress", "nblocks=100", "address=" + miner)
            for amount, inputs in ((20, 1), (120, 3)):
                funded = rpc("walletcreatefundedpsbt", "inputs=[]",
                             "outputs=" + json.dumps([{miner: amount}]),
                             "options=" + json.dumps({"fee_rate": 2}), wallet="watch")
                unsigned, signed = Path(work) / f"unsigned-{inputs}.psbt", Path(work) / f"signed-{inputs}.psbt"
                unsigned.write_text(funded["psbt"] + "\n")
                decoded = rpc("decodepsbt", "psbt=" + funded["psbt"])
                check(len(decoded["inputs"]) == inputs, f"PSBT spends {inputs} card-owned inputs")
                output = card_test("satochip_cli_sign_for_regtest", OMS_CARD_PSBT=str(unsigned),
                                   OMS_CARD_SIGNED_PSBT=str(signed))
                check(f"signed {inputs} input(s)" in output and "verified by the wallet descriptor" in output,
                      "CLI signs all inputs and independently proves change")
                signatures = signed.read_text().strip()
                decoded = rpc("decodepsbt", "psbt=" + signatures)
                card_signatures = [signature_for_input(item, args.account_type) for item in decoded["inputs"]]
                check(len(card_signatures) == inputs, "each input has one card signature")
                combined = rpc("combinepsbt", "txs=" + json.dumps([funded["psbt"], signatures]))
                final_psbt = rpc("finalizepsbt", "psbt=" + combined, "extract=false")
                analysis = rpc("analyzepsbt", "psbt=" + final_psbt["psbt"])
                check(final_psbt["complete"] and analysis["next"] == "extractor",
                      "Core analyzepsbt confirms every input finalized")
                final = rpc("finalizepsbt", "psbt=" + combined)
                check(final["complete"], "Core finalizepsbt completes")
                accepted = rpc("testmempoolaccept", "rawtxs=" + json.dumps([final["hex"]]))
                check(accepted[0]["allowed"], "Core testmempoolaccept accepts all card signatures")
                signature = card_signatures[0]
                damaged = bytearray(signature)
                damaged[10] ^= 1
                raw = bytes.fromhex(final["hex"])
                check(raw.count(signature) == 1, "negative judge locates the exact card signature")
                bad = raw.replace(signature, damaged, 1).hex()
                rejected = rpc("testmempoolaccept", "rawtxs=" + json.dumps([bad]))
                check(not rejected[0]["allowed"], "Core rejects the deliberately damaged signature")
            print("dedicated-card CLI/Core regtest passed", flush=True)
        finally:
            try:
                rpc("stop")
                node.wait(timeout=30)
            except Exception:
                node.terminate()
                node.wait(timeout=30)


if __name__ == "__main__":
    main()
