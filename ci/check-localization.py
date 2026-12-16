#!/usr/bin/env python3
"""Check registered Android locale resources and all hard-coded UI copy."""

from __future__ import annotations

import argparse
import collections
import re
import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable


ANDROID_RES = Path("app-android/src/main/res")
ANDROID_KOTLIN = Path("app-android/src/main/java")
APP_LANGUAGE_SOURCE = ANDROID_KOTLIN / "org/oms/signer/i18n/AppLanguage.kt"
ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
DEFAULT_LOCALE = "en"
EXPECTED_PRODUCT_LOCALES = frozenset({"en", "zh-Hans"})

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
BRAND_NAMES = {"Pigeon Signer"}
APP_LANGUAGE_ENTRY = re.compile(
    r'^\s*[A-Z][A-Z0-9_]*\s*\(\s*"([A-Za-z0-9]+(?:-[A-Za-z0-9]+)*)"\s*,\s*"([^"]+)"\s*\)',
    re.MULTILINE,
)
LOCALE_TAG = re.compile(r"^[A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8})*$")


@dataclass(frozen=True)
class Resource:
    kind: str
    source: str
    values: dict[str, str]


def locale_folder_for_tag(tag: str) -> str:
    """Map a registered BCP 47 tag to Android's values resource folder."""
    if not LOCALE_TAG.fullmatch(tag):
        raise ValueError(f"invalid registered locale tag {tag!r}")
    if tag == DEFAULT_LOCALE:
        return "values"
    parts = tag.split("-")
    if len(parts) == 1:
        return f"values-{tag.lower()}"
    return "values-b+" + "+".join(parts)


def locale_tag_for_folder(folder: str) -> str | None:
    """Return the language tag encoded by a locale-specific Android values folder."""
    if folder == "values":
        return DEFAULT_LOCALE
    if not folder.startswith("values-"):
        return None
    qualifier = folder.removeprefix("values-")
    if qualifier.startswith("b+"):
        tag = qualifier[2:].replace("+", "-")
        return tag if LOCALE_TAG.fullmatch(tag) else None
    if re.fullmatch(r"[a-z]{2,3}", qualifier):
        return qualifier
    legacy = re.fullmatch(r"([a-z]{2,3})-r([A-Z]{2})", qualifier)
    return f"{legacy.group(1)}-{legacy.group(2)}" if legacy else None


def registered_app_locales(source: Path) -> list[str]:
    """Read supported locale tags from the AppLanguage enum registry."""
    content = source.read_text(encoding="utf-8")
    enum = re.search(r"\benum\s+class\s+AppLanguage\b[^\{]*\{(?P<body>[\s\S]*?)^\}", content, re.MULTILINE)
    if enum is None:
        raise ValueError(f"{source}: AppLanguage enum registry not found")
    tags = APP_LANGUAGE_ENTRY.findall(enum.group("body"))
    locales = [tag for tag, _ in tags]
    if not locales:
        raise ValueError(f"{source}: AppLanguage enum has no locale entries")
    invalid = [tag for tag in locales if not LOCALE_TAG.fullmatch(tag)]
    if invalid:
        raise ValueError(f"{source}: invalid locale tags {invalid}")
    duplicates = sorted(tag for tag, count in collections.Counter(locales).items() if count > 1)
    if duplicates:
        raise ValueError(f"{source}: duplicate locale tags {duplicates}")
    return locales


def locale_filter_for_tag(tag: str) -> str:
    """Map a BCP 47 tag to the AGP localeFilters spelling."""
    if not LOCALE_TAG.fullmatch(tag):
        raise ValueError(f"invalid registered locale tag {tag!r}")
    return tag if "-" not in tag else "b+" + tag.replace("-", "+")


