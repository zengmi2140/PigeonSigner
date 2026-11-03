#!/bin/sh
# Fetch the pinned Satochip 0.16 upstream sources into an ignored local cache and
# verify every file digest listed in test-vectors/satochip/v0.16/sources.json.
# The cache is rebuildable and is never copied into this repository (AGPL/LGPL);
# this script is not part of check-all, product code or the release graph.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
dir=${OMS_UPSTREAM_SRC_DIR:-$root/build/upstream-src}
index=$root/test-vectors/satochip/v0.16/sources.json

command -v git >/dev/null && command -v python3 >/dev/null && command -v shasum >/dev/null || {
    echo "FAIL: git, python3 and shasum are required" >&2
    exit 1
}
mkdir -p "$dir"

checkout() { # url dir commit
    [ -d "$2/.git" ] || git clone --quiet "$1" "$2"
    git -C "$2" cat-file -e "$3^{commit}" 2>/dev/null || git -C "$2" fetch --quiet origin
    git -C "$2" checkout --quiet --detach "$3"
    [ "$(git -C "$2" rev-parse HEAD)" = "$3" ] || { echo "FAIL: $2 is not at $3" >&2; exit 1; }
    [ -z "$(git -C "$2" status --porcelain)" ] || { echo "FAIL: $2 has local changes" >&2; exit 1; }
}

python3 - "$index" <<'PY' > "$dir/.sources.tsv"
import json, sys
for source in json.load(open(sys.argv[1]))["sources"]:
    print("R", source["repository"], source["cache_subdir"], source["commit"])
    for item in source["files"]:
        print("F", source["cache_subdir"], item["path"], item["sha256"])
PY

failed=0
while read -r kind a b c; do
    if [ "$kind" = R ]; then
        checkout "$a" "$dir/$b" "$c"
        echo "OK $b at $c"
    else
        actual=$(shasum -a 256 "$dir/$a/$b" 2>/dev/null | cut -d' ' -f1)
        if [ "$actual" = "$c" ]; then
            echo "OK $a/$b"
        else
            echo "FAIL: SHA-256 mismatch for $a/$b: ${actual:-missing}" >&2
            failed=1
        fi
    fi
done < "$dir/.sources.tsv"
rm -f "$dir/.sources.tsv"
[ "$failed" = 0 ] || exit 1
echo "Satochip 0.16 upstream sources verified in $dir"
