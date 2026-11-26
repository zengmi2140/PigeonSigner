#!/bin/sh
# Source-text guardrails from docs/05 section 4. Each rule prints offending lines and fails.
set -eu
cd "$(dirname "$0")/.."

failed=0
fail() {
    printf 'FAIL: %s\n' "$1" >&2
    failed=1
}
# Prints matches and returns success when the pattern is found.
found() {
    rg -n --no-heading "$@"
}

# 1. Every crate except oms-ffi forbids unsafe code; oms-ffi has no handwritten unsafe.
for root in crates/*/src/lib.rs crates/*/src/main.rs; do
    [ -f "$root" ] || continue
    case "$root" in crates/oms-ffi/*) continue ;; esac
    grep -q '^#!\[forbid(unsafe_code)\]' "$root" || fail "$root lacks #![forbid(unsafe_code)]"
done
if found '\bunsafe\b' crates/oms-ffi/src; then
    fail "handwritten unsafe in oms-ffi"
fi

# 2. Libraries do not print or log; only oms-cli may touch the platform.
lib_dirs=$(ls -d crates/*/src | grep -v '^crates/oms-cli/')
# shellcheck disable=SC2086
if found '\b(e?println!|e?print!|dbg!)|\blog::' $lib_dirs; then
    fail "printing or logging in a library crate"
fi
# shellcheck disable=SC2086
if found 'std::(net|fs|process|env)\b|std::\{[^}]*\b(net|fs|process|env)\b' $lib_dirs; then
    fail "std::net / std::fs / std::process / std::env outside oms-cli"
fi

# 3. Randomness: seed entropy has one entry point; ECDSA nonces use RFC 6979.
rand_dirs=$(ls -d crates/*/src crates/*/tests 2>/dev/null | grep -v '^crates/oms-signer-satochip/' || true)
# shellcheck disable=SC2086
if found '\brand::|thread_rng|rand::random|\bOsRng\b|\brand_core\b' $rand_dirs; then
    fail "unapproved random number source outside oms-signer-satochip"
fi
# shellcheck disable=SC2086
if found '\bgetrandom\b' --glob '!crates/oms-card-provisioning/src/entropy.rs' --glob '!crates/oms-signer-keycard/src/random.rs' $rand_dirs; then
    fail "getrandom outside oms-signer-satochip, the provisioning entropy entry point and the keycard random source"
fi

# The public factory transfers ownership; only these modules define the raw secret.
entropy_guard_dirs=$(ls -d crates/*/src crates/*/tests 2>/dev/null || true)
# shellcheck disable=SC2086
if found 'PigeonSigner/bip39-entropy/phone\+card/v1' --glob '!crates/oms-card-provisioning/src/entropy.rs' --glob '!crates/oms-card-provisioning/src/secret.rs' $entropy_guard_dirs; then
    fail "card entropy domain label outside provisioning entropy or secret"
fi
# shellcheck disable=SC2086
if found '\bExternalEntropy\s*(\(|\{)' --glob '!crates/oms-card-provisioning/src/entropy.rs' --glob '!crates/oms-card-provisioning/src/secret.rs' $entropy_guard_dirs; then
    fail "direct ExternalEntropy construction outside provisioning entropy or secret"
fi
# shellcheck disable=SC2086
if found '\bExternalEntropy\s*::\s*new\b' --glob '!crates/oms-ffi/**' --glob '!crates/oms-card-provisioning/src/entropy.rs' --glob '!crates/oms-card-provisioning/src/secret.rs' --glob '!crates/oms-card-provisioning/src/generation_tests.rs' $entropy_guard_dirs; then
    fail "ExternalEntropy factory outside ffi or provisioning entropy tests"
fi

# Card initialization seed bytes may pass only to the Rust FFI assembly layer.
seed_transfer_dirs=$(ls -d crates/*/src | grep -v '^crates/oms-ffi/')
# shellcheck disable=SC2086
if found '\binto_card_initialization_seed\b' --glob '!crates/oms-card-provisioning/src/generation.rs' $seed_transfer_dirs; then
    fail "card initialization seed transfer outside oms-ffi"
fi

# 4. Secret types live in `secret` modules: no Clone, no derived Debug, no to_string.
secret_files=$(find crates -path '*/src/*' \( -name 'secret.rs' -o -path '*/src/secret/*' \) -name '*.rs' | sort)
for file in $secret_files; do
    if found -U '#\[derive\([^)]*\b(Clone|Copy|Debug)\b' "$file"; then
        fail "$file derives Clone/Copy/Debug on a secret type"
    fi
    if found -U 'impl[^{]*\b(?:Clone|Display)\b\s*for|\.to_string\(\)' "$file"; then
        fail "$file implements Clone/Display or calls to_string on secrets"
    fi
    grep -q '"<redacted>"' "$file" || fail "$file has no redacted Debug output"
done

# 5. Test mnemonic and fault injection stay in oms-signer-seed-testing (oms-cli may use them).
nontest_dirs=$(ls -d crates/*/src | grep -v -e '^crates/oms-signer-seed-testing/' -e '^crates/oms-cli/')
# shellcheck disable=SC2086
if found -i '\babandon\b' $nontest_dirs; then
    fail "test mnemonic outside oms-signer-seed-testing"
fi
# shellcheck disable=SC2086
if found '\bFault[A-Za-z]*\b|\bfail_at\b' $nontest_dirs; then
    fail "fault injection outside oms-signer-seed-testing"
fi

# 6. Android PIN/PUK management screens and flows never hold secrets in String fields or parameters.
if [ -d app-android/src/main/java ]; then
    pin_manage_kotlin=""
    for candidate in \
        app-android/src/main/java/org/oms/signer/session/CardPinManageFlow.kt \
        app-android/src/main/java/org/oms/signer/ui/CardPinManageScreens.kt
    do
        [ -f "$candidate" ] && pin_manage_kotlin="$pin_manage_kotlin $candidate"
    done
    if [ -n "$pin_manage_kotlin" ]; then
        # shellcheck disable=SC2086
        if found -i '\b(?:val|var)\s+[a-z0-9_]*(?:pin|puk)[a-z0-9_]*\s*:\s*String\b|\b[a-z0-9_]*(?:oldPin|newPin|confirmPin|candidatePin|puk)[a-z0-9_]*\s*:\s*String\b' $pin_manage_kotlin; then
            fail "secret PIN/PUK String storage or parameter in CardPinManage Kotlin files"
        fi
    fi
fi

# 7. Route A pure hardware-card invariant: no software Signer or SeedQR in product code.
if found 'impl\s+Signer\s+for|\bSeedSigner\b' crates/oms-card-provisioning/src; then
    fail "software Signer or SeedSigner in oms-card-provisioning"
fi
if found '\bSeedEntry\b|\bSeedSigner\b|SessionBackend::Seed' crates/oms-ffi/src; then
    fail "removed seed-signing FFI surface in oms-ffi"
fi
if [ -d app-android/src/main/java ]; then
    if found '\bSeedEntry\b|SeedQR|CompactSeedQR|\brxing\b|临时种子|输入助记词临时使用|临时使用，助记词或贴卡' app-android/src/main/java; then
        fail "removed temporary-seed or SeedQR symbol/copy in product Kotlin"
    fi
fi

[ "$failed" -eq 0 ] || exit 1
echo "source rules passed"
