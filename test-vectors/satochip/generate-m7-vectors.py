#!/usr/bin/env python3
"""Emit source-backed M7 protocol cases, using previously approved signed fixtures."""

import ast
import hashlib
import json
import subprocess
import sys
import tempfile
from pathlib import Path
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
SOURCES = json.loads((HERE / "sources.json").read_text())
SPKI_PREFIX = bytes.fromhex("3036301006072a8648ce3d020106052b8104000a032200")


def source_sha256(project, path):
    matches = [
        item["sha256"]
        for source in SOURCES["sources"]
        if source["project"] == project
        for item in source["files"]
        if item["path"] == path
    ]
    if len(matches) != 1:
        sys.exit(f"missing unique source digest for {project}:{path}")
    return matches[0]


card_edge_sha256 = source_sha256("SatochipApplet", "src/org/satochip/applet/CardEdge.java")
card_connector_sha256 = source_sha256("pysatochip", "pysatochip/CardConnector.py")
card_parser_sha256 = source_sha256("pysatochip", "pysatochip/CardDataParser.py")
if len(sys.argv) not in (3, 4):
    sys.exit("usage: generate-m7-vectors.py <pinned CardEdge.java> <pinned CardConnector.py> [output.json]")
if hashlib.sha256(Path(sys.argv[1]).read_bytes()).hexdigest() != card_edge_sha256:
    sys.exit("CardEdge.java does not match sources.json")
connector_path = Path(sys.argv[2])
connector = connector_path.read_bytes()
if hashlib.sha256(connector).hexdigest() != card_connector_sha256:
    sys.exit("CardConnector.py does not match sources.json")
parser_path = connector_path.parent / "CardDataParser.py"
if not parser_path.exists() or hashlib.sha256(parser_path.read_bytes()).hexdigest() != card_parser_sha256:
    sys.exit("CardDataParser.py next to CardConnector.py does not match sources.json")

# Run the pinned upstream encoder against a fake channel. No card is contacted.
tree = ast.parse(connector)
cls = next(n for n in tree.body if isinstance(n, ast.ClassDef) and n.name == "CardConnector")
methods = [n for n in cls.body if isinstance(n, ast.FunctionDef) and n.name in ("card_setup", "card_bip32_import_seed", "card_challenge_response_pki")]
assert len(methods) == 3
host_challenge = bytes([0] * 31 + [1])
scope = {
    "JCconstants": SimpleNamespace(
        CardEdge_CLA=0xb0,
        INS_SETUP=0x2a,
        INS_BIP32_IMPORT_SEED=0x6c,
        INS_CHALLENGE_RESPONSE_PKI=0x9a,
    ),
    "logger": SimpleNamespace(debug=lambda *_: None),
    "urandom": lambda n: host_challenge if n == 32 else bytes(n),
}
exec(compile(ast.fix_missing_locations(ast.Module(body=methods, type_ignores=[])), "<pinned CardConnector.py>", "exec"), scope)
sent = []
fake = SimpleNamespace(
    card_transmit=lambda apdu: (sent.append(bytes(apdu).hex()) or ([], 0x90, 0)),
    set_pin=lambda *_: None,
    parser=SimpleNamespace(verify_challenge_response_pki=lambda *_: (True, "")),
)
scope["card_setup"](fake, 5, 1, b"1234", bytes(range(16)), 1, 1, bytes(range(16, 32)), bytes(range(32, 48)), 32, 0, 1, 1, 1)
setup_apdu = sent.pop()
# An error response avoids invoking the upstream identity parser on our fake channel.
fake.card_transmit = lambda apdu: (sent.append(bytes(apdu).hex()) or ([], 0x9c, 0x06))
scope["card_bip32_import_seed"](fake, bytes(range(64)))
import_apdu = sent.pop()
scope["card_challenge_response_pki"](fake, b"\x02" * 33)
challenge_apdu = sent.pop()

