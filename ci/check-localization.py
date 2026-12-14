#!/usr/bin/env python3
"""Check Android locale resource parity and new hard-coded UI copy."""

from __future__ import annotations

import argparse
import collections
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import Path


DEFAULT_BASE = "8a4ff94e7cbf1201dbfb70f609489f617bf3d2ca"
ANDROID_RES = Path("app-android/src/main/res")
ANDROID_KOTLIN = Path("app-android/src/main/java")
DEFAULT_LOCALE = "values"
SUPPORTED_LOCALE = "values-b+zh+Hans"

VISIBLE_CALL = re.compile(
    r"\b(?:Text|Title|Sub|Body|Tiny|HintCard|Primary|Quiet|PreferenceRow|"
    r"KeyValue|showSnackbar|scanFailed|onNotice)\s*\(\s*(?:text\s*=\s*)?"
    r"\"((?:\\.|[^\"\\])*)\"|"
    r"\bcontentDescription\s*=\s*\"((?:\\.|[^\"\\])*)\"|"
    r"\b(?:message|notice|title|description)\s*=\s*\"((?:\\.|[^\"\\])*)\"|"
    r"Toast\.makeText\s*\([^,]+,\s*\"((?:\\.|[^\"\\])*)\"|"
    r"PublicScanResult\.Error\s*\(\s*\"((?:\\.|[^\"\\])*)\"|"
    r"RejectionView\s*\([^,]+,\s*\"((?:\\.|[^\"\\])*)\"",
    re.DOTALL,
)
PROTOCOL_OR_DATA = re.compile(
    r"^(?:P2PKH|P2SH|P2WPKH|P2WSH|P2TR|BIP(?:32|39|84|86|129)|"
    r"Keycard(?:\s+[0-9.]+)?|Satochip(?:\s+[0-9.]+)?|"
    r"sat|sats|sat/vB|BTC|vB|UR|BBQR|PSBT|PIN|PUK|AES-GCM|HMAC-SHA256)$"
)
FORMAT = re.compile(r"%(?:(\d+)\$)?([-#+ 0,(<]*)?(\d+)?(?:\.\d+)?([a-zA-Z%])")
LANGUAGE_SELF_NAMES = {"English", "简体中文"}


@dataclass(frozen=True)
class Resource:
    kind: str
    source: str
    values: dict[str, str]


def _text_content(element: ET.Element) -> str:
    """Flatten Android inline markup while preserving the text around it."""
    return "".join(element.itertext())


def _resource_files(resource_dir: Path) -> dict[str, dict[str, Resource]]:
    """Return translatable strings and plurals, keyed by locale and resource name."""
    result: dict[str, dict[str, Resource]] = {}
    if not resource_dir.is_dir():
        return result
    for folder in sorted(resource_dir.glob("values*")):
        if not folder.is_dir():
            continue
        locale = folder.name
        catalog = result.setdefault(locale, {})
        for source in sorted(folder.glob("*.xml")):
            try:
                root = ET.parse(source).getroot()
            except (ET.ParseError, OSError) as error:
                raise ValueError(f"{source}: cannot parse XML: {error}") from error
            for node in root:
                if node.tag not in {"string", "plurals"}:
                    continue
                name = node.attrib.get("name")
                if not name or node.attrib.get("translatable", "true").lower() == "false":
                    continue
                kind = node.tag
                if kind == "string":
                    content = _text_content(node)
                    values = {"string": content}
                else:
                    values = {
                        item.attrib.get("quantity", ""): _text_content(item)
                        for item in node.findall("item")
                    }
                if name in catalog:
                    raise ValueError(f"{source}: duplicate resource name {name!r} in {locale}")
                catalog[name] = Resource(kind, str(source), values)
    return result


def _format_arguments(value: str) -> collections.Counter[tuple[int, str]]:
    arguments: collections.Counter[tuple[int, str]] = collections.Counter()
    next_implicit = 1
    for match in FORMAT.finditer(value):
        conversion = match.group(4)
        if conversion == "%":
            continue
        position = int(match.group(1)) if match.group(1) else next_implicit
        if not match.group(1):
            next_implicit += 1
        # Android's String.format accepts s, d, f, x, c, and related Java conversions.
        kind = "d" if conversion in "doxX" else "f" if conversion in "eEfgGaA" else conversion.lower()
        arguments[(position, kind)] += 1
    return arguments


