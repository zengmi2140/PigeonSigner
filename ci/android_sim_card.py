"""Run the disposable host applet used by Android device tests."""

from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import uuid

from android_device_config import ROOT


@contextmanager
def simulator_classpath():
    simulator = Path(os.environ.get("OMS_SATOCHIP_SIM_DIR", "/tmp/pigeon-satochip-sim"))
    classpath = (simulator / "classpath-v016.txt").read_text().strip()
    sources = ROOT / "ci/satochip-sim"
    with tempfile.TemporaryDirectory() as classes:
        subprocess.run(["javac", "-cp", classpath, "-d", classes, sources / "AndroidExportCard.java",
                        sources / "SatochipSimCheckV016.java"], check=True)
        yield classes + os.pathsep + classpath


@contextmanager
def disposable_card(adb, classpath, mnemonic, diagnostics):
    vector = json.loads((ROOT / "test-vectors/satochip/v0.16/init-vectors.json").read_text())
    setup = vector["setup"]["plain_apdu_from_pysatochip_test_only"]
    seed = hashlib.pbkdf2_hmac("sha512", mnemonic.encode(), b"mnemonic", 2048)
    endpoint = "oms-test-card-" + uuid.uuid4().hex
    with subprocess.Popen(["java", "-cp", classpath, "AndroidExportCard"], stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE, stderr=diagnostics, text=True) as card:
        try:
            card.stdin.write(setup + "\n" + seed.hex() + "\n")
            card.stdin.close()
            identity = re.fullmatch(r"IDENTITY (0[23][0-9a-f]{64})\n", card.stdout.readline())
            port = re.fullmatch(r"PORT (\d+)\n", card.stdout.readline())
            if not identity or not port:
                raise RuntimeError("Simulator failed to provide a card identity and port")
            forward = "localabstract:" + endpoint
            subprocess.run(adb + ["reverse", "--no-rebind", forward, "tcp:" + port[1]], check=True)
            try:
                yield endpoint, identity[1], card
            finally:
                subprocess.run(adb + ["reverse", "--remove", forward], check=True)
        finally:
            if card.poll() is None:
                card.kill()
