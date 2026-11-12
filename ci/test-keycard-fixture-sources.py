#!/usr/bin/env python3
"""Regression tests for the fixed Keycard source helper.

The repository manifest is validated in place; every
digest, version, anchor and commit check is exercised against synthetic trees in
temporary directories, so the suite runs without network access, without the
upstream cache and without touching a card. Test CA derivation uses the Rust library.
"""

import copy
import hashlib
import json
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "ci"))

import keycard_fixture_sources as helper
from keycard_fixture_sources import SourceError

SCHEMA = "oms-keycard-sources-v1"
TEST_CA = "025877220aaae6e54a6f974602d5995c0fe24a3ea7ddabd8644bec795b9da00743"
OTHER_CA = "029ab99ee1e7a71bdf45b3f9c58c99866ff1294d2c1e304e228a86e10c3343501c"
TEST_CA_SECRET = "a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6e7f8a9b0c1d2e3f4a5b6c7d8e9f0a1b2"
GENERATOR = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
PUBLICATION = "https://docs.keycard.tech/en/developers/apdu/overview#card-identity"
RELEASE = "https://status.app/blog/announcing-keycard-v2-enhanced-security-and-a-striking-new-look"
COMMIT = "0123456789abcdef0123456789abcdef01234567"


def go_byte_array(name: str, hex_key: str) -> str:
    bytes_text = ", ".join(f"0x{hex_key[index:index + 2]}" for index in range(0, len(hex_key), 2))
    return f"package demo\n\nvar {name} = [33]byte{{\n\t{bytes_text},\n}}\n"


def go_hex_literal(name: str, value: str, upper: bool = False) -> str:
    text = value.upper() if upper else value
    return f'package demo\n\nconst {name} = "{text}"\n'


def write(path: Path, data) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    if isinstance(data, str):
        path.write_text(data, encoding="utf-8")
    else:
        path.write_bytes(data)
    return path


def digest(data) -> str:
    if isinstance(data, str):
        data = data.encode()
    return hashlib.sha256(data).hexdigest()


def environment(base: Path, name: str) -> tuple[Path, dict]:
    """Creates a synthetic checkout with one source, one claim and two anchors."""

    cache = base / name / "cache"
    files = {
        "constants.go": go_byte_array("TestCAPublicKey", TEST_CA),
        "cmd/run.go": go_hex_literal("testCardCA", TEST_CA, upper=True),
        "cmd/ident.go": go_hex_literal("testCAKey", TEST_CA_SECRET),
        "version.go": "package demo\n\nconst APPLICATION_VERSION = 0x0400\n",
    }
    for relative, contents in files.items():
        write(cache / "demo-1.0" / relative, contents)
    manifest = {
        "schema": SCHEMA,
        "scope": "synthetic",
        "cache_dir": "unused",
        "ca_publications_sha256": digest((ROOT / helper.CA_PUBLICATIONS).read_bytes()),
        "sources": [
            {
                "id": "demo",
                "project": "demo",
                "repository": "https://example.invalid/demo.git",
                "tag": "1.0",
                "commit": COMMIT,
                "cache_subdir": "demo-1.0",
                "license": "MIT",
                "applet_version": "0x0400",
                "files": [
                    {"path": relative, "sha256": digest(contents)}
                    for relative, contents in files.items()
                ],
            }
        ],
        "version_claims": [
            {
                "id": "applet-version",
                "source": "demo",
                "path": "version.go",
                "contains": "const APPLICATION_VERSION = 0x0400",
            }
        ],
        "identity_anchors": [
            {
                "id": "test",
                "status": "confirmed",
                "documentation": PUBLICATION,
                "documented_public_key": TEST_CA,
                "records": [
                    {
                        "source": "demo",
                        "path": "constants.go",
                        "form": "byte_array",
                        "name": "TestCAPublicKey",
                        "public_key": TEST_CA,
                    },
                    {
                        "source": "demo",
                        "path": "cmd/run.go",
                        "form": "hex_literal",
                        "name": "testCardCA",
                        "public_key": TEST_CA,
                    },
                ],
                "derived_from": {
                    "source": "demo",
                    "path": "cmd/ident.go",
                    "form": "hex_literal",
                    "name": "testCAKey",
                    "curve": "secp256k1",
                    "encoding": "compressed",
                },
            }
        ],
    }
    return cache, manifest


def expect_error(name: str, message: str, function, *arguments):
    try:
        function(*arguments)
    except SourceError as exc:
        if message not in str(exc):
            raise SystemExit(f"{name}: unexpected error: {exc}") from exc
        print(f"PASS {name}")
    else:
        raise SystemExit(f"{name}: expected SourceError, none raised")


