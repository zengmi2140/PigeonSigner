#!/bin/sh
# Opt-in desktop simulator for the Satochip 0.16 / 0.1 profile: reuses the pinned
# jCardSim build from build.sh and compiles the pinned SatochipApplet 048d789 from the
# verified upstream cache (ci/fetch-satochip-upstream.sh). Nothing here enters product
# code, check-all, or the release dependency graph; simulator results never replace
# real-card evidence. Optional argument "check" runs the minimal P1 verification.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
sim=${OMS_SATOCHIP_SIM_DIR:-/tmp/pigeon-satochip-sim}
upstream=${OMS_UPSTREAM_SRC_DIR:-$root/build/upstream-src}
source_index=$root/test-vectors/satochip/v0.16/sources.json

# Verifies the commit and every pinned digest before anything is compiled.
OMS_UPSTREAM_SRC_DIR=$upstream sh "$root/ci/fetch-satochip-upstream.sh" >/dev/null
sh "$here/build.sh" >/dev/null

applet_subdir=$(python3 - "$source_index" <<'PY'
import json
import sys

sources = [s for s in json.load(open(sys.argv[1]))["sources"] if s["project"] == "SatochipApplet"]
if len(sources) != 1 or not sources[0].get("cache_subdir"):
    raise SystemExit("expected one SatochipApplet cache_subdir")
print(sources[0]["cache_subdir"])
PY
)
applet_path=$(python3 - "$source_index" <<'PY'
import json
import sys

sources = [s for s in json.load(open(sys.argv[1]))["sources"] if s["project"] == "SatochipApplet"]
paths = [item["path"] for source in sources for item in source["files"]
         if item["path"].endswith("/Satochip.java")]
if len(sources) != 1 or len(paths) != 1:
    raise SystemExit("expected one Satochip.java source path")
print(paths[0])
PY
)
applet_src=$upstream/$applet_subdir/$(dirname "$applet_path")

out="$sim/classes"
deps=$(ls "$sim"/jars/*.jar | tr '\n' ':')
rm -rf "$out/applet-v016" "$out/check-v016" && mkdir -p "$out/applet-v016" "$out/check-v016"
# The NDEF applet is a separate instance that the project never selects; it is not installed.
javac -nowarn -encoding UTF-8 -source 11 -target 11 -cp "$out/jcardsim" -d "$out/applet-v016" \
    "$applet_src/Satochip.java" "$applet_src/SecureChannel.java" "$applet_src/Secp256k1.java" \
    "$applet_src/Biginteger.java" "$applet_src/HmacSha160.java" "$applet_src/HmacSha512.java" \
    "$applet_src/SharedMemory.java" >"$sim/build-v016.log" 2>&1
javac -nowarn -encoding UTF-8 -cp "$out/jcardsim:$deps" -d "$out/check-v016" \
    "$here/SatochipSimBridge.java" "$here/SatochipSimRsaCipher.java" "$here/SatochipSimCheckV016.java" >>"$sim/build-v016.log" 2>&1
printf '%s\n' "$out/check-v016:$out/applet-v016:$out/jcardsim:$deps" > "$sim/classpath-v016.txt"
echo "Satochip 0.16 simulator ready: OMS_SATOCHIP_SIM_CLASSPATH=\$(cat $sim/classpath-v016.txt)"
echo "Bridge: java -cp \"\$OMS_SATOCHIP_SIM_CLASSPATH\" SatochipSimBridge org.satochip.applet.Satochip 5361746F4368697000"
if [ "${1:-}" = check ]; then
    java -version 2>&1 | head -1
    setup=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["setup"]["plain_apdu_from_pysatochip_test_only"])' \
        "$root/test-vectors/satochip/v0.16/init-vectors.json")
    java -cp "$(cat "$sim/classpath-v016.txt")" SatochipSimCheckV016 "$setup"
fi