def _balanced_kotlin_block(source: str, name: str) -> str | None:
    """Extract a named Kotlin DSL block, ignoring braces inside comments and strings."""
    uncommented = _without_kotlin_comments(source)
    match = re.search(rf"\b{re.escape(name)}\s*\{{", uncommented)
    if match is None:
        return None
    opening = uncommented.find("{", match.start())
    depth = 1
    index = opening + 1
    state = "code"
    while index < len(uncommented):
        if state == "code":
            if uncommented.startswith('"""', index):
                state = "raw_string"
                index += 3
                continue
            if uncommented[index] == '"':
                state = "string"
            elif uncommented[index] == "'":
                state = "character"
            elif uncommented[index] == "{":
                depth += 1
            elif uncommented[index] == "}":
                depth -= 1
                if depth == 0:
                    return source[opening + 1:index]
        elif state == "string":
            if uncommented[index] == "\\":
                index += 2
                continue
            if uncommented[index] == '"':
                state = "code"
        elif state == "raw_string":
            if uncommented.startswith('"""', index):
                state = "code"
                index += 3
                continue
        elif state == "character":
            if uncommented[index] == "\\":
                index += 2
                continue
            if uncommented[index] == "'":
                state = "code"
        index += 1
    return None


def _parse_properties_value(path: Path, key: str) -> tuple[list[str], list[str]]:
    """Read a simple Java properties key while rejecting duplicate declarations."""
    try:
        lines = path.read_text(encoding="utf-8").splitlines()
    except OSError as error:
        return [], [f"{path}: cannot read resource locale defaults: {error}"]
    values: list[str] = []
    for number, line in enumerate(lines, start=1):
        stripped = line.lstrip()
        if not stripped or stripped.startswith(("#", "!")):
            continue
        match = re.match(rf"{re.escape(key)}\s*(?:=|:)\s*(.*?)\s*$", stripped)
        if match:
            values.append(match.group(1))
        elif re.match(rf"{re.escape(key)}(?:\s|$)", stripped):
            return values, [f"{path}:{number}: invalid {key} property"]
    return values, []


def validate_android_locale_configuration(repo: Path, app_locales: Iterable[str]) -> list[str]:
    """Require AGP's generated locale config to derive only from the app registry."""
    repo = repo.resolve()
    source_root = repo / "app-android/src"
    gradle_path = repo / "app-android/build.gradle.kts"
    properties_path = repo / "app-android/src/main/res/resources.properties"
    problems: list[str] = []
    locales = list(app_locales)
    if not locales or len(locales) != len(set(locales)):
        problems.append(f"{APP_LANGUAGE_SOURCE}: locale registry must be non-empty and unique")
        return problems
    try:
        expected_filters = [locale_filter_for_tag(tag) for tag in locales]
    except ValueError as error:
        return [str(error)]

    try:
        gradle_source = gradle_path.read_text(encoding="utf-8")
    except OSError as error:
        return [f"{gradle_path}: cannot read AGP locale configuration: {error}"]
    resources_block = _balanced_kotlin_block(gradle_source, "androidResources")
    if resources_block is None:
        problems.append(f"{gradle_path}: missing androidResources block")
    else:
        uncommented = _without_kotlin_comments(resources_block)
        generate_values = re.findall(r"\bgenerateLocaleConfig\s*=\s*(true|false)\b", uncommented)
        if generate_values != ["true"]:
            problems.append(f"{gradle_path}: androidResources.generateLocaleConfig must be set to true exactly once")
        filter_occurrences = list(re.finditer(r"\blocaleFilters\b", uncommented))
        filter_assignments = list(re.finditer(r"\blocaleFilters\s*\+=\s*listOf\s*\(([^)]*)\)", uncommented, re.DOTALL))
        filters: list[str] = []
        if len(filter_occurrences) != 1 or len(filter_assignments) != 1:
            problems.append(f"{gradle_path}: localeFilters must be declared once as localeFilters += listOf(...)")
        else:
            argument_text = filter_assignments[0].group(1)
            strings = re.findall(r'"([^"\\]*(?:\\.[^"\\]*)*)"', argument_text)
            remainder = re.sub(r'"[^"\\]*(?:\\.[^"\\]*)*"', "", argument_text)
            if re.sub(r"[\s,]", "", remainder):
                problems.append(f"{gradle_path}: localeFilters must contain only quoted locale tags")
            filters = [bytes(value, "utf-8").decode("unicode_escape") for value in strings]
            if len(filters) != len(set(filters)):
                problems.append(f"{gradle_path}: localeFilters contains duplicates")
            if filters != expected_filters:
                problems.append(
                    f"{gradle_path}: localeFilters must match AppLanguage in registry order "
                    f"(expected {expected_filters}, found {filters})"
                )

    defaults, property_problems = _parse_properties_value(properties_path, "unqualifiedResLocale")
    problems.extend(property_problems)
    if defaults != [DEFAULT_LOCALE]:
        problems.append(
            f"{properties_path}: unqualifiedResLocale must be {DEFAULT_LOCALE} exactly once "
            f"(found {defaults})"
        )
    for path in sorted(source_root.rglob("resources.properties")):
        if path != properties_path:
            problems.append(f"{path}: locale defaults must be declared only in src/main/res/resources.properties")

    if source_root.is_dir():
        for manifest_path in sorted(source_root.rglob("AndroidManifest.xml")):
            try:
                manifest = ET.parse(manifest_path).getroot()
            except (ET.ParseError, OSError) as error:
                problems.append(f"{manifest_path}: cannot parse manifest: {error}")
                continue
            for element in manifest.iter():
                if f"{{{ANDROID_NAMESPACE}}}localeConfig" in element.attrib:
                    problems.append(f"{manifest_path}: localeConfig must be generated by AGP, not declared in source")
                    break
        for xml_path in sorted(source_root.rglob("*.xml")):
            try:
                root = ET.parse(xml_path).getroot()
            except (ET.ParseError, OSError):
                continue
            if root.tag == "locale-config" or any(node.tag == "locale-config" for node in root.iter()):
                problems.append(f"{xml_path}: hand-authored <locale-config> is forbidden; AGP generates it")
    return problems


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


