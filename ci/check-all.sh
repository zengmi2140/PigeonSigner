#!/bin/sh
# Single entry point for every machine guardrail in docs/05 section 4.
set -eu
cd "$(dirname "$0")/.."

step() { printf '\n== %s\n' "$1"; }

vectors_before=$(mktemp)
vectors_after=$(mktemp)
trap 'rm -f "$vectors_before" "$vectors_after"' EXIT
sh ci/snapshot-test-vectors.sh >"$vectors_before"

step "cargo fmt"
cargo fmt --all --check
step "cargo clippy"
cargo clippy --workspace --all-targets --locked -- -D warnings
step "cargo test"
cargo test --workspace --locked
step "keycard BIP86 acceptance build"
cargo test -p oms-ffi --features keycard-bip86-acceptance --locked
step "cargo deny"
cargo deny check
step "dependency whitelist and direction"
python3 ci/check-deps.py
step "source rules"
sh ci/check-source.sh
python3 ci/test-source-guards.py
python3 ci/test-external-fixture-sources.py
python3 ci/test-keycard-fixture-sources.py
python3 ci/test-keycard-regtest.py
step "Android localization"
python3 ci/check-localization.py
python3 ci/test-localization.py
python3 ci/test-android-test-language.py
step "documentation consistency"
python3 ci/test-docs.py
python3 ci/check-docs.py
step "regtest end-to-end"
sh ci/regtest-e2e.sh
step "Android JVM, lint, builds, bindings and release package"
sh ci/check-android.sh
step "test-vectors unchanged"
sh ci/snapshot-test-vectors.sh >"$vectors_after"
if ! diff -u "$vectors_before" "$vectors_after"; then
    printf 'FAIL: checks changed test-vectors/; write tool output to build/ instead.\n' >&2
    exit 1
fi

printf '\nAll guardrails passed.\n'
