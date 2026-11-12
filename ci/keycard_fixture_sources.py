"""Read and verify the fixed Keycard protocol sources.

The manifest `test-vectors/keycard/sources.json` pins the Applet 4.0 / 4.0.1
commits, the official keycard-go SDK and keycard-cli versions, every file digest,
the licence of each source, and the production / test CA anchors. Loading a
fixture goes through this module: a commit, digest, version claim or anchor that
does not match is an error, never a warning.

The module is side-effect free on import. It never downloads anything: callers
pass an existing checkout root produced by `ci/fetch-keycard-upstream.sh`.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import subprocess
import sys
from pathlib import Path, PurePosixPath, PureWindowsPath
from typing import Any, Mapping

SCHEMA = "oms-keycard-sources-v1"
MANIFEST_RELATIVE = Path("test-vectors/keycard/sources.json")
REPO_ROOT = Path(__file__).resolve().parent.parent
CA_PUBLICATIONS = MANIFEST_RELATIVE.with_name("ca-publications.json")
DEFAULT_CACHE = Path("build/upstream-src/keycard")
SHA256_LENGTH = 64
COMMIT_LENGTH = 40
ANCHOR_HEX_LENGTH = 66
FORMS = ("hex_literal", "byte_array")
ANCHOR_STATUS = ("confirmed", "conflicting")
_HEX_BYTE = re.compile(r"0x([0-9a-fA-F]{2})")

class SourceError(ValueError):
    """A fixed source, digest, version claim or identity anchor is invalid."""


def _require_string(value: Any, label: str) -> str:
    if not isinstance(value, str) or not value:
        raise SourceError(f"{label} must be a non-empty string")
    return value


def _require_mapping(value: Any, label: str) -> Mapping[str, Any]:
    if not isinstance(value, Mapping):
        raise SourceError(f"{label} must be an object")
    return value


def _require_list(value: Any, label: str) -> list[Any]:
    if not isinstance(value, list) or not value:
        raise SourceError(f"{label} must be a non-empty array")
    return value


def _require_sha256(value: Any, label: str) -> str:
    digest = _require_string(value, label)
    if len(digest) != SHA256_LENGTH or any(char not in "0123456789abcdef" for char in digest):
        raise SourceError(f"{label} must be a lowercase SHA-256 digest")
    return digest


def _require_commit(value: Any, label: str) -> str:
    commit = _require_string(value, label)
    if len(commit) != COMMIT_LENGTH or any(char not in "0123456789abcdef" for char in commit):
        raise SourceError(f"{label} must be a full lowercase Git commit")
    return commit


def _relative_parts(value: Any, label: str) -> tuple[str, ...]:
    text = _require_string(value, label)
    if "\\" in text or PureWindowsPath(text).is_absolute() or PurePosixPath(text).is_absolute():
        raise SourceError(f"{label} must be a relative POSIX path")
    parts = tuple(text.split("/"))
    if any(part in ("", ".") for part in parts):
        raise SourceError(f"{label} contains an ambiguous path component")
    if ".." in parts:
        raise SourceError(f"{label} must not escape its root")
    return parts


def _anchor_bytes(hex_key: Any, label: str) -> bytes:
    text = _require_string(hex_key, label)
    if len(text) != ANCHOR_HEX_LENGTH or any(char not in "0123456789abcdef" for char in text):
        raise SourceError(f"{label} must be a lowercase 33-byte compressed public key")
    if not text.startswith(("02", "03")):
        raise SourceError(f"{label} must be a compressed secp256k1 public key")
    return bytes.fromhex(text)


def _source_by_id(sources: Mapping[str, Any], source_id: str) -> Mapping[str, Any]:
    for source in sources["sources"]:
        if source["id"] == source_id:
            return source
    raise SourceError(f"unknown source id: {source_id}")


def _declared_paths(source: Mapping[str, Any]) -> set[str]:
    return {item["path"] for item in source["files"]}


def _validate_reference(
    reference: Any, label: str, sources: Mapping[str, Any]
) -> Mapping[str, Any]:
    value = _require_mapping(reference, label)
    source = _source_by_id(sources, _require_string(value.get("source"), f"{label}.source"))
    path = _require_string(value.get("path"), f"{label}.path")
    if path not in _declared_paths(source):
        raise SourceError(f"{label}.path is not listed in its source: {path}")
    form = _require_string(value.get("form"), f"{label}.form")
    if form not in FORMS:
        raise SourceError(f"{label}.form must be one of {', '.join(FORMS)}")
    _require_string(value.get("name"), f"{label}.name")
    return value


def _validate_derivation(anchor: Mapping[str, Any], label: str, sources: Mapping[str, Any]) -> None:
    derivation = _validate_reference(anchor["derived_from"], f"{label}.derived_from", sources)
    if derivation.get("curve") != "secp256k1":
        raise SourceError(f"{label}.derived_from.curve must be secp256k1")
    if derivation.get("encoding") != "compressed":
        raise SourceError(f"{label}.derived_from.encoding must be compressed")


def validate(sources: Any) -> Mapping[str, Any]:
    if not isinstance(sources, Mapping):
        raise SourceError("manifest must be a JSON object")
    if sources.get("schema") != SCHEMA:
        raise SourceError("unsupported Keycard source manifest schema")
    _require_string(sources.get("scope"), "scope")
    _require_string(sources.get("cache_dir"), "cache_dir")
    _require_sha256(sources.get("ca_publications_sha256"), "ca_publications_sha256")

    seen_ids: set[str] = set()
    for index, source in enumerate(_require_list(sources.get("sources"), "sources")):
        label = f"sources[{index}]"
        value = _require_mapping(source, label)
        source_id = _require_string(value.get("id"), f"{label}.id")
        if source_id in seen_ids:
            raise SourceError(f"duplicate source id: {source_id}")
        seen_ids.add(source_id)
        for field in ("project", "repository", "tag", "license"):
            _require_string(value.get(field), f"{label}.{field}")
        _require_commit(value.get("commit"), f"{label}.commit")
        _relative_parts(value.get("cache_subdir"), f"{label}.cache_subdir")
        if "applet_version" in value:
            version = _require_string(value["applet_version"], f"{label}.applet_version")
            if not re.fullmatch(r"0x[0-9a-f]{4}", version):
                raise SourceError(f"{label}.applet_version must be 0xNNNN")
        seen_paths: set[str] = set()
        for file_index, item in enumerate(_require_list(value.get("files"), f"{label}.files")):
            file_label = f"{label}.files[{file_index}]"
            entry = _require_mapping(item, file_label)
            path = _require_string(entry.get("path"), f"{file_label}.path")
            _relative_parts(path, f"{file_label}.path")
            if path in seen_paths:
                raise SourceError(f"{label} lists {path} twice")
            seen_paths.add(path)
            _require_sha256(entry.get("sha256"), f"{file_label}.sha256")

    claim_ids: set[str] = set()
    claimed_sources: set[str] = set()
    for index, claim in enumerate(_require_list(sources.get("version_claims"), "version_claims")):
        label = f"version_claims[{index}]"
        value = _require_mapping(claim, label)
        claim_id = _require_string(value.get("id"), f"{label}.id")
        if claim_id in claim_ids:
            raise SourceError(f"duplicate version claim id: {claim_id}")
        claim_ids.add(claim_id)
        source = _source_by_id(sources, _require_string(value.get("source"), f"{label}.source"))
        path = _require_string(value.get("path"), f"{label}.path")
        if path not in _declared_paths(source):
            raise SourceError(f"{label}.path is not listed in its source: {path}")
        declaration = _require_string(value.get("contains"), f"{label}.contains")
        if source["id"] in claimed_sources:
            raise SourceError(f"duplicate version claim for {source['id']}")
        claimed_sources.add(source["id"])
        if "applet_version" in source:
            pattern = r"\bAPPLICATION_VERSION\s*=\s*(?:\(short\)\s*)?(0x[0-9a-f]{4})\b"
            match = re.search(pattern, declaration)
            if not match or match[1] != source["applet_version"]:
                raise SourceError(f"version claim {claim_id} does not match {source['id']}.applet_version")
    if missing := seen_ids - claimed_sources:
        raise SourceError("missing version claims for " + ", ".join(sorted(missing)))

    anchor_ids: set[str] = set()
    for index, anchor in enumerate(_require_list(sources.get("identity_anchors"), "identity_anchors")):
        label = f"identity_anchors[{index}]"
        value = _require_mapping(anchor, label)
        anchor_id = _require_string(value.get("id"), f"{label}.id")
        if anchor_id in anchor_ids:
            raise SourceError(f"duplicate identity anchor id: {anchor_id}")
        anchor_ids.add(anchor_id)
        status = _require_string(value.get("status"), f"{label}.status")
        if status not in ANCHOR_STATUS:
            raise SourceError(f"{label}.status must be one of {', '.join(ANCHOR_STATUS)}")
        _anchor_bytes(value.get("documented_public_key"), f"{label}.documented_public_key")
        _require_string(value.get("documentation"), f"{label}.documentation")
        if status == "conflicting":
            _require_string(value.get("conflict_note"), f"{label}.conflict_note")
            candidate = _require_mapping(value.get("candidate"), f"{label}.candidate")
            _require_string(candidate.get("publication"), f"{label}.candidate.publication")
            _anchor_bytes(candidate.get("public_key"), f"{label}.candidate.public_key")
        for ref_index, record in enumerate(_require_list(value.get("records"), f"{label}.records")):
            record_label = f"{label}.records[{ref_index}]"
            parsed = _validate_reference(record, record_label, sources)
            _anchor_bytes(parsed.get("public_key"), f"{record_label}.public_key")
        if "derived_from" in value:
            _validate_derivation(value, label, sources)
    return sources


def read_sources(repo_root: str | Path) -> dict[str, Any]:
    """Reads and structurally validates the manifest. Touches no checkout."""

    path = Path(repo_root).resolve().joinpath(*MANIFEST_RELATIVE.parts)
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError) as exc:
        raise SourceError(f"cannot read the Keycard source manifest: {path}") from exc
    return dict(validate(value))


def source_root(checkout_root: str | Path, source: Mapping[str, Any]) -> Path:
    """Returns the checkout directory of one source below the caller's root.

    `cache_subdir` already rejects absolute paths and `..`, so the result stays
    inside the root. Symlinked cache entries are allowed; their bytes still have
    to match the manifest.
    """

    base = Path(checkout_root).resolve()
    parts = _relative_parts(source["cache_subdir"], f"{source['id']}.cache_subdir")
    return base.joinpath(*parts)


def _read_text(path: Path, label: str) -> str:
    try:
        return path.read_text(encoding="utf-8")
    except (OSError, UnicodeError) as exc:
        raise SourceError(f"cannot read {label}: {path}") from exc


def verify_files(root: str | Path, source: Mapping[str, Any]) -> int:
    """Verifies every declared digest of one source. Returns the file count."""

    base = Path(root)
    for item in source["files"]:
        path = base.joinpath(*PurePosixPath(item["path"]).parts)
        try:
            data = path.read_bytes()
        except OSError as exc:
            raise SourceError(f"cannot read {source['id']}/{item['path']}") from exc
        actual = hashlib.sha256(data).hexdigest()
        if actual != item["sha256"]:
            raise SourceError(
                f"SHA-256 mismatch for {source['id']}/{item['path']}: "
                f"expected {item['sha256']}, found {actual}"
            )
    return len(source["files"])


def _git(root: Path, *arguments: str) -> str:
    try:
        result = subprocess.run(
            ["git", "-C", str(root), *arguments],
            capture_output=True,
            text=True,
            check=False,
        )
    except OSError as exc:
        raise SourceError("git is required to verify a Keycard source checkout") from exc
    if result.returncode != 0:
        raise SourceError(f"git {' '.join(arguments)} failed in {root}: {result.stderr.strip()}")
    return result.stdout.strip()


def verify_checkout(checkout_root: str | Path, source: Mapping[str, Any]) -> int:
    """Verifies the commit, a clean tree and every digest of one source."""

    root = source_root(checkout_root, source)
    if not (root / ".git").exists():
        raise SourceError(f"{source['id']} is not a git checkout: {root}")
    head = _git(root, "rev-parse", "HEAD")
    if head != source["commit"]:
        raise SourceError(
            f"commit mismatch for {source['id']}: expected {source['commit']}, found {head}"
        )
    if _git(root, "status", "--porcelain"):
        raise SourceError(f"{source['id']} has local changes in {root}")
    return verify_files(root, source)


def verify_version_claims(checkout_root: str | Path, sources: Mapping[str, Any]) -> int:
    """Requires every version claim to appear verbatim in its pinned file."""

    claims = sources["version_claims"]
    for claim in claims:
        source = _source_by_id(sources, claim["source"])
        path = source_root(checkout_root, source).joinpath(*PurePosixPath(claim["path"]).parts)
        text = _read_text(path, f"{source['id']}/{claim['path']}")
        if claim["contains"] not in text:
            raise SourceError(
                f"version claim {claim['id']} is missing from {source['id']}/{claim['path']}: "
                f"expected {claim['contains']!r}"
            )
    return len(claims)


def _hex_literal(text: str, name: str) -> bytes:
    pattern = re.compile(rf"\b{re.escape(name)}\b\s*=\s*\"([0-9a-fA-F]+)\"")
    values = {bytes.fromhex(match.group(1)) for match in pattern.finditer(text)}
    if not values:
        raise SourceError(f"hex literal {name} not found")
    if len(values) > 1:
        raise SourceError(f"hex literal {name} is declared with different values")
    return values.pop()


def _byte_array(text: str, name: str) -> bytes:
    pattern = re.compile(rf"\b{re.escape(name)}\b\s*=\s*(?:\[[^\]]*\][A-Za-z0-9_]*)?\s*\{{")
    matches = list(pattern.finditer(text))
    if not matches:
        raise SourceError(f"byte array {name} not found")
    values = set()
    for match in matches:
        end = text.find("}", match.end())
        if end < 0:
            raise SourceError(f"byte array {name} is not closed")
        values.add(bytes(int(byte, 16) for byte in _HEX_BYTE.findall(text[match.end() : end])))
    if len(values) > 1:
        raise SourceError(f"byte array {name} is declared with different values")
    return values.pop()


def declared_bytes(text: str, reference: Mapping[str, Any]) -> bytes:
    """Reads the bytes of a declared constant in either supported form."""

    if reference["form"] == "hex_literal":
        return _hex_literal(text, reference["name"])
    return _byte_array(text, reference["name"])


def _verify_test_ca(scalar: bytes, expected: bytes, name: str) -> None:
    if len(scalar) != 32:
        raise SourceError(f"{name} must be a 32-byte test scalar")
    try:
        subprocess.run(
            ["cargo", "run", "--quiet", "--offline", "--locked", "-p", "oms-signer-keycard",
             "--example", "verify_test_ca"],
            cwd=REPO_ROOT, input=scalar + expected, stderr=subprocess.PIPE, check=True,
        )
    except OSError as exc:
        raise SourceError("cargo is required to verify the Keycard test CA") from exc
    except subprocess.CalledProcessError as exc:
        if exc.returncode == 1:
            raise SourceError(f"test CA anchor does not derive from {name}") from exc
        detail = exc.stderr.decode(errors="replace").strip()
        raise SourceError(f"test CA verifier failed (exit {exc.returncode}): {detail}") from exc


def _read_ca_publications(repo_root: Path, sources: Mapping[str, Any]) -> Mapping[str, Any]:
    path = repo_root / CA_PUBLICATIONS
    try:
        data = path.read_bytes()
        if hashlib.sha256(data).hexdigest() != sources["ca_publications_sha256"]:
            raise SourceError("SHA-256 mismatch for Keycard CA publications")
        return _require_mapping(json.loads(data), "CA publications")
    except (OSError, UnicodeError, json.JSONDecodeError) as exc:
        raise SourceError(f"cannot read CA publications: {path}") from exc


def _verify_published_anchor(
    publications: Mapping[str, Any], url: str, anchor_id: str, expected: bytes
) -> None:
    record = _require_mapping(publications.get(url), f"CA publication {url}")
    actual = _anchor_bytes(record.get(anchor_id), f"{anchor_id} CA publication {url}")
    if actual != expected:
        raise SourceError(f"{anchor_id} CA anchor does not match the pinned publication: {url}")


def verify_identity_anchors(
    checkout_root: str | Path, sources: Mapping[str, Any], repo_root: Path = REPO_ROOT
) -> int:
    """Checks pinned publications, source constants, and the declared conflict."""
    publications = _read_ca_publications(repo_root, sources)
    anchors = sources["identity_anchors"]
    for anchor in anchors:
        documented = _anchor_bytes(
            anchor["documented_public_key"], f"{anchor['id']}.documented_public_key"
        )
        _verify_published_anchor(publications, anchor["documentation"], anchor["id"], documented)
        observed = {documented}
        for record in anchor["records"]:
            source = _source_by_id(sources, record["source"])
            path = source_root(checkout_root, source).joinpath(*PurePosixPath(record["path"]).parts)
            declared = _anchor_bytes(record["public_key"], f"{record['name']}.public_key")
            actual = declared_bytes(_read_text(path, f"{source['id']}/{record['path']}"), record)
            if actual != declared:
                raise SourceError(
                    f"{anchor['id']} CA anchor does not match {record['name']} in "
                    f"{source['id']}/{record['path']}: expected {declared.hex()}, "
                    f"found {actual.hex()}"
                )
            observed.add(actual)
        if anchor["status"] == "confirmed" and len(observed) != 1:
            raise SourceError(
                f"{anchor['id']} CA anchor is declared confirmed but reads "
                f"{len(observed)} different values: "
                + ", ".join(sorted(value.hex() for value in observed))
            )
        if anchor["status"] == "conflicting" and len(observed) < 2:
            raise SourceError(
                f"{anchor['id']} CA anchor is declared conflicting but every source "
                f"reads {documented.hex()}"
            )
        if anchor["status"] == "conflicting":
            candidate = anchor["candidate"]
            key = _anchor_bytes(candidate["public_key"], f"{anchor['id']} CA candidate")
            _verify_published_anchor(publications, candidate["publication"], anchor["id"], key)
            if key not in observed - {documented}:
                raise SourceError(f"{anchor['id']} CA candidate must match a conflicting source record")
        derivation = anchor.get("derived_from")
        if derivation is not None:
            source = _source_by_id(sources, derivation["source"])
            path = source_root(checkout_root, source).joinpath(
                *PurePosixPath(derivation["path"]).parts
            )
            secret = declared_bytes(
                _read_text(path, f"{source['id']}/{derivation['path']}"), derivation
            )
            _verify_test_ca(secret, documented, derivation["name"])
    return len(anchors)


def verify_all(
    checkout_root: str | Path,
    repo_root: str | Path | None = None,
    sources: Mapping[str, Any] | None = None,
) -> dict[str, int]:
    """Verifies every source, version claim and anchor. Raises on any mismatch."""

    if sources is None:
        if repo_root is None:
            raise SourceError("a repository root or an explicit manifest is required")
        sources = read_sources(repo_root)
    value = validate(sources)
    files = sum(verify_checkout(checkout_root, source) for source in value["sources"])
    return {
        "sources": len(value["sources"]),
        "files": files,
        "version_claims": verify_version_claims(checkout_root, value),
        "identity_anchors": verify_identity_anchors(checkout_root, value, Path(repo_root) if repo_root else REPO_ROOT),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--cache-dir", type=Path, help="root of the pinned checkouts")
    parser.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parent.parent)
    arguments = parser.parse_args(argv)
    cache = arguments.cache_dir or arguments.repo_root / DEFAULT_CACHE
    try:
        counts = verify_all(cache, repo_root=arguments.repo_root)
    except SourceError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 1
    print(
        f"Keycard sources verified in {cache}: {counts['sources']} sources, "
        f"{counts['files']} files, {counts['version_claims']} version claims, "
        f"{counts['identity_anchors']} CA anchors"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
