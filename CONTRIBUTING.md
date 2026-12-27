<!-- source-sha256: 1b8fac640b840de13c469aa38d9b29b6739788524933c9612e27f23d45ca68fd -->

# Contributing to Pigeon Signer

English · [简体中文](CONTRIBUTING.zh-CN.md)

> **Audience**: Contributors and reviewers.

You can help by reporting bugs, improving the docs, adding tests, or contributing code. Feel free to use English or Chinese in discussions and pull requests.

Pigeon Signer has not undergone an independent security audit. Review the [test results and limitations](docs/en/development/testing/evidence.md#compatibility-and-validation-scope) before using it. **[Report suspected vulnerabilities privately](SECURITY.md).** Keep sensitive details out of public issues and pull requests.

## 1. Getting started

**Local development and forks.** Developers decide the scope of local work, and fork maintainers are responsible for approvals in their projects. You do not need to create or claim an upstream issue or have upstream write access. The engineering and verification requirements in sections 2 and 3 apply to local changes. Verification records may be kept locally; protect sensitive information.

**Contributing upstream to Pigeon Signer.** Follow these conventions when reporting issues or submitting PRs. Sections 4 and 5 cover upstream review and merging.

- **Report an issue.** Search [GitHub Issues](https://github.com/zengmi2140/PigeonSigner/issues) first. If there is no related discussion, provide the version or commit, reproduction steps, expected result, and actual behavior. Use only synthetic data in images; never upload a mnemonic, PIN, or wallet information.
- **Submit changes.** Open a PR from your fork. Link an existing issue or create one describing the goal and verification method; assignment and label management are not required. Consult upstream maintainers first about security-critical changes, allowlists, license exceptions, check rules, or changes to an agreed scope.
- **Set up your environment.** Follow the [quick start](docs/en/development/quick-start.md) to configure development tools and use the [code navigation guide](docs/en/development/code-navigation.md) to find implementations. Building the Android app does not require a phone or card reader.

## 2. Writing code and documentation

Use English for code, comments, and supporting documentation. We maintain the root README, CONTRIBUTING, SECURITY, and the [engineering docs](docs/README.md) in English and Simplified Chinese. The Chinese text is authoritative. You can edit either language and leave coordination of the translation to the maintainers.

Keep each change focused on one issue. Follow the [architecture](docs/en/03-architecture.md) and [interface specification](docs/en/04-interfaces.md), and explain cross-module changes. When changing bindings, update the Rust interface first, then regenerate them with the [build script](scripts/build-android.sh).

Reproduce a problem with a test before fixing it. Cover both acceptance and rejection for new rules. When changing dependencies or [test vectors](test-vectors/README.md), record their sources and rationale under the [approval process](docs/en/05-development-principles.md#21-source-approval-for-dependencies-and-test-vectors), and update the relevant manifests and lockfiles.

## 3. Verifying changes

Use the [testing guide](docs/en/development/testing.md#1-unified-pre-commit-entry-point) to choose which checks to run before submitting. For Markdown-only changes that do not trigger the full checks, run `python3 ci/check-docs.py` from the repository root and verify the commands and rules affected by the change.

Use only test wallets without real funds for development and regression tests. Read the [security model](docs/en/02-threat-model.md) before working with secrets, transaction verification, or hardware cards. Before using a [dedicated test card](docs/en/development/testing/hardware-card-testing.md), obtain explicit authorization from its owner or authorized administrator for the target card and specific operations. Initialization, erasure, overwriting an applet, changing management keys, rewriting a wallet, and exhausting PIN retries each require explicit authorization. Do not guess or retry an unknown PIN. USB is only for development, installation, and testing.

## 4. Submission, review, and handoff

Before submitting, review the diff, exclude unrelated files, and update affected specifications. When changing public descriptions, check both English and Chinese READMEs; for usage restrictions, permissions, or data handling, also check the [public policies and in-app translations](docs/en/development/android-localization.md#terms-of-use-and-privacy-policy). Link the relevant issue in an upstream PR and cover all four items in the [PR template](.github/pull_request_template.md).

1. **What changed?** Describe the problem and behavior after the change.
2. **What did you verify?** List the commands you ran, their exit status, and any independent checks you used. For documentation, explain how references and commands were checked.
3. **What still needs testing?** List relevant outstanding checks, distinguishing simulations, physical card operations, and camera scans.
4. **Known limitations and open questions.** Describe remaining limitations, approval decisions, and documentation updates.

## 5. Review responsibilities

Upstream maintainers review PRs and decide whether to merge them. Local or fork approval does not replace upstream review. While the project has a single maintainer, ordinary changes do not require approval from a second person.

| Change type | Review focus |
| --- | --- |
| Documentation, translations, assets, and visual changes that do not affect transaction information | A maintainer checks content, references, and affected presentation. |
| General code, tools, and tests | A maintainer checks the implementation, regression risks, and relevant test results; AI may assist with review. |
| Security-critical changes | Explain the security impact and provide positive and negative tests and independent verification evidence. Explicit maintainer approval is required. Record any independent human review separately. |

Classify changes by their actual impact. For example, changes to how a recipient address or transaction fee warning is displayed are security-critical even if they only affect text or layout. See the [review requirements](docs/en/05-development-principles.md#23-review-of-security-critical-changes) for scope and independent review recording requirements.

Direct pushes upstream, merges, and remote settings changes require explicit upstream maintainer authorization. Merging code does not authorize broadcasting a transaction or releasing an APK. The person authorizing a transaction must separately confirm its broadcast. Official releases require separate approval by the upstream release owner under [release acceptance](docs/en/development/testing/release-testing.md).
