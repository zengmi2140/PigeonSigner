#!/usr/bin/env python3
"""Generate and check multisig vectors on isolated Bitcoin Core regtest."""
import hashlib
import json
import os
from pathlib import Path
import re
import socket
import subprocess
import sys
import tempfile
import time

CI_DIR = Path(__file__).resolve().parent
if str(CI_DIR) not in sys.path:
    sys.path.insert(0, str(CI_DIR))

from external_fixture_sources import (  # noqa: E402
    check_current_policy,
    read_sources,
    verify_bundle,
)

ROOT = CI_DIR.parent
TOOLS = Path(os.environ.get("OMS_DEV_TOOLS", Path.home() / ".local/share/oms-dev"))
SEED = "5eb00bbddcf069084889a8ab9155568165f5c453ccb85e70811aaed6f6da5fc19a5ac40b389cd370d086206dec8aa6c43daea6690f20ad3d8d48b2d2ce9e38e4"
CLI = ROOT / "target/debug/oms-cli"
OUT = ROOT / "test-vectors/psbt/multisig-core.json"
POLICIES = {
    "p2sh-multisig": ("sh({})", "m/45h"),
    "p2sh-p2wsh": ("sh(wsh({}))", "m/48h/1h/{account}h/1h"),
    "p2wsh": ("wsh({})", "m/48h/1h/{account}h/2h"),
}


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


def source_identity(sources):
    tool = sources["tool"]
    bundle = tool["bundle"]
    name = tool["name"]
    if name.endswith(" BIP39"):
        name = name[:-len(" BIP39")]
    return f'{name} {tool["version"]} SHA-256 {bundle["sha256"]}'


def run(*args, **kwargs):
    return subprocess.check_output([str(arg) for arg in args], text=True, **kwargs).strip()


def oracle_accounts(path, n, local_slot, bundle, bundle_hash, mainnet=False, include_private=True):
    requests = []
    for slot in range(n):
        seed = SEED if slot == local_slot else hashlib.sha256(f"OMS #70 cosigner {slot}".encode()).hexdigest()
        requests.append(dict(seed=seed, path=path, mainnet=mainnet,
                             include_private=include_private and slot != local_slot))
    return json.loads(run("node", ROOT / "test-vectors/bip/single-sig-oracle.cjs",
                          bundle, bundle_hash,
                          input=json.dumps(dict(accounts=requests))))


def case(rpc, work, miner, name, kind, threshold, n, local_slot, account, mode,
         bundle, bundle_hash):
    wrap, pattern = POLICIES[kind]
    path = pattern.format(account=account)
    accounts = oracle_accounts(path, n, local_slot, bundle, bundle_hash)

    def descriptor(branch, private_slot=None):
        keys = []
        for slot, cosigner in enumerate(accounts):
            xkey = cosigner["xprv" if slot == private_slot else "xpub"]
            keys.append(f'[{cosigner["fingerprint"]}{path[1:]}]{xkey}/{branch}/*')
        return wrap.format(f"sortedmulti({threshold},{','.join(keys)})")

    def checksummed(body):
        return f"{body}#{rpc('getdescriptorinfo', descriptor=body)['checksum']}"

    policy = checksummed(descriptor("<0;1>"))
    paired = "\n".join(checksummed(descriptor(branch)) for branch in (0, 1))
    addresses = [rpc("deriveaddresses", descriptor=desc, range=[0, 2])
                 for desc in paired.splitlines()]
    local = accounts[local_slot]
    cosigner = f'[{local["fingerprint"]}{path[1:]}]{local["xpub"]}'
    for network in ("bitcoin", "signet"):
        export_path = path.replace("/1h/", "/0h/", 1) if network == "bitcoin" else path
        external = oracle_accounts(export_path, n, local_slot, bundle, bundle_hash,
                                   mainnet=network == "bitcoin", include_private=False)[local_slot]
        expected = f'[{external["fingerprint"]}{export_path[1:]}]{external["xpub"]}'
        assert f"cosigner: {expected}" in run(CLI, "account", "--network", network, "--path",
                                              export_path, "--test-seed")
    config = work / "policy.txt"
    config.write_text(paired if mode == "others-first" else policy)
    account_args = [CLI, "account", "--network", "regtest", "--path", path, "--test-seed"]
    assert f"cosigner: {cosigner}" in run(*account_args)
    shown = run(*account_args, "--confirmed-policy", config)
    assert all(address in shown for address in addresses[0] + addresses[1][:1])

    requests = [dict(desc=desc, active=False, internal=branch == 1, timestamp="now", range=[0, 10])
                for branch, desc in enumerate(paired.splitlines())]
    rpc("createwallet", wallet_name=name, disable_private_keys=True, blank=True)
    assert all(item["success"] for item in rpc("importdescriptors", wallet=name, requests=requests))
    for address in addresses[0][:2]:
        rpc("sendtoaddress", wallet="miner", address=address, amount=1, fee_rate=1)
    rpc("generatetoaddress", nblocks=1, address=miner)
    owned = rpc("listunspent", wallet=name)
    assert len(owned) == 2
    selected = owned + (rpc("listunspent", wallet="miner", minconf=101)[:1] if mode == "mixed" else [])
    amount = round(sum(item["amount"] for item in selected) - 0.101, 8)
    unsigned = rpc("createpsbt", inputs=[dict(txid=u["txid"], vout=u["vout"]) for u in selected],
                   outputs=[{miner: amount}, {addresses[1][0]: 0.1}])
    psbt = rpc("walletprocesspsbt", wallet=name, psbt=unsigned, sign=False)["psbt"]
    if mode == "mixed":
        psbt = rpc("walletprocesspsbt", wallet="miner", psbt=psbt, finalize=False)["psbt"]
    other_slots = [slot for slot in range(n) if slot != local_slot][:threshold-1]

    def add_others(data):
        for slot in other_slots:
            private_descs = [checksummed(descriptor(branch, slot)) for branch in (0, 1)]
            data = rpc("descriptorprocesspsbt", psbt=data, descriptors=private_descs, finalize=False)["psbt"]
        return data

    input_psbt = add_others(psbt) if mode == "others-first" else psbt
    source, signed = work / "input.psbt", work / "signed.psbt"
    source.write_text(input_psbt)
    sign_args = [CLI, "sign", "--network", "regtest", "--type", kind, "--account", account,
                 "--confirmed-policy", config, "--test-seed", "--psbt", source, "--out", signed]
    if mode == "mixed":
        sign_args += ["--fail-at", "1", "--resume"]
    review = run(*sign_args)
    assert addresses[1][0] in review
    signed_psbt = signed.read_text().strip()
    before = rpc("decodepsbt", psbt=input_psbt)
    after = rpc("decodepsbt", psbt=signed_psbt)
    assert before["tx"] == after["tx"] and before["outputs"] == after["outputs"]
    for old, new in zip(before["inputs"], after["inputs"]):
        assert all(new[key] == value for key, value in old.items() if key != "partial_signatures")
        assert all(new.get("partial_signatures", {}).get(key) == value
                   for key, value in old.get("partial_signatures", {}).items())
    combined = rpc("combinepsbt", txs=[input_psbt, signed_psbt])
    if mode != "others-first":
        combined = add_others(combined)
    final = rpc("finalizepsbt", psbt=combined)
    assert final["complete"], (kind, mode)
    accepted = rpc("testmempoolaccept", rawtxs=[final["hex"]])[0]
    assert accepted["allowed"], (kind, mode, accepted)
    source.write_text(signed_psbt)
    duplicate = subprocess.run([str(arg) for arg in sign_args], capture_output=True, text=True)
    assert duplicate.returncode != 0 and "本机没有需要新增" in duplicate.stderr
    print(f"Core passed {kind} {threshold}-of-{n} {mode}", flush=True)
    return dict(type=kind, threshold=threshold, signers=n, local_slot=local_slot, account=account,
                mode=mode, cosigner=cosigner, policy=policy, paired=paired, receive=addresses[0],
                change=addresses[1], psbt=input_psbt, signed=signed_psbt, finalize=final, accept=accepted)