def validate_resources(resource_dir: Path, registered_locales: Iterable[str] | None = None) -> list[str]:
    """Validate the English default and every locale enabled in the app registry."""
    problems: list[str] = []
    folders = _resource_files(resource_dir)
    if registered_locales is None:
        locales = [
            tag for folder in folders
            if (tag := locale_tag_for_folder(folder)) is not None
        ]
    else:
        locales = list(registered_locales)
    if DEFAULT_LOCALE not in locales:
        problems.append(f"{resource_dir}: AppLanguage must register the English default ({DEFAULT_LOCALE})")
        locales.insert(0, DEFAULT_LOCALE)
    duplicates = sorted(tag for tag, count in collections.Counter(locales).items() if count > 1)
    if duplicates:
        problems.append(f"{resource_dir}: duplicate registered locales {duplicates}")
    invalid = sorted(tag for tag in locales if not LOCALE_TAG.fullmatch(tag))
    if invalid:
        problems.append(f"{resource_dir}: invalid registered locale tags {invalid}")
        locales = [tag for tag in locales if LOCALE_TAG.fullmatch(tag)]

    expected_folders: dict[str, str] = {}
    for tag in locales:
        folder = locale_folder_for_tag(tag)
        if folder in expected_folders and expected_folders[folder] != tag:
            problems.append(f"{resource_dir}: locales {expected_folders[folder]} and {tag} share {folder}")
        expected_folders[folder] = tag
    actual_folders = {
        folder for folder in folders
        if locale_tag_for_folder(folder) is not None
    }
    for folder in sorted(actual_folders - set(expected_folders)):
        tag = locale_tag_for_folder(folder)
        problems.append(f"{folder}: locale {tag} has resources but is not registered")
    for folder in sorted(set(expected_folders) - actual_folders):
        problems.append(f"{folder}: registered locale {expected_folders[folder]} has no resources")

    catalogs = {
        tag: folders.get(folder, {})
        for folder, tag in expected_folders.items()
    }
    english = catalogs.get(DEFAULT_LOCALE, {})
    if not english:
        problems.append(f"{resource_dir}: missing default English resources in values/")

    for catalog in catalogs.values():
        for name, resource in catalog.items():
            for quantity, value in resource.values.items():
                if not value.strip():
                    problems.append(f"{resource.source}: empty translation for {name} ({quantity})")

    english_names = set(english)
    for locale in sorted(tag for tag in catalogs if tag != DEFAULT_LOCALE):
        translated = catalogs[locale]
        translated_names = set(translated)
        for name in sorted(english_names - translated_names):
            problems.append(f"{locale_folder_for_tag(locale)}: missing translation for {name}")
        for name in sorted(translated_names - english_names):
            problems.append(f"{locale_folder_for_tag(locale)}: resource {name} has no English default")
        for name in sorted(english_names & translated_names):
            en_resource = english[name]
            translated_resource = translated[name]
            en_kind, en_path = en_resource.kind, en_resource.source
            locale_path = translated_resource.source
            if en_kind != translated_resource.kind:
                problems.append(f"{locale_path}: {name} uses {translated_resource.kind}, expected {en_kind} from {en_path}")
                continue
            if en_kind == "plurals":
                en_values = en_resource.values
                translated_values = translated_resource.values
                en_quantities = set(en_values)
                translated_quantities = set(translated_values)
                if "other" not in en_quantities:
                    problems.append(f"{en_path}: plurals {name} is missing quantity=\"other\"")
                if "other" not in translated_quantities:
                    problems.append(f"{locale_path}: plurals {name} is missing quantity=\"other\"")
                quantities = (en_quantities | translated_quantities) - {"zero", "one", "two", "few", "many", "other"}
                if quantities:
                    problems.append(f"{locale_path}: plurals {name} has invalid quantities {sorted(quantities)}")
                if "other" not in en_values or "other" not in translated_values:
                    continue
                for quantity in sorted(en_quantities | translated_quantities):
                    _validate_format_pair(
                        problems, name, quantity,
                        en_values.get(quantity, en_values["other"]),
                        translated_values.get(quantity, translated_values["other"]),
                        en_path, locale_path,
                    )
            else:
                _validate_format_pair(
                    problems, name, "", en_resource.values["string"],
                    translated_resource.values["string"], en_path, locale_path,
                )
    return problems


