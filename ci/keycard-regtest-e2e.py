#!/usr/bin/env python3
"""Desktop Core judge for the Keycard backend: sign, finalize, accept.

Isolated offline regtest. The card wallet has no mnemonic backup and no real funds.
The PIN comes from the gitignored `docs/local/keycard-test-card.md` and is only ever
written to the CLI's hidden terminal prompt through a pty, never to argv or a file.

Single-signature P2PKH, P2SH-P2WPKH, P2WPKH and BIP86 P2TR accounts are funded from a miner
wallet, signed by the card, combined, finalized and accepted by Core. The native P2WSH
2-of-2 account is completed by the independent integration test seed, so the threshold is
met by a second backend rather than the same card twice. A P2WPKH and a P2TR case also
drop the reader after the first signature and resume on the same card.
"""

import argparse
import base64
import importlib.util
import shutil
import fcntl
import json
import os
import pty
import re
import select
import socket
import subprocess
import sys
import tempfile
import termios
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CLI = ROOT / "target/debug/oms-cli"
CARD_FILE = ROOT / "docs/local/keycard-test-card.md"
SPARROW_APP = Path(os.environ.get("SPARROW_APP", "/Applications/Sparrow.app"))
WRAP = {44: "pkh({})", 49: "sh(wpkh({}))", 84: "wpkh({})", 86: "tr({})", 48: "wsh({})"}
KINDS = {44: "p2pkh", 49: "p2sh-p2wpkh", 84: "p2wpkh", 86: "p2tr"}


def check(condition, message):
    if not condition:
        raise RuntimeError(message)
    print("ok: " + message, flush=True)


def card_facts():
    text = CARD_FILE.read_text(encoding="utf-8")
    identity = re.search(r"身份公钥\*\*：`([0-9a-f]{66})`", text)
    pin = re.search(r"测试 PIN\*\*：`(\d{6})`", text)
    if not identity or not pin:
        raise SystemExit("docs/local/keycard-test-card.md lacks the identity key or PIN")
    return identity.group(1), pin.group(1)


def sparrow_judge(work):
    """Builds the repository's headless Sparrow PSBT judge."""
    if not SPARROW_APP.exists():
        raise RuntimeError("Sparrow is required")
    runtime = SPARROW_APP / "Contents/runtime/Contents/Home"
    java_home = Path(
        subprocess.check_output(["/usr/libexec/java_home", "-v", "17"], text=True).strip()
    )
    sources = ROOT / "ci/sparrow-single-sig"
    launcher = work / "jvm"
    subprocess.run(
        [
            "clang",
            f"-I{java_home / 'include'}",
            f"-I{java_home / 'include/darwin'}",
            str(sources / "JvmLauncher.c"),
            "-o",
            str(launcher),
        ],
        check=True,
        capture_output=True,
    )
    classes = work / "classes"
    classes.mkdir()
    subprocess.run(
        [str(java_home / "bin/javac"), "-d", str(classes), str(sources / "SingleSigSparrowJudge.java")],
        check=True,
        capture_output=True,
    )

    def judge(original, signed):
        result = subprocess.run(
            [
                str(launcher),
                str(runtime / "lib/server/libjvm.dylib"),
                f"-Djava.class.path={classes}",
                "SingleSigSparrowJudge",
                str(original),
                str(signed),
            ],
            capture_output=True,
            text=True,
        )
        if result.returncode != 0:
            raise RuntimeError(f"Sparrow judge failed: {result.stderr.strip()[-600:]}")
        return result.stdout.strip()

    return judge


