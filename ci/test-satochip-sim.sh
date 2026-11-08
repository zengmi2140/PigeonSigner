#!/bin/sh
# Opt-in complete dual-profile P8 simulator run. Never accesses a physical card.
# OMS_REFERENCE_PYTHON must provide ecdsa; each profile selects its pinned
# pysatochip source through its own sources.json (0.12 via PYTHONPATH, 0.16 via cache).
set -eu
cd "$(dirname "$0")/.."
if [ "${OMS_P8_PHYSICAL_CARD+x}" = x ]; then
    echo "FAIL: unset OMS_P8_PHYSICAL_CARD before simulator tests" >&2
    exit 1
fi
python=${OMS_REFERENCE_PYTHON:-python3}
"$python" -c 'import ecdsa'
"$python" ci/satochip-reference.py --profile 0.12 --check-runtime
"$python" ci/satochip-reference.py --profile 0.16 --check-runtime
sh ci/satochip-sim/build-v016.sh check
sim=${OMS_SATOCHIP_SIM_DIR:-/tmp/pigeon-satochip-sim}
OMS_SATOCHIP_SIM_CLASSPATH="$(cat "$sim/classpath.txt")" \
    cargo test --locked -p oms-cli --bin oms-cli simulator_ -- --ignored --skip simulator_v016_ --nocapture
OMS_SATOCHIP_SIM_CLASSPATH="$(cat "$sim/classpath-v016.txt")" \
    cargo test --locked -p oms-cli --bin oms-cli simulator_v016_ -- --ignored --nocapture
echo "P8 dual-profile simulator checks passed (not a physical-card result)."