def _validate_format_pair(
    problems: list[str], name: str, quantity: str, english: str, translated: str, en_path: str, locale_path: str
) -> None:
    en_args = _format_arguments(english)
    translated_args = _format_arguments(translated)
    if en_args != translated_args:
        suffix = f" ({quantity})" if quantity else ""
        problems.append(
            f"{locale_path}: {name}{suffix} format arguments {sorted(translated_args.elements())} "
            f"do not match English {sorted(en_args.elements())} in {en_path}"
        )


def _without_kotlin_comments(source: str) -> str:
    """Mask Kotlin comments without changing string literals or source offsets."""
    chars = list(source)
    state = "code"
    block_depth = 0
    index = 0
    while index < len(source):
        if state == "code":
            if source.startswith("//", index):
                state = "line_comment"
                chars[index] = chars[index + 1] = " "
                index += 2
                continue
            if source.startswith("/*", index):
                state = "block_comment"
                block_depth = 1
                chars[index] = chars[index + 1] = " "
                index += 2
                continue
            if source.startswith('"""', index):
                state = "raw_string"
                index += 3
                continue
            if source[index] == '"':
                state = "string"
            elif source[index] == "'":
                state = "character"
        elif state == "line_comment":
            if source[index] == "\n":
                state = "code"
            else:
                chars[index] = " "
        elif state == "block_comment":
            if source.startswith("/*", index):
                block_depth += 1
                chars[index] = chars[index + 1] = " "
                index += 2
                continue
            if source.startswith("*/", index):
                block_depth -= 1
                chars[index] = chars[index + 1] = " "
                index += 2
                if block_depth == 0:
                    state = "code"
                continue
            if source[index] != "\n":
                chars[index] = " "
        elif state == "string":
            if source[index] == "\\":
                index += 2
                continue
            if source[index] == '"':
                state = "code"
        elif state == "raw_string":
            if source.startswith('"""', index):
                state = "code"
                index += 3
                continue
        elif state == "character":
            if source[index] == "\\":
                index += 2
                continue
            if source[index] == "'":
                state = "code"
        index += 1
    return "".join(chars)


