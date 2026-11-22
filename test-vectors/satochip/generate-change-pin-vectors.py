#!/usr/bin/env python3
"""Generate source-backed Satochip CHANGE_PIN (0x44) protocol vectors for 0.12 and 0.16."""
import ast
import hashlib
import json
import os
import subprocess
import sys
from pathlib import Path
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
UPSTREAM = Path(os.environ.get("OMS_UPSTREAM_SRC_DIR", ROOT / "build/upstream-src"))
SOURCES_012 = json.loads((HERE / "sources.json").read_text())
SOURCES_016 = json.loads((HERE / "v0.16/sources.json").read_text())


def sha256_of(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def verify_012(card_edge_path: Path, connector_dir: Path):
    expected_edge = next(
        f["sha256"]
        for s in SOURCES_012["sources"]
        if s["project"] == "SatochipApplet"
        for f in s["files"]
        if f["path"] == "src/org/satochip/applet/CardEdge.java"
    )
    if sha256_of(card_edge_path) != expected_edge:
        sys.exit(f"{card_edge_path} does not match test-vectors/satochip/sources.json")
    for s in SOURCES_012["sources"]:
        if s["project"] != "pysatochip":
            continue
        for f in s["files"]:
            rel = Path(f["path"]).name
            p = connector_dir / rel
            if not p.exists() or sha256_of(p) != f["sha256"]:
                sys.exit(f"{p} does not match test-vectors/satochip/sources.json")
    return card_edge_path.read_text(), (connector_dir / "CardConnector.py").read_bytes(), (connector_dir / "JCconstants.py").read_text()


def verify_016():
    paths = {}
    for source in SOURCES_016["sources"]:
        base = UPSTREAM / source["cache_subdir"]
        head = subprocess.check_output(["git", "-C", str(base), "rev-parse", "HEAD"], text=True).strip()
        if head != source["commit"]:
            sys.exit(f"{base} is not at {source['commit']}")
        for item in source["files"]:
            path = base / item["path"]
            if sha256_of(path) != item["sha256"]:
                sys.exit(f"{path} does not match v0.16/sources.json")
            paths[(source["project"], item["path"])] = path
    return paths


def capture_pysatochip_change_pin(connector_bytes: bytes, old_pin: bytes, new_pin: bytes) -> str:
    tree = ast.parse(connector_bytes)
    cls = next(n for n in tree.body if isinstance(n, ast.ClassDef) and n.name == "CardConnector")
    method = next(n for n in cls.body if isinstance(n, ast.FunctionDef) and n.name == "card_change_PIN")
    sent = []
    scope = {
        "JCconstants": SimpleNamespace(CardEdge_CLA=0xB0, INS_CHANGE_PIN=0x44),
        "logger": SimpleNamespace(debug=lambda *_: None),
    }
    exec(compile(ast.fix_missing_locations(ast.Module(body=[method], type_ignores=[])), "<pinned CardConnector.py>", "exec"), scope)
    fake = SimpleNamespace(
        card_transmit=lambda apdu: (sent.append(bytes(apdu).hex()) or ([], 0x90, 0x00)),
        set_pin=lambda *_: None,
    )
    scope["card_change_PIN"](fake, 0x00, list(old_pin), list(new_pin))
    assert len(sent) == 1
    return sent[0]


def main():
    default_card_edge = Path("/tmp/pigeon-satochip-sim/src/SatochipApplet/src/org/satochip/applet/CardEdge.java")
    default_012_dir = UPSTREAM / "pysatochip-05829eb/pysatochip"
    card_edge_path = Path(sys.argv[1]) if len(sys.argv) >= 2 else default_card_edge
    dir_012 = Path(sys.argv[2]) if len(sys.argv) >= 3 else default_012_dir

    edge_text, conn_012, jc_012 = verify_012(card_edge_path, dir_012)
    paths_016 = verify_016()
    sato_016 = paths_016[("SatochipApplet", "src/main/java/org/satochip/applet/Satochip.java")].read_text()
    conn_016 = paths_016[("pysatochip", "pysatochip/CardConnector.py")].read_bytes()
    jc_016 = paths_016[("pysatochip", "pysatochip/JCconstants.py")].read_text()

    assert "INS_CHANGE_PIN =  0x44;" in jc_012
    assert "INS_CHANGE_PIN =  0x44;" in jc_016
    assert "INS_CHANGE_PIN = (byte) 0x44;" in sato_016
    assert "ins: 0x44" in edge_text and "private short ChangePIN(APDU apdu, byte[] buffer)" in edge_text
    assert "private short ChangePIN(APDU apdu, byte[] buffer)" in sato_016
    assert "return (short)0;" in edge_text.split("private short ChangePIN", 1)[1].split("private short UnblockPIN", 1)[0]
    assert "return (short)0;" in sato_016.split("private short ChangePIN", 1)[1].split("private short UnblockPIN", 1)[0]

    samples = [
        ("four_digit_pin", b"1234", b"5678"),
        ("six_digit_pin", b"123456", b"654321"),
        ("sixteen_digit_pin", b"0123456789012345", b"5432109876543210"),
    ]
    valid_cases = []
    for case_id, old_pin, new_pin in samples:
        apdu_012 = capture_pysatochip_change_pin(conn_012, old_pin, new_pin)
        apdu_016 = capture_pysatochip_change_pin(conn_016, old_pin, new_pin)
        assert apdu_012 == apdu_016
        raw = bytes.fromhex(apdu_012)
        assert raw[:4] == bytes([0xB0, 0x44, 0x00, 0x00])
        assert raw[4] == 1 + len(old_pin) + 1 + len(new_pin)
        assert raw[5:] == bytes([len(old_pin)]) + old_pin + bytes([len(new_pin)]) + new_pin
        valid_cases.append(
            {
                "id": case_id,
                "old_pin_ascii": old_pin.decode("ascii"),
                "new_pin_ascii": new_pin.decode("ascii"),
                "inner_apdu": apdu_012,
                "payload": raw[5:].hex(),
                "expected_response_data": "",
            }
        )

    encoded = {
        "schema": "oms-satochip-change-pin-vectors-v1",
        "sources": {
            "v0_12": "SatochipApplet c3baeb6b + pysatochip v0.12.6 05829eb",
            "v0_16": "SatochipApplet v0.16-0.1 048d789 + pysatochip v0.18.5 49d1100",
        },
        "command": {
            "cla": "b0",
            "ins": "44",
            "p1": "00",
            "p2": "00",
            "layout": "[old_len(1) || old_pin || new_len(1) || new_pin]",
            "pin_min_length": 4,
            "pin_max_length": 16,
            "encrypted_response": False,
            "success_response_data": "",
        },
        "valid_cases": valid_cases,
        "invalid_pin_lengths": [3, 17],
        "status_words": {
            "ok": "9000",
            "wrong_pin_masked_prefix": "63c0",
            "wrong_pin_legacy": "9c02",
            "setup_not_done": "9c04",
            "pin_blocked": "9c0c",
            "invalid_parameter": "9c0f",
            "incorrect_p1": "9c10",
        },
    }
    out = HERE / "change-pin-vectors.json"
    out.write_text(json.dumps(encoded, indent=2) + "\n")
    print(f"wrote {out}")


if __name__ == "__main__":
    main()
