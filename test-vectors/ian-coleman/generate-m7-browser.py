#!/usr/bin/env python3
"""Capture the pinned Ian Coleman UI using an isolated offline Chromium context."""

import hashlib
import importlib.util
import json
import os
import sys
from pathlib import Path

from playwright.sync_api import sync_playwright

HERE = Path(__file__).resolve().parent
TOOLS = Path(os.environ.get("OMS_DEV_TOOLS", Path.home() / ".local/share/oms-dev"))
HTML = TOOLS / "bip39-0.5.6/bip39-standalone.html"
WORDLIST = TOOLS / "references/python-mnemonic/src/mnemonic/wordlist/english.txt"
HTML_SHA = "129b03505824879b8a4429576e3de6951c8599644c1afcaae80840f79237695a"
WORDLIST_SHA = "2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda"
assert hashlib.sha256(HTML.read_bytes()).hexdigest() == HTML_SHA
assert hashlib.sha256(WORDLIST.read_bytes()).hexdigest() == WORDLIST_SHA

source = json.loads((HERE / "m7-account.json").read_text())
wordlist = WORDLIST.read_text().splitlines()
phrase = " ".join(wordlist[index] for index in source["input_word_indices"])
blocked = []
with sync_playwright() as playwright:
    browser = playwright.chromium.launch(headless=True)
    version = browser.version
    context = browser.new_context(offline=True)

    def guard(route):
        if route.request.url.startswith("file://"):
            route.continue_()
        else:
            blocked.append(route.request.url)
            route.abort()

    context.route("**/*", guard)
    page = context.new_page()
    page.goto(HTML.as_uri())
    page.select_option("#network-phrase", label="BTC - Bitcoin Testnet")
    page.fill("#phrase", phrase)
    page.click("#bip84-tab")
    page.fill("#account-bip84", "0")
    page.fill("#change-bip84", "0")
    page.wait_for_function(
        """() => {const r=document.querySelector('.addresses tr');
            return r && r.querySelector('.index').innerText.trim() === "m/84'/1'/0'/0/0"
                && r.querySelector('.pubkey').innerText.trim().length > 0;}""",
        timeout=30000,
    )
    row = page.query_selector(".addresses tr")
    output = {
        "account_vpub": page.input_value("#account-xpub-bip84"),
        "path": row.query_selector(".index").inner_text().strip(),
        "child_0_0_public_key": row.query_selector(".pubkey").inner_text().strip(),
        "child_0_0_address": row.query_selector(".address").inner_text().strip(),
    }
    page.click("#bip32-tab")
    page.fill("#bip32-path", "m")
    page.wait_for_function(
        "() => document.querySelector('#extended-pub-key').value.startsWith('tpub')",
        timeout=30000,
    )
    output["master_tpub"] = page.input_value("#extended-pub-key")
    context.close()
    browser.close()

assert not blocked, blocked
spec = importlib.util.spec_from_file_location("coleman_compare", HERE / "compare.py")
compare = importlib.util.module_from_spec(spec)
spec.loader.exec_module(compare)
account_tpub = compare.b58check_encode(compare.TPUB_VERSION + compare.b58check_decode(output["account_vpub"])[4:])
master_key = compare.b58check_decode(output["master_tpub"])[45:78]
fingerprint = hashlib.new("ripemd160", hashlib.sha256(master_key).digest()).hexdigest()[:8]
expected = source["coleman_result"]
assert account_tpub == expected["account_tpub"]
assert fingerprint == expected["master_fingerprint"]
assert output["child_0_0_public_key"] == expected["child_0_0_public_key"]
assert output["child_0_0_address"] == expected["child_0_0_address"]

result = {
    "tool": "Ian Coleman BIP39 0.5.6",
    "tool_sha256": HTML_SHA,
    "operated_by": "AI, installed Playwright Chromium headless, offline context, all non-file requests aborted",
    "browser_version": version,
    "input_fixture": "A-014 public word indices",
    "network": "BTC - Bitcoin Testnet (signet encoding)",
    "path": "m/84h/1h/0h",
    "passphrase": "",
    "blocked_non_file_requests": blocked,
    "output": output,
}
target = Path(sys.argv[1]) if len(sys.argv) > 1 else HERE / "m7-browser-account.json"
target.write_text(json.dumps(result, indent=2) + "\n")
print("PASS: offline browser account, fingerprint, child key and address match external public evidence")