def _is_language_neutral_display(value: str) -> bool:
    """Allow data-only formatting literals and fixed technical terms."""
    remaining = re.sub(r"\$\{[^}]*\}|\$[A-Za-z_]\w*", "", value).strip()
    if not remaining or not re.search(r"[A-Za-z一-鿿]", remaining):
        return True
    if remaining in BRAND_NAMES or PROTOCOL_OR_DATA.fullmatch(remaining):
        return True
    return bool(re.fullmatch(r"\d+[- ]bit", remaining))


def hardcoded_copy_in_line(line: str, source_path: str = "") -> list[str]:
    """Find visible literal copy without treating comments or data formatting as UI text."""
    line = _without_kotlin_comments(line)
    found: list[str] = []
    matched_spans = set()
    for match in VISIBLE_CALL.finditer(line):
        matched_spans.add(match.span())
        value = next((part for part in match.groups() if part is not None), "")
        language_self_name = Path(source_path).name == "AppLanguage.kt" and value.strip() in LANGUAGE_SELF_NAMES
        if value and value.strip() and not language_self_name and not _is_language_neutral_display(value):
            found.append(value)
    # Domain state often supplies copy via when branches or intermediate variables.
    for match in re.finditer(r'"([^"\n]*[一-鿿][^"\n]*)"', line):
        value = match.group(1)
        if Path(source_path).name == "AppLanguage.kt" and value in LANGUAGE_SELF_NAMES:
            continue
        if not any(start <= match.start() < end for start, end in matched_spans):
            found.append(value)
    return found


def validate_hardcoded_copy(repo: Path) -> list[str]:
    """Reject visible literal copy anywhere in the current Android Kotlin source."""
    problems: list[str] = []
    repo = repo.resolve()
    source_root = repo / ANDROID_KOTLIN
    if not source_root.is_dir():
        return [f"{source_root}: Android Kotlin source directory not found"]
    for path in sorted(source_root.rglob("*.kt")):
        if not path.is_file():
            continue
        relative = path.relative_to(repo).as_posix()
        current = path.read_text(encoding="utf-8")
        for value in hardcoded_copy_in_line(current, relative):
            problems.append(f"{relative}: hard-coded UI text {value!r}")
    return problems


def validate_product_locale_registry(locales: Iterable[str]) -> list[str]:
    """Keep the current product registration aligned with its two-language contract."""
    actual = frozenset(locales)
    if actual == EXPECTED_PRODUCT_LOCALES:
        return []
    return [
        "AppLanguage product registry must contain exactly English and Simplified Chinese "
        f"({sorted(EXPECTED_PRODUCT_LOCALES)}), found {sorted(actual)}"
    ]


def validate_registered_resources(repo: Path) -> list[str]:
    """Validate production resources, generated system registration, and app language registry."""
    try:
        locales = registered_app_locales(repo / APP_LANGUAGE_SOURCE)
    except (OSError, ValueError) as error:
        return [str(error)]
    problems = validate_product_locale_registry(locales)
    problems.extend(validate_resources(repo / ANDROID_RES, locales))
    problems.extend(validate_android_locale_configuration(repo, locales))
    return problems


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path.cwd(), help="repository root")
    arguments = parser.parse_args()
    problems = validate_registered_resources(arguments.root)
    problems.extend(validate_hardcoded_copy(arguments.root))
    if problems:
        print("Android localization checks failed:", file=sys.stderr)
        for problem in problems:
            print(f"- {problem}", file=sys.stderr)
        return 1
    print("Android localization resources and hard-coded UI copy passed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
