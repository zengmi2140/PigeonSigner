<!-- source-sha256: 3f857603e36b3d6883780786b3bf7bd2130fd348107a78c92a343b47f743c3e8 -->

# Pigeon Signer: Development and Acceptance Principles

> **Audience**: Developers, reviewers, and people evaluating test results.

## 1. Acceptance Principles

First define the behavior to verify and its expected result, then select evidence that supports the conclusion. When changing a rule, read the pinned vectors, reproduce the problem with a failing case, implement in small steps, and compare against an external baseline. Tests must cover both acceptance and rejection.

| Question | Evidence required |
| --- | --- |
| Does the implementation obey module, dependency, and build constraints? | [Automated check](#4-automated-guardrail-principles) results identifying the source commit and build environment. |
| Are parsing, derivation, or signing results correct? | Specification vectors, a pinned external implementation, or independent tool output; see section 3. |
| Can the phone, card, and watch-only wallet work together? | Actual operation records on the target build, device, card type, and Applet; QR cases require a real camera scan. |

Record human confirmation, automated tests, and independent verification separately. Conclusions apply only to combinations and scenarios actually covered. Mark conclusions awaiting verification when necessary evidence is missing. See [Testing and Acceptance](development/testing.md#acceptance-scope-rules) for scope and [Test Results and Coverage](development/testing/evidence.md#compatibility-and-validation-scope) for existing evidence.

## 2. Verification Basis and Auditability

“Maintainer” here means a person with decision authority over the target project. For a personal local project, the developer decides; for a fork, its maintainer decides. Contributions to Pigeon Signer upstream receive independent approval from upstream maintainers under the [contribution guide](../../CONTRIBUTING.md). Local approval does not grant upstream merge or official release authority.

Before implementing security-critical changes in section 2.3, dependency allowlist adjustments, license exceptions, or check-guardrail changes, obtain explicit approval of the proposal from the target project's maintainer. Approval does not replace implementation verification. AI may provide technical verification and recommendations, but cannot substitute for human approval. Device and real-card operations also require explicit permission from the owner or authorized administrator.

### 2.1 Source Approval for Dependencies and Test Vectors

- **Dependencies.** When introducing, upgrading, or adjusting a crate or feature in the [Rust allowlist](03-architecture.md#61-rust-direct-dependency-allowlist), check its crates.io source, license, recent releases, maintainers, and outstanding security advisories. Prefer an already verified version and pass `cargo deny check`. For additions outside the allowlist or license exceptions, first obtain target-project maintainer approval and update the relevant specification and `deny.toml`. Update architecture documentation, `Cargo.toml`, and the lockfile together.
- **Vectors.** Expected values must come only from original specifications, pinned external reference source, or independent tool output; using this project to generate expected values is forbidden. Store inputs, expected results, and a source inventory in the [test-vector directory](../../test-vectors/README.md), identifying source links and applicable commits, versions, or file digests.

The maintainer decides based on source-verification results. Record the basis, conclusion, and approver. Local development may use a local record; upstream contributions must provide this information in the PR or issue and identify upstream approval status. Record undisclosed vulnerabilities privately under the [security reporting guide](../../SECURITY.md). Source approval does not replace independent verification of implementation behavior.

### 2.2 Reviewing External Tool Results

Record tool version and digest, commands, public test inputs, and raw output. See [Evidence and Records](development/testing.md#evidence-and-records) for storage locations and submission conditions. Ian Coleman must run in an offline browser context with all non-`file://` requests blocked.

### 2.3 Review of Security-Critical Changes

The following changes require item-by-item verification evidence and final approval by the target-project maintainer, including when committed directly to `main`.

- **Transactions and authorization.** PSBT parsing; verification and display of amounts, fees, change, and receiving addresses; signing plans, authorization, and signature verification.
- **Hardware and secrets.** Card protocols, identity checks, mnemonic and credential lifecycles, entropy sources, cryptographic implementations, and critical dependencies.
- **Platform and delivery.** Offline gates, permissions, storage protection, build processes, release signing, and CI security rules.

Review records should identify the specific commit and state security impact, positive and negative test results, independent verification basis, and maintainer decision. Security-critical changes lacking evidence or maintainer approval must not be used with real assets or released formally.

Independent human review and an independent security audit are recommended, not prerequisites for real-asset use or release. When a developer who did not implement the change conducts review, separately record reviewer, scope, conclusion, and outstanding issues. Maintainer self-review, AI review, and external-tool verification must not be recorded as independent human review.

For every release, provide release notes in English first, followed by Simplified Chinese. Both versions must cover the same changes, risks, and known limitations. Whether or not publicly released, before real-asset use both English and Chinese READMEs must disclose that the code is primarily AI-written; release notes may omit this fact. Both READMEs and release notes must recommend using only small amounts. Until an independent security audit is complete, README, the security reporting guide, and release notes must state “not independently security audited” and the resulting risks.

## 3. Verify Every Security Claim with an Independent Tool

Choose an independent tool suited to the task. Successful signing and verification by the project itself are not independent proof of signature correctness.

| Acceptance subject | Independent basis and pass criteria |
| --- | --- |
| PSBT parsing, amounts, fees, change, and rejection conditions | Compare with official BIP174 vectors and vectors converted from pinned SeedSigner test cases. |
| Signature hashes and account derivation | Compare hashes with BIP143 and BIP341. Compare xpubs, fingerprints, and addresses with BIP32, BIP39, BIP84, BIP86, offline Ian Coleman output, and addresses imported into Sparrow. |
| Individual PSBT | Sparrow must be able to finalize it; import or parsing alone is insufficient. Run Bitcoin Core `analyzepsbt` and `finalizepsbt` offline, retaining unfinalized `partial_sigs`. |
| Transaction execution and phone round trip | On regtest, verify with Core `finalizepsbt` and `testmempoolaccept`. Sparrow and Bitcoin Core independently verify the complete Android physical-device QR signing round trip. Testnet broadcast requires separate authorization and is not required during development. |
| QR interoperability | Verify actual Sparrow reading and return; compare other formats against fragment reassembly results from SeedSigner test examples. |
| Satochip | Compare xpub and account fields on the same card with a matching pysatochip version. Independently verify signatures on the same hash; random on-card nonces do not require identical DER bytes. Request MAC and IV negative vectors must be rejected as expected. Responses lack a MAC; successful encryption does not prove integrity. |
| Keycard | Check protocol vectors against [pinned Applet and SDK sources](../../test-vectors/keycard/README.md). Real NFC, disconnection/resumption, and compatibility across Applets require testing on target combinations. |
| Card and test seed | With the same public test mnemonic, compare xpubs and fingerprints exported by the card and `oms-signer-seed-testing`. Sparrow must finalize both signature results for the same PSBT. |
| Release package | Use `aapt dump badging` to verify absence of `INTERNET` permission and inspect the merged manifest for disabled backup. Use `strings` to check APK, DEX, and native libraries for test mnemonics, and separately check test-code and dependency isolation. |

**Limits of signature evidence.** Sparrow 2.5.2 can finalize an equivalent high-S signature. Bitcoin Core 31.1 can also return `complete=true` for a high-S file that already contains a final witness. Neither proves low S; a completion flag on an existing final witness alone does not prove signature validity. When recovering `partial_sigs` from a final witness, verify that the transaction and public signatures are unchanged. See [Signature Verification Vectors](../../test-vectors/psbt/README.md#signature-verification-vectors).

## 4. Automated Guardrail Principles

Check tiers and triggers for `./ci/check-all.sh` are maintained centrally in the [Testing and Acceptance entry point](development/testing.md#1-unified-pre-commit-entry-point); this section does not duplicate the tier table.

Local guardrails cover formatting and lint, tests, dependency direction and licenses, source security, bindings, builds, and package inspection. Checks themselves must not modify `test-vectors/`. Applicable failing guardrails block merging; skipping or weakening them is forbidden. Pay particular attention to these boundaries:

- `oms-core` and API do not depend on backends; backends do not depend on one another. The software test signer is only for desktop CLI and development tests and does not enter the `oms-ffi` release dependency graph.
- All crates except `oms-ffi` forbid `unsafe`; FFI permits only UniFFI-generated use. Product Rust platform isolation, logging prohibition, and secret-type requirements are in [Architecture](03-architecture.md) and the [Security Model](02-threat-model.md#4-secret-handling-and-lifecycle). Secret types require redaction and erasure tests; source guardrails self-test with positive and negative cases.
- Pin the Rust toolchain and commit Cargo lockfile, Gradle version catalog, dependency lockfiles, and SHA-256 verification lists. Verify new checksums against sources under [Pinned Environment and Reproducible Builds](development/reproducible-builds.md); automatic acceptance of digest changes is forbidden. Rust Release enables integer overflow checks. Amounts, lengths, and indices from external data still require explicit checks and errors; panic cannot serve as rejection. Reproducibility requires independent rebuild comparison.

## 5. Scope of Acceptance Conclusions

Public distribution of an official APK requires [Release Acceptance](development/testing/release-testing.md), the [public distribution checklist](development/testing/release-testing.md#4-public-distribution-checklist), and approval by the upstream release owner. Before using real assets, also satisfy the [security requirements](02-threat-model.md#before-using-real-assets).

Release Test packages signed with a debug key are only for tests with no real funds. After complete automated and package checks, only the upstream release owner may distribute them directly to designated testers; they must not be uploaded to public channels.

## 6. Card Source Approval and Independent Verification

- **Satochip.** Compare [0.12](../../test-vectors/satochip/sources.json) against pysatochip 0.12.6 and [0.16](../../test-vectors/satochip/v0.16/sources.json) against 0.18.5. `GET_RANDOM` has no corresponding wrapper; verify it with the pinned Applet, SatochipTest, and simulator instead. A successful command does not prove randomness quality.
- **Keycard.** Before loading fixtures, verify Applet, official SDK and CLI commits, versions, digests, and production/test CA anchors against the [source inventory](../../test-vectors/keycard/sources.json). Reject missing or mismatched data. Check the secure-channel `GET CHALLENGE` command and length using [pinned vectors](../../test-vectors/keycard/challenge-vectors.json).
- **Code constraints and guardrails:** See [03 section 6.1](03-architecture.md#61-rust-direct-dependency-allowlist) for `getrandom` call scope and Keycard `random.rs` isolation, and [Shared Card Interface section 3.2](protocols/card-interface.md#32-entropy-mixing-and-generation-entry-points) for provisioning entropy mixing and `ExternalEntropy` construction restrictions. Both source and randomness guardrails require positive and negative tests.
