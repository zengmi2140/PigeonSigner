#!/bin/sh
# Single entry point for every machine guardrail in docs/05 section 4.
set -eu
cd "$(dirname "$0")/.."

step() { printf '\n== %s\n' "$1"; }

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
step "regtest end-to-end"
sh ci/regtest-e2e.sh
step "Android JVM, lint, builds, bindings and release package"
sh ci/check-android.sh

printf '\nAll guardrails passed.\n'
