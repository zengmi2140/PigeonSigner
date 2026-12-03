#!/usr/bin/env python3
"""Exercise installed Android product bindings against disposable Satochip 0.16 applets."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

from android_device_config import ROOT, instrumentation_component
from android_sim_card import disposable_card, simulator_classpath


def vectors(relative):
    return json.loads((ROOT / "test-vectors" / relative).read_text())


def fixtures():
    seed_signer = vectors("psbt/seedsigner.json")
    for name, case_id in (("review", "payment-and-change"), ("multi", "two-inputs")):
        case = next(c for c in seed_signer["cases"] if c["id"] == case_id)
        yield name, seed_signer["wallets"][case["wallet"]]["mnemonic"], case["psbt_base64"], {}
    accounts = vectors("bip/single-sig-accounts.json")["cases"]
    purposes = {"p2pkh": 44, "p2sh-p2wpkh": 49, "p2wpkh": 84, "p2tr": 86}
    cases = vectors("psbt/single-sig-core.json")["cases"]
    for kind, sighash in (("p2pkh", "ALL"), ("p2sh-p2wpkh", "ALL"), ("p2wpkh", "ALL"),
                          ("p2tr", "DEFAULT"), ("p2tr", "ALL")):
        case, = (c for c in cases if c["type"] == kind and c["sighash"] == sighash
                 and c["inputs"] == 3 and not c["mixed"])
        purpose = purposes[kind]
        account = next(a for a in accounts if a["network"] == "signet" and a["purpose"] == purpose and a["account"] == 0)
        yield (kind + "-" + sighash, "abandon " * 11 + "about", case["psbt"],
               {"asset": f"single-sig-{kind}-3-{sighash}", "kind": kind.upper().replace("-", "_"), "path": f"m/{purpose}h/1h/0h",
                "xpub": account["text_qr"].split("]")[1]})


def device_export(adb, classpath, out, name, mnemonic, account):
    with (out / (name + "-sim.log")).open("w") as diagnostics, \
            disposable_card(adb, classpath, mnemonic, diagnostics) as (endpoint, identity, card):
        args = {"suite": "cardexport", "fixture": name, "endpoint": endpoint, "identity": identity, **account}
        command = adb + ["shell", "am", "instrument", "-w"]
        for key, value in args.items():
            command.extend(["-e", key, value])
        log = out / (name + ".log")
        with log.open("w") as stream:
            subprocess.run(command + [instrumentation_component()], stdout=stream, check=True, timeout=120)
        if f"INSTRUMENTATION_RESULT: result=PASS: cardexport {name}" not in log.read_text().splitlines():
            raise RuntimeError(f"Android export failed; see {log}")
        if card.wait(timeout=10):
            raise RuntimeError(f"Simulator failed; see {diagnostics.name}")
        return log


def judge(script, dest, logs, originals, field, reason):
    command = [sys.executable, str(ROOT / "ci" / script), "--out", str(dest)]
    subprocess.run(command + logs, check=True)
    # Keep the successful instrumentation status and all other fields from this run.
    with tempfile.TemporaryDirectory() as tmp:
        negative = Path(tmp) / "unsigned.log"
        first = logs[0]
        content, count = re.subn(r"^INSTRUMENTATION_STATUS: " + field + r"=\S+$",
            "INSTRUMENTATION_STATUS: " + field + "=" + originals[first.stem], first.read_text(), flags=re.M)
        assert count == 1
        negative.write_text(content)
        negative_command = [*command[:-1], str(Path(tmp) / dest.name)]
        result = subprocess.run(negative_command + [negative, *logs[1:]], capture_output=True, text=True)
        if not result.returncode or ("AssertionError: " + reason) not in result.stderr:
            raise RuntimeError("unsigned control did not fail at the signature check: " + result.stderr)
        print(f"PASS: {script} rejected unsigned {first.stem}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--serial", default=os.environ.get("OMS_ADB_SERIAL"))
    args = parser.parse_args()
    out = args.out.resolve()
    out.mkdir(parents=True, exist_ok=True)
    adb = ["adb", "-s", args.serial] if args.serial else ["adb", "-d"]
    logs, singles, originals = [], [], {}
    with simulator_classpath() as classpath:
        for name, mnemonic, original, account in fixtures():
            log = device_export(adb, classpath, out, name, mnemonic, account)
            originals[name] = original
            (singles if account else logs).append(log)
    judge("check-signing-exports.py", out / "core.json", logs, originals, "signed_review",
          "missing or invalid partial signature")
    judge("check-single-sig-device-exports.py", out / "single-sig", singles, originals, "signed_single_sig",
          "missing or unexpected ECDSA signature fields")


if __name__ == "__main__":
    main()