def sign_challenge_response(scalar_int, card_random, challenge):
    msg = b"Challenge:" + card_random + challenge
    digest = hashlib.sha256(msg).digest()
    with tempfile.TemporaryDirectory(prefix="pigeon-m7-pki-") as td:
        tmp = Path(td)
        key_der = bytes.fromhex("302e0201010420") + scalar_int.to_bytes(32, "big") + bytes.fromhex("a00706052b8104000a")
        key_path = tmp / "key.der"
        key_path.write_bytes(key_der)
        pub_compressed = subprocess.run(
            ["openssl", "ec", "-inform", "DER", "-in", str(key_path), "-pubout", "-outform", "DER", "-conv_form", "compressed"],
            check=True, capture_output=True,
        ).stdout[-33:]
        pub_path = tmp / "pub.der"
        pub_path.write_bytes(SPKI_PREFIX + pub_compressed)
        digest_path = tmp / "digest"
        digest_path.write_bytes(digest)
        sig = subprocess.run(
            ["openssl", "pkeyutl", "-sign", "-keyform", "DER", "-inkey", str(key_path), "-in", str(digest_path), "-pkeyopt", "digest:sha256", "-pkeyopt", "nonce-type:1"],
            check=True, capture_output=True,
        ).stdout
        sig_path = tmp / "sig"
        sig_path.write_bytes(sig)
        subprocess.run(
            ["openssl", "pkeyutl", "-verify", "-pubin", "-keyform", "DER", "-inkey", str(pub_path), "-in", str(digest_path), "-sigfile", str(sig_path), "-pkeyopt", "digest:sha256"],
            check=True, capture_output=True,
        )
        return sig, pub_compressed

card_random_32 = bytes(range(0x10, 0x30))
sig_valid, pub_1 = sign_challenge_response(1, card_random_32, host_challenge)
sig_wrong_key, _ = sign_challenge_response(2, card_random_32, host_challenge)
sig_wrong_challenge, _ = sign_challenge_response(1, card_random_32, bytes(32))
pki_challenge_response_plaintext = card_random_32 + len(sig_valid).to_bytes(2, "big") + sig_valid
pki_wrong_key_plaintext = card_random_32 + len(sig_wrong_key).to_bytes(2, "big") + sig_wrong_key
pki_wrong_challenge_plaintext = card_random_32 + len(sig_wrong_challenge).to_bytes(2, "big") + sig_wrong_challenge

signer = json.loads((HERE / "signer-vectors.json").read_text())
other = json.loads((HERE / "first-use-vectors.json").read_text())["mismatched_identity"]
identity = signer["identity"]
uncompressed = "04" + identity["authentikey_public_key_compressed"][2:] + "483ada7726a3c4655da4fbfc0e1108a8fd17b448a68554199c47d08ffb10d4b8"
# The parser first requires 44 bytes, then rejects this declared length before
# inspecting a signature. Keep the 31-byte coordinate and trailer zero-filled.
wrong_length_authentikey = "001f" + "00" * (31 + 11)

