#!/usr/bin/env python3
"""Regenerate public identity-write vectors using the pinned Keycard sources."""
import argparse
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "ci"))
import keycard_fixture_sources as fixed_sources


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("output", nargs="?", type=Path, default=Path(__file__).with_name("init-vectors.json"))
    parser.add_argument("--cache-dir", type=Path, default=ROOT / fixed_sources.DEFAULT_CACHE)
    args = parser.parse_args()
    fixed_sources.verify_all(args.cache_dir, repo_root=ROOT)
    for version in ("4.0", "4.0.1"):
        root = args.cache_dir / f"status-keycard-{version}/src/main/java/im/status/keycard"
        main = (root / "KeycardApplet.java").read_text()
        ident = (root / "IdentApplet.java").read_text()
        assert "static final short CERT_LEN = 98;" in (root / "SharedMemory.java").read_text()
        assert "final static short KEY_SECRET_SIZE = 32;" in (root / "Crypto.java").read_text()
        process = main.split("public void process(APDU apdu)", 1)[1].split("apdu.setIncomingAndReceive();", 1)[0]
        assert process.index("SharedMemory.idCert[0] != IdentApplet.CERT_VALID") < process.index("selectingApplet()")
        assert "ISO7816.SW_CONDITIONS_NOT_SATISFIED" in process
        select = ident.split("private void processSelect(APDU apdu)", 1)[1].split("private void", 1)[0]
        assert "if (SharedMemory.idCert[0] == CERT_VALID)" in select and select.count("setOutgoingAndSend") == 1
        store = ident.split("private void processStoreData(APDU apdu)", 1)[1]
        assert "if (SharedMemory.idCert[0] == CERT_VALID)" in store
        assert "SharedMemory.CERT_LEN + Crypto.KEY_SECRET_SIZE" in store
    result = subprocess.run(
        ["go", "run", "-mod=readonly", str(Path(__file__).with_suffix(".go"))],
        cwd=args.cache_dir / "keycard-go-v4.0.2", check=True, stdout=subprocess.PIPE,
    )
    args.output.write_bytes(result.stdout)
    print(f"wrote {args.output}")


if __name__ == "__main__":
    main()