def expect_ok(name: str, function, *arguments):
    result = function(*arguments)
    print(f"PASS {name}")
    return result


def git_environment(base: Path, name: str) -> tuple[Path, dict]:
    """Creates the synthetic fixture as a committed Git checkout."""

    cache, manifest = environment(base, name)
    root = cache / "demo-1.0"
    identity = ["-c", "user.name=Pigeon Guard", "-c", "user.email=guard@example.invalid"]
    subprocess.run(["git", "init", "--quiet", str(root)], check=True)
    subprocess.run(["git", "-C", str(root), *identity, "add", "."], check=True)
    subprocess.run(
        ["git", "-C", str(root), *identity, "commit", "--quiet", "-m", "fixture"], check=True
    )
    manifest["sources"][0]["commit"] = subprocess.run(
        ["git", "-C", str(root), "rev-parse", "HEAD"], capture_output=True, text=True, check=True
    ).stdout.strip()
    return cache, manifest


def git_repository(base: Path, name: str) -> tuple[Path, str]:
    root = base / name / "demo-1.0"
    root.mkdir(parents=True)
    identity = ["-c", "user.name=Pigeon Guard", "-c", "user.email=guard@example.invalid"]
    subprocess.run(["git", "init", "--quiet", str(root)], check=True)
    write(root / "version.go", "package demo\n")
    subprocess.run(["git", "-C", str(root), *identity, "add", "."], check=True)
    subprocess.run(
        ["git", "-C", str(root), *identity, "commit", "--quiet", "-m", "fixture"], check=True
    )
    head = subprocess.run(
        ["git", "-C", str(root), "rev-parse", "HEAD"], capture_output=True, text=True, check=True
    ).stdout.strip()
    return root.parent, head


