"""Read and verify fixed external fixture sources.

This module is deliberately side-effect free on import. Callers provide both
repository and external-tool roots explicitly, so each existing consumer keeps
its own ``OMS_DEV_TOOLS`` default and historical checks do not read the current
policy unless ``check_current_policy`` is requested.
"""

from __future__ import annotations

import hashlib
import json
from collections.abc import Mapping as MappingABC
from pathlib import Path, PurePosixPath, PureWindowsPath
from typing import Any, Mapping, Optional, Union


PathLike = Union[str, Path]
Sources = Mapping[str, Any]


class SourceError(ValueError):
    """Raised when a fixed source manifest, path, digest, or policy is invalid."""


_MANIFEST_RELATIVE = Path("test-vectors/ian-coleman/sources.json")
_SHA256_LENGTH = 64


def _as_path(value: PathLike, label: str) -> Path:
    if isinstance(value, (str, Path)):
        return Path(value).resolve()
    raise SourceError(f"{label} must be a path")


def _read_json(path: Path, label: str) -> Mapping[str, Any]:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError) as exc:
        raise SourceError(f"cannot read {label}: {path}") from exc
    if not isinstance(value, dict):
        raise SourceError(f"{label} must be a JSON object")
    return value


def _require_mapping(value: Any, label: str) -> Mapping[str, Any]:
    if not isinstance(value, MappingABC):
        raise SourceError(f"{label} must be an object")
    return value


def _require_string(value: Any, label: str) -> str:
    if not isinstance(value, str) or not value:
        raise SourceError(f"{label} must be a non-empty string")
    return value


def _require_sha256(value: Any, label: str) -> str:
    digest = _require_string(value, label)
    if len(digest) != _SHA256_LENGTH or any(char not in "0123456789abcdef" for char in digest):
        raise SourceError(f"{label} must be a lowercase SHA-256 digest")
    return digest


def _relative_parts(value: Any, label: str, allow_parent: bool) -> tuple[str, ...]:
    text = _require_string(value, label)
    if "\\" in text or PureWindowsPath(text).is_absolute() or PurePosixPath(text).is_absolute():
        raise SourceError(f"{label} must be a relative POSIX path")
    parts = tuple(text.split("/"))
    if any(part in ("", ".") for part in parts):
        raise SourceError(f"{label} contains an ambiguous path component")
    if not allow_parent and ".." in parts:
        raise SourceError(f"{label} must not escape its root")
    return parts


def _resolve_under(root: PathLike, relative: Any, label: str, allow_parent: bool = False) -> Path:
    base = _as_path(root, f"{label} root")
    parts = _relative_parts(relative, label, allow_parent)
    candidate = (base.joinpath(*parts)).resolve(strict=False)
    try:
        candidate.relative_to(base)
    except ValueError as exc:
        raise SourceError(f"{label} escapes its root") from exc
    return candidate


def _resolve_cached_file(root: PathLike, relative: Any, label: str) -> Path:
    # Existing tool caches may link approved files into a shared cache outside
    # their root. Keep that behavior; verify_bundle/verify_wordlist check bytes.
    base = _as_path(root, f"{label} root")
    parts = _relative_parts(relative, label, allow_parent=False)
    return base.joinpath(*parts).resolve(strict=False)


def _existing_file(path: Path, label: str) -> Path:
    try:
        if not path.is_file():
            raise SourceError(f"{label} is not a regular file: {path}")
    except OSError as exc:
        raise SourceError(f"cannot inspect {label}: {path}") from exc
    return path


def _validate_wordlist_reference(value: Any) -> Mapping[str, Any]:
    reference = _require_mapping(value, "wordlist")
    _relative_parts(reference.get("source_manifest"), "wordlist.source_manifest", allow_parent=True)
    _require_string(reference.get("key"), "wordlist.key")
    _relative_parts(reference.get("relative_path"), "wordlist.relative_path", allow_parent=False)
    forbidden = {"sha256", "bytes", "commit", "identical_python_mnemonic_commit"}
    duplicated = sorted(forbidden.intersection(reference))
    if duplicated:
        raise SourceError("wordlist reference must not duplicate existing source identity")
    return reference


def _validate_sources(sources: Sources) -> Mapping[str, Any]:
    if not isinstance(sources, MappingABC):
        raise SourceError("sources must be a JSON object")
    if sources.get("schema") != "oms-ian-coleman-sources-v1":
        raise SourceError("unsupported Ian Coleman source manifest schema")
    tool = _require_mapping(sources.get("tool"), "tool")
    _require_string(tool.get("name"), "tool.name")
    _require_string(tool.get("version"), "tool.version")
    _require_string(tool.get("source"), "tool.source")
    bundle = _require_mapping(tool.get("bundle"), "tool.bundle")
    _relative_parts(bundle.get("relative_path"), "tool.bundle.relative_path", allow_parent=False)
    _require_sha256(bundle.get("sha256"), "tool.bundle.sha256")
    _validate_wordlist_reference(sources.get("wordlist"))
    policy = _require_mapping(sources.get("current_policy"), "current_policy")
    _relative_parts(policy.get("manifest"), "current_policy.manifest", allow_parent=False)
    _require_string(policy.get("key"), "current_policy.key")
    return sources


def _manifest_path(repo_root: PathLike) -> Path:
    root = _as_path(repo_root, "repository")
    return _existing_file(
        _resolve_under(root, _MANIFEST_RELATIVE.as_posix(), "source manifest"),
        "source manifest",
    )


