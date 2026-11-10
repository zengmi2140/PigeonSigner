#!/usr/bin/env python3
"""Regression tests for the fixed external fixture source helper.

Standard library only; synthetic manifests and files live in temporary
directories, so the tests run in a clean repository without downloading data
or regenerating vectors. Positive and negative cases cover digest and
byte-count errors, path escapes, approved cache symlinks, and the separation
of historical sources from the current policy gate.
"""

import hashlib
import json
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "ci"))

import external_fixture_sources as helper
from external_fixture_sources import SourceError

BUNDLE_BYTES = b"offline Ian Coleman bundle fixture"
WORD_BYTES = b"wordlist fixture bytes"
MNEMONIC_COMMIT = "b57a5ad77a981e743f4167ab2f7927a55c1e82a8"
BUNDLE_RELATIVE = "bip39-0.5.6/bip39-standalone.html"
WORDLIST_RELATIVE = "references/python-mnemonic/src/mnemonic/wordlist/english.txt"


def write(path: Path, data) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    if isinstance(data, str):
        path.write_text(data, encoding="utf-8")
    else:
        path.write_bytes(data)
    return path


def digest(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def environment(base: Path, name: str, *, tool_version="0.5.6", policy_version="0.5.6"):
    """Creates a synthetic repository and tool cache with one valid manifest."""
    root = base / name
    repo = root / "repo"
    tools = root / "tools"
    bundle = write(tools / BUNDLE_RELATIVE, BUNDLE_BYTES)
    wordlist = write(tools / WORDLIST_RELATIVE, WORD_BYTES)
    write(
        repo / "test-vectors/input/sources.json",
        json.dumps(
            {
                "wordlist": {
                    "sha256": digest(WORD_BYTES),
                    "bytes": len(WORD_BYTES),
                    "identical_python_mnemonic_commit": MNEMONIC_COMMIT,
                }
            }
        ),
    )
    write(
        repo / "ci/toolchain.json",
        json.dumps({"judges": {"ian_coleman_bip39": policy_version}}),
    )
    sources = {
        "schema": "oms-ian-coleman-sources-v1",
        "tool": {
            "name": "Ian Coleman BIP39",
            "version": tool_version,
            "source": "https://example.invalid/bip39",
            "bundle": {"relative_path": BUNDLE_RELATIVE, "sha256": digest(BUNDLE_BYTES)},
        },
        "wordlist": {
            "source_manifest": "../input/sources.json",
            "key": "wordlist",
            "relative_path": WORDLIST_RELATIVE,
        },
        "current_policy": {"manifest": "ci/toolchain.json", "key": "judges.ian_coleman_bip39"},
    }
    return repo, tools, sources, bundle, wordlist


def expect_error(name: str, message: str, fn, *args):
    try:
        fn(*args)
    except SourceError as exc:
        if message not in str(exc):
            raise SystemExit(f"{name}: unexpected error: {exc}") from exc
        print(f"PASS {name}")
    else:
        raise SystemExit(f"{name}: expected SourceError, none raised")


def main() -> None:
    # The repository's own manifest must stay structurally valid, the wordlist
    # reference must resolve, and the current policy gate must agree.
    sources = helper.read_sources(ROOT)
    helper.read_wordlist_source(ROOT, sources)
    version = helper.check_current_policy(ROOT, sources)
    print(f"PASS repository manifest, wordlist record and current policy ({version})")

    with tempfile.TemporaryDirectory(prefix="fixed-source-regressions-") as temp:
        base = Path(temp)

        # Positive: digest and byte count both match the record.
        repo, tools, synthetic, bundle, wordlist = environment(base, "positive")
        words = helper.read_wordlist_source(repo, synthetic)
        assert helper.verify_bundle(tools, synthetic) == bundle.resolve()
        assert helper.verify_wordlist(wordlist, words) == wordlist.resolve()
        assert words["bytes"] == len(WORD_BYTES)
        print("PASS plain approved cache verifies")

        # Approved caches may link shared files from outside the tool root;
        # bytes must still verify and resolution must follow the link.
        repo, _, synthetic, _, _ = environment(base, "linked")
        linked_bundle = write(base / "linked/shared/bundle.html", BUNDLE_BYTES)
        linked_word = write(base / "linked/shared/english.txt", WORD_BYTES)
        cache_root = base / "linked/cache-tools"
        bundle_link = cache_root / synthetic["tool"]["bundle"]["relative_path"]
        bundle_link.parent.mkdir(parents=True)
        bundle_link.symlink_to(linked_bundle)
        word_link = cache_root / synthetic["wordlist"]["relative_path"]
        word_link.parent.mkdir(parents=True)
        word_link.symlink_to(linked_word)
        assert helper.verify_bundle(cache_root, synthetic) == linked_bundle.resolve()
        assert (
            helper.verify_wordlist(
                helper.resolve_wordlist(cache_root, synthetic),
                helper.read_wordlist_source(repo, synthetic),
            )
            == linked_word.resolve()
        )
        print("PASS approved cache symlinks resolve and verify")

        # Digest and byte-count errors.
        repo, tools, synthetic, bundle, wordlist = environment(base, "digest")
        bundle.write_bytes(b"wrong bundle bytes")
        expect_error(
            "wrong bundle digest rejected",
            "SHA-256 mismatch",
            helper.verify_bundle,
            tools,
            synthetic,
        )
        bundle.write_bytes(BUNDLE_BYTES)
        words = helper.read_wordlist_source(repo, synthetic)
        wordlist.write_bytes(b"wrong wordlist bytes!!")  # same length, new digest
        expect_error(
            "wrong wordlist digest rejected",
            "SHA-256 mismatch",
            helper.verify_wordlist,
            wordlist,
            words,
        )
        wordlist.write_bytes(WORD_BYTES)
        words["bytes"] = len(WORD_BYTES) + 1
        expect_error(
            "wrong wordlist byte count rejected",
            "byte count mismatch",
            helper.verify_wordlist,
            wordlist,
            words,
        )

        # Path escapes: the bundle and policy paths may not leave the given
        # root; the wordlist manifest reference may traverse within the
        # repository but not beyond it.
        repo, tools, synthetic, _, _ = environment(base, "escape")
        synthetic["tool"]["bundle"]["relative_path"] = "../outside/bundle.html"
        expect_error(
            "bundle parent escape rejected",
            "must not escape its root",
            helper.verify_bundle,
            tools,
            synthetic,
        )
        synthetic["tool"]["bundle"]["relative_path"] = "/etc/passwd"
        expect_error(
            "absolute bundle path rejected",
            "must be a relative POSIX path",
            helper.verify_bundle,
            tools,
            synthetic,
        )
        synthetic["tool"]["bundle"]["relative_path"] = "dir\\bundle.html"
        expect_error(
            "windows bundle path rejected",
            "must be a relative POSIX path",
            helper.verify_bundle,
            tools,
            synthetic,
        )
        synthetic["tool"]["bundle"]["relative_path"] = BUNDLE_RELATIVE
        synthetic["wordlist"]["source_manifest"] = "../../../outside/sources.json"
        expect_error(
            "wordlist manifest escape rejected",
            "escapes its root",
            helper.read_wordlist_source,
            repo,
            synthetic,
        )
        synthetic["wordlist"]["source_manifest"] = "../input/sources.json"
        synthetic["current_policy"]["manifest"] = "../../outside/toolchain.json"
        expect_error(
            "policy manifest escape rejected",
            "must not escape its root",
            helper.check_current_policy,
            repo,
            synthetic,
        )

        # The wordlist reference must not copy existing source identity.
        repo, tools, synthetic, _, _ = environment(base, "duplicate")
        synthetic["wordlist"]["sha256"] = digest(WORD_BYTES)
        expect_error(
            "wordlist identity duplication rejected",
            "must not duplicate existing source identity",
            helper.verify_bundle,
            tools,
            synthetic,
        )

        # Structural manifest errors in the repository copy.
        repo, tools, synthetic, _, _ = environment(base, "structure")
        manifest = repo / "test-vectors/ian-coleman/sources.json"
        write(manifest, json.dumps({**synthetic, "schema": "oms-other-v1"}))
        expect_error(
            "foreign schema rejected",
            "unsupported Ian Coleman source manifest schema",
            helper.read_sources,
            repo,
        )
        write(manifest, b"[]")
        expect_error(
            "non-object manifest rejected",
            "must be a JSON object",
            helper.read_sources,
            repo,
        )

        # Historical sources stay usable without the current policy, and the
        # policy gate itself refuses missing or diverging versions.
        repo, tools, synthetic, _, wordlist = environment(base, "separation")
        (repo / "ci/toolchain.json").unlink()
        words = helper.read_wordlist_source(repo, synthetic)
        helper.verify_bundle(tools, synthetic)
        helper.verify_wordlist(wordlist, words)
        print("PASS historical source functions ignore the current policy gate")
        expect_error(
            "policy gate requires its manifest",
            "current policy manifest is not a regular file",
            helper.check_current_policy,
            repo,
            synthetic,
        )
        repo, tools, synthetic, _, _ = environment(base, "policy-mismatch", policy_version="0.5.7")
        expect_error(
            "diverging current policy rejected",
            "current Coleman policy mismatch",
            helper.check_current_policy,
            repo,
            synthetic,
        )

    print("All external fixture source regressions passed.")


if __name__ == "__main__":
    main()