def main() -> None:
    sources = helper.read_sources(ROOT)
    ids = [source["id"] for source in sources["sources"]]
    print(f"PASS repository manifest: {len(ids)} sources, {len(sources['version_claims'])} claims")
    assert ids == ["applet-4.0", "applet-4.0.1", "sdk-keycard-go-v4.0.2", "cli-keycard-cli-v4.0.1"]
    assert all("license" in source for source in sources["sources"])

    missing_claim = copy.deepcopy(sources)
    missing_claim["version_claims"].pop()
    expect_error(
        "one missing source claim rejected", "missing version claims for",
        helper.validate, missing_claim,
    )

    # The documented production and test anchors must stay distinct, and the test
    # anchor must stay a confirmed statement so a divergence cannot pass silently.
    anchors = {anchor["id"]: anchor for anchor in sources["identity_anchors"]}
    assert anchors["production"]["status"] == "conflicting"
    assert anchors["production"]["conflict_note"]
    assert anchors["test"]["status"] == "confirmed"
    assert (
        anchors["production"]["documented_public_key"]
        != anchors["test"]["documented_public_key"]
    )
    print("PASS repository anchors: production conflict pinned, test anchor confirmed")

    # Known-answer test for the library-backed fixture verifier.
    helper._verify_test_ca((1).to_bytes(32, "big"), bytes.fromhex(GENERATOR), "generator")
    expect_error(
        "zero scalar rejected", "does not derive", helper._verify_test_ca,
        bytes(32), bytes.fromhex(GENERATOR), "zero",
    )
    expect_error(
        "short scalar rejected", "must be a 32-byte test scalar", helper._verify_test_ca,
        bytes(31), bytes.fromhex(GENERATOR), "short",
    )

    with tempfile.TemporaryDirectory(prefix="keycard-source-regressions-") as temp:
        base = Path(temp)

        cache, manifest = environment(base, "positive")
        counts = expect_ok(
            "plain synthetic checkout verifies", helper.verify_version_claims, cache, manifest
        )
        assert counts == 1
        expect_ok("synthetic anchors verify", helper.verify_identity_anchors, cache, manifest)
        assert helper.verify_files(cache / "demo-1.0", manifest["sources"][0]) == 4
        print("PASS synthetic digests verify")

        # Digests and missing files.
        tampered = cache / "demo-1.0" / "constants.go"
        original = tampered.read_bytes()
        tampered.write_bytes(original.replace(b"0x58", b"0x59", 1))
        expect_error(
            "tampered digest rejected",
            "SHA-256 mismatch",
            helper.verify_files,
            cache / "demo-1.0",
            manifest["sources"][0],
        )
        tampered.write_bytes(original)
        missing = cache / "demo-1.0" / "version.go"
        missing.unlink()
        expect_error(
            "missing file rejected",
            "cannot read",
            helper.verify_files,
            cache / "demo-1.0",
            manifest["sources"][0],
        )

        # Version claims.
        cache, manifest = environment(base, "versions")
        write(cache / "demo-1.0" / "version.go", "package demo\n\nconst APPLICATION_VERSION = 0x0401\n")
        expect_error(
            "diverging version claim rejected",
            "version claim applet-version is missing",
            helper.verify_version_claims,
            cache,
            manifest,
        )
        write(cache / "demo-1.0" / "version.go", "package demo\n")
        expect_error(
            "absent version claim rejected",
            "is missing",
            helper.verify_version_claims,
            cache,
            manifest,
        )

        for label, edit in (
            ("missing version claims", lambda value: value.pop("version_claims")),
            ("empty version claims", lambda value: value.update(version_claims=[])),
            ("different applet version", lambda value: value["sources"][0].update(applet_version="0x0401")),
        ):
            cache, manifest = git_environment(base, label)
            edit(manifest)
            expect_error(label, "version", helper.verify_all, cache, None, manifest)

        # Anchors.
        cache, manifest = environment(base, "anchors")
        write(cache / "demo-1.0" / "constants.go", go_byte_array("TestCAPublicKey", OTHER_CA))
        expect_error(
            "anchor byte-array mismatch rejected",
            "CA anchor does not match TestCAPublicKey",
            helper.verify_identity_anchors,
            cache,
            manifest,
        )
        cache, manifest = environment(base, "anchor-hex")
        write(cache / "demo-1.0" / "cmd/run.go", go_hex_literal("testCardCA", OTHER_CA))
        expect_error(
            "anchor hex-literal mismatch rejected",
            "CA anchor does not match testCardCA",
            helper.verify_identity_anchors,
            cache,
            manifest,
        )
        cache, manifest = environment(base, "anchor-missing")
        write(cache / "demo-1.0" / "constants.go", "package demo\n")
        expect_error(
            "absent anchor constant rejected",
            "byte array TestCAPublicKey not found",
            helper.verify_identity_anchors,
            cache,
            manifest,
        )
        cache, manifest = environment(base, "anchor-derivation")
        write(cache / "demo-1.0" / "cmd/ident.go", go_hex_literal("testCAKey", "01" * 32))
        expect_error(
            "wrong test CA private key rejected",
            "does not derive from testCAKey",
            helper.verify_identity_anchors,
            cache,
            manifest,
        )
        cache, manifest = environment(base, "confirmed")
        manifest["identity_anchors"][0]["records"][0]["public_key"] = OTHER_CA
        write(cache / "demo-1.0" / "constants.go", go_byte_array("TestCAPublicKey", OTHER_CA))
        expect_error(
            "confirmed anchor with two values rejected",
            "declared confirmed but reads 2 different values",
            helper.verify_identity_anchors,
            cache,
            manifest,
        )
        cache, manifest = environment(base, "conflicting")
        manifest["identity_anchors"][0]["status"] = "conflicting"
        manifest["identity_anchors"][0]["conflict_note"] = "synthetic"
        expect_error(
            "conflicting anchor without a divergence rejected",
            "declared conflicting but every source reads",
            helper.verify_identity_anchors,
            cache,
            manifest,
        )

        cache, manifest = environment(base, "production-conflict")
        anchor = manifest["identity_anchors"][0]
        anchor.update(
            id="production", status="conflicting", conflict_note="synthetic",
            documented_public_key=sources["identity_anchors"][0]["documented_public_key"],
            candidate={"publication": RELEASE, "public_key": OTHER_CA},
        )
        del anchor["derived_from"]
        anchor["records"][0]["public_key"] = OTHER_CA
        anchor["records"][1]["public_key"] = OTHER_CA
        write(cache / "demo-1.0" / "constants.go", go_byte_array("TestCAPublicKey", OTHER_CA))
        write(cache / "demo-1.0" / "cmd/run.go", go_hex_literal("testCardCA", OTHER_CA))
        expect_ok("pinned production conflict verifies", helper.verify_identity_anchors, cache, manifest)
        edited = copy.deepcopy(manifest)
        edited["identity_anchors"][0]["documented_public_key"] = GENERATOR
        expect_error(
            "different documentation key rejected", "does not match the pinned publication",
            helper.verify_identity_anchors, cache, edited,
        )
        edited = copy.deepcopy(manifest)
        edited["identity_anchors"][0]["candidate"]["public_key"] = GENERATOR
        expect_error(
            "different candidate rejected", "does not match the pinned publication",
            helper.verify_identity_anchors, cache, edited,
        )
        expect_error(
            "changed publication digest rejected", "SHA-256 mismatch",
            helper.verify_identity_anchors, cache, dict(manifest, ca_publications_sha256="0" * 64),
        )

        # Structural errors.
        def structural(name: str, message: str, mutate):
            _, manifest = environment(base, f"structure-{name}")
            broken = copy.deepcopy(manifest)
            mutate(broken)
            expect_error(name, message, helper.validate, broken)

        structural(
            "foreign schema rejected",
            "unsupported Keycard source manifest schema",
            lambda value: value.update({"schema": "oms-other-v1"}),
        )
        expect_error(
            "non-object manifest rejected",
            "manifest must be a JSON object",
            helper.validate,
            [],
        )
        structural(
            "duplicate source id rejected",
            "duplicate source id",
            lambda value: value["sources"].append(copy.deepcopy(value["sources"][0])),
        )
        structural(
            "unknown source in claim rejected",
            "unknown source id",
            lambda value: value["version_claims"][0].update({"source": "missing"}),
        )
        structural(
            "claim path outside its source rejected",
            "is not listed in its source",
            lambda value: value["version_claims"][0].update({"path": "other.go"}),
        )
        structural(
            "escaping cache subdir rejected",
            "must not escape its root",
            lambda value: value["sources"][0].update({"cache_subdir": "../outside"}),
        )
        structural(
            "absolute file path rejected",
            "must be a relative POSIX path",
            lambda value: value["sources"][0]["files"][0].update({"path": "/etc/passwd"}),
        )
        structural(
            "windows file path rejected",
            "must be a relative POSIX path",
            lambda value: value["sources"][0]["files"][0].update({"path": "dir\\file.go"}),
        )
        structural(
            "uppercase digest rejected",
            "must be a lowercase SHA-256 digest",
            lambda value: value["sources"][0]["files"][0].update({"sha256": "A" * 64}),
        )
        structural(
            "short commit rejected",
            "must be a full lowercase Git commit",
            lambda value: value["sources"][0].update({"commit": COMMIT[:8]}),
        )
        structural(
            "uncompressed anchor rejected",
            "must be a compressed secp256k1 public key",
            lambda value: value["identity_anchors"][0].update(
                {"documented_public_key": "04" + TEST_CA[2:]}
            ),
        )
        structural(
            "conflicting anchor without a note rejected",
            "conflict_note must be a non-empty string",
            lambda value: value["identity_anchors"][0].update({"status": "conflicting"}),
        )
        structural(
            "unknown anchor form rejected",
            "must be one of hex_literal, byte_array",
            lambda value: value["identity_anchors"][0]["records"][0].update({"form": "text"}),
        )

        # Commit and cleanliness gates against real Git repositories.
        checkout_root, head = git_repository(base, "git")
        _, manifest = environment(base, "git-manifest")
        manifest["sources"][0].update(
            {"commit": head, "files": [{"path": "version.go", "sha256": digest(b"package demo\n")}]}
        )
        assert helper.verify_checkout(checkout_root, manifest["sources"][0]) == 1
        print("PASS pinned commit verifies")
        manifest["sources"][0]["commit"] = COMMIT
        expect_error(
            "commit mismatch rejected",
            "commit mismatch for demo",
            helper.verify_checkout,
            checkout_root,
            manifest["sources"][0],
        )
        manifest["sources"][0]["commit"] = head
        write(checkout_root / "demo-1.0" / "dirty.go", "package demo\n")
        expect_error(
            "dirty checkout rejected",
            "has local changes",
            helper.verify_checkout,
            checkout_root,
            manifest["sources"][0],
        )
        (checkout_root / "demo-1.0" / "dirty.go").unlink()
        (checkout_root / "demo-1.0" / ".git").rename(checkout_root / "demo-1.0" / "git-backup")
        expect_error(
            "checkout without git rejected",
            "is not a git checkout",
            helper.verify_checkout,
            checkout_root,
            manifest["sources"][0],
        )

        # End-to-end entry point on a synthetic Git checkout.
        cache, manifest = git_environment(base, "end-to-end")
        counts = expect_ok("end-to-end verify_all", helper.verify_all, cache, None, manifest)
        assert counts == {
            "sources": 1,
            "files": 4,
            "version_claims": 1,
            "identity_anchors": 1,
        }, counts
        print(f"PASS end-to-end counts {counts}")

        manifest_file = base / "end-to-end" / "repo"
        write(
            manifest_file / "test-vectors/keycard/sources.json",
            json.dumps(manifest),
        )
        assert helper.read_sources(manifest_file)["schema"] == SCHEMA
        print("PASS manifest reads back from a repository root")

    print("All Keycard source regressions passed.")


if __name__ == "__main__":
    main()
