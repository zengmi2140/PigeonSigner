#!/usr/bin/env python3
"""Read-only documentation consistency check: links, anchors, scripts, and key facts."""

from collections import Counter
import hashlib
import importlib.util
from pathlib import Path
import re
import subprocess
import sys
from urllib.parse import unquote
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent.parent

LINK_RE = re.compile(r"!?\[[^\]]*\]\(([^)]+)\)")
HEADING_RE = re.compile(r"^#{1,6}\s+(.*)$")
SCRIPT_PATH_RE = re.compile(
    r"(?<![A-Za-z0-9_./*-])(?:\./)?((?:ci|scripts)/[A-Za-z0-9_.-]+\.(?:py|sh|java))(?![A-Za-z0-9_./*-])"
)
BACKTICK_CRATE_RE = re.compile(r"`([a-z0-9][a-z0-9_-]*)`")
EXTERNAL_PREFIXES = ("http://", "https://", "mailto:", "conversation://", "sidecar://", "file://")
STRIP_PUNCT = set("，。；：、（）()【】《》“”\"'‘’·／/!?！？,.:;")


def load_module(name: str, rel_path: str):
    path = ROOT / rel_path
    spec = importlib.util.spec_from_file_location(name, path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load {rel_path}")
    mod = importlib.util.module_from_spec(spec)
    sys.modules[name] = mod
    spec.loader.exec_module(mod)
    return mod


def markdown_files() -> list[str]:
    out = subprocess.check_output(
        ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard", "--", "*.md"],
        cwd=ROOT,
    )
    return sorted({name for name in out.decode("utf-8").split("\0") if name})


def slugify(text: str) -> str:
    text = re.sub(r"\[([^\]]+)\]\([^)]+\)", r"\1", text)
    text = text.replace("`", "")
    text = text.strip().lower()
    chars = []
    for ch in text:
        if ch in STRIP_PUNCT:
            continue
        if ch.isalnum() or ch in (" ", "-", "_") or ord(ch) > 127:
            chars.append(ch)
    return re.sub(r"\s+", "-", "".join(chars))


def collect_anchors(text: str) -> set[str]:
    counts: Counter[str] = Counter()
    anchors: set[str] = set()
    in_code = False
    for line in text.splitlines():
        if line.strip().startswith("```"):
            in_code = not in_code
            continue
        if in_code:
            continue
        m = HEADING_RE.match(line)
        if not m:
            continue
        base = slugify(m.group(1))
        idx = counts[base]
        counts[base] += 1
        anchors.add(base if idx == 0 else f"{base}-{idx}")
    return anchors


def extract_section(text: str, heading: str) -> str:
    lines = text.splitlines()
    level = len(heading) - len(heading.lstrip("#"))
    start = None
    for i, line in enumerate(lines):
        if line.strip() == heading:
            start = i + 1
            break
    if start is None:
        return ""
    out = []
    for line in lines[start:]:
        m = re.match(r"^(#{1,6})\s+", line)
        if m and len(m.group(1)) <= level:
            break
        out.append(line)
    return "\n".join(out)


ROOT_TRANSLATIONS = {
    "CONTRIBUTING.md": "CONTRIBUTING.zh-CN.md",
    "SECURITY.md": "SECURITY.zh-CN.md",
}
PUBLIC_LINKS = (
    "TERMS.md", "PRIVACY.md", *ROOT_TRANSLATIONS,
    "docs/zh-CN/development/testing/evidence.md", "docs/zh-CN/development/testing/release-testing.md", "docs/zh-CN/development/quick-start.md",
    "docs/zh-CN/development/reproducible-builds.md",
)
WARNINGS = {
    "README.md": ("not undergone an independent security audit", "written by AI", "loss of funds", "only small amounts"),
    "README.zh-CN.md": ("未经独立安全审计", "主要由 AI 编写", "资金损失", "小额资金"),
}


def check_readme(name, text, errors):
    warning = " ".join(line for line in text.splitlines() if line.startswith(">"))
    for phrase in WARNINGS[name]:
        if phrase not in warning:
            errors.append(f"{name}: review safety warning: missing {phrase!r}")
    links = {unquote(link.split("#")[0]) for link in LINK_RE.findall(text)}
    for target in PUBLIC_LINKS:
        if name == "README.md":
            target = target.replace("docs/zh-CN/", "docs/en/")
        else:
            target = ROOT_TRANSLATIONS.get(target, target)
        if target not in links:
            errors.append(f"{name}: missing navigation to {target}")
    wrong_prefix = "docs/zh-CN/" if name == "README.md" else "docs/en/"
    wrong_root = set(ROOT_TRANSLATIONS.values()) if name == "README.md" else set(ROOT_TRANSLATIONS.keys())
    for link in sorted(links):
        if link.startswith(wrong_prefix) or link in wrong_root:
            errors.append(f"{name}: unexpected wrong-language link to {link}")


def check_policy(name, xml, errors):
    try:
        resources = ET.fromstring(xml)
    except ET.ParseError as exc:
        errors.append(f"{name}: {exc}")
        return
    for key in ("help_terms_risk", "help_privacy_collection"):
        if not resources.findtext(f"string[@name='{key}']", "").strip():
            errors.append(f"{name}: missing policy resource {key}")


def check_evidence(text, errors):
    # Shallow CI checkouts can validate syntax but lack historical commits.
    shallow = subprocess.check_output(["git", "rev-parse", "--is-shallow-repository"], cwd=ROOT).strip()
    for oid in sorted(set(re.findall(r"(?:基线|提交)\s*`([^`]+)`", text))):
        if not re.fullmatch(r"[0-9a-f]{7,40}", oid):
            errors.append(f"evidence.md: invalid commit ID {oid}")
        elif shallow == b"false" and subprocess.run(
            ["git", "rev-parse", "--verify", "--quiet", f"{oid}^{{commit}}"],
            cwd=ROOT, stdout=subprocess.DEVNULL,
        ).returncode:
            errors.append(f"evidence.md: unknown commit {oid}")


def check_apks(project, gradle, guide, errors):
    versions = re.search(r'versionName\s*=\s*if\s*\([^)]+\)\s*"([^"]+)"\s*else\s*"([^"]+)"', gradle)
    suffix = re.search(r'versionNameSuffix\s*=\s*"([^"]+)"', gradle)
    if not project or not versions or not suffix:
        errors.append("cannot determine APK name or build variants from Gradle")
        return
    special, base = versions.groups()
    for value in (f"debug/{project}-debug.apk", f"release/{project}-release-unsigned.apk",
                  f"{project}-release.apk", special, base + suffix.group(1)):
        if value not in guide:
            errors.append(f"release-testing.md: missing Gradle artifact or version {value}")


def check_key_facts(errors: list[str]) -> int:
    checked = 0

    # Fact 1: Rust direct-dependency whitelist crates in docs/zh-CN/03-architecture.md vs ci/check-deps.py
    checked += 1
    deps_mod = load_module("oms_check_deps", "ci/check-deps.py")
    expected_crates = set(deps_mod.WHITELIST.keys())
    arch_path = ROOT / "docs/zh-CN/03-architecture.md"
    arch_section = extract_section(arch_path.read_text(encoding="utf-8"), "### 6.1 Rust 直接依赖白名单")
    if not arch_section:
        errors.append("docs/zh-CN/03-architecture.md: missing section `### 6.1 Rust 直接依赖白名单`")
    else:
        doc_crates: set[str] = set()
        for line in arch_section.splitlines():
            s = line.strip()
            if not s.startswith("|"):
                continue
            cols = [c.strip() for c in s.strip("|").split("|")]
            if not cols or cols[0] in ("crate", "---") or set(cols[0]) <= {"-", " "}:
                continue
            doc_crates.update(BACKTICK_CRATE_RE.findall(cols[0]))
        missing = sorted(expected_crates - doc_crates)
        extra = sorted(doc_crates - expected_crates)
        if missing:
            errors.append(
                f"docs/zh-CN/03-architecture.md: whitelist missing crate(s) from ci/check-deps.py: {', '.join(missing)}"
            )
        if extra:
            errors.append(
                f"docs/zh-CN/03-architecture.md: whitelist lists extra crate(s) not in ci/check-deps.py: {', '.join(extra)}"
            )

    # Fact 2: Product locales and resource folders in android-localization.md vs ci/check-localization.py
    checked += 1
    loc_mod = load_module("oms_check_localization", "ci/check-localization.py")
    loc_path = ROOT / "docs/zh-CN/development/android-localization.md"
    loc_text = loc_path.read_text(encoding="utf-8")
    sec1 = extract_section(loc_text, "## 1. 语言选择与系统回退契约")
    sec2 = extract_section(loc_text, "## 2. 资源与接入")
    if not sec1 or not sec2:
        errors.append("docs/zh-CN/development/android-localization.md: missing §1 or §2 section for locale fact check")
    else:
        for name in sorted(loc_mod.LANGUAGE_SELF_NAMES):
            if name not in sec1:
                errors.append(
                    f"docs/zh-CN/development/android-localization.md: §1 missing product language self-name `{name}`"
                )
        for tag in sorted(loc_mod.EXPECTED_PRODUCT_LOCALES):
            folder = loc_mod.locale_folder_for_tag(tag)
            if f"{folder}/" not in sec2:
                errors.append(
                    f"docs/zh-CN/development/android-localization.md: §2 missing locale resource folder `{folder}/` for `{tag}`"
                )

    # Fact 3: Android applicationId and testApplicationId in release & device acceptance docs
    checked += 1
    pkg_id = (ROOT / "ci/android-package-id.txt").read_text(encoding="utf-8").strip()
    test_pkg_id = f"{pkg_id}.test"
    for rel in (
        "docs/zh-CN/development/testing/release-testing.md",
        "docs/zh-CN/development/testing/android-device-testing.md",
    ):
        text = (ROOT / rel).read_text(encoding="utf-8")
        for expected in (pkg_id, test_pkg_id):
            if expected not in text:
                errors.append(f"{rel}: missing package id `{expected}` from ci/android-package-id.txt")

    for name in WARNINGS:
        check_readme(name, (ROOT / name).read_text(encoding="utf-8"), errors)
    for tag in sorted(loc_mod.EXPECTED_PRODUCT_LOCALES):
        folder = loc_mod.locale_folder_for_tag(tag)
        path = ROOT / "app-android/src/main/res" / folder / "strings_help.xml"
        check_policy(path.relative_to(ROOT), path.read_text(encoding="utf-8"), errors)

    testing = ROOT / "docs/zh-CN/development/testing"
    check_evidence((testing / "evidence.md").read_text(encoding="utf-8"), errors)
    settings = (ROOT / "app-android/settings.gradle.kts").read_text(encoding="utf-8")
    project = re.search(r'rootProject[.]name\s*=\s*"([^"]+)"', settings)
    check_apks(project.group(1) if project else None,
               (ROOT / "app-android/build.gradle.kts").read_text(encoding="utf-8"),
               (testing / "release-testing.md").read_text(encoding="utf-8"), errors)
    return checked + 4


def check_translations(documents: dict[str, str], errors: list[str]) -> None:
    pairs = dict(ROOT_TRANSLATIONS)
    for name in documents:
        if name.startswith("docs/zh-CN/"):
            pairs[name.replace("docs/zh-CN/", "docs/en/", 1)] = name
        elif name.startswith("docs/en/"):
            pairs[name] = name.replace("docs/en/", "docs/zh-CN/", 1)

    for target, source in pairs.items():
        if target not in documents:
            if source in documents:
                print(f"WARN: missing translation: {target}", file=sys.stderr)
            continue
        if source not in documents:
            errors.append(f"{target}: missing source {source}")
            continue
        first_line = documents[target].partition("\n")[0]
        header = re.fullmatch(r"<!-- source-sha256: ([0-9a-f]{64}) -->", first_line)
        if not header:
            errors.append(f"{target}: invalid source-sha256 header")
        elif header[1] != hashlib.sha256((ROOT / source).read_bytes()).hexdigest():
            print(f"WARN: outdated translation: {target}", file=sys.stderr)


def main() -> int:
    md_files = markdown_files()
    errors: list[str] = []
    documents: dict[str, str] = {}
    for rel in md_files:
        try:
            documents[rel] = (ROOT / rel).read_text(encoding="utf-8")
        except (OSError, UnicodeError) as exc:
            errors.append(f"{rel}: cannot read Markdown: {exc}")

    anchor_map = {(ROOT / rel).resolve(): collect_anchors(body) for rel, body in documents.items()}
    link_count = 0
    script_count = 0

    for rel, body in documents.items():
        p = ROOT / rel
        in_code = False
        for lineno, line in enumerate(body.splitlines(), 1):
            if line.strip().startswith("```"):
                in_code = not in_code
                continue

            for sm in SCRIPT_PATH_RE.finditer(line):
                script_rel = sm.group(1)
                script_count += 1
                if not (ROOT / script_rel).is_file():
                    errors.append(f"{rel}:{lineno}: missing script path `{script_rel}`")

            if in_code:
                continue

            for lm in LINK_RE.finditer(line):
                raw_target = lm.group(1).strip()
                if not raw_target:
                    continue
                if raw_target.startswith("<") and ">" in raw_target:
                    target = raw_target[1:raw_target.index(">")]
                else:
                    target = raw_target.split()[0]
                if target.startswith(EXTERNAL_PREFIXES):
                    continue
                link_count += 1
                path, _, fragment = target.partition("#")
                dest = (p.parent / unquote(path)).resolve() if path else p.resolve()
                frag = unquote(fragment)
                if not dest.exists():
                    errors.append(f"{rel}:{lineno}: broken path `{target}`")
                    continue
                if frag and dest.suffix == ".md":
                    anchors = anchor_map.get(dest)
                    if anchors is None:
                        try:
                            anchors = collect_anchors(dest.read_text(encoding="utf-8"))
                        except (OSError, UnicodeError) as exc:
                            errors.append(f"{rel}:{lineno}: cannot read anchor target `{target}`: {exc}")
                            continue
                        anchor_map[dest] = anchors
                    if frag not in anchors:
                        errors.append(f"{rel}:{lineno}: broken anchor `{target}`")

    try:
        check_translations(documents, errors)
        fact_count = check_key_facts(errors)
    except (OSError, UnicodeError) as exc:
        errors.append(f"cannot read key fact source: {exc}")
        fact_count = 0

    summary = (f"{len(md_files)} discovered, {len(documents)} checked, "
               f"{link_count} local links, {script_count} script references, {fact_count} fact checks")
    if errors:
        for err in errors:
            print(f"FAIL: {err}", file=sys.stderr)
        print(f"check-docs failed: {len(errors)} issue(s) ({summary}).", file=sys.stderr)
        return 1

    print(f"check-docs passed: {summary}, 0 issues.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