def read_sources(repo_root: PathLike) -> dict[str, Any]:
    """Read and structurally validate the fixed Ian Coleman manifest.

    No environment variables, home-directory defaults, current policy, or
    external files are read by this function.
    """

    value = dict(_read_json(_manifest_path(repo_root), "source manifest"))
    _validate_sources(value)
    return value


def _sources_or_read(repo_root: Optional[PathLike], sources: Optional[Sources]) -> Mapping[str, Any]:
    if sources is not None:
        return _validate_sources(sources)
    if repo_root is None:
        raise SourceError("repository root is required when sources are omitted")
    return read_sources(repo_root)


def resolve_bundle(tool_root: PathLike, sources: Sources) -> Path:
    """Resolve the manifest's bundle path below the caller-provided tool root."""

    value = _validate_sources(sources)
    relative = value["tool"]["bundle"]["relative_path"]
    return _resolve_cached_file(tool_root, relative, "tool.bundle.relative_path")


def verify_bundle(tool_root: PathLike, sources: Sources) -> Path:
    """Verify the fixed bundle digest and return its resolved path."""

    value = _validate_sources(sources)
    bundle = _existing_file(resolve_bundle(tool_root, value), "Coleman bundle")
    expected = value["tool"]["bundle"]["sha256"]
    try:
        actual = hashlib.sha256(bundle.read_bytes()).hexdigest()
    except OSError as exc:
        raise SourceError(f"cannot read Coleman bundle: {bundle}") from exc
    if actual != expected:
        raise SourceError(f"Coleman bundle SHA-256 mismatch: expected {expected}, found {actual}")
    return bundle


def read_wordlist_source(repo_root: PathLike, sources: Optional[Sources] = None) -> dict[str, Any]:
    """Read the existing ``input/sources.json.wordlist`` record.

    The Coleman manifest only points to this record; it does not copy its
    commit, SHA-256, byte count, or license fields.
    """

    value = _sources_or_read(repo_root, sources)
    root = _as_path(repo_root, "repository")
    reference = value["wordlist"]
    source_manifest_relative = (
        _MANIFEST_RELATIVE.parent / reference["source_manifest"]
    ).as_posix()
    manifest = _resolve_under(
        root,
        source_manifest_relative,
        "wordlist.source_manifest",
        allow_parent=True,
    )
    source_data = _read_json(manifest, "wordlist source manifest")
    key = reference["key"]
    if key not in source_data:
        raise SourceError(f"wordlist source manifest has no {key!r} entry")
    wordlist = _require_mapping(source_data[key], "wordlist source")
    _require_sha256(wordlist.get("sha256"), "wordlist source.sha256")
    byte_count = wordlist.get("bytes")
    if not isinstance(byte_count, int) or byte_count < 0:
        raise SourceError("wordlist source.bytes must be a non-negative integer")
    _require_string(wordlist.get("identical_python_mnemonic_commit"), "wordlist source.commit")
    return dict(wordlist)


def resolve_wordlist(tool_root: PathLike, sources: Sources) -> Path:
    """Resolve the external wordlist path below the caller-provided tool root."""

    value = _validate_sources(sources)
    relative = value["wordlist"]["relative_path"]
    return _resolve_cached_file(tool_root, relative, "wordlist.relative_path")


def verify_wordlist(wordlist_path: PathLike, wordlist_source: Sources) -> Path:
    """Verify an existing input wordlist record against an explicit file path."""

    source = _require_mapping(wordlist_source, "wordlist source")
    expected = _require_sha256(source.get("sha256"), "wordlist source.sha256")
    byte_count = source.get("bytes")
    if not isinstance(byte_count, int) or byte_count < 0:
        raise SourceError("wordlist source.bytes must be a non-negative integer")
    path = _existing_file(_as_path(wordlist_path, "wordlist"), "wordlist")
    try:
        data = path.read_bytes()
    except OSError as exc:
        raise SourceError(f"cannot read wordlist: {path}") from exc
    actual = hashlib.sha256(data).hexdigest()
    if len(data) != byte_count:
        raise SourceError(f"wordlist byte count mismatch: expected {byte_count}, found {len(data)}")
    if actual != expected:
        raise SourceError(f"wordlist SHA-256 mismatch: expected {expected}, found {actual}")
    return path


def _lookup_dotted(value: Mapping[str, Any], key: str) -> Any:
    current: Any = value
    for part in key.split("."):
        if not part or not isinstance(current, dict) or part not in current:
            raise SourceError(f"current policy key not found: {key}")
        current = current[part]
    return current


def check_current_policy(repo_root: PathLike, sources: Optional[Sources] = None) -> str:
    """Explicitly require the current tool policy to match the fixed version.

    This is intentionally separate from all historical source and digest
    functions. A caller replaying old evidence must not invoke this gate unless
    it is testing the current policy.
    """

    value = _sources_or_read(repo_root, sources)
    root = _as_path(repo_root, "repository")
    policy = value["current_policy"]
    manifest = _existing_file(
        _resolve_under(root, policy["manifest"], "current_policy.manifest"),
        "current policy manifest",
    )
    data = _read_json(manifest, "current policy manifest")
    actual = _lookup_dotted(data, policy["key"])
    expected = value["tool"]["version"]
    if not isinstance(actual, str) or actual != expected:
        raise SourceError(
            f"current Coleman policy mismatch: expected {expected!r}, found {actual!r}"
        )
    return actual
