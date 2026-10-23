#!/usr/bin/env python3
"""Prepare M3 public optical materials without changing the product or wallets."""
import base64
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "build/m3-acceptance-materials"


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def load(path):
    return json.loads((ROOT / path).read_text())


def prepare():
    OUT.mkdir(parents=True, exist_ok=True)
    evidence = "docs/reports/evidence/stage3-package/"
    artifacts = load(evidence + "artifacts.json")
    # Check archived candidate files, not mutable Gradle outputs such as mapping.txt.
    candidates = {name: expected for name, expected in artifacts.items()
                  if name.startswith("build/stage3-package-artifacts/")}
    assert len(candidates) == 3
    for name, expected in candidates.items():
        assert sha(ROOT / name) == expected, "Candidate changed: " + name
    inputs = load(evidence + "production-inputs.json")
    for name, expected in inputs.items():
        assert sha(ROOT / name) == expected, "Production input changed: " + name
    source_roots = ["crates", "app-android/src/main"]
    subprocess.run(["git", "diff", "--exit-code", "a838eb4b7d35921a0a5d6a0cfd9bea24f63bc312",
                    "--"] + source_roots, cwd=ROOT, stdout=subprocess.DEVNULL, check=True)
    assert not subprocess.check_output(["git", "ls-files", "--others", "--exclude-standard", "--"]
                                       + source_roots, cwd=ROOT), "Untracked production source"
    companion = load("docs/reports/evidence/stage3-acceptance-prep/companion.json")
    for name, expected in {**companion["apks"], **companion["test_sources"]}.items():
        assert sha(ROOT / name) == expected, "Optical companion changed: " + name
    sources = load("test-vectors/qr/sources.json")["sources"]
    for item in sources:
        assert sha(ROOT / "test-vectors" / item["path"]) == item["sha256"], item["path"]

    images = []
    catalog = []
    cases = []

    def frame(name, payload):
        images.append((name, payload))
        return str((OUT / (name + ".png")).relative_to(ROOT))

    for source in sources[:2]:
        for case in load("test-vectors/" + source["path"])["cases"]:
            payload = base64.b64decode(case["expected_psbt_base64"], validate=True)
            assert len(payload) == case["expected_size"]
            assert hashlib.sha256(payload).hexdigest() == case["expected_sha256"]
            folder = OUT / "psbt" / case["id"]
            folder.mkdir(parents=True, exist_ok=True)
            (folder / "expected.psbt").write_bytes(payload)
            (folder / "frames.txt").write_text("\n".join(case["frames"]) + "\n")
            paths = [frame("psbt/" + case["id"] + f"/{i:02d}", text.encode("ascii"))
                     for i, text in enumerate(case["frames"], 1)]
            cases.append({"id": case["id"], "source": "test-vectors/" + source["path"],
                          "bytes": len(payload), "expected_sha256": case["expected_sha256"],
                          "frames": paths, "optical_status": "not_run"})
            catalog.append((case["id"], paths))

    seeds = load("test-vectors/preparation/seedqr/seedqr-cases.json")
    seed_ids = [f"vector{number}-{kind}" for number in (4, 1)
                for kind in ("standard", "compact", "mnemonic-text")]
    negative_ids = ["standard-bad-checksum", "standard-index-2048", "mnemonic-bad-checksum",
                    "mnemonic-unknown-word", "not-seed-address", "not-seed-ur-psbt"]
    for group, names in (("positive", seed_ids), ("negative", negative_ids)):
        for name in names:
            case = next(c for c in seeds[group] if c["id"] == name)
            path = frame("seed-public-only/" + name, bytes.fromhex(case["payload_hex"]))
            catalog.append((name + (" · 应拒绝" if group == "negative" else " · 公开种子"), [path]))

    accounts = load("test-vectors/qr/native-accounts.json")
    (OUT / "accounts.json").write_text(json.dumps(accounts, indent=2) + "\n")
    for case in accounts["cases"]:
        name = f"address/{case['network']}-{case['account']}"
        paths = []
        for chain, indices in (("receive", range(3)), ("change", range(1))):
            for index in indices:
                address = case[chain][index]
                for suffix, value in (("address", address), ("uri", "bitcoin:" + address)):
                    paths.append(frame(f"{name}-{chain}-{index}-{suffix}", value.encode("ascii")))
        catalog.append((f"{case['network']} / account {case['account']} / 73c5da0a", paths))

    jar = next((Path.home() / ".gradle/caches/modules-2/files-2.1/com.google.zxing/core/3.5.4").glob("*/*.jar"))
    with tempfile.TemporaryDirectory(prefix="oms-acceptance-render-") as directory:
        temporary = Path(directory)
        manifest = temporary / "render.txt"
        manifest.write_text("\n".join(name + "\t" + value.hex() for name, value in images) + "\n")
        subprocess.run(["javac", "-cp", str(jar), "-d", directory,
                        str(ROOT / "scripts/AcceptanceQr.java")], check=True)
        subprocess.run(["java", "-Djava.awt.headless=true", "-cp", directory + ":" + str(jar),
                        "AcceptanceQr", str(manifest), str(OUT)], check=True)

    lines = ["# M3 集中验收公开图片目录", "", "只在专用测试电脑展示；种子图不得用于资产。",
             "用预览逐张打开，同一分帧案例保持手机同一次扫描；换案例先重新开始。",
             "这里只列准备材料，不表示光学通过。账户预期见 accounts.json；现场表见仓库验收操作表。", ""]
    for label, paths in catalog:
        lines.extend(["## " + label, ""] + [f"- [{Path(path).name}]({ROOT / path})" for path in paths] + [""])
    (OUT / "目录.md").write_text("\n".join(lines))
    files = {str(path.relative_to(ROOT)): sha(path) for path in sorted(OUT.rglob("*"))
             if path.is_file() and path.name != "manifest.json"}
    report = {"candidate_commit": "a838eb4b7d35921a0a5d6a0cfd9bea24f63bc312", "candidate_apks": candidates,
              "optical_companion": companion,
              "oracles": {name: sha(ROOT / name) for name in (
                  "docs/reports/evidence/stage3-acceptance-prep/seed-oracle.json",
                  "docs/reports/evidence/stage3-acceptance-prep/sparrow-observer.json")},
              "production_inputs_checked": len(inputs), "sources": sources,
              "pngs_checked": len(images), "psbt_cases": cases, "files": files,
              "scope": "public fixture preparation only; no optical result, wallet mutation or transaction creation"}
    (OUT / "manifest.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    print(f"PASS: {len(candidates)} archived APKs, {len(inputs)} production inputs, {len(cases)} PSBT payloads")
    print(OUT / "目录.md")


if __name__ == "__main__":
    prepare()