def validate_resources(resource_dir: Path) -> list[str]:
    """Validate default-English and Simplified Chinese resource catalogs."""
    problems: list[str] = []
    catalogs = _resource_files(resource_dir)
    english = catalogs.get(DEFAULT_LOCALE, {})
    chinese = catalogs.get(SUPPORTED_LOCALE, {})
    if not english and not chinese:
        return [f"{resource_dir}: missing default English resources in values/"]
    english_names = set(english)
    chinese_names = set(chinese)
    for name in sorted(english_names - chinese_names):
        problems.append(f"{SUPPORTED_LOCALE}: missing translation for {name}")
    for name in sorted(chinese_names - english_names):
        problems.append(f"{SUPPORTED_LOCALE}: resource {name} has no English default")
    for catalog in (english, chinese):
        for name, resource in catalog.items():
            for quantity, value in resource.values.items():
                if not value.strip():
                    problems.append(f"{resource.source}: empty translation for {name} ({quantity})")
    for name in sorted(english_names & chinese_names):
        en_resource = english[name]
        zh_resource = chinese[name]
        en_kind, en_path, en_quantities = en_resource.kind, en_resource.source, set(en_resource.values)
        zh_kind, zh_path, zh_quantities = zh_resource.kind, zh_resource.source, set(zh_resource.values)
        if en_kind != zh_kind:
            problems.append(f"{zh_path}: {name} uses {zh_kind}, expected {en_kind} from {en_path}")
            continue
        if en_kind == "plurals":
            en_values = en_resource.values
            zh_values = zh_resource.values
            if "other" not in en_quantities:
                problems.append(f"{en_path}: plurals {name} is missing quantity=\"other\"")
            if "other" not in zh_quantities:
                problems.append(f"{zh_path}: plurals {name} is missing quantity=\"other\"")
            quantities = (en_quantities | zh_quantities) - {"zero", "one", "two", "few", "many", "other"}
            if quantities:
                problems.append(f"{zh_path}: plurals {name} has invalid quantities {sorted(quantities)}")
            if "other" not in en_values or "other" not in zh_values:
                continue
            for quantity in sorted(en_quantities | zh_quantities):
                _validate_format_pair(problems, name, quantity, en_values.get(quantity, en_values["other"]),
                                      zh_values.get(quantity, zh_values["other"]), en_path, zh_path)
        else:
            en_values = en_resource.values
            zh_values = zh_resource.values
            _validate_format_pair(problems, name, "", en_values["string"], zh_values["string"], en_path, zh_path)
    return problems


def _validate_format_pair(
    problems: list[str], name: str, quantity: str, english: str, chinese: str, en_path: str, zh_path: str
) -> None:
    en_args = _format_arguments(english)
    zh_args = _format_arguments(chinese)
    if en_args != zh_args:
        suffix = f" ({quantity})" if quantity else ""
        problems.append(
            f"{zh_path}: {name}{suffix} format arguments {sorted(zh_args.elements())} "
            f"do not match English {sorted(en_args.elements())} in {en_path}"
        )


def hardcoded_copy_in_line(line: str, source_path: str = "") -> list[str]:
    """Find literal arguments in common user-visible Android/Kotlin calls."""
    found: list[str] = []
    matched_spans = set()
    for match in VISIBLE_CALL.finditer(line):
        matched_spans.add(match.span())
        value = next((part for part in match.groups() if part is not None), "")
        language_self_name = Path(source_path).name == "AppLanguage.kt" and value.strip() in LANGUAGE_SELF_NAMES
        if value and value.strip() and not language_self_name and not PROTOCOL_OR_DATA.fullmatch(value.strip()):
            found.append(value)
    # Domain state often supplies copy via when branches or intermediate variables.
    for match in re.finditer(r'"([^"\n]*[一-鿿][^"\n]*)"', line):
        value = match.group(1)
        if Path(source_path).name == "AppLanguage.kt" and value in LANGUAGE_SELF_NAMES:
            continue
        if not any(start <= match.start() < end for start, end in matched_spans):
            found.append(value)
    return found


def validate_new_hardcoded_copy(repo: Path, base_ref: str) -> list[str]:
    """Reject visible literal copy newly added since the documented baseline."""
    problems: list[str] = []
    repo = repo.resolve()
    output = subprocess.run(
        ["git", "ls-tree", "-r", "--name-only", base_ref, str(ANDROID_KOTLIN)],
        cwd=repo,
        text=True,
        capture_output=True,
        check=False,
    )
    if output.returncode:
        return [f"cannot read Kotlin baseline {base_ref}: {output.stderr.strip()}"]
    baseline_paths = set(output.stdout.splitlines())
    working_paths = {
        path.relative_to(repo).as_posix()
        for path in (repo / ANDROID_KOTLIN).rglob("*.kt")
        if path.is_file()
    }
    for relative in sorted(working_paths):
        path = repo / relative
        current = path.read_text(encoding="utf-8")
        if relative in baseline_paths:
            result = subprocess.run(
                ["git", "show", f"{base_ref}:{relative}"],
                cwd=repo,
                text=True,
                capture_output=True,
                check=False,
            )
            if result.returncode:
                problems.append(f"{relative}: cannot read baseline source")
                continue
            baseline = result.stdout
        else:
            baseline = ""
        old_copy = collections.Counter(hardcoded_copy_in_line(baseline, relative))
        new_copy = collections.Counter(hardcoded_copy_in_line(current, relative))
        for value, count in (new_copy - old_copy).items():
            for _ in range(count):
                problems.append(f"{relative}: added hard-coded UI text {value!r}")
    return problems


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", default=DEFAULT_BASE, help="Git baseline for existing source copy")
    parser.add_argument("--root", type=Path, default=Path.cwd(), help="repository root")
    arguments = parser.parse_args()
    problems = validate_resources(arguments.root / ANDROID_RES)
    problems.extend(validate_new_hardcoded_copy(arguments.root, arguments.base))
    if problems:
        print("Android localization checks failed:", file=sys.stderr)
        for problem in problems:
            print(f"- {problem}", file=sys.stderr)
        return 1
    print("Android localization resources and new UI copy passed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