def main():
    sources = read_sources(ROOT)
    check_current_policy(ROOT, sources)
    bundle = verify_bundle(TOOLS, sources)
    bundle_hash = sources["tool"]["bundle"]["sha256"]
    expected_core = load_judge_versions()["bitcoin_core"]
    version = run("bitcoind", "-nosettings", "-version").splitlines()[0]
    require_compatible_version(version, expected_core, "Bitcoin Core")
    subprocess.run(["cargo", "build", "--locked", "-q", "-p", "oms-cli"], cwd=ROOT, check=True)
    with tempfile.TemporaryDirectory(prefix="oms-multisig-") as directory:
        work = Path(directory)
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
        args = ["-regtest", f"-datadir={work}", f"-rpcport={port}"]
        node = subprocess.Popen(["bitcoind", *args, "-networkactive=0", "-listen=0",
                                 "-dnsseed=0", "-discover=0", "-fixedseeds=0"],
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

        def rpc(method, wallet=None, **kwargs):
            command = ["bitcoin-cli", *args]
            if wallet:
                command.append(f"-rpcwallet={wallet}")
            command += ["-named", method]
            command += [f"{key}={value if isinstance(value, str) else json.dumps(value)}"
                        for key, value in kwargs.items()]
            result = run(*command, stderr=subprocess.PIPE)
            try:
                return json.loads(result)
            except json.JSONDecodeError:
                return result

        try:
            for _ in range(100):
                try:
                    status = rpc("getnetworkinfo")
                    break
                except subprocess.CalledProcessError:
                    time.sleep(0.2)
            else:
                raise RuntimeError("Core did not start")
            assert not status["networkactive"] and status["connections"] == 0
            require_compatible_version(status["subversion"], expected_core, "Bitcoin Core")
            rpc("createwallet", wallet_name="miner")
            miner = rpc("getnewaddress", wallet="miner")
            rpc("generatetoaddress", nblocks=101, address=miner)
            matrix = [
                ("p2sh-multisig", 2, 3, 0, 0, "local-first"),
                ("p2sh-p2wsh", 2, 3, 1, 0, "others-first"),
                ("p2wsh", 2, 3, 2, 0, "mixed"),
                ("p2wsh", 3, 5, 4, 1, "others-first"),
                ("p2sh-multisig", 1, 2, 1, 0, "local-first"),
                ("p2sh-p2wsh", 3, 3, 2, 1, "local-first"),
            ]
            cases = [case(rpc, work, miner, str(i), *row, bundle, bundle_hash)
                     for i, row in enumerate(matrix)]
            OUT.write_text(json.dumps(dict(source=version, account_source=source_identity(sources),
                                           networkactive=False, cases=cases), indent=2) + "\n")
        finally:
            node.terminate()
            node.wait(timeout=30)


if __name__ == "__main__":
    main()