def drive(argv, pin):
    """Runs the CLI on a pty and answers its hidden PIN prompt."""
    master, slave = pty.openpty()

    def session_leader():
        os.setsid()
        fcntl.ioctl(0, termios.TIOCSCTTY, 0)

    process = subprocess.Popen(
        argv,
        stdin=slave,
        stdout=slave,
        stderr=slave,
        close_fds=True,
        preexec_fn=session_leader,
    )
    os.close(slave)
    output = b""
    answered = 0
    while True:
        ready, _, _ = select.select([master], [], [], 120)
        if not ready:
            break
        try:
            chunk = os.read(master, 4096)
        except OSError:
            break
        if not chunk:
            break
        output += chunk
        prompts = output.count(b"card PIN")
        while answered < prompts:
            os.write(master, pin.encode() + b"\n")
            answered += 1
    process.wait(timeout=120)
    os.close(master)
    text = output.decode(errors="replace")
    if process.returncode != 0:
        raise RuntimeError(f"{argv[1]} failed: {text.strip()[-400:]}")
    return text


def parse_account(text):
    fields = {}
    for line in text.splitlines():
        if ":" in line:
            key, value = line.split(":", 1)
            fields[key.strip()] = value.strip()
    return fields


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--case", action="append", choices=[*KINDS.values(), "p2wpkh-resume", "p2tr-resume", "p2wsh-multisig"])
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    selected = set(args.case or [*KINDS.values(), "p2wpkh-resume", "p2tr-resume", "p2wsh-multisig"])
    spec = importlib.util.spec_from_file_location("device_judge", ROOT / "ci/check-single-sig-device-exports.py")
    version_helpers = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(version_helpers)
    versions = version_helpers.load_judge_versions()
    if not SPARROW_APP.is_dir():
        raise RuntimeError("Sparrow is required")
    sparrow_version = version_helpers.read_sparrow_version(SPARROW_APP / "Contents/app/Sparrow.cfg")
    version_helpers.require_compatible_version(sparrow_version, versions["sparrow"], "Sparrow")
    core_versions = {}
    for tool in ("bitcoind", "bitcoin-cli"):
        path = shutil.which(tool)
        if not path:
            raise RuntimeError(f"{tool} is required")
        version = subprocess.check_output([path, "-version"], text=True).splitlines()[0]
        version_helpers.require_compatible_version(version, versions["bitcoin_core"], tool)
        core_versions[tool] = version
    args.out.mkdir(parents=True, exist_ok=True)
    identity, pin = card_facts()
    subprocess.run(["cargo", "build", "--locked", "-q", "-p", "oms-cli"], cwd=ROOT, check=True)
    with tempfile.TemporaryDirectory(prefix="oms-keycard-regtest-") as work:
        data = Path(work) / "node"
        data.mkdir()
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
        base = ["bitcoin-cli", "-regtest", f"-datadir={data}", f"-rpcport={port}"]

        def rpc(method, wallet=None, **kwargs):
            command = base + ([f"-rpcwallet={wallet}"] if wallet else []) + ["-named", method]
            command += [
                f"{key}={json.dumps(value) if not isinstance(value, str) else value}"
                for key, value in kwargs.items()
            ]
            result = subprocess.run(command, capture_output=True, text=True, check=True).stdout.strip()
            try:
                return json.loads(result)
            except json.JSONDecodeError:
                return result

        node = subprocess.Popen(
            [
                "bitcoind",
                "-regtest",
                f"-datadir={data}",
                f"-rpcport={port}",
                "-server=1",
                "-rpcbind=127.0.0.1",
                "-rpcallowip=127.0.0.1",
                "-networkactive=0",
                "-listen=0",
                "-dnsseed=0",
                "-discover=0",
                "-fixedseeds=0",
            ],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        try:
            for _ in range(150):
                try:
                    info = rpc("getnetworkinfo")
                    break
                except subprocess.CalledProcessError:
                    time.sleep(0.2)
            else:
                raise RuntimeError("Core failed to start")
            check(info["networkactive"] is False and info["connections"] == 0, "Core is offline")

            rpc("createwallet", wallet_name="miner")
            miner = rpc("getnewaddress", wallet="miner")
            rpc("generatetoaddress", nblocks=101, address=miner)

            cases = []
            def record_case(case):
                case["judge_versions"] = {"sparrow": sparrow_version, **core_versions}
                cases.append(case)
                (args.out / (case["type"] + ".json")).write_text(json.dumps(case, indent=2) + "\n")
            judge = sparrow_judge(Path(work))
            for purpose, kind in KINDS.items():
                if kind not in selected:
                    continue
                path = f"m/{purpose}h/1h/0h"
                text = drive(
                    [
                        str(CLI),
                        "keycard-account",
                        "--trusted-card",
                        identity,
                        "--path",
                        path,
                        "--network",
                        "regtest",
                    ],
                    pin,
                )
                account = parse_account(text)
                xpub = account["account xpub"]
                fingerprint = account["master fingerprint"]
                check(
                    account["parent fingerprint"] == xpub_parent_fingerprint(xpub),
                    f"{kind} parent fingerprint matches the exported chain",
                )
                wallet = str(purpose)
                rpc("createwallet", wallet_name=wallet, disable_private_keys=True, blank=True)
                key = f"[{fingerprint}/{purpose}h/1h/0h]{xpub}"
                requests = []
                for chain in (0, 1):
                    descriptor = rpc(
                        "getdescriptorinfo",
                        descriptor=WRAP[purpose].format(key + f"/{chain}/*"),
                    )["descriptor"]
                    requests.append(
                        dict(desc=descriptor, active=True, internal=chain == 1, timestamp="now", range=[0, 20])
                    )
                check(
                    all(item["success"] for item in rpc("importdescriptors", wallet=wallet, requests=requests)),
                    f"{kind} descriptor imported",
                )
                addresses = rpc("deriveaddresses", descriptor=requests[0]["desc"], range=[0, 2])
                for index, amount in enumerate((1, 2)):
                    rpc("sendtoaddress", wallet="miner", address=addresses[index], amount=amount, fee_rate=1)
                rpc("generatetoaddress", nblocks=1, address=miner)
                utxos = rpc("listunspent", wallet=wallet)
                check(len(utxos) == 2, f"{kind} has two card-owned UTXOs")
                value = sum(utxo["amount"] for utxo in utxos)
                change = rpc("deriveaddresses", descriptor=requests[1]["desc"], range=[0, 0])[0]
                unsigned = rpc(
                    "createpsbt",
                    inputs=[dict(txid=utxo["txid"], vout=utxo["vout"]) for utxo in utxos],
                    outputs=[{miner: round(value - 0.11, 8)}, {change: 0.1}],
                )
                # The watch-only wallet adds the UTXO and derivation data the core needs.
                unsigned = rpc(
                    "walletprocesspsbt",
                    wallet=wallet,
                    psbt=unsigned,
                    sign=False,
                    sighashtype="ALL",
                    bip32derivs=True,
                )["psbt"]
                source = Path(work) / f"{kind}.psbt"
                signed = Path(work) / f"{kind}.signed.psbt"
                source.write_text(unsigned, encoding="utf-8")
                output = drive(
                    [
                        str(CLI),
                        "sign",
                        "--keycard",
                        "--trusted-card",
                        identity,
                        "--network",
                        "regtest",
                        "--type",
                        kind,
                        "--account",
                        "0",
                        "--psbt",
                        str(source),
                        "--out",
                        str(signed),
                    ],
                    pin,
                )
                check(signed.exists() and signed.stat().st_size > 0, f"{kind} signed by the card")
                print(output.strip().splitlines()[-1], flush=True)
                combined = rpc("combinepsbt", txs=[unsigned, signed.read_text().strip()])
                final = rpc("finalizepsbt", psbt=combined)
                check(final["complete"], f"Core finalizes the {kind} spend")
                accepted = rpc("testmempoolaccept", rawtxs=[final["hex"]])[0]
                check(accepted["allowed"], f"Core accepts the {kind} spend")
                if judge is not None:
                    # Sparrow's PSBT class reads raw bytes, not the base64 text form.
                    raw_source = Path(work) / f"{kind}.raw.psbt"
                    raw_signed = Path(work) / f"{kind}.raw.signed.psbt"
                    raw_source.write_bytes(base64.b64decode(unsigned, validate=True))
                    raw_signed.write_bytes(base64.b64decode(signed.read_text().strip(), validate=True))
                    check(
                        "PASS Sparrow PSBT judge" in judge(raw_source, raw_signed),
                        f"Sparrow verifies the {kind} signatures",
                    )
                shutil.copy2(source, args.out / source.name)
                shutil.copy2(signed, args.out / signed.name)
                record_case(dict(type=kind, inputs=len(utxos), finalize=final["complete"], accept=accepted, sparrow=True, interruption="none"))

            for purpose in (84, 86):
                if f"{KINDS[purpose]}-resume" in selected:
                    record_case(resume_case(rpc, work, miner, identity, pin, judge, args.out, purpose))
            if "p2wsh-multisig" in selected:
                record_case(multisig_case(rpc, work, miner, identity, pin, judge, args.out))
            report = dict(sparrow=sparrow_version, core=core_versions, cases=cases)
            (args.out / "summary.json").write_text(json.dumps(report, indent=2) + "\n")
            print(json.dumps(report, indent=2))
        finally:
            try:
                rpc("stop")
                node.wait(timeout=30)
            except Exception:
                node.terminate()
                node.wait(timeout=30)


def resume_case(rpc, work, miner, identity, pin, judge, out, purpose=84):
    """Two card inputs: drop after the first signature, re-authorize and finish."""
    work = Path(work)
    kind = KINDS[purpose]
    path = f"m/{purpose}h/1h/0h"
    text = drive(
        [str(CLI), "keycard-account", "--trusted-card", identity, "--path", path, "--network", "regtest"],
        pin,
    )
    account = parse_account(text)
    wallet = f"resume-{purpose}"
    rpc("createwallet", wallet_name=wallet, disable_private_keys=True, blank=True)
    key = f'[{account["master fingerprint"]}/{purpose}h/1h/0h]{account["account xpub"]}'
    requests = []
    for chain in (0, 1):
        descriptor = rpc(
            "getdescriptorinfo", descriptor=WRAP[purpose].format(key + f"/{chain}/*")
        )["descriptor"]
        requests.append(
            dict(desc=descriptor, active=True, internal=chain == 1, timestamp="now", range=[0, 20])
        )
    rpc("importdescriptors", wallet=wallet, requests=requests)
    addresses = rpc("deriveaddresses", descriptor=requests[0]["desc"], range=[0, 2])
    for index, amount in enumerate((1, 2)):
        rpc("sendtoaddress", wallet="miner", address=addresses[index], amount=amount, fee_rate=1)
    rpc("generatetoaddress", nblocks=1, address=miner)
    utxos = rpc("listunspent", wallet=wallet)
    value = sum(utxo["amount"] for utxo in utxos)
    change = rpc("deriveaddresses", descriptor=requests[1]["desc"], range=[0, 0])[0]
    unsigned = rpc(
        "createpsbt",
        inputs=[dict(txid=utxo["txid"], vout=utxo["vout"]) for utxo in utxos],
        outputs=[{miner: round(value - 0.11, 8)}, {change: 0.1}],
    )
    unsigned = rpc(
        "walletprocesspsbt",
        wallet=wallet,
        psbt=unsigned,
        sign=False,
        sighashtype="ALL",
        bip32derivs=True,
    )["psbt"]
    source = work / f"resume-{purpose}.psbt"
    signed = work / f"resume-{purpose}.signed.psbt"
    source.write_text(unsigned, encoding="utf-8")
    # The hook delivers the first signature, then reports the card gone; the resumed
    # session must finish the second input only.
    output = drive(
        [
            str(CLI),
            "sign",
            "--keycard",
            "--trusted-card",
            identity,
            "--network",
            "regtest",
            "--type",
            kind,
            "--account",
            "0",
            "--drop-after",
            "1",
            "--resume",
            "--psbt",
            str(source),
            "--out",
            str(signed),
        ],
        pin,
    )
    check(
        "interrupted (Disconnected) after 1 verified signature(s)" in output,
        "the first signature survives a reader drop",
    )
    check("reauthorized and resumed" in output, "the same card re-authorized and resumed")
    check(output.count("card PIN") == 2, "the PIN was requested once per authorization")
    planned = re.search(r"inputs: (\d+)", output)
    check(planned is not None, "the review lists the planned inputs")
    check(
        f"signed {planned.group(1)} input(s)" in output,
        "the resumed session finished every planned input",
    )
    combined = rpc("combinepsbt", txs=[unsigned, signed.read_text().strip()])
    raw_source = work / f"resume-{purpose}.raw.psbt"
    raw_signed = work / f"resume-{purpose}.raw.signed.psbt"
    raw_source.write_bytes(base64.b64decode(unsigned, validate=True))
    raw_signed.write_bytes(base64.b64decode(signed.read_text().strip(), validate=True))
    check("PASS Sparrow PSBT judge" in judge(raw_source, raw_signed), "Sparrow verifies resumed signatures")
    shutil.copy2(source, out / source.name)
    shutil.copy2(signed, out / signed.name)
    final = rpc("finalizepsbt", psbt=combined)
    check(final["complete"], "Core finalizes the resumed spend")
    accepted = rpc("testmempoolaccept", rawtxs=[final["hex"]])[0]
    check(accepted["allowed"], "Core accepts the resumed spend")
    return dict(type=f"{kind}-resume", inputs=len(utxos), finalize=final["complete"], accept=accepted, sparrow=True, interruption="simulated")


def multisig_case(rpc, work, miner, identity, pin, judge, out):
    """2-of-2 native P2WSH: the card signs one half, the integration seed the other."""
    work = Path(work)
    path = "m/48h/1h/0h/2h"
    card_text = drive(
        [
            str(CLI),
            "keycard-account",
            "--trusted-card",
            identity,
            "--path",
            path,
            "--network",
            "regtest",
        ],
        pin,
    )
    card = parse_account(card_text)
    card_key = f'[{card["master fingerprint"]}/48h/1h/0h/2h]{card["account xpub"]}'
    seed_text = subprocess.run(
        [str(CLI), "account", "--network", "regtest", "--path", path, "--integration-test-seed"],
        capture_output=True,
        text=True,
        check=True,
    ).stdout
    seed_key = re.search(r"cosigner: (\[[0-9a-f]{8}/48h/1h/0h/2h\]tpub[1-9A-HJ-NP-Za-km-z]+)", seed_text)
    if seed_key is None:
        raise RuntimeError("the integration seed did not export a multisig cosigner")
    # Each key needs its own <0;1> branch.
    branches = ",".join(key + "/<0;1>/*" for key in sorted([card_key, seed_key.group(1)]))
    body = f"wsh(sortedmulti(2,{branches}))"
    checksum = rpc("getdescriptorinfo", descriptor=body)["checksum"]
    policy = work / "policy.txt"
    policy.write_text(f"{body}#{checksum}\n", encoding="utf-8")

    wallet = "p2wsh"
    rpc("createwallet", wallet_name=wallet, disable_private_keys=True, blank=True)
    requests = []
    for chain in (0, 1):
        branch = body.replace("/<0;1>/*", f"/{chain}/*")
        descriptor = rpc("getdescriptorinfo", descriptor=branch)["descriptor"]
        requests.append(
            dict(desc=descriptor, active=True, internal=chain == 1, timestamp="now", range=[0, 20])
        )
    check(
        all(item["success"] for item in rpc("importdescriptors", wallet=wallet, requests=requests)),
        "2-of-2 P2WSH descriptor imported",
    )
    addresses = rpc("deriveaddresses", descriptor=requests[0]["desc"], range=[0, 1])
    for index, amount in enumerate((1, 2)):
        rpc("sendtoaddress", wallet="miner", address=addresses[index], amount=amount, fee_rate=1)
    rpc("generatetoaddress", nblocks=1, address=miner)
    utxos = rpc("listunspent", wallet=wallet)
    check(len(utxos) == 2, "2-of-2 P2WSH has two shared UTXOs")
    value = sum(utxo["amount"] for utxo in utxos)
    change = rpc("deriveaddresses", descriptor=requests[1]["desc"], range=[0, 0])[0]
    unsigned = rpc(
        "createpsbt",
        inputs=[dict(txid=utxo["txid"], vout=utxo["vout"]) for utxo in utxos],
        outputs=[{miner: round(value - 0.11, 8)}, {change: 0.1}],
    )
    unsigned = rpc(
        "walletprocesspsbt",
        wallet=wallet,
        psbt=unsigned,
        sign=False,
        sighashtype="ALL",
        bip32derivs=True,
    )["psbt"]
    source = work / "p2wsh.psbt"
    source.write_text(unsigned, encoding="utf-8")

    card_signed = work / "p2wsh.card.psbt"
    drive(
        [
            str(CLI),
            "sign",
            "--keycard",
            "--trusted-card",
            identity,
            "--network",
            "regtest",
            "--type",
            "p2wsh",
            "--account",
            "0",
            "--confirmed-policy",
            str(policy),
            "--psbt",
            str(source),
            "--out",
            str(card_signed),
        ],
        pin,
    )
    seed_signed = work / "p2wsh.seed.psbt"
    subprocess.run(
        [
            str(CLI),
            "sign",
            "--integration-test-seed",
            "--network",
            "regtest",
            "--type",
            "p2wsh",
            "--account",
            "0",
            "--confirmed-policy",
            str(policy),
            "--psbt",
            str(source),
            "--out",
            str(seed_signed),
        ],
        check=True,
        capture_output=True,
    )
    check(card_signed.exists() and seed_signed.exists(), "2-of-2 P2WSH signed by card and seed")
    combined = rpc(
        "combinepsbt",
        txs=[unsigned, card_signed.read_text().strip(), seed_signed.read_text().strip()],
    )
    raw_source = work / "p2wsh.raw.psbt"
    raw_signed = work / "p2wsh.raw.signed.psbt"
    raw_source.write_bytes(base64.b64decode(unsigned, validate=True))
    raw_signed.write_bytes(base64.b64decode(combined, validate=True))
    check("PASS Sparrow PSBT judge" in judge(raw_source, raw_signed), "Sparrow verifies multisig signatures")
    (out / "p2wsh.psbt").write_text(unsigned + "\n")
    (out / "p2wsh.combined.psbt").write_text(combined + "\n")
    final = rpc("finalizepsbt", psbt=combined)
    check(final["complete"], "Core finalizes the 2-of-2 P2WSH spend")
    accepted = rpc("testmempoolaccept", rawtxs=[final["hex"]])[0]
    check(accepted["allowed"], "Core accepts the 2-of-2 P2WSH spend")
    return dict(type="p2wsh-multisig", inputs=len(utxos), finalize=final["complete"], accept=accepted, sparrow=True, interruption="none")


def xpub_parent_fingerprint(xpub):
    """Reads the parent fingerprint the xpub itself carries."""
    alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    value = 0
    for char in xpub:
        value = value * 58 + alphabet.index(char)
    raw = value.to_bytes(82, "big")
    return raw[5:9].hex()


if __name__ == "__main__":
    sys.exit(main())