output = {
    "schema": "oms-satochip-m7-init-v1",
    "source_index": "sources.json",
    "source_sha256": card_edge_sha256,
    "scope": "Source-derived APDU facts and synthetic parser contracts; not a real-card test",
    "status_words": {"ok": "9000", "setup_not_done": "9c04", "setup_already_done": "9c07", "unauthorized": "9c06", "already_seeded": "9c17", "invalid_parameter": "9c0f", "incorrect_p1": "9c10", "incorrect_p2": "9c11", "wrong_length": "6700", "blocked": "9c0c"},
    "setup": {
        "cla": "b0", "ins": "2a", "p1": "00", "p2": "00",
        "synthetic_plain_apdu_from_pysatochip": setup_apdu,
        "synthetic_inputs": {"pin0_ascii": "1234", "puk0_hex": bytes(range(16)).hex(), "pin1_hex": bytes(range(16, 32)).hex(), "puk1_hex": bytes(range(32, 48)).hex(), "tries": [5, 1, 1, 1], "secmem_slots": 32, "rfu": "0000010101"},
        "fields": ["default_pin_len:u8", "default_pin:bytes", "pin0_tries:u8", "puk0_tries:u8", "pin0_len:u8", "pin0:bytes", "puk0_len:u8", "puk0:bytes", "pin1_tries:u8", "puk1_tries:u8", "pin1_len:u8", "pin1:bytes", "puk1_len:u8", "puk1:bytes", "secmem_size:u16be", "rfu:u16be", "rfu:3bytes", "optional_flags:u16be"],
        "pin_length": {"min": 4, "max": 16},
        "write_order": ["personalization_done=true", "validate_default_pin", "update_pin0", "update_puk0", "update_pin1", "update_puk1", "initialize_storage", "setup_done=true"],
        "cases": [
            {"id": "valid", "state": "not_setup", "default_pin": "valid", "pin_lengths": [4, 16, 16, 16], "expect_sw": "9000"},
            {"id": "already_setup", "state": "setup", "expect_sw": "9c07"},
            {"id": "pin_length_three", "state": "not_setup", "default_pin": "valid", "pin_lengths": [3, 16, 16, 16], "expect_sw": "9c0f", "side_effect": "personalization_done"},
            {"id": "pin_length_seventeen", "state": "not_setup", "default_pin": "valid", "pin_lengths": [17, 16, 16, 16], "expect_sw": "9c0f", "side_effect": "personalization_done"},
            {"id": "wrong_default_pin", "state": "not_setup", "tries_before": 5, "default_pin": "wrong", "expect_sw": "63c4", "side_effect": "personalization_done"},
            {"id": "blocked_default_pin", "state": "not_setup", "tries_before": 0, "expect_sw": "9c0c", "side_effect": "personalization_done"},
            {"id": "partial_setup", "state": "personalized_pin_changed_not_setup", "expect_client": "stop_do_not_retry_setup_or_pin"},
            {"id": "truncated_payload", "expect_client": "reject_before_send", "source_note": "The applet does not consistently bounds-check all internal fields; do not assume a specific SW."}
        ]
    },
    "get_status": {
        "cla": "b0", "ins": "3c", "p1": "00", "p2": "00", "response_fields": ["protocol_major", "protocol_minor", "applet_major", "applet_minor", "pin0_tries", "puk0_tries", "pin1_tries", "puk1_tries", "two_fa", "seeded", "setup_done", "needs_secure_channel"],
        "cases": [
            {"id": "not_setup", "response_hex": "000c00050000000000000001", "expect": "not_setup"},
            {"id": "setup_unseeded", "response_hex": "000c00050505050500000101", "expect": "setup_unseeded"},
            {"id": "setup_seeded", "response_hex": "000c00050505050500010101", "expect": "reject_seeded"},
            {"id": "truncated", "response_hex": "000c000505050505000001", "expect": "reject"},
            {"id": "wrong_version", "response_hex": "000d00050505050500000101", "expect": "reject_unsupported_profile"},
            {"id": "two_factor_enabled", "response_hex": "000c00050505050501000101", "expect": "reject_two_factor"},
            {"id": "no_secure_channel", "response_hex": "000c00050505050500000100", "expect": "reject_unprotected"},
            {"id": "bad_p1", "p1": "01", "expect_sw": "9c10"},
            {"id": "bad_p2", "p2": "01", "expect_sw": "9c11"}
        ],
        "security": "unauthenticated; status can cause refusal but cannot authenticate a card"
    },
    "import_seed": {
        "cla": "b0", "ins": "6c", "p1": "seed_length", "p2": "00", "data": "seed bytes", "response": "u16be(32) || x_coordinate || u16be(signature_length) || DER self_signature",
        "synthetic_plain_apdu_from_pysatochip": import_apdu,
        "cases": [
            {"id": "64_bytes", "state": "setup_unseeded_pin_verified", "p1": 64, "data_length": 64, "expect_sw": "9000"},
            {"id": "before_setup", "state": "not_setup", "expect_sw": "9c04"},
            {"id": "without_pin", "state": "setup_unseeded_pin_unverified", "expect_sw": "9c06"},
            {"id": "already_seeded", "state": "setup_seeded_pin_verified", "expect_sw": "9c17"},
            {"id": "bad_p2", "state": "setup_unseeded_pin_verified", "p2": "01", "expect_sw": "9c11"},
            {"id": "too_long", "state": "setup_unseeded_pin_verified", "p1": 65, "expect_sw": "6700"},
            {"id": "truncated", "state": "setup_unseeded_pin_verified", "p1": 64, "data_length": 63, "expect_sw": "6700"},
            {"id": "lost_response", "state": "seed_written_response_lost", "expect_client": "same_session_reauthorize_and_compare_readback"}
        ],
        "source_note": "Applet checks Lc >= P1 and P1 <= 64, not exact Lc nor a minimum; M7 sends exactly 64 seed bytes."
    },
    "identity": {
        "pki_ins": "98", "authentikey_ins": "ad", "requires_pin0": True,
        "pki_response_format": "uncompressed SEC1 public key: 65 bytes",
        "authentikey_response_format": "u16be(32) || x_coordinate || u16be(signature_length) || DER self_signature",
        "handshake_fixture": "crypto-vectors.json:handshake",
        "cases": [
            {"id": "matching", "pki_response_hex": uncompressed, "authentikey_response_hex": identity["authentikey_response_plaintext"], "handshake_key_hex": identity["authentikey_public_key_compressed"], "expect": "accept"},
            {"id": "different_authentikey", "pki_response_hex": uncompressed, "authentikey_response_hex": other["authentikey_response_plaintext"], "handshake_key_hex": identity["authentikey_public_key_compressed"], "expect": "reject"},
            {"id": "different_pki_key", "pki_response_hex": "04c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee51ae168fea63dc339a3c58419466ceaee f7f632653266d0e1236431a950cfe52a".replace(" ", ""), "authentikey_response_hex": identity["authentikey_response_plaintext"], "handshake_key_hex": identity["authentikey_public_key_compressed"], "expect": "reject"},
            {"id": "different_handshake_key", "pki_response_hex": uncompressed, "authentikey_response_hex": identity["authentikey_response_plaintext"], "handshake_key_hex": other["authentikey_public_key_compressed"], "expect": "reject"},
            {"id": "truncated_pki", "pki_response_hex": uncompressed[:-2], "authentikey_response_hex": identity["authentikey_response_plaintext"], "expect": "reject"},
            {"id": "invalid_pki_prefix", "pki_response_hex": "05" + uncompressed[2:], "authentikey_response_hex": identity["authentikey_response_plaintext"], "expect": "reject"},
            {"id": "truncated_authentikey", "pki_response_hex": uncompressed, "authentikey_response_hex": identity["authentikey_response_plaintext"][:-2], "expect": "reject"},
            {"id": "wrong_authentikey_x_length", "pki_response_hex": uncompressed, "authentikey_response_hex": wrong_length_authentikey, "expect": "reject"},
            {"id": "invalid_self_signature", "pki_response_hex": uncompressed, "authentikey_response_hex": identity["authentikey_response_plaintext"][:-2] + "00", "expect": "reject"},
            {"id": "risk_confirmation_declined", "pki_response_hex": uncompressed, "authentikey_response_hex": identity["authentikey_response_plaintext"], "expect": "end_without_seed_write"},
            {"id": "no_pin_pki", "state": "setup_pin_unverified", "ins": "98", "expect_sw": "9c06"},
            {"id": "no_pin_authentikey", "state": "setup_pin_unverified", "ins": "ad", "expect_sw": "9c06"},
            {"id": "personalized_before_setup_pki", "state": "personalized_not_setup", "ins": "98", "expect_sw": "9c04"},
            {"id": "unpersonalized_before_setup_authentikey", "state": "not_personalized_not_setup", "ins": "ad", "expect_sw": "9c04"}
        ]
    },
    "challenge_response_pki": {
        "cla": "b0",
        "ins": "9a",
        "p1": "00",
        "p2": "00",
        "synthetic_plain_apdu_from_pysatochip": challenge_apdu,
        "host_challenge_hex": host_challenge.hex(),
        "authentikey_compressed_hex": pub_1.hex(),
        "card_random_hex_test_only": card_random_32.hex(),
        "signed_message_prefix_ascii": "Challenge:",
        "valid_response_plaintext_hex": pki_challenge_response_plaintext.hex(),
        "wrong_key_response_plaintext_hex": pki_wrong_key_plaintext.hex(),
        "wrong_challenge_response_plaintext_hex": pki_wrong_challenge_plaintext.hex(),
        "cases": [
            {"id": "collected", "expect": "Collected"},
            {"id": "sw_9c06", "expect_sw": "9c06", "expect": "Failed", "pin": "erase"},
            {"id": "sw_9c21", "expect_sw": "9c21", "expect": "Failed", "pin": "erase"},
            {"id": "sw_6d00", "expect_sw": "6d00", "expect": "Unavailable"},
            {"id": "short_33", "expect": "Failed", "pin": "erase"},
            {"id": "trailing_byte", "expect": "Failed", "pin": "erase"},
            {"id": "wrong_key_signature", "expect": "Failed", "pin": "erase"},
            {"id": "wrong_challenge_signature", "expect": "Failed", "pin": "erase"}
        ]
    }
}
target = Path(sys.argv[3]) if len(sys.argv) == 4 else HERE / "m7-init-vectors.json"
target.write_text(json.dumps(output, indent=2) + "\n")
