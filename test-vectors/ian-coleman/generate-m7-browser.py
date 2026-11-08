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
ROOT = HERE.parent.parent


def _load_source_api():
    ci_path = str(ROOT / "ci")
    if ci_path not in sys.path:
        sys.path.insert(0, ci_path)
    from external_fixture_sources import (
        SourceError,
        read_sources,
        read_wordlist_source,
        resolve_bundle,
        resolve_wordlist,
        verify_bundle,
        verify_wordlist,
    )

    return (
        SourceError,
        read_sources,
        read_wordlist_source,
        resolve_bundle,
        resolve_wordlist,
        verify_bundle,
        verify_wordlist,
    )


def _capture_account(bundle: Path, phrase: str) -> tuple[dict[str, str], str, list[str]]:
    blocked: list[str] = []
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(headless=True)
        try:
            version = browser.version
            context = browser.new_context(offline=True)
            try:
                def guard(route):
                    if route.request.url.startswith("file://"):
                        route.continue_()
                    else:
                        blocked.append(route.request.url)
                        route.abort()

                context.route("**/*", guard)
                page = context.new_page()
                page.goto(bundle.as_uri())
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
                return output, version, blocked
            finally:
                context.close()
        finally:
            browser.close()


def main() -> None:
    (
        source_error,
        read_sources,
        read_wordlist_source,
        resolve_bundle,
        resolve_wordlist,
        verify_bundle,
        verify_wordlist,
    ) = _load_source_api()
    sources = read_sources(ROOT)
    tool = sources["tool"]
    tool_root = Path(os.environ.get("OMS_DEV_TOOLS", Path.home() / ".local/share/oms-dev"))
    bundle = verify_bundle(tool_root, sources)
    wordlist_source = read_wordlist_source(ROOT, sources)
    wordlist = verify_wordlist(resolve_wordlist(tool_root, sources), wordlist_source)

    source = json.loads((HERE / "m7-account.json").read_text(encoding="utf-8"))
    if source.get("coleman_tool_sha256") != tool["bundle"]["sha256"]:
        raise source_error(
            "historical M7 fixture Coleman SHA does not match the fixed source manifest"
        )
    words = wordlist.read_text(encoding="utf-8").splitlines()
    phrase = " ".join(words[index] for index in source["input_word_indices"])
    output, browser_version, blocked = _capture_account(bundle, phrase)

    if blocked:
        raise AssertionError(blocked)
    spec = importlib.util.spec_from_file_location("coleman_compare", HERE / "compare.py")
    if spec is None or spec.loader is None:
        raise RuntimeError("cannot load Coleman comparison helpers")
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
        "tool": f"{tool['name']} {tool['version']}",
        "tool_sha256": tool["bundle"]["sha256"],
        "operated_by": "AI, installed Playwright Chromium headless, offline context, all non-file requests aborted",
        "browser_version": browser_version,
        "input_fixture": "A-014 public word indices",
        "network": "BTC - Bitcoin Testnet (signet encoding)",
        "path": "m/84h/1h/0h",
        "passphrase": "",
        "blocked_non_file_requests": blocked,
        "output": output,
    }
    target = Path(sys.argv[1]) if len(sys.argv) > 1 else HERE / "m7-browser-account.json"
    target.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print("PASS: offline browser account, fingerprint, child key and address match external public evidence")


if __name__ == "__main__":
    main()
