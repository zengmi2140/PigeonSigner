#!/usr/bin/env python3
"""Generate the Satochip 0.16 / 0.1 vector set (docs/protocols/Satochip.md sections 8-9).

Facts come from the pinned SatochipApplet 048d789 and pysatochip 0.18.5 sources,
verified against sources.json before use. SETUP / IMPORT_SEED / RESET_TO_FACTORY_V3
APDUs are captured by running the pinned pysatochip encoders against a fake channel.
Synthetic keys are derived from public labels; signatures use OpenSSL deterministic
ECDSA (RFC 6979), envelopes use OpenSSL AES-128-CBC and CPython HMAC-SHA1. Every
signature is re-verified with OpenSSL before output, so two runs are byte-identical.
The actual OpenSSL version is recorded; no exact-version acceptance gate is added.
No project code runs. All values are public test data; never use them on a real card.

usage: generate-v016-vectors.py [output_dir]
"""

import ast
import hashlib
import hmac
import json
import os
import subprocess
import sys
import tempfile
from pathlib import Path
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
UPSTREAM = Path(os.environ.get("OMS_UPSTREAM_SRC_DIR", ROOT / "build/upstream-src"))
SOURCES = json.loads((HERE / "sources.json").read_text())
N = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141
LABEL = "PigeonSigner/test-vector/satochip-v0.16/"
SPKI_PREFIX = bytes.fromhex("3036301006072a8648ce3d020106052b8104000a032200")
OPENSSL = "openssl"


def verify_sources():
    paths = {}
    for source in SOURCES["sources"]:
        base = UPSTREAM / source["cache_subdir"]
        head = subprocess.check_output(["git", "-C", str(base), "rev-parse", "HEAD"], text=True).strip()
        if head != source["commit"]:
            sys.exit(f"{base} is not at {source['commit']}; run ci/fetch-satochip-upstream.sh")
        for item in source["files"]:
            path = base / item["path"]
            if hashlib.sha256(path.read_bytes()).hexdigest() != item["sha256"]:
                sys.exit(f"{path} does not match sources.json")
            paths[(source["project"], item["path"])] = path
    return paths


def openssl(args, data=None):
    return subprocess.run([OPENSSL, *args], input=data, check=True, capture_output=True).stdout


def openssl_version():
    return subprocess.run([OPENSSL, "version"], check=True, capture_output=True, text=True).stdout.strip()


class Key:
    """Synthetic secp256k1 key from a public label; the scalar never leaves this generator."""

    def __init__(self, tmp, label):
        scalar = int.from_bytes(hashlib.sha256((LABEL + "key/" + label).encode()).digest(), "big") % (N - 1) + 1
        der = bytes.fromhex("302e0201010420") + scalar.to_bytes(32, "big") + bytes.fromhex("a00706052b8104000a")
        self.path = tmp / f"{label}.der"
        self.path.write_bytes(der)
        spki = openssl(["ec", "-inform", "DER", "-in", str(self.path), "-pubout", "-outform", "DER", "-conv_form", "compressed"])
        self.compressed = spki[-33:]
        point = openssl(["ec", "-inform", "DER", "-in", str(self.path), "-pubout", "-outform", "DER", "-conv_form", "uncompressed"])
        self.uncompressed = point[-65:]
        self.x = self.compressed[1:]
        self.pub_path = tmp / f"{label}.pub.der"
        self.pub_path.write_bytes(SPKI_PREFIX + self.compressed)
        self.tmp = tmp

    def sign_digest(self, digest):
        digest_path = self.tmp / "digest"
        digest_path.write_bytes(digest)
        sig = openssl(["pkeyutl", "-sign", "-keyform", "DER", "-inkey", str(self.path), "-in", str(digest_path),
                       "-pkeyopt", "digest:sha256", "-pkeyopt", "nonce-type:1"])
        if not verify(self.pub_path, digest, sig):
            raise SystemExit("OpenSSL signature does not verify")
        return sig

    def sign(self, message):
        return self.sign_digest(hashlib.sha256(message).digest())

    def ecdh_x(self, peer):
        return openssl(["pkeyutl", "-derive", "-keyform", "DER", "-inkey", str(self.path),
                        "-peerform", "DER", "-peerkey", str(peer.pub_path)])


def verify(pub_path, digest, sig):
    d = pub_path.parent / "verify-digest"
    s = pub_path.parent / "verify-sig"
    d.write_bytes(digest)
    s.write_bytes(sig)
    result = subprocess.run([OPENSSL, "pkeyutl", "-verify", "-pubin", "-keyform", "DER", "-inkey", str(pub_path),
                             "-in", str(d), "-sigfile", str(s), "-pkeyopt", "digest:sha256"], capture_output=True)
    return result.returncode == 0


def der_parse(sig):
    assert sig[0] == 0x30 and sig[2] == 0x02
    rl = sig[3]
    r = int.from_bytes(sig[4:4 + rl], "big")
    assert sig[4 + rl] == 0x02
    sl = sig[5 + rl]
    s = int.from_bytes(sig[6 + rl:6 + rl + sl], "big")
    return r, s


