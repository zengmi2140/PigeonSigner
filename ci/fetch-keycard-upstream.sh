#!/bin/sh
# Fetch the pinned Keycard 4.0 / 4.0.1 upstream sources into an ignored local cache
# and verify every commit, file digest, version claim and CA anchor listed in
# test-vectors/keycard/sources.json.
# The cache is rebuildable and is never copied into this repository (Apache-2.0 /
# MPL-2.0); this script is not part of check-all, product code or the release graph.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
dir=${OMS_UPSTREAM_SRC_DIR:-$root/build/upstream-src}/keycard
index=$root/test-vectors/keycard/sources.json

command -v git >/dev/null && command -v python3 >/dev/null && command -v cargo >/dev/null || {
    echo "FAIL: git, python3 and cargo are required" >&2
    exit 1
}
mkdir -p "$dir"

python3 - "$index" <<'PY' > "$dir/.sources.tsv"
import json, sys
for source in json.load(open(sys.argv[1]))["sources"]:
    print("R", source["repository"], source["cache_subdir"], source["commit"])
PY

while read -r kind url subdir commit; do
    [ "$kind" = R ] || continue
    target="$dir/$subdir"
    [ -d "$target/.git" ] || git clone --quiet "$url" "$target"
    git -C "$target" cat-file -e "$commit^{commit}" 2>/dev/null || git -C "$target" fetch --quiet origin
    git -C "$target" checkout --quiet --detach "$commit"
    echo "checked out $subdir at $commit"
done < "$dir/.sources.tsv"
rm -f "$dir/.sources.tsv"

python3 "$root/ci/keycard_fixture_sources.py" --repo-root "$root" --cache-dir "$dir"
