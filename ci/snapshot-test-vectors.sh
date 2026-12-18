#!/bin/sh
# Prints a content fingerprint of every tracked or unignored file under test-vectors/.
# check-all.sh compares a snapshot taken before and after the checks so that no
# check silently rewrites committed reference data.
set -eu
cd "$(dirname "$0")/.."

git ls-files -co --exclude-standard -- test-vectors | LC_ALL=C sort -u |
while IFS= read -r path; do
    if [ -f "$path" ]; then
        printf '%s  %s\n' "$(git hash-object -- "$path")" "$path"
    else
        printf 'missing  %s\n' "$path"
    fi
done