def der_int(v):
    b = v.to_bytes((v.bit_length() + 7) // 8 or 1, "big")
    if b[0] & 0x80:
        b = b"\x00" + b
    return b"\x02" + bytes([len(b)]) + b


def der(r, s):
    body = der_int(r) + der_int(s)
    return b"\x30" + bytes([len(body)]) + body


def u16(n):
    return n.to_bytes(2, "big")


def lv(data):
    return u16(len(data)) + data


def label_bytes(label, size=32):
    return hashlib.sha256((LABEL + "bytes/" + label).encode()).digest()[:size]


def hash160(data):
    return hashlib.new("ripemd160", hashlib.sha256(data).digest()).digest()


class Channel:
    """One synthetic secure channel: client and card ephemeral keys plus the card authentikey."""

    def __init__(self, tmp, name, authentikey):
        self.name = name
        self.client = Key(tmp, f"{name}-client-ephemeral")
        self.card = Key(tmp, f"{name}-card-ephemeral")
        self.authentikey = authentikey
        head = lv(self.card.x)
        self.self_sig = self.card.sign(head)
        signed = head + lv(self.self_sig)
        self.authentikey_sig = authentikey.sign(signed)
        self.legacy_response = signed + lv(self.authentikey_sig)
        self.response = self.legacy_response + lv(authentikey.x)
        shared = self.client.ecdh_x(self.card)
        if shared != self.card.ecdh_x(self.client):
            raise SystemExit("ECDH mismatch")
        self.shared_x = shared
        self.aes_key = hmac.new(shared, b"sc_key", "sha1").digest()[:16]
        self.mac_key = hmac.new(shared, b"sc_mac", "sha1").digest()

    def iv(self, counter, side):
        return label_bytes(f"{self.name}/{side}-iv-random", 12) + counter.to_bytes(4, "big")

    def aes(self, iv, plaintext):
        return openssl(["enc", "-aes-128-cbc", "-K", self.aes_key.hex(), "-iv", iv.hex()], plaintext)

    def request(self, counter, plain):
        assert counter % 2 == 1
        iv = self.iv(counter, "client")
        ct = self.aes(iv, plain)
        mac_input = iv + lv(ct)
        body = mac_input + lv(hmac.new(self.mac_key, mac_input, "sha1").digest())
        return bytes([0xB0, 0x82, 0, 0, len(body)]) + body

    def response_for(self, counter, plaintext):
        assert counter % 2 == 0
        iv = self.iv(counter, "card")
        return iv + lv(self.aes(iv, plaintext))

    def describe(self):
        return {
            "client_ephemeral_public_key_uncompressed": self.client.uncompressed.hex(),
            "init_secure_channel_apdu": (bytes([0xB0, 0x81, 0, 0, 65]) + self.client.uncompressed).hex(),
            "card_ephemeral_public_key_compressed": self.card.compressed.hex(),
            "authentikey_public_key_compressed": self.authentikey.compressed.hex(),
            "response_hex": self.response.hex(),
            "shared_secret_x_test_only": self.shared_x.hex(),
            "session_aes_key_test_only": self.aes_key.hex(),
            "session_mac_key_test_only": self.mac_key.hex(),
        }


def authentikey_response(key):
    head = lv(key.x)
    return head + lv(key.sign(head))


def extended_key_response(child, chain_code, authentikey):
    head = chain_code + lv(child.x)
    signed = head + lv(child.sign(head))
    return signed + lv(authentikey.sign(signed))


def capture_pysatochip(path):
    tree = ast.parse(path.read_bytes())
    cls = next(n for n in tree.body if isinstance(n, ast.ClassDef) and n.name == "CardConnector")
    wanted = ("card_setup", "card_bip32_import_seed", "card_reset_factory_v3")
    methods = [n for n in cls.body if isinstance(n, ast.FunctionDef) and n.name in wanted]
    assert sorted(m.name for m in methods) == sorted(wanted)
    scope = {
        "JCconstants": SimpleNamespace(CardEdge_CLA=0xB0, INS_SETUP=0x2A, INS_BIP32_IMPORT_SEED=0x6C),
        "logger": SimpleNamespace(debug=lambda *_: None, error=lambda *_: None, info=lambda *_: None, warning=lambda *_: None),
        "CardSetupNotDoneError": RuntimeError, "UnsupportedFeatureError": RuntimeError, "UnexpectedSW12Error": RuntimeError,
    }
    exec(compile(ast.fix_missing_locations(ast.Module(body=methods, type_ignores=[])), "<pinned CardConnector.py>", "exec"), scope)
    sent = []
    fake = SimpleNamespace(card_type="Satochip", set_pin=lambda *_: None,
                           card_transmit=lambda apdu: (sent.append(bytes(apdu)) or ([], 0x90, 0x00)))
    # Same public inputs as the 0.12 m7 vector; 0.16 ignores the default PIN and the pin1/ublk1 fields.
    scope["card_setup"](fake, 5, 1, b"1234", bytes(range(16)), 1, 1, bytes(range(16, 32)), bytes(range(32, 48)), 32, 0, 1, 1, 1)
    setup = sent.pop()
    # An error SW keeps the upstream identity parser out of the fake channel; 0.18.5 raises on it.
    fake.card_transmit = lambda apdu: (sent.append(bytes(apdu)) or ([], 0x9C, 0x06))
    try:
        scope["card_bip32_import_seed"](fake, bytes(range(64)))
    except RuntimeError:
        pass
    import_seed = sent.pop()
    fake.card_transmit = lambda apdu: (sent.append(bytes(apdu)) or ([], 0x90, 0x00))
    scope["card_reset_factory_v3"](fake)
    reset = sent.pop()
    return setup, import_seed, reset


def status(pin=0, puk=0, two_fa=0, seeded=0, setup=0, nfc=0, features=(0, 0, 0, 0, 0), version=(0, 16, 0, 1), sc=1, pin1=0, puk1=0):
    return bytes([*version, pin, puk, pin1, puk1, two_fa, seeded, setup, sc, nfc, *features]).hex()


def main():
    paths = verify_sources()
    version = openssl_version()
    setup_apdu, import_apdu, reset_apdu = capture_pysatochip(paths[("pysatochip", "pysatochip/CardConnector.py")])
    out_dir = Path(sys.argv[1]) if len(sys.argv) > 1 else HERE
    source_ref = {
        "index": "test-vectors/satochip/v0.16/sources.json",
        "applet_commit": SOURCES["sources"][0]["commit"],
        "pysatochip_commit": SOURCES["sources"][1]["commit"],
        "generator": "test-vectors/satochip/v0.16/generate-v016-vectors.py",
        "openssl_version": version,
    }

    blank = status()
    setup_unseeded = status(pin=5, puk=1, setup=1)
    seeded = status(pin=5, puk=1, seeded=1, setup=1)

    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        ak = Key(tmp, "authentikey")
        other_ak = Key(tmp, "other-authentikey")
        first = Channel(tmp, "first-tap", ak)
        second = Channel(tmp, "second-tap", ak)
        foreign = Channel(tmp, "foreign-card", other_ak)

        ak_plain = authentikey_response(ak)
        other_ak_plain = authentikey_response(other_ak)

        # Synthetic BIP32 material: parser and binding contract only, not a real derivation.
        nodes = {}
        for name, path in (("root", "m"), ("parent", "m/84h/1h"), ("account", "m/84h/1h/0h"), ("input", "m/84h/1h/0h/0/3")):
            key = Key(tmp, f"bip32-{name}")
            chain = label_bytes(f"bip32-{name}-chain-code")
            nodes[name] = {"path": path, "key": key, "chain": chain, "plain": extended_key_response(key, chain, ak)}
        # Same response shape signed by a foreign authentikey: must be rejected after binding.
        foreign_account = extended_key_response(nodes["account"]["key"], nodes["account"]["chain"], other_ak)

        sighash = hashlib.sha256(label_bytes("sighash-preimage")).digest()
        input_key = nodes["input"]["key"]
        low = input_key.sign_digest(sighash)
        r, s = der_parse(low)
        if s > N // 2:
            s = N - s
        low = der(r, s)
        high = der(r, N - s)
        for sig in (low, high):
            if not verify(input_key.pub_path, sighash, sig):
                raise SystemExit("normalized signature does not verify")
        wrong_key_sig = nodes["account"]["key"].sign_digest(sighash)

        pin = b"1234"
        plain_verify = bytes([0xB0, 0x42, 0x00, 0x00, len(pin)]) + pin
        plain_ad = bytes.fromhex("b0ad0000")
        plain_98 = bytes.fromhex("b0980000")
        plain_random = bytes.fromhex("b0302000")
        plain_reset = reset_apdu
        card_random = label_bytes("card-random-32")

        def path_bytes(path):
            out = b""
            for part in path.split("/")[1:]:
                hardened = part.endswith("h")
                out += (int(part.rstrip("h")) + (0x80000000 if hardened else 0)).to_bytes(4, "big")
            return out

        def ext_request(path):
            data = path_bytes(path)
            return bytes([0xB0, 0x6D, len(data) // 4, 0x00, len(data)]) + data if data else bytes([0xB0, 0x6D, 0, 0])

        sign_plain = bytes([0xB0, 0x7A, 0xFF, 0x00, 32]) + sighash

        # ---------------- protocol-facts.json ----------------
        status_cases = [
            {"id": "blank", "response_hex": blank, "expect": "accept_not_setup"},
            {"id": "setup_unseeded", "response_hex": setup_unseeded, "expect": "accept_setup_unseeded"},
            {"id": "seeded", "response_hex": seeded, "expect": "accept_seeded"},
            {"id": "pin_locked_seeded", "response_hex": status(pin=0, puk=1, seeded=1, setup=1), "expect": "accept_seeded_pin_locked"},
            {"id": "random_disabled", "response_hex": status(pin=5, puk=1, setup=1, features=(0, 0, 0, 0, 1)), "expect": "accept_random_policy_disabled"},
            {"id": "random_blocked", "response_hex": status(pin=5, puk=1, setup=1, features=(0, 0, 0, 0, 2)), "expect": "accept_random_policy_blocked"},
            {"id": "nfc_disabled_contact_read", "response_hex": status(pin=5, puk=1, seeded=1, setup=1, nfc=1), "expect": "reject_nfc_policy_for_contactless_session", "note": "Readable over a contact reader only; contactless SELECT throws 9C48"},
            {"id": "two_factor", "response_hex": status(pin=5, puk=1, two_fa=1, seeded=1, setup=1), "expect": "reject_two_factor"},
            {"id": "length_12_legacy_shape", "response_hex": "000c00050505050500010101", "expect": "reject"},
            {"id": "length_17", "response_hex": seeded[:-2], "expect": "reject"},
            {"id": "length_19", "response_hex": seeded + "00", "expect": "reject"},
            {"id": "protocol_0_15", "response_hex": status(pin=5, puk=1, seeded=1, setup=1, version=(0, 15, 0, 1)), "expect": "reject_unsupported_protocol"},
            {"id": "applet_0_2", "response_hex": status(pin=5, puk=1, seeded=1, setup=1, version=(0, 16, 0, 2)), "expect": "reject_unsupported_applet"},
            {"id": "pin1_nonzero", "response_hex": status(pin=5, puk=1, seeded=1, setup=1, pin1=1), "expect": "reject"},
            {"id": "puk1_nonzero", "response_hex": status(pin=5, puk=1, seeded=1, setup=1, puk1=1), "expect": "reject"},
            {"id": "two_fa_out_of_range", "response_hex": status(pin=5, puk=1, two_fa=2, seeded=1, setup=1), "expect": "reject"},
            {"id": "seeded_out_of_range", "response_hex": status(pin=5, puk=1, seeded=2, setup=1), "expect": "reject"},
            {"id": "setup_out_of_range", "response_hex": status(pin=5, puk=1, seeded=1, setup=2), "expect": "reject"},
            {"id": "secure_channel_zero", "response_hex": status(pin=5, puk=1, seeded=1, setup=1, sc=0), "expect": "reject"},
            {"id": "nfc_policy_out_of_range", "response_hex": status(pin=5, puk=1, seeded=1, setup=1, nfc=3), "expect": "reject"},
        ] + [
            {"id": f"{name}_policy_out_of_range", "response_hex": status(pin=5, puk=1, seeded=1, setup=1, features=tuple(3 if i == idx else 0 for i in range(5))), "expect": "reject"}
            for idx, name in enumerate(("schnorr", "nostr", "liquid", "musig2", "random"))
        ] + [
            {"id": "tries_before_setup", "response_hex": status(pin=5, puk=1), "expect": "reject", "basis": "client_rule", "note": "GetStatus reports zero tries while setup is not done"},
            {"id": "seeded_before_setup", "response_hex": status(seeded=1), "expect": "reject", "basis": "client_rule", "note": "setup clears the seed flag and factory reset clears it before setup; the combination is not produced by the applet"},
        ]

        handshake_cases = [
            {"id": "valid", "response_hex": first.response.hex(), "expect": "accept_and_recover_authentikey", "authentikey_public_key_compressed": ak.compressed.hex()},
            {"id": "missing_trailer_legacy_shape", "response_hex": first.legacy_response.hex(), "expect": "reject"},
            {"id": "trailer_length_31", "response_hex": (first.legacy_response + u16(31) + ak.x[:31]).hex(), "expect": "reject"},
            {"id": "trailer_length_33", "response_hex": (first.legacy_response + u16(33) + b"\x00" + ak.x).hex(), "expect": "reject"},
            {"id": "trailer_truncated", "response_hex": first.response[:-1].hex(), "expect": "reject"},
            {"id": "trailer_extra_byte", "response_hex": (first.response + b"\x00").hex(), "expect": "reject"},
            {"id": "trailer_other_coordinate", "response_hex": (first.legacy_response + lv(other_ak.x)).hex(), "expect": "reject", "note": "the authentikey signature does not verify for either key with this X coordinate"},
            {"id": "self_signature_corrupted", "response_hex": (lv(first.card.x) + lv(first.self_sig[:-1] + bytes([first.self_sig[-1] ^ 1])) + lv(first.authentikey_sig) + lv(ak.x)).hex(), "expect": "reject"},
            {"id": "foreign_authentikey_valid_shape", "response_hex": foreign.response.hex(), "expect": "accept_shape_reject_if_locked_identity_differs", "authentikey_public_key_compressed": other_ak.compressed.hex()},
        ]

        sw = {
            "ok": "9000", "setup_not_done": "9c04", "unauthorized": "9c06", "setup_already_done": "9c07",
            "invalid_parameter": "9c0f", "incorrect_p1": "9c10", "incorrect_p2": "9c11", "incorrect_initialization": "9c13",
            "bip32_uninitialized_seed": "9c14", "bip32_initialized_seed": "9c17", "secure_channel_required": "9c20",
            "secure_channel_wrong_iv": "9c22", "secure_channel_wrong_mac": "9c23", "instruction_deprecated": "9c26",
            "nfc_disabled": "9c48", "nfc_blocked": "9c49", "feature_disabled": "9c4a", "feature_blocked": "9c4b",
            "iso_incorrect_p1p2": "6a86", "iso_wrong_length": "6700", "pin_failed_prefix": "63c",
        }

        protocol_facts = {
            "schema": "oms-satochip-v016-protocol-facts-v1",
            "source": source_ref,
            "scope": "Source-backed format facts and parser cases for protocol 0.16 / applet 0.1. Not a real-card result; status and outer SW are unauthenticated.",
            "card_profile": {"protocol_version": "0.16", "applet_version": "0.1"},
            "select": {
                "apdu_hex": "00a40400085361746f43686970",
                "aid_note": "8-byte 'SatoChip' AID, as sent by pysatochip and this project; the applet instance AID is 5361746F4368697000 and is reached by partial selection",
                "response": "18-byte status identical to GET_STATUS (Satochip.process() returns GetStatus on selectingApplet())",
            },
            "status": {
                "length": 18,
                "fields": ["protocol_major", "protocol_minor", "applet_major", "applet_minor", "pin0_tries", "puk0_tries",
                           "pin1_tries_always_0", "puk1_tries_always_0", "two_fa", "seeded", "setup_done", "needs_secure_channel_always_1",
                           "nfc_policy", "schnorr_policy", "nostr_policy", "liquid_policy", "musig2_policy", "random_policy"],
                "policy_values": {"0": "enabled", "1": "disabled", "2": "blocked"},
                "tries_before_setup": "all four try bytes are 0",
                "cases": status_cases,
                "security": "unauthenticated; may select a branch or reject, never proves card state",
            },
            "identification": {
                "rule": "SELECT with empty data then 12-byte GET_STATUS 0.12/0.5 selects V0_12; SELECT with 18-byte data 0.16/0.1 selects V0_16; anything else is rejected",
                "cases": [
                    {"id": "v016_select_status", "select_response_hex": blank + "9000", "expect": "V0_16"},
                    {"id": "v012_empty_select_then_status", "select_response_hex": "9000", "get_status_response_hex": "000c00050505050500010101" + "9000", "expect": "V0_12"},
                    {"id": "select_data_claims_0_12", "select_response_hex": "000c00050505050500010101" + "9000", "expect": "reject"},
                    {"id": "empty_select_then_18_byte_status", "select_response_hex": "9000", "get_status_response_hex": seeded + "9000", "expect": "reject"},
                    {"id": "select_data_unknown_version", "select_response_hex": status(version=(0, 17, 0, 1)) + "9000", "expect": "reject"},
                    {"id": "select_nfc_disabled_or_blocked", "select_response_hex": "9c48", "expect": "NfcDisabled"},
                    {"id": "select_9c49_unexpected", "select_response_hex": "9c49", "expect": "reject_unexpected_sw", "note": "9C49 comes only from setNfcPolicy(); select() throws 9C48 for both disabled and blocked"},
                    {"id": "profile_differs_from_expected", "expected_profile": "V0_12", "select_response_hex": seeded + "9000", "expect": "ProfileMismatch_before_pin"},
                ],
            },
            "init_secure_channel": {
                "request": "B0 81 00 00 41 || client uncompressed secp256k1 point (65 bytes); the card rejects points off the curve with 9C0F",
                "response_fields": ["coordx_size:u16=32", "ephemeral_coordx:32", "self_sig_size:u16", "self_sig:DER over coordx_size||ephemeral_coordx",
                                    "authentikey_sig_size:u16", "authentikey_sig:DER over all preceding bytes", "authentikey_coordx_size:u16=32", "authentikey_coordx:32"],
                "key_derivation": "x = ECDH x-coordinate; aes_key = HMAC-SHA1(x, 'sc_key')[0:16]; mac_key = HMAC-SHA1(x, 'sc_mac')",
                "side_effect": "LogOutAll() and close the previous channel: PIN is never carried into a new channel",
                "first_use": "The trailer lets the client recover the Authentikey before PIN, but it is self-reported and does not authenticate the card",
                "cases": handshake_cases,
            },
            "envelopes": {
                "request": "IV(16: random12 || odd counter4 strictly increasing) || u16 ciphertext length (multiple of 16) || AES-128-CBC(PKCS#7) || u16(20) || HMAC-SHA1(mac_key, IV||length||ciphertext)",
                "response": "IV(16: card random12 || request counter + 1) || u16 length || AES-128-CBC(PKCS#7)",
                "response_mac": False,
                "no_data_response": "outer 9000 with no envelope (VERIFY_PIN, SETUP, RESET_TO_FACTORY_V3)",
                "case_one_inner_command": "B0 INS P1 P2 without Lc is accepted (Lc set to 0); pysatochip sends Lc 00 for 0xFD; both are equivalent",
            },
            "commands": {
                "verify_pin": {"inner": "B0 42 00 00 Lc PIN", "p1_must_be": "00", "bad_p1_sw": "9c10", "bad_p2_sw": "9c11", "success": "9000 no data", "wrong_pin_sw": "63cX (X = tries remaining)", "blocked_sw": "9c0c"},
                "export_authentikey": {"inner_hex": plain_ad.hex(), "requires_pin": False, "requires_seed": False, "response": "u16(32) || authentikey_x || u16 sig_len || DER self-signature over the first 34 bytes", "example_plaintext_hex": ak_plain.hex()},
                "bip32_get_authentikey_legacy": {"inner_hex": "b0730000", "requires_pin": False, "unseeded_sw": "9c14", "note": "not used for 0.16; 0xAD replaces it"},
                "export_pki_pubkey": {"inner_hex": plain_98.hex(), "requires_pin": False, "response": "65-byte uncompressed authentikey", "example_plaintext_hex": ak.uncompressed.hex()},
                "get_random": {
                    "inner_hex": plain_random.hex(), "ins": "30", "p1": "number of bytes 1..64; this project sends 0x20", "p2": "00 by convention; not checked by the applet",
                    "response": "exactly P1 random bytes", "check_order": ["setup_done else 9c04", "PIN validated else 9c06", "random_policy == 0 else 9c4a (disabled and blocked alike)", "1 <= P1 <= 64 else 9c10"],
                    "cases": [
                        {"id": "collected", "state": "setup_pin_verified_policy_0", "expect_sw": "9000", "expect_length": 32},
                        {"id": "policy_disabled", "state": "setup_pin_verified_policy_1", "expect_sw": "9c4a", "client": "not sent when status policy is 1"},
                        {"id": "policy_blocked", "state": "setup_pin_verified_policy_2", "expect_sw": "9c4a", "client": "not sent when status policy is 2"},
                        {"id": "unauthorized", "state": "setup_pin_not_verified", "expect_sw": "9c06"},
                        {"id": "before_setup", "state": "not_setup", "expect_sw": "9c04"},
                        {"id": "p1_zero", "p1": "00", "expect_sw": "9c10"},
                        {"id": "p1_65", "p1": "41", "expect_sw": "9c10"},
                        {"id": "sw_9c4b_injected", "expect_sw": "9c4b", "basis": "negative_injection", "client": "unexpected SW: failure, not a blocked-policy signal"},
                    ],
                },
                "reset_to_factory_v3": {
                    "inner_hex_from_pysatochip": plain_reset.hex(), "requires_secure_channel": True, "requires_pin": False,
                    "bad_p1_p2_sw": "6a86", "blank_card_sw": "9c04", "success": "9000 no data",
                    "erase_order": ["seed and keys", "2FA", "secure channel, NFC and feature policies, label", "setup flag", "PIN and PUK objects"],
                    "plaintext_ff_reset_sw": "9c20",
                },
                "setup": {"default_pin": "parsed and ignored", "tries_range": "1..16 else 9c0f", "fields_after_puk0": "ignored and may be omitted", "success": "9000 no data"},
                "import_seed": {"seed_length": "16..64 else 6700", "requires_pin": True},
                "sign_transaction_hash": {"inner": "B0 7A FF 00 20 || hash", "low_s": "not guaranteed; client normalizes before verifying", "derived_key_lost_sw": "9c13", "note": "the derived key lives only in this card session; reconnect requires a new BIP32_GET_EXTENDED_KEY"},
                "deprecated": {"ins": ["6f", "71", "6e", "40", "48", "74", "75"], "sw": "9c26", "also_deprecated_not_in_04": ["72"]},
            },
            "status_words": sw,
            "status_word_context": [
                "9C4A from GET_RANDOM means disabled or blocked; only the status field distinguishes them",
                "9C4B is thrown only by setFeaturePolicy() for a blocked feature; from GET_RANDOM it is an unexpected SW",
                "9C48 from contactless SELECT means NFC disabled or blocked; 9C49 is thrown only by setNfcPolicy()",
            ],
        }

        # ---------------- signer-vectors.json ----------------
        signer = {
            "schema": "oms-satochip-v016-signer-v1",
            "source": dict(source_ref, generation=f"{version} deterministic ECDSA (nonce-type:1), OpenSSL AES-128-CBC, CPython HMAC-SHA1; synthetic keys from public labels, private scalars not emitted"),
            "scope": "Synthetic 0.16 signer-session responses: parser, identity binding, counter layout and high-S handling. Not a BIP32 derivation or real-card oracle.",
            "status_supported": seeded,
            "identity": {
                "authentikey_public_key_compressed": ak.compressed.hex(),
                "authentikey_fingerprint": hash160(ak.compressed)[:4].hex(),
                "export_authentikey_plaintext": ak_plain.hex(),
                "other_authentikey_public_key_compressed": other_ak.compressed.hex(),
                "other_export_authentikey_plaintext": other_ak_plain.hex(),
            },
            "channels": {"first_tap": first.describe(), "second_tap": second.describe(), "foreign_card": foreign.describe()},
            "first_tap_counter_layout": [
                "VERIFY_PIN request 1, no encrypted response",
                "EXPORT_AUTHENTIKEY 0xAD request 3, response 4",
                "root extended key request 5, response 6",
                "account extended key request 7, response 8",
                "parent extended key request 9, response 10",
                "input key request 11, response 12",
                "SIGN_TRANSACTION_HASH request 13, response 14",
            ],
            "first_tap": {
                "verify_pin_request_counter_1": first.request(1, plain_verify).hex(),
                "verify_pin_plaintext_test_only": plain_verify.hex(),
                "export_authentikey_request_counter_3": first.request(3, plain_ad).hex(),
                "export_authentikey_response_counter_4": first.response_for(4, ak_plain).hex(),
                "foreign_export_authentikey_response_counter_4": first.response_for(4, other_ak_plain).hex(),
                "root_request_counter_5": first.request(5, ext_request("m")).hex(),
                "root_response_counter_6": first.response_for(6, nodes["root"]["plain"]).hex(),
                "account_request_counter_7": first.request(7, ext_request("m/84h/1h/0h")).hex(),
                "account_response_counter_8": first.response_for(8, nodes["account"]["plain"]).hex(),
                "account_signed_by_foreign_authentikey_response_counter_8": first.response_for(8, foreign_account).hex(),
                "parent_request_counter_9": first.request(9, ext_request("m/84h/1h")).hex(),
                "parent_response_counter_10": first.response_for(10, nodes["parent"]["plain"]).hex(),
                "input_key_request_counter_11": first.request(11, ext_request("m/84h/1h/0h/0/3")).hex(),
                "input_key_response_counter_12": first.response_for(12, nodes["input"]["plain"]).hex(),
                "sign_request_counter_13": first.request(13, sign_plain).hex(),
                "signature_low_s_response_counter_14": first.response_for(14, low).hex(),
                "signature_high_s_response_counter_14": first.response_for(14, high).hex(),
                "signature_wrong_key_response_counter_14": first.response_for(14, wrong_key_sig).hex(),
            },
            "second_tap": {
                "purpose": "Same authentikey, new channel: verify the handshake against the locked key before PIN; derive again before signing",
                "verify_pin_request_counter_1": second.request(1, plain_verify).hex(),
                "input_key_request_counter_3": second.request(3, ext_request("m/84h/1h/0h/0/3")).hex(),
                "input_key_response_counter_4": second.response_for(4, nodes["input"]["plain"]).hex(),
                "sign_request_counter_5": second.request(5, sign_plain).hex(),
                "signature_low_s_response_counter_6": second.response_for(6, low).hex(),
                "sign_without_derivation_sw": "9c13",
            },
            "accounts": {
                name: {
                    "path": node["path"],
                    "chain_code": node["chain"].hex(),
                    "public_key_compressed": node["key"].compressed.hex(),
                    "fingerprint": hash160(node["key"].compressed)[:4].hex(),
                    "response_plaintext_test_only": node["plain"].hex(),
                } for name, node in nodes.items()
            },
            "signing": {
                "path": "m/84h/1h/0h/0/3",
                "sighash": sighash.hex(),
                "expected_public_key_compressed": input_key.compressed.hex(),
                "signature_low_s_der": low.hex(),
                "signature_high_s_der": high.hex(),
                "normalized_from_high_s": low.hex(),
                "wrong_key_signature_der": wrong_key_sig.hex(),
                "sign_plaintext": sign_plain.hex(),
            },
            "verification_order": ["SELECT (18-byte status)", "INIT_SECURE_CHANNEL (recover Authentikey from trailer)", "VERIFY_PIN P1=00",
                                   "EXPORT_AUTHENTIKEY 0xAD on first tap; must equal the handshake Authentikey", "BIP32_GET_EXTENDED_KEY", "SIGN_TRANSACTION_HASH P1=FF"],
        }

        # ---------------- init-vectors.json ----------------
        random_short = first.response_for(10, card_random[:31])
        random_long = first.response_for(10, card_random + b"\x00")
        init_ch = first
        init = {
            "schema": "oms-satochip-v016-init-v1",
            "source": source_ref,
            "scope": "0.16 initialization APDUs (SETUP / IMPORT_SEED from the pinned pysatochip 0.18.5 encoder), GET_RANDOM results and stage-one state contract. Not a real-card test.",
            "status": {"blank": blank, "setup_unseeded": setup_unseeded, "seeded_reject": seeded,
                       "random_disabled": status(pin=5, puk=1, setup=1, features=(0, 0, 0, 0, 1)),
                       "random_blocked": status(pin=5, puk=1, setup=1, features=(0, 0, 0, 0, 2)),
                       "blank_random_disabled": status(features=(0, 0, 0, 0, 1))},
            "setup": {
                "plain_apdu_from_pysatochip_test_only": setup_apdu.hex(),
                "synthetic_inputs": {"pin0_ascii": "1234", "puk0_hex": bytes(range(16)).hex(), "tries": [5, 1, 1, 1]},
                "applet_reads": "default PIN (ignored), pin0 tries, puk0 tries, pin0, puk0; the remaining fields are ignored",
                "status_after_success": setup_unseeded,
                "cases": [
                    {"id": "valid", "state": "not_setup", "expect_sw": "9000"},
                    {"id": "already_setup", "state": "setup", "expect_sw": "9c07"},
                    {"id": "tries_zero", "pin_tries": 0, "expect_sw": "9c0f"},
                    {"id": "tries_17", "pin_tries": 17, "expect_sw": "9c0f"},
                    {"id": "pin_length_3", "expect_sw": "9c0f"},
                    {"id": "truncated_before_puk", "expect_sw": "6700"},
                    {"id": "response_lost", "expect_client": "no automatic resend; follow docs/protocols/Satochip.md section 6 SETUP-unknown rule"},
                ],
            },
            "import_seed": {"plain_apdu_from_pysatochip_test_only": import_apdu.hex(), "seed_length_range": [16, 64],
                            "response": "u16(32) || authentikey_x || u16 sig_len || DER self-signature", "response_plaintext": ak_plain.hex()},
            "first_stage_counter_layout": [
                "SETUP request 1 (blank card only), no encrypted response",
                "VERIFY_PIN request 3, no encrypted response",
                "EXPORT_AUTHENTIKEY 0xAD request 5, response 6",
                "EXPORT_PKI_PUBKEY 0x98 request 7, response 8",
                "GET_RANDOM P1=20 request 9, response 10 (random policy 0 only)",
            ],
            "first_stage": {
                "channel": "signer-vectors.json channels.first_tap",
                "setup_request_counter_1": init_ch.request(1, setup_apdu).hex(),
                "verify_pin_request_counter_3": init_ch.request(3, plain_verify).hex(),
                "export_authentikey_request_counter_5": init_ch.request(5, plain_ad).hex(),
                "export_authentikey_response_counter_6": init_ch.response_for(6, ak_plain).hex(),
                "export_pki_pubkey_request_counter_7": init_ch.request(7, plain_98).hex(),
                "export_pki_pubkey_response_counter_8": init_ch.response_for(8, ak.uncompressed).hex(),
                "foreign_export_pki_pubkey_response_counter_8": init_ch.response_for(8, other_ak.uncompressed).hex(),
                "get_random_request_counter_9": init_ch.request(9, plain_random).hex(),
                "card_random_plaintext_test_only": card_random.hex(),
                "get_random_response_counter_10": init_ch.response_for(10, card_random).hex(),
                "get_random_short_31_response_counter_10": random_short.hex(),
                "get_random_long_33_response_counter_10": random_long.hex(),
                "get_random_bad_padding_response_counter_10": (init_ch.iv(10, "card") + lv(openssl(["enc", "-aes-128-cbc", "-nopad", "-K", init_ch.aes_key.hex(), "-iv", init_ch.iv(10, "card").hex()], card_random))).hex(),
            },
            "card_random_results": [
                {"id": "collected", "status": "policy_0", "get_random_sw": "9000", "plaintext_length": 32, "expect": "Collected"},
                {"id": "status_disabled", "status": "random_disabled", "get_random": "not_sent", "expect": "Disabled"},
                {"id": "status_blocked", "status": "random_blocked", "get_random": "not_sent", "expect": "Blocked"},
                {"id": "sw_9c4a_with_enabled_status", "status": "policy_0", "get_random_sw": "9c4a", "expect": "Unavailable"},
                {"id": "sw_9c06", "status": "policy_0", "get_random_sw": "9c06", "expect": "Failed", "pin": "erase"},
                {"id": "sw_9c4b_injected", "status": "policy_0", "get_random_sw": "9c4b", "expect": "Failed", "pin": "erase", "basis": "negative_injection"},
                {"id": "sw_6700_injected", "status": "policy_0", "get_random_sw": "6700", "expect": "Failed", "pin": "erase", "basis": "negative_injection"},
                {"id": "short_31", "status": "policy_0", "get_random_sw": "9000", "plaintext_length": 31, "expect": "Failed", "pin": "erase"},
                {"id": "long_33", "status": "policy_0", "get_random_sw": "9000", "plaintext_length": 33, "expect": "Failed", "pin": "erase"},
                {"id": "bad_padding", "status": "policy_0", "get_random_sw": "9000", "expect": "Failed", "pin": "erase"},
                {"id": "tag_lost", "status": "policy_0", "transport": "tag_lost_after_send", "expect": "Failed", "pin": "keep"},
                {"id": "timeout", "status": "policy_0", "transport": "timeout", "expect": "Failed", "pin": "keep"},
                {"id": "v012_profile", "profile": "V0_12", "get_random": "not_sent", "expect": "NotApplicable"},
            ],
            "stage_one_contract": {
                "basis": "docs/protocols/Satochip.md section 9.4 (project contract, A-106), not an applet fact",
                "cases": [
                    {"id": "collected_completes_stage", "after": "Collected", "expect": "close_channel_erase_pin_stage_complete"},
                    {"id": "unavailable_waits_for_choice", "after": "Disabled|Blocked|Unavailable", "expect": "close_channel_erase_pin_wait_for_phone_only_confirmation_or_import"},
                    {"id": "failed_waits_for_retry", "after": "Failed", "expect": "close_channel_keep_identity_and_setup_result_stage_not_complete"},
                    {"id": "retry_after_communication_failure", "pin": "kept", "expect": "reidentify_same_profile_verify_locked_handshake_then_pin_then_get_random"},
                    {"id": "retry_after_non_communication_failure", "pin": "erased", "expect": "user_reenters_pin_before_tap"},
                    {"id": "retry_never_resends_setup", "expect": "no_setup_apdu_on_retry"},
                    {"id": "retry_identity_mismatch", "handshake": "foreign_card", "expect": "reject_before_pin_no_accept_new_card_option"},
                    {"id": "retry_profile_mismatch", "select_status": "000c-profile", "expect": "reject_before_pin"},
                    {"id": "no_retry_after_completion", "expect": "reject_retry"},
                    {"id": "late_result_after_cancel", "expect": "discard_and_erase_no_handle_created"},
                    {"id": "one_pin_per_tap", "expect": "at_most_one_verify_pin_per_tap_no_automatic_pin_retry"},
                    {"id": "import_choice_discards_random", "expect": "erase_card_random_and_complete_stage_without_fallback_confirmation"},
                    {"id": "phone_only_requires_confirmation", "expect": "complete_stage_only_after_explicit_confirmation"},
                ],
            },
            "generation": {"v016_word_count": 24, "mix_vectors": "test-vectors/bip/card-entropy-mix.json"},
        }

        # ---------------- factory-reset.json ----------------
        reset_ch = second
        factory_reset = {
            "schema": "oms-satochip-v016-factory-reset-v1",
            "source": source_ref,
            "scope": "0.16 one-tap factory reset: identification, locked-identity handshake, wrapped 0xFD and same-tap readback; client policy from docs/protocols/Satochip.md section 9.6",
            "select_hex": "00a40400085361746f43686970",
            "get_status_hex": "b03c0000",
            "reset_inner_apdu_from_pysatochip": plain_reset.hex(),
            "states": {"seeded": seeded, "setup_unseeded": setup_unseeded, "locked": status(pin=0, puk=1, seeded=1, setup=1),
                       "puk_locked": status(pin=0, puk=0, seeded=1, setup=1), "blank": blank,
                       "two_factor": status(pin=5, puk=1, two_fa=1, seeded=1, setup=1)},
            "identify_tap": {
                "channel": "signer-vectors.json channels.first_tap",
                "commands": ["SELECT", "INIT_SECURE_CHANNEL", "EXPORT_AUTHENTIKEY 0xAD (request 1, response 2; no PIN)", "close"],
                "export_authentikey_request_counter_1": first.request(1, plain_ad).hex(),
                "export_authentikey_response_counter_2": first.response_for(2, ak_plain).hex(),
                "foreign_export_authentikey_response_counter_2": first.response_for(2, other_ak_plain).hex(),
                "expect": "lock Authentikey when 0xAD equals the handshake trailer key",
            },
            "reset_tap": {
                "channel": "signer-vectors.json channels.second_tap",
                "commands": ["check tag id", "SELECT", "INIT_SECURE_CHANNEL", "verify handshake with locked Authentikey", "mark result unknown",
                             "wrapped RESET_TO_FACTORY_V3 (request 1)", "expect 9000 with no data", "plain GET_STATUS", "require setup=0 seeded=0 2fa=0"],
                "reset_request_counter_1": reset_ch.request(1, plain_reset).hex(),
                "reset_response_hex": "9000",
                "readback_status_hex": blank + "9000",
                "pin_sent": False,
            },
            "cases": [
                {"id": "complete", "reset_response": "9000", "readback": blank, "expect": "complete"},
                {"id": "blank_needs_no_reset", "identify_status": blank, "expect": "no_reset_needed"},
                {"id": "two_factor_rejected", "identify_status": "two_factor", "expect": "reject_before_channel"},
                {"id": "locked_pin_allowed", "identify_status": "locked", "expect": "allowed"},
                {"id": "identity_mismatch_identify", "export_authentikey": "foreign", "expect": "stop_before_confirmation"},
                {"id": "identity_mismatch_reset_tap", "handshake": "foreign_card", "expect": "stop_before_reset_command"},
                {"id": "tag_differs", "expect": "no_apdu_sent"},
                {"id": "response_with_data", "reset_response": "00" + "9000", "expect": "reject_result_unknown_read_only"},
                {"id": "wrong_p1_p2", "reset_response": "6a86", "expect": "reject_result_unknown_read_only"},
                {"id": "setup_not_done", "reset_response": "9c04", "expect": "reject_result_unknown_read_only"},
                {"id": "tag_lost_after_reset", "transport": "tag_lost_after_send", "expect": "pending_read_only_confirmation_no_resend"},
                {"id": "readback_still_setup", "reset_response": "9000", "readback": setup_unseeded, "expect": "not_complete_reidentify_and_confirm_before_retry"},
                {"id": "readback_still_seeded", "reset_response": "9000", "readback": seeded, "expect": "not_complete_reidentify_and_confirm_before_retry"},
                {"id": "readback_two_factor", "reset_response": "9000", "readback": status(two_fa=1), "expect": "not_complete"},
                {"id": "readback_lost", "reset_response": "9000", "transport": "tag_lost_before_readback", "expect": "pending_read_only_confirmation_no_resend"},
                {"id": "plaintext_ff_on_v016", "plain_apdu": "b0ff0000", "applet_sw": "9c20", "expect": "never_sent_for_v016"},
                {"id": "cancel_late_result", "expect": "discard"},
            ],
            "progress": {"v0_12_total_steps": 5, "v0_16_total_steps": 1},
        }

    for name, data in (("protocol-facts.json", protocol_facts), ("signer-vectors.json", signer),
                       ("init-vectors.json", init), ("factory-reset.json", factory_reset)):
        (out_dir / name).write_text(json.dumps(data, indent=2) + "\n")


if __name__ == "__main__":
    main()
