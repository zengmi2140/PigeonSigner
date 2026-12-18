#!/usr/bin/env python3
"""Capture fixed offline Ian Coleman BIP39 output and compare it with oms-cli.

Usage (from the repository root):
    python3 test-vectors/ian-coleman/compare.py

Needs the Python `playwright` package and a system Chrome. The page runs in an
offline browser context and every non-file:// request is aborted and counted.
Raw tool output and the oms-cli output go to build/ian-coleman/; the committed
ian-coleman-signet-84h-1h-0h.json is never overwritten. Exit status 0 only if
every field matches.
"""

import hashlib
import json
import os
import pathlib
import subprocess
import sys

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parent.parent
OUT = ROOT / "build" / "ian-coleman"
CI = ROOT / "ci"
if str(CI) not in sys.path:
    sys.path.insert(0, str(CI))

from external_fixture_sources import check_current_policy, read_sources, verify_bundle


NETWORK_LABEL = "BTC - Bitcoin Testnet"
TPUB_VERSION = bytes.fromhex("043587cf")
B58 = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"


def b58check_decode(text):
    number = 0
    for char in text:
        number = number * 58 + B58.index(char)
    raw = number.to_bytes((number.bit_length() + 7) // 8, "big")
    raw = b"\0" * (len(text) - len(text.lstrip("1"))) + raw
    body, checksum = raw[:-4], raw[-4:]
    if hashlib.sha256(hashlib.sha256(body).digest()).digest()[:4] != checksum:
        sys.exit(f"bad base58 checksum: {text}")
    return body


def b58check_encode(body):
    raw = body + hashlib.sha256(hashlib.sha256(body).digest()).digest()[:4]
    number = int.from_bytes(raw, "big")
    out = ""
    while number:
        number, rem = divmod(number, 58)
        out = B58[rem] + out
    return "1" * (len(raw) - len(raw.lstrip(b"\0"))) + out


def wait_rows(page, first_path):
    page.wait_for_function(
        """(p) => {
            const row = document.querySelector('.addresses tr');
            const index = row && row.querySelector('.index');
            const address = row && row.querySelector('.address');
            return !!index && !!address && index.innerText.trim() === p
                && address.innerText.trim().length > 0;
        }""",
        arg=first_path,
        timeout=30000,
    )


def read_rows(page, count):
    rows = page.query_selector_all(".addresses tr")[:count]
    return [
        {
            "path": row.query_selector(".index").inner_text().strip(),
            "address": row.query_selector(".address").inner_text().strip(),
            "pubkey": row.query_selector(".pubkey").inner_text().strip(),
        }
        for row in rows
    ]


def configured_tool_root():
    return pathlib.Path(
        os.environ.get("OMS_DEV_TOOLS", pathlib.Path.home() / ".local/share/oms-dev")
    ).resolve()


def prepare_sources():
    sources = read_sources(ROOT)
    check_current_policy(ROOT, sources)
    bundle = verify_bundle(configured_tool_root(), sources)
    return sources, bundle


def _tool_label(sources):
    tool = sources["tool"]
    bundle_name = pathlib.PurePosixPath(tool["bundle"]["relative_path"]).name
    return f"{tool['name']} {tool['version']} offline ({bundle_name})"


def capture(mnemonic, prepared=None):
    if prepared is None:
        prepared = prepare_sources()
    sources, tool = prepared
    tool_sha256 = sources["tool"]["bundle"]["sha256"]
    external = []
    from playwright.sync_api import sync_playwright

    with sync_playwright() as p:
        browser = p.chromium.launch(channel="chrome", headless=True)
        context = browser.new_context(offline=True)

        def guard(route):
            if route.request.url.startswith("file://"):
                route.continue_()
            else:
                external.append(route.request.url)
                route.abort()

        context.route("**/*", guard)
        page = context.new_page()
        page.goto(tool.as_uri())
        page.select_option("#network-phrase", label=NETWORK_LABEL)
        page.fill("#phrase", mnemonic)
        page.click("#bip84-tab")
        page.fill("#account-bip84", "0")
        page.fill("#change-bip84", "0")
        wait_rows(page, "m/84'/1'/0'/0/0")
        account_xpub = page.input_value("#account-xpub-bip84")
        receive = read_rows(page, 3)
        page.fill("#change-bip84", "1")
        wait_rows(page, "m/84'/1'/0'/1/0")
        change = read_rows(page, 1)
        page.click("#bip32-tab")
        page.fill("#bip32-path", "m")
        wait_rows(page, "m/0")
        page.wait_for_function(
            "() => document.querySelector('#extended-pub-key').value.startsWith('tpub')",
            timeout=30000,
        )
        master_xpub = page.input_value("#extended-pub-key")
        browser.close()
    return {
        "tool": _tool_label(sources),
        "tool_sha256": tool_sha256,
        "operated_by": "AI (Droid), headless system Chrome via Playwright, offline context",
        "external_requests": external,
        "network": NETWORK_LABEL,
        "tab": "BIP84, purpose 84, coin 1, account 0",
        "passphrase": "",
        "account_extended_public_key": account_xpub,
        "receive": receive,
        "change": change,
        "bip32_tab_path_m_extended_public_key": master_xpub,
    }


def main():
    prepared = prepare_sources()
    vector = json.loads((ROOT / "test-vectors/bip/bip84.json").read_text())
    tool = capture(vector["mnemonic"], prepared)
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "ian-coleman-signet-84h-1h-0h.json").write_text(json.dumps(tool, indent=2) + "\n")

    cli = subprocess.run(
        ["cargo", "run", "-q", "--locked", "-p", "oms-cli", "--", "account",
         "--network", "signet", "--path", "m/84h/1h/0h", "--test-seed"],
        cwd=ROOT, check=True, capture_output=True, text=True,
    ).stdout
    (OUT / "oms-cli-signet-84h-1h-0h.txt").write_text(cli)
    fields = dict(line.split(": ", 1) for line in cli.strip().splitlines())

    # Auxiliary conversions; all inputs come from the tool output above.
    account_tpub = b58check_encode(TPUB_VERSION + b58check_decode(tool["account_extended_public_key"])[4:])
    master_key = b58check_decode(tool["bip32_tab_path_m_extended_public_key"])[45:78]
    fingerprint = hashlib.new("ripemd160", hashlib.sha256(master_key).digest()).hexdigest()[:8]
    expected_origin = f"wpkh([{fingerprint}/84'/1'/0']{account_tpub}/<0;1>/*)#"

    checks = [
        ("no external requests", tool["external_requests"] == []),
        ("master fingerprint", fields["master fingerprint"] == fingerprint),
        ("descriptor key and origin", fields["descriptor"].startswith(expected_origin)),
    ]
    for label, rows in (("receive", tool["receive"]), ("change", tool["change"])):
        for index, row in enumerate(rows):
            path, address, pubkey = fields[f"{label} {index}"].split(" ")
            checks.append((f"{label} {index} path", path.replace("h", "'") == row["path"]))
            checks.append((f"{label} {index} address", address == row["address"]))
            checks.append((f"{label} {index} public key", pubkey == row["pubkey"]))
    for label, ok in checks:
        print(f"{'PASS' if ok else 'FAIL'} {label}")
    sys.exit(0 if all(ok for _, ok in checks) else 1)


if __name__ == "__main__":
    main()
