<!-- source-sha256: 19ce9ed16f7c7ea093da55ed764dd6da187e3cc1c6369e561e92331ab8e4374e -->

# Android UI localization

> **Audience**: Developers, translators, and agents writing, translating, or reviewing Android UI copy and resources.

This guide explains how the app selects a language and when it falls back to English. It also covers resource files, terminology, and how to add a language. See the [UI guidelines](../design/ui-guidelines.md#10-localization-and-screen-adaptation) for layout and screen adaptation and [Android device testing](testing/android-device-testing.md#5-ui-language) for validation.

## 1. Language selection and system fallback contract

- The language menu in Settings lists only `English` and `简体中文`, each named in its own language. When no selection has been made, the current effective language is indicated. Selecting the current item also makes it an explicit choice. There is no automatic, follow-system, or reset item in the app. System menus managed by Android retain platform behavior.
- On first installation, upgrade from an older version without an explicit selection, and every subsequent launch without one, resolve only the first system language without app overrides. All English regions map to English. For Chinese, check an explicit script first: `Hans` maps to Simplified Chinese; `Hant` and other explicit Chinese scripts fall back to English. Without a script, bare `zh`, `CN`, and `SG` map to Simplified Chinese; other Chinese regions fall back to English. Unsupported, empty, and malformed values fall back to English. Resource resolution uses a single effective app language and must not rely on fallback to a secondary system language. The automatic result is not saved as an explicit preference.
- On Android API levels 26–32, the app uses an explicit preference persisted by the app; the main process and newly created `:session` read the same authoritative value. On API level 33 and later, Android uses the system app language as the source of explicit selection, synchronizing in-app selection and system settings in both directions. When the system value is cleared, there is no explicit selection: recompute from the current first system language instead of restoring an old app cache. Read the system and app locale lists separately to avoid mistaking the framework's merged list for the system preference. Both processes display the same language. See the platform APIs for [Android app languages](https://developer.android.com/guide/topics/resources/app-languages) and [LocaleManager](https://developer.android.com/reference/android/app/LocaleManager).
- UI copy is supplied by offline, bundled native Android resources. Default English is complete, and Simplified Chinese has a corresponding entry for each item. Both resource sets and language registration declarations ship with the package; translations are not downloaded, no network is used, and no translation SDK is introduced. Language selection affects display only. Mnemonic words and word indexes, PIN/PUK, passphrases, user names, addresses, paths, fingerprints, descriptors, amount and fee-rate formats, and PSBT/QR bytes remain unchanged. Activity recreation after a language change follows the cleanup, relocking, and window protection rules in the [security model](../02-threat-model.md); secrets and invalidated authorizations are not restored.

| Scenario | Android 26–32 | Android 33+ |
| --- | --- | --- |
| First install or upgrade from a version without language support; first system preference is `en-US` or `en-GB` | English, no manual selection | English, system app language empty |
| No manual selection; first preference is `zh`, `zh-CN`, `zh-SG`, or `zh-Hans` | Simplified Chinese | Simplified Chinese |
| No manual selection; first preference is `zh-Hant`, `zh-TW`, `zh-HK`, or `zh-MO` | English | English |
| No manual selection; first preference is `zh-Hans-TW` or `zh-Hant-CN` | Simplified Chinese and English, respectively | Simplified Chinese and English, respectively |
| No manual selection; first preference `es`, second `zh-CN`, or first preference empty/malformed | English | English |
| Manually select English in the Chinese UI, or Simplified Chinese in the English UI | Update immediately and save app preference | Update immediately and sync system app language |
| Manually select the currently displayed item, change first system preference, and cold start | Continue showing the manually selected language | Continue showing the manually selected language |
| Never manually selected; change first system preference from `en` to `zh-CN` and cold start | Simplified Chinese, no explicit preference | Simplified Chinese, system app language still empty |
| Change app language from English to Simplified Chinese in system settings | No such system entry | Takes effect and persists across restart; Simplified Chinese selected in app |
| Clear system app language; first system preference `es`, second `zh-CN` | No such system entry | Immediately returns to English; cold start agrees |
| Enter a new `:session` after the above changes | Matches main process language | Matches main process language |

## 2. Resources and integration

Default English is in [values/](../../../app-android/src/main/res/values), and Simplified Chinese is in [values-b+zh+Hans/](../../../app-android/src/main/res/values-b+zh+Hans). Complete translatable resources for every product language in the same change. Choose `strings_<module>.xml` using the table below and check existing keys first.

| Copy | Module |
| --- | --- |
| Top bar, shared actions, offline gate, and general accessibility descriptions | `common` |
| Language menu, settings and about, pre-use notice, security information, terms of use and privacy policy | `language`, `settings`, `help` |
| Wallet workbench and details, account export, address and multisig configuration | `wallet`, `account` |
| Card identification and trust, initialization and recovery, record and credential management, shared errors | `card_access`, `card_init`, `card_manage`, `card_errors` |
| Scanning and playback, transaction rejection, review and warnings, signing and return | `scan`, `transaction`, `review`, `signing` |

### Writing resources

- Name new keys `<module>_<scenario>_<meaning>`. Share only when semantics match; create separate keys for different actions even if their current translations match. Put complete sentences, combined prompts, separators, and meaningful accessibility descriptions in resources. Do not announce purely decorative icons.
- Use numbered placeholders such as `%1$s` and `%2$d` for dynamic values. Translations may reorder them but must retain parameter numbers, types, and meanings; document units and public sources in comments. Use `plurals` for quantities, provide applicable categories for each language, and retain `other`. For example, `card_manage_attempts_remaining` handles only remaining attempts explicitly reported by the card.
- Preserve brands, original license text, word lists, and protocol identifiers. Insert addresses, paths, amounts, and fee rates after formatting them according to established rules. Where needed, isolate bidirectional text only at the display layer without changing copied or exported bytes. Localize default names only when creating them and check for duplicates; read saved names unchanged.
- Mnemonics, word indexes, PINs, PUKs, passphrases, and seeds must not enter translation parameters or accessibility descriptions. Handle dedicated displays and publicly disclosable masked states according to [02 section 4](../02-threat-model.md#4-secret-handling-and-lifecycle). Private copy must not be uploaded to external translation services.

### Integrating code

- Compose uses resource interfaces such as `stringResource`. Non-Compose state and callbacks pass [UiMessage.Text or Plural](../../../app-android/src/main/java/org/oms/signer/i18n/UiMessage.kt), with only `PublicText`, `PublicInt`, and `PublicLong` values approved for disclosure. At display time, call `UiMessages.resolve(context, message)` using the current Activity or `LocalContext.current`. Persistence, cross-process protocols, and business decisions use stable identifiers and must not depend on translations or resource IDs.
- Cards, scanning, and transactions share [CardText](../../../app-android/src/main/java/org/oms/signer/i18n/CardText.kt). Each process binds localized resources when its Activity is created and does not cache the Activity. Multisig configuration and scanning failures are passed through [ScanFailure.Policy and ScanFailure.Scanner](../../../app-android/src/main/java/org/oms/signer/session/HostState.kt), respectively.
- [CardErrors.kt](../../../app-android/src/main/java/org/oms/signer/session/CardErrors.kt) matches card error titles, bodies, and actions by error and card type.
- See [TransactionMessages.kt](../../../app-android/src/main/java/org/oms/signer/session/TransactionMessages.kt) for transaction rejection and signing failures, and [ReviewScreen.kt](../../../app-android/src/main/java/org/oms/signer/ui/transaction/ReviewScreen.kt) for review warnings. Prefer mapping by core code. Extract public parameters only from known formats, distinguishing input, output, address, and signing-item numbers. Mark matching constants `translatable="false"`. Use localized prompts for unknown errors; do not echo raw diagnostics or scanned content. Recheck mappings and public fixtures whenever engine diagnostics change.

## 3. Terminology and security semantics

The table maintains terminology across modules; XML is authoritative for complete sentences. Check similar resources before adding concepts. When changing terminology, search titles, bodies, actions, accessibility descriptions, and copy assertions, and review each language. Tests locate elements using stable semantic identifiers and separately assert visible translations.

Use short phrases for subtitles in ordinary feature lists and consistently omit final periods within a group. In Chinese, prefer concise wording to reduce orphan characters while preserving conditions and the object of an action; avoid hard line breaks for a single width. Use multisig configuration for import, review, and save entry points, and multisig policy for the signing policy. Use canceled for the English cancellation state and Airplane mode for the system toggle.

| Simplified Chinese | English | Usage |
| --- | --- | --- |
| 我的钱包／我的卡片 | My wallets / My cards | Use wallet profile for wallet records; identify the target card when operating on a card |
| 密码保护／PIN／PUK | App lock / PIN / PUK | Distinguish system authentication, card PIN, and unlock credentials |
| 助记词／密码短语／种子 | recovery phrase / passphrase / seed | Use word for an individual word and recovery phrase backup for a backup; a BIP39 passphrase differs from a PIN |
| 钱包指纹 | Wallet fingerprint | Use this label on the account verification screen, distinct from the card hardware public key and system fingerprint authentication |
| 单签／多签 | Single-signature / Multisignature | Use full names for account types; multisig may be used in threshold summaries, retaining threshold and total participants |
| 找零／手续费／费率 | change / fee / fee rate | Retain verification status and sat/vB units |
| 签名／签名交易 | signature / Sign transaction | Distinguish the signature result from initiating the action |

**Security copy review.** Compare the subject, state, risk, and permitted next step in every branch across languages. Translations must not expand authority or increase the certainty of a conclusion.

- **Transactions.** Distinguish declared from verified fees, retaining reasons for unverified fees and reminders not to sign twice. Display unproven change as payment; when validation is limited, prompt users to check every output. Describe locally verified signature progress, multisig threshold, and broadcast status separately.
- **Credentials.** Show known attempts as the actual count; use distinct copy for an unknown count and a locked state. Suggest PUK unlock only when permitted. Distinguish read-only checks from actively verifying a new PIN once; see the [card interface](../protocols/card-interface.md#4-cross-family-pin-change-and-keycard-puk-unblock).
- **Writing and resetting cards.** Before reset, explain irreversibility, what is cleared, affected wallets, and backup requirements. If the outcome is unknown, explain that the card may have changed; retain the backup and tap the same card again for a read-only check, without directing the user to retry immediately.

### Terms of use and privacy policy

The repository's public English texts are the [Terms of Use](../../../TERMS.md) and [Privacy Policy](../../../PRIVACY.md). When either policy changes, compare each section against `help_terms_*` and `help_privacy_*` in every language's `strings_help.xml`, and check the settings entry and pre-use notice. Paragraphing and layout may change, but scope, risks, responsibilities, and data-processing meanings must remain consistent.

Review the privacy policy when permissions or data retention or deletion behavior changes. Review the terms when use restrictions, responsibilities, or audit disclosures change. Check scripts can confirm only that resources and links exist; manually check semantics and offline reading experience using the [page language walkthrough](testing/android-device-testing.md#page-language-walkthrough).

## 4. Adding a language

1. **Define matching rules.** Determine the language's self-name, BCP 47 tag, and script and region matching. Register it in [AppLanguage.kt](../../../app-android/src/main/java/org/oms/signer/i18n/AppLanguage.kt), and check the matching order and English fallback in `resolveRegisteredLanguageTag`. Product screens continue to use the common message interface.
2. **Complete resources.** Choose the directory according to [locale_folder_for_tag](../../../ci/check-localization.py). For example, `zh-Hans` maps to `values-b+zh+Hans`. Extract translatable keys from default English and complete accessibility, system prompt, plural, and error recovery copy; do not copy non-translatable constants.
3. **Update packaging and checks.** Add the resource qualifier (such as `b+zh+Hans`) to `localeFilters` in [build.gradle.kts](../../../app-android/build.gradle.kts). Retain default English and the automatically generated system language declaration in [resources.properties](../../../app-android/src/main/res/resources.properties). Update `EXPECTED_PRODUCT_LOCALES`, `LANGUAGE_SELF_NAMES`, and the [positive and negative cases](../../../ci/test-localization.py) in check scripts. Test-only languages must not enter the product package.
4. **Validate language behavior.** Update matching cases in [LanguageChecks.kt](../../../app-android/src/test/java/org/oms/signer/i18n/LanguageChecks.kt) and XML loading and copy assertions in [ResourceCopyChecks.kt](../../../app-android/src/test/java/org/oms/signer/i18n/ResourceCopyChecks.kt). Check resources, both processes, system settings, and UI according to [UI language acceptance](testing/android-device-testing.md#5-ui-language), and verify APK language declarations with [check-package.py](../../../ci/check-package.py).
5. **Update supported scope.** When accepted and enabled, update this document, the [product specification](../01-product-specification.md#8-settings-and-help), and [evidence](testing/evidence.md#compatibility-and-validation-scope).
