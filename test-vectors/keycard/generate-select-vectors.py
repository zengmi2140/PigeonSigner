#!/usr/bin/env python3
"""Generate the fixed Keycard SELECT vectors from the pinned Applet sources.

Every structural fact is asserted against the pinned Java sources before a single
byte is emitted: the TLV tags, the application version, the capability bits, the
98-byte certificate length and the exact outer-length expression of each applet
release. A source that drifts makes generation fail instead of silently producing
new expectations.

The certificates are real secp256k1 objects. The test-CA certificate is signed
with the private key the pinned official CLI uses to mint test certificates, so
the recovered CA key is the real test anchor. The synthetic issuer and the
synthetic production stand-in are derived from public labels and are test-only.

Reproduce with:

    sh ci/fetch-keycard-upstream.sh
    python3 test-vectors/keycard/generate-select-vectors.py [--cache DIR] [output]

Two runs must be byte identical. This generator does not run project Rust code.
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
sys.path.insert(0, str(ROOT / "ci"))

import keycard_fixture_sources as fixed_sources

ORDER = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141
FIELD = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC2F
GENERATOR = (
    0x79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798,
    0x483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8,
)

CERT_LEN = 98
KEY_UID = bytes(range(0x10, 0x30))
SELECT_AID = bytes.fromhex("a000000804000101") + b"\x01"


class GenerationError(RuntimeError):
    """A pinned source no longer states the fact this generator depends on."""


def point_add(first, second):
    if first is None:
        return second
    if second is None:
        return first
    if first[0] == second[0] and (first[1] + second[1]) % FIELD == 0:
        return None
    if first == second:
        slope = 3 * first[0] * first[0] * pow(2 * first[1], -1, FIELD) % FIELD
    else:
        slope = (second[1] - first[1]) * pow(second[0] - first[0], -1, FIELD) % FIELD
    x = (slope * slope - first[0] - second[0]) % FIELD
    return (x, (slope * (first[0] - x) - first[1]) % FIELD)


def point_mul(scalar, point):
    result = None
    addend = point
    while scalar:
        if scalar & 1:
            result = point_add(result, addend)
        addend = point_add(addend, addend)
        scalar >>= 1
    return result


def public_key(secret: bytes) -> bytes:
    scalar = int.from_bytes(secret, "big")
    if not 0 < scalar < ORDER:
        raise GenerationError("a secp256k1 secret key must be in [1, n)")
    x, y = point_mul(scalar, GENERATOR)
    return bytes([0x02 if y % 2 == 0 else 0x03]) + x.to_bytes(32, "big")


def _bits2octets(digest: bytes) -> bytes:
    return (int.from_bytes(digest, "big") % ORDER).to_bytes(32, "big")


def _rfc6979_nonce(secret: int, digest: bytes) -> int:
    """RFC 6979 HMAC-SHA256 nonce, so two runs produce the same signature."""

    value = bytearray(b"\x01" * 32)
    key = bytearray(b"\x00" * 32)
    seed = secret.to_bytes(32, "big") + _bits2octets(digest)
    key = bytearray(hmac.new(key, bytes(value) + b"\x00" + seed, hashlib.sha256).digest())
    value = bytearray(hmac.new(key, bytes(value), hashlib.sha256).digest())
    key = bytearray(hmac.new(key, bytes(value) + b"\x01" + seed, hashlib.sha256).digest())
    value = bytearray(hmac.new(key, bytes(value), hashlib.sha256).digest())
    while True:
        value = bytearray(hmac.new(key, bytes(value), hashlib.sha256).digest())
        candidate = int.from_bytes(value, "big")
        if 0 < candidate < ORDER:
            return candidate
        key = bytearray(hmac.new(key, bytes(value) + b"\x00", hashlib.sha256).digest())
        value = bytearray(hmac.new(key, bytes(value), hashlib.sha256).digest())


def sign_recoverable(secret: bytes, digest: bytes) -> tuple[int, int, int]:
    scalar = int.from_bytes(secret, "big")
    nonce = _rfc6979_nonce(scalar, digest)
    point = point_mul(nonce, GENERATOR)
    r = point[0] % ORDER
    s = pow(nonce, -1, ORDER) * (int.from_bytes(digest, "big") + r * scalar) % ORDER
    recovery_id = (point[1] & 1) | (2 if point[0] >= ORDER else 0)
    if s > ORDER // 2:
        s = ORDER - s
        recovery_id ^= 1
    return r, s, recovery_id


def certificate(issuer_secret: bytes, identity_secret: bytes) -> bytes:
    """Builds the 98-byte certificate the applet stores for one identity key."""

    identity_public = public_key(identity_secret)
    digest = hashlib.sha256(identity_public).digest()
    r, s, recovery_id = sign_recoverable(issuer_secret, digest)
    return identity_public + r.to_bytes(32, "big") + s.to_bytes(32, "big") + bytes([recovery_id])


def labelled_secret(label: str) -> bytes:
    """Derives a public test-only secret so regeneration stays reproducible."""

    return hashlib.sha256(b"PigeonSigner/keycard/select-vectors/" + label.encode()).digest()


def require(text: str, pattern: str, label: str) -> re.Match:
    match = re.search(pattern, text)
    if match is None:
        raise GenerationError(f"pinned source no longer states {label}")
    return match


def applet_facts(cache: Path, sources: dict) -> dict:
    """Reads the pinned applet sources and returns the facts they state."""

    facts = {}
    for source_id in ("applet-4.0", "applet-4.0.1"):
        source = next(item for item in sources["sources"] if item["id"] == source_id)
        root = fixed_sources.source_root(cache, source)
        fixed_sources.verify_files(root, source)
        applet = (root / "src/main/java/im/status/keycard/KeycardApplet.java").read_text()
        ident = (root / "src/main/java/im/status/keycard/IdentApplet.java").read_text()
        memory = (root / "src/main/java/im/status/keycard/SharedMemory.java").read_text()

        tags = {
            "application_info": int(
                require(applet, r"TLV_APPLICATION_INFO_TEMPLATE = \(byte\) 0x([0-9A-F]{2})", "the info tag")
                .group(1),
                16,
            ),
            "version": int(
                require(applet, r"\n  static final byte TLV_INT = \(byte\) 0x([0-9A-F]{2})", "the version tag")
                .group(1),
                16,
            ),
            "status": int(
                require(applet, r"TLV_STATUS = \(byte\) 0x([0-9A-F]{2})", "the status tag").group(1), 16
            ),
            "key_uid": int(
                require(applet, r"TLV_KEY_UID = \(byte\) 0x([0-9A-F]{2})", "the key UID tag").group(1), 16
            ),
            "capabilities": int(
                require(applet, r"TLV_CAPABILITIES = \(byte\) 0x([0-9A-F]{2})", "the capabilities tag")
                .group(1),
                16,
            ),
            "certificate": int(
                require(ident, r"TLV_CERT = \(byte\) 0x([0-9A-F]{2})", "the certificate tag").group(1), 16
            ),
        }
        version = int(
            require(applet, r"APPLICATION_VERSION = \(short\) 0x([0-9A-F]{4})", "the app version").group(1), 16
        )
        key_uid_len = int(
            require(applet, r"KEY_UID_LENGTH = (\d+)", "the key UID length").group(1)
        )
        cert_len = int(require(memory, r"CERT_LEN = (\d+)", "the certificate length").group(1))
        capabilities = 0
        for bit in (
            "CAPABILITY_SECURE_CHANNEL",
            "CAPABILITY_KEY_MANAGEMENT",
            "CAPABILITY_CREDENTIALS_MANAGEMENT",
            "CAPABILITY_NDEF",
            "CAPABILITY_FACTORY_RESET",
        ):
            capabilities |= int(
                require(applet, rf"{bit} = \(byte\) 0x([0-9A-F]{{2}})", bit).group(1), 16
            )
        status_bits = {
            "initialized": int(
                require(applet, r"APP_STATUS_INITIALIZED = 0x([0-9A-F]{2})", "the initialized bit").group(1),
                16,
            ),
            "lee_mode": int(
                require(applet, r"APP_STATUS_LEE_MODE = 0x([0-9A-F]{2})", "the LEE bit").group(1), 16
            ),
        }
        # 4.0 writes `off - lenoff - 2`, one byte less than the content it emitted;
        # 4.0.1 writes `off - lenoff - 1`, the exact content length.
        expression = require(
            applet,
            r"apduBuffer\[lenoff\] = \(byte\)\(off - lenoff - (\d+)\);",
            "the outer length expression",
        )
        shortfall = int(expression.group(1)) - 1
        if (version, key_uid_len, cert_len) != (0x0400, 32, CERT_LEN):
            raise GenerationError(f"{source_id} states an unexpected version, key UID or certificate length")
        facts[source_id] = {
            "tags": tags,
            "version": version,
            "key_uid_length": key_uid_len,
            "certificate_length": cert_len,
            "capabilities": capabilities,
            "status_bits": status_bits,
            "outer_length_shortfall": shortfall,
            "length_expression": f"off - lenoff - {expression.group(1)}",
        }
    return facts


def _ber_length(length: int) -> bytes:
    if not 0 <= length < 0x80:
        return bytes([length])
    if length < 0x100:
        return bytes([0x81, length])
    raise GenerationError("the applet only writes one length byte")


def wrap_body(facts: dict, body: bytes, *, initialized: bool = True, shortfall: int = 0) -> bytes:
    """Wraps a field list exactly as `selectApplet` does, with a chosen shortfall."""

    out = bytearray([facts["tags"]["application_info"]])
    if initialized:
        # `selectApplet` writes 0x81 before the length when the master key exists.
        out += b"\x81"
    out += _ber_length(len(body) - shortfall)
    out += body
    return bytes(out)


def field_body(
    facts: dict,
    *,
    version: int | None = None,
    status: int | None = None,
    key_uid: bytes = KEY_UID,
    capabilities: int | None = None,
    certificate: bytes = b"",
) -> bytes:
    """The field list of one application information template."""

    tags = facts["tags"]
    version = facts["version"] if version is None else version
    status = (facts["status_bits"]["initialized"] | 0x01) if status is None else status
    capabilities = facts["capabilities"] if capabilities is None else capabilities

    body = bytearray()
    body += bytes([tags["version"], 2]) + version.to_bytes(2, "big")
    body += bytes([tags["status"], 1, status])
    body += bytes([tags["key_uid"], len(key_uid)]) + key_uid
    body += bytes([tags["capabilities"], 1, capabilities])
    body += bytes([tags["certificate"], len(certificate)]) + certificate
    return bytes(body)


def select_response(facts: dict, **fields) -> bytes:
    """Builds the SELECT response the pinned applet would send for this state."""

    shortfall = fields.pop("shortfall", None)
    initialized = fields.pop("initialized", True)
    if shortfall is None:
        shortfall = facts["outer_length_shortfall"]
    return wrap_body(
        facts,
        field_body(facts, **fields),
        initialized=initialized,
        shortfall=shortfall,
    )


def with_status_word(data: bytes, status: int = 0x9000) -> str:
    return (data + status.to_bytes(2, "big")).hex()


def build(cache: Path) -> dict:
    sources = fixed_sources.read_sources(ROOT)
    facts = applet_facts(cache, sources)
    cli = next(item for item in sources["sources"] if item["id"] == "cli-keycard-cli-v4.0.1")
    cli_root = fixed_sources.source_root(cache, cli)
    fixed_sources.verify_files(cli_root, cli)
    test_ca_secret = bytes.fromhex(
        require(
            (cli_root / "cmd/ident.go").read_text(),
            r'loadIdentTestCAKey = "([0-9a-f]{64})"',
            "the test CA private key",
        ).group(1)
    )

    test_identity = labelled_secret("identity/test/v1")
    synthetic_issuer = labelled_secret("issuer/synthetic/v1")
    synthetic_identity = labelled_secret("identity/synthetic/v1")
    production_stand_in = labelled_secret("issuer/synthetic-production/v1")
    production_identity = labelled_secret("identity/synthetic-production/v1")
    replay_identity = labelled_secret("identity/replay/v1")

    certificates = {
        "test_ca": certificate(test_ca_secret, test_identity),
        "synthetic_issuer": certificate(synthetic_issuer, synthetic_identity),
        "synthetic_production_stand_in": certificate(production_stand_in, production_identity),
        "invalid_identity_point": bytes([0x02]) + bytes([0xFF] * 32) + bytes(CERT_LEN - 33),
    }
    for name, value in certificates.items():
        if len(value) != CERT_LEN:
            raise GenerationError(f"{name} is not {CERT_LEN} bytes")

    four_oh = facts["applet-4.0"]
    four_oh_one = facts["applet-4.0.1"]
    version_hex = f"0x{four_oh['version']:04x}"
    capabilities_hex = f"0x{four_oh['capabilities']:02x}"
    responses: dict[str, dict] = {}

    def add(name: str, source: str, data: bytes, expect: dict, note: str) -> None:
        responses[name] = {
            "source": source,
            "note": note,
            "response": with_status_word(data),
            "expect": expect,
        }

    initialized_expect = {
        "version": version_hex,
        "initialized": True,
        "lee_mode": False,
        "pin_tries_remaining": 1,
        "key_uid": KEY_UID.hex(),
        "capabilities": capabilities_hex,
        "issuer": "test",
        "ca_public_key": public_key(test_ca_secret).hex(),
        "identity_public_key": public_key(test_identity).hex(),
        "outer_length_shortfall": 1,
    }
    add(
        "initialized_applet_4_0",
        "applet-4.0",
        select_response(four_oh, certificate=certificates["test_ca"]),
        initialized_expect,
        "Applet 4.0 under-reports the outer length by one byte; the certificate is still 98 bytes.",
    )
    add(
        "initialized_applet_4_0_1",
        "applet-4.0.1",
        select_response(four_oh_one, certificate=certificates["test_ca"]),
        {**initialized_expect, "outer_length_shortfall": 0},
        "Applet 4.0.1 reports the exact outer length; the wire format is otherwise identical.",
    )
    add(
        "uninitialized_applet_4_0_1",
        "applet-4.0.1",
        select_response(
            four_oh_one,
            status=0x00,
            key_uid=b"",
            certificate=certificates["test_ca"],
            initialized=False,
        ),
        {
            "version": version_hex,
            "initialized": False,
            "lee_mode": False,
            "pin_tries_remaining": 0,
            "key_uid": "",
            "capabilities": capabilities_hex,
            "issuer": "test",
            "ca_public_key": public_key(test_ca_secret).hex(),
            "identity_public_key": public_key(test_identity).hex(),
            "outer_length_shortfall": 0,
        },
        "No master key: no 0x81 marker, short-form length, empty key UID, status without the initialized bit.",
    )
    add(
        "lee_mode_applet_4_0_1",
        "applet-4.0.1",
        select_response(
            four_oh_one,
            status=four_oh_one["status_bits"]["initialized"] | four_oh_one["status_bits"]["lee_mode"] | 0x03,
            certificate=certificates["test_ca"],
        ),
        {
            "version": version_hex,
            "initialized": True,
            "lee_mode": True,
            "pin_tries_remaining": 3,
            "key_uid": KEY_UID.hex(),
            "capabilities": capabilities_hex,
            "issuer": "test",
            "ca_public_key": public_key(test_ca_secret).hex(),
            "identity_public_key": public_key(test_identity).hex(),
            "outer_length_shortfall": 0,
        },
        "LEE mode bit and the low nibble PIN retry counter share the status byte.",
    )
    add(
        "unknown_issuer_applet_4_0_1",
        "applet-4.0.1",
        select_response(four_oh_one, certificate=certificates["synthetic_issuer"]),
        {
            "version": version_hex,
            "initialized": True,
            "lee_mode": False,
            "pin_tries_remaining": 1,
            "key_uid": KEY_UID.hex(),
            "capabilities": capabilities_hex,
            "issuer": "other",
            "ca_public_key": public_key(synthetic_issuer).hex(),
            "identity_public_key": public_key(synthetic_identity).hex(),
            "outer_length_shortfall": 0,
        },
        "A well-formed certificate from a CA that is neither anchor is still identified, as `other`.",
    )
    add(
        "synthetic_production_anchor_applet_4_0_1",
        "applet-4.0.1",
        select_response(four_oh_one, certificate=certificates["synthetic_production_stand_in"]),
        {
            "version": version_hex,
            "initialized": True,
            "lee_mode": False,
            "pin_tries_remaining": 1,
            "key_uid": KEY_UID.hex(),
            "capabilities": capabilities_hex,
            "issuer": "production",
            "ca_public_key": public_key(production_stand_in).hex(),
            "identity_public_key": public_key(production_identity).hex(),
            "outer_length_shortfall": 0,
        },
        "The test injects this stand-in key as the production anchor; the real production anchor is still undecided.",
    )

    base = select_response(four_oh_one, certificate=certificates["test_ca"])
    base_4_0 = select_response(four_oh, certificate=certificates["test_ca"])
    base_body = field_body(four_oh_one, certificate=certificates["test_ca"])
    body_start = 3  # A4 81 <len>
    cert_field = bytes([four_oh_one["tags"]["certificate"], CERT_LEN])
    cert_offset = base.index(cert_field) + 2

    def derived(
        name: str,
        data: bytes,
        error: str,
        note: str,
        origin: str = "initialized_applet_4_0_1",
        extra: dict | None = None,
    ) -> None:
        responses[name] = {
            "source": f"derived:{origin}",
            "note": note,
            "response": with_status_word(data),
            "expect": {"error": error, **(extra or {})},
        }

    derived(
        "truncated_after_version",
        base[: body_start + 4],
        "invalid_response",
        "A response that ends inside the version field must be rejected.",
    )
    derived(
        "truncated_inside_certificate",
        base[: cert_offset + 40],
        "invalid_response",
        "A certificate cut short must never be treated as a 98-byte certificate.",
    )
    derived(
        "extended_by_one_byte",
        base + b"\x00",
        "invalid_response",
        "One trailing byte beyond the certificate leaves the field list unconsumed.",
    )
    derived(
        "extended_by_two_bytes",
        base + b"\x00\x00",
        "invalid_response",
        "Two extra bytes also break the declared length.",
    )
    derived(
        "shortfall_two_bytes",
        base[:2] + bytes([len(base) - body_start - 2]) + base[body_start:],
        "invalid_response",
        "Only a one-byte shortfall is the Applet 4.0 form; two bytes is a different defect.",
    )
    derived(
        "duplicate_version_field",
        wrap_body(
            four_oh_one,
            bytes([four_oh_one["tags"]["version"], 2, 0x04, 0x00]) + base_body,
        ),
        "invalid_response",
        "A repeated version field is ambiguous and must be rejected.",
    )
    derived(
        "duplicate_certificate_field",
        wrap_body(four_oh_one, base_body + cert_field + certificates["test_ca"]),
        "invalid_response",
        "A second certificate field must be rejected, not merged.",
    )
    derived(
        "unknown_trailing_field",
        wrap_body(four_oh_one, base_body + b"\x99\x01\x00"),
        "invalid_response",
        "Only the pinned field list is accepted for applet 4.0.1, even at a correct outer length.",
    )
    derived(
        "invalid_identity_point",
        select_response(four_oh_one, certificate=certificates["invalid_identity_point"]),
        "invalid_certificate",
        "A certificate whose identity key is not on the curve must be rejected.",
    )
    derived(
        "certificate_length_97",
        wrap_body(
            four_oh_one,
            base_body[:-CERT_LEN - 1]
            + bytes([four_oh_one["tags"]["certificate"], CERT_LEN - 1])
            + certificates["test_ca"][: CERT_LEN - 1],
        ),
        "invalid_response",
        "A certificate field shorter than 98 bytes is not a Keycard certificate.",
    )
    derived(
        "key_uid_length_31",
        select_response(four_oh_one, key_uid=KEY_UID[:31], certificate=certificates["test_ca"]),
        "invalid_response",
        "A key UID that is neither empty nor 32 bytes must be rejected.",
    )
    derived(
        "unsupported_version_0_4_1",
        select_response(four_oh_one, version=0x0401, certificate=certificates["test_ca"]),
        "unsupported_version",
        "Only 0x0400 is supported; a future version is not parsed on faith.",
        extra={"version": "0x0401"},
    )
    derived(
        "unsupported_version_0_3_0",
        select_response(four_oh_one, version=0x0300, certificate=certificates["test_ca"]),
        "unsupported_version",
        "A 3.x applet uses secure channel v1 and must not be treated as 4.0.",
        extra={"version": "0x0300"},
    )
    derived(
        "wrong_outer_tag",
        b"\xa5" + base[1:],
        "invalid_response",
        "The response must be the application information template.",
    )
    derived(
        "recovery_impossible",
        select_response(
            four_oh_one,
            certificate=public_key(replay_identity) + bytes([0x00] * 65),
        ),
        "invalid_certificate",
        "An all-zero signature cannot recover a CA key.",
    )
    derived(
        "truncated_4_0_last_byte",
        base_4_0[:-1],
        "invalid_response",
        "The 4.0 response with its last byte missing: the outer length now matches, "
        "but the certificate field no longer fits.",
        origin="initialized_applet_4_0",
    )

    return {
        "scope": (
            "Keycard Applet 4.0 / 4.0.1 SELECT response. Wire facts come from the pinned applet "
            "sources; certificates are real secp256k1 objects signed with the pinned official CLI "
            "test CA key or with public test-only labels."
        ),
        "generator": "test-vectors/keycard/generate-select-vectors.py",
        "sources": {
            "manifest": "sources.json",
            "verified": ["applet-4.0", "applet-4.0.1", "cli-keycard-cli-v4.0.1"],
        },
        "command": {
            "apdu": "00a4040009" + SELECT_AID.hex() + "00",
            "cla": "0x00",
            "ins": "0xa4",
            "p1": "0x04",
            "p2": "0x00",
            "data": SELECT_AID.hex(),
            "le": "0x00",
            "note": "ISO 7816-4 SELECT by DF name of AID a000000804000101 plus instance 1, Le = 0.",
        },
        "source_facts": {
            source_id: {
                "tags": {name: f"0x{value:02x}" for name, value in facts["tags"].items()},
                "version": f"0x{facts['version']:04x}",
                "key_uid_length": facts["key_uid_length"],
                "certificate_length": facts["certificate_length"],
                "capabilities": f"0x{facts['capabilities']:02x}",
                "status_bits": {
                    name: f"0x{value:02x}" for name, value in facts["status_bits"].items()
                },
                "outer_length_expression": facts["length_expression"],
                "outer_length_shortfall": facts["outer_length_shortfall"],
            }
            for source_id, facts in facts.items()
        },
        "certificates": {
            name: {
                "certificate": value.hex(),
                "identity_public_key": value[:33].hex(),
                "signature": value[33:97].hex(),
                "recovery_id": value[97],
            }
            for name, value in certificates.items()
        },
        "issuers": {
            "test_ca_public_key": public_key(test_ca_secret).hex(),
            "synthetic_issuer_public_key": public_key(synthetic_issuer).hex(),
            "synthetic_production_public_key": public_key(production_stand_in).hex(),
        },
        "responses": responses,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--cache-dir", type=Path, help="root of the pinned checkouts")
    parser.add_argument("output", nargs="?", type=Path, default=HERE / "select-vectors.json")
    arguments = parser.parse_args(argv)
    cache = arguments.cache_dir or ROOT / fixed_sources.DEFAULT_CACHE
    try:
        document = build(cache)
    except (GenerationError, fixed_sources.SourceError) as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 1
    text = json.dumps(document, indent=2, ensure_ascii=False) + "\n"
    arguments.output.write_text(text, encoding="utf-8")
    print(f"wrote {arguments.output} with {len(document['responses'])} SELECT responses")
    return 0


if __name__ == "__main__":
    sys.exit(main())
