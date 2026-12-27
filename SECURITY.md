<!-- source-sha256: 4a605b95a589a79a81cd776deab9141cb801c3b48b21328f9dc65828cab2e035 -->

# Reporting Security Issues

English · [简体中文](SECURITY.zh-CN.md)

> **Audience**: Contributors and researchers who suspect a vulnerability, a leak of sensitive data, or a problem with transaction security.

## 1. Security statement and reporting scope

Pigeon Signer has not undergone an independent security audit. Bugs and user errors can lead to loss of funds. Before using the app, assess the risks yourself. Verification results apply only to tested configurations; see [the tested configurations](docs/en/development/testing/evidence.md#compatibility-and-validation-scope).

Please report any suspected breach of our [security boundaries](docs/en/02-threat-model.md). Examples include leaked secrets, incorrect amounts or change, and ways to bypass card identity checks or signing authorization. We also want to hear about failures in offline checks, session cleanup, or local profile protection, and any signs that dependencies, builds, or release packages have been tampered with.

See the [Terms of Use](TERMS.md) for usage risks and responsibilities, and the [Privacy Policy](PRIVACY.md) for how the app handles local data.

## 2. How to report

**Report vulnerabilities privately.** If there is an urgent risk, stop the affected operation first. Do not disclose vulnerability details, exploit code, or reproduction attachments in issues, comments, PRs, commits, or build logs.

- **GitHub private vulnerability reporting (recommended):** Open **Security → Advisories → Report a vulnerability** in this repository, or use the [private reporting page](https://github.com/zengmi2140/PigeonSigner/security/advisories/new), and submit redacted information as described in section 3. Reports are visible only to the reporter and maintainers; their details are not published.
- **Existing private contact:** If you already have a private way to reach a maintainer, contact them directly with the redacted information described in section 3.

We use GitHub for private reports. We currently have no dedicated security email address or PGP public key.

## 3. What to include in a private report

- The affected commit or APK SHA-256, device model, and OS version. For card issues, include the card type and applet version.
- Trigger conditions, minimal reproduction steps, and expected and actual results. Prefer [public test vectors](test-vectors/README.md) or synthetic data.
- Potentially affected security boundaries, checks already performed, and anything not yet confirmed. If you cannot reproduce safely, report your observations directly.

## 4. Sensitive information and verification limits

**Never send real secrets, even through private channels.** This includes mnemonics and word indices, seeds, passphrases, PINs, PUKs, private keys, and secure-channel keys. When reporting exposure, describe only the type of information, where it appeared, and the conditions of exposure.

Do not attach wallet databases, unredacted account information, transaction material involving real assets, or seed QR codes and fragments. Check screenshots, recordings, logs, and error reports individually before submitting them to exclude all such information.

Use only test wallets that hold no real funds when reproducing an issue. Do not operate someone else's wallet or card without authorization. Physical card verification is limited to dedicated test cards explicitly authorized by the device/card owner, with authorization covering the target card and specific operations. General test authorization does not imply permission to initialize or reset a card, guess a PIN, or exhaust retries; see [hardware card acceptance](docs/en/development/testing/hardware-card-testing.md).

## 5. Acknowledgment and coordinated disclosure

The project owner aims to acknowledge private reports **within seven days of receipt**. Issues that could endanger funds or expose secrets are prioritized. Fix times depend on severity, reproducibility, and verification scope; no fixed deadline is promised.

The project owner will coordinate disclosure timing and scope with the reporter. Until then, do not publish reproducible details or information that could endanger users' assets. The project currently offers no bug bounty and will publicly credit reporters only with their consent. No formal release support period is currently promised.
