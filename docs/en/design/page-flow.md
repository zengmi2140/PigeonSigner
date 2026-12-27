<!-- source-sha256: 130a4bcf65d26e9279f94792404b93065777bef6ab87ac71bf25eab06508be7e -->

# Android Page Flows

> **Audience**: Product owners, designers, developers, and agents mapping, implementing, or accepting Android navigation.

This document lists entry points, branches, and return destinations by task. See [UI Design Guidelines](ui-guidelines.md) for layout, controls, and shared feedback. Conditions for entering branches, security rules, and final outcomes are governed by [01 Product Specification](../01-product-specification.md) and are not repeated here. Return paths below assume the session remains valid; loss of focus, screen-off, and loss of offline conditions follow [02 section 4](../02-threat-model.md#4-secret-handling-and-lifecycle).

## 1. Startup and Home

```mermaid
flowchart TD
    Start["Start"] --> Gate{"Offline conditions met?"}
    Gate -->|No| Guide["List missing conditions and offer system settings"]
    Guide -->|Recheck on return| Gate
    Gate -->|Yes| Notice{"Pre-use notice requires confirmation?"}
    Notice -->|Yes| Read["Read to the end and confirm"]
    Read --> Lock
    Notice -->|No| Lock{"Unlock required?"}
    Lock -->|Yes| Auth["Unlock Pigeon Signer"]
    Auth -->|Authentication succeeds| Home["My Wallets"]
    Lock -->|No| Home
    Home --> Detail["Saved wallet details"]
    Home --> Add["Add wallet"]
    Home --> Tools["Card tools"]
    Home --> Settings["Settings"]
```

- If offline conditions are unmet, remain on the check prompt and allow the user to open system settings. Recheck on return and continue startup after passing. On first use or notice updates, read to the end and confirm; normal returns to Home do not repeat the notice.
- Cancelling system authentication leaves the unlock page available for another attempt. A failed profile read can be retried; clearing the local wallet list requires separate confirmation.
- Home displays wallets by network. The empty state offers adding a wallet, opening the guide, or card tools. With wallets present, switch between stacked-card and list views; both support long-press dragging, saving order on release.
- Tap a wallet for details. Swipe a list item left to rename or confirm removal directly; tap “⋯” or “Wallet management” in details for the full menu. Cancellation returns to the originating page.
- If NFC is off when a tap is needed, offer system settings; if NFC hardware is absent, explain the limitation. Home, settings, and the local card list remain accessible.

## 2. Adding and Using a Wallet

```mermaid
flowchart TD
    Family["Choose card type"] --> Identify["Identify on first tap"]
    Identify -->|Identification fails| Model["Retry or select model manually"]
    Model --> Identify
    Identify -->|Uninitialized| Init["Guide to the appropriate initialization wizard"]
    Identify -->|First trust requires confirmation| Trust["Check card and risk"]
    Trust -->|Continue| Account["Choose address type and account number"]
    Identify -->|Identified and enrolled| Account
    Account --> Unlock["Enter PIN and tap card"]
    Unlock --> Check["Check wallet fingerprint and account details"]
    Check -->|Save| Name["Name and save wallet"]
    Name --> Detail["Saved wallet details"]
    Check -->|Temporary use this time| Temp["Temporary wallet"]
    Temp -->|Save to My Wallets| Name
```

Home's “Add wallet” opens card-type selection. After the first tap, a blank card can go directly to the [initialization wizard](#initialization-wizard). Manual model selection is offered only after automatic identification fails; identity must still be checked. When first-trust confirmation is required, prompt before PIN entry; cancellation returns Home.

On the account page choose single-signature or multisig, address type, and account number. If the card does not support the chosen type, return and choose another. After reading the card, check the wallet fingerprint, path, and account public key. Saving pre-fills an editable name and opens details on success; temporary use opens a temporary wallet.

### Wallet Home and Return

| Page | Available tasks | Exit and return |
| --- | --- | --- |
| Saved wallet details | Receive addresses, account export, wallet management, multisig configuration, and transaction scanning | Back returns Home. Cancelling transaction scanning, returning from review, returning after rejection, or completing export returns to the originating details |
| Temporary wallet | View addresses, export account, check multisig configuration, scan transactions, or save wallet. Changing a single-signature account requires another card tap and returns to the wallet after checking | Back opens a confirmation drawer to clear the wallet. “Continue using” dismisses the drawer; confirming clear or losing foreground conditions while the drawer is open ends the session |

## 3. Account Export and Multisig Configuration

Open account export from wallet home. Both single-signature and multisig default to a static text QR code, with a direct switch above it to animated UR (`crypto-account`, fixed medium density and standard speed). Back returns to the originating wallet.

### Multisig Configuration

| Entry | Review and completion |
| --- | --- |
| Wallet details awaiting configuration, own public-key export, or risk prompt before transaction scanning | Scan complete configuration → check according to [01 section 6](../01-product-specification.md#6-multisig-wallets) → read to the end and confirm → return to the original profile, retaining name and color slot |
| Configured wallet details | Open read-only configuration; Back returns to the same details |
| Public-key export for a configured wallet | “Create another multisig wallet with this public key” → scan and check → confirm to open a new wallet; the original profile is unchanged |
| Temporary multisig wallet | Scan and check → confirm to return to this wallet; clear temporary configuration when the session ends |

Cancelling scanning or review does not adopt the new policy. While configuration is pending, the address list is unavailable; each transaction scan requires choosing to complete configuration or confirming limited-verification risk.

## 4. Viewing and Verifying Addresses

Wallet home → receive addresses → switch between receive and change chains → page by index. Tap an address to open a QR panel showing chain, index, and derivation path; close to return to the same list.

Select “Scan to verify address” to open the viewfinder. A match shows receive or change, index, and path; completion returns to the list. A non-match explains the current account and searched range, advises against using the address, and offers another scan.

Transaction, address, and multisig configuration scans share camera permission handling. Request permission only upon entering a scan. After denial allow return; after permanent denial offer app settings. Scanning errors allow a rescan.

## 5. Transaction Review and Signing

```mermaid
flowchart TD
    Wallet["Wallet home"] -->|Complete configuration| Scan["Scan transaction"]
    Wallet -->|Multisig configuration pending| Risk["Limited-verification notice"]
    Risk -->|Accept risk| Scan
    Risk -->|Import configuration| Policy["Scan and check multisig configuration"]
    Policy --> Wallet
    Scan -->|Reject| Reject["Show rejection reason"]
    Reject --> Wallet
    Scan -->|Reviewable| Review["Transaction review"]
    Review -->|View address| Address["Complete address panel"]
    Address -->|Close| Review
    Review -->|Back, abandon transaction| Wallet
    Review -->|Slide to confirm| Pin["Enter this transaction's PIN and tap card"]
    Pin -->|Cancel authorization| Review
    Pin --> Sign["Signing progress"]
    Sign -->|Card removed| Pause["Interruption and completed progress"]
    Pause -->|Continue| Retry["Retap, re-enter PIN if needed"]
    Retry --> Sign
    Sign -->|Complete| QR["Signed transaction QR"]
    QR -->|Scanned| Wallet
```

### Review and Confirmation

A saved wallet can enter offline review directly without first tapping a card. If limited verification is selected for pending multisig, display the notice throughout review. The rejection page explains the reason and returns to the originating wallet.

Payments, data outputs, and change all show their original zero-based transaction output index. Change additionally shows the change address derivation index and wallet script type, and states that the wallet descriptor verified it. Suspected change remains a payment.

The complete-address panel offers a character-by-character view. Closing it restores position and reading progress. A different transaction requires a new scan. After reading to the end and sliding to confirm, proceed to this transaction's PIN and tap authorization.

There is no separate abandon button on review. Top-bar and system Back directly abandon this review and return to the originating wallet; no signature has been made, so no second confirmation is needed.

### Authorization, Interruption, and Return

| Situation | Next step |
| --- | --- |
| Cancel authorization | Return to this review if no verified signature has been produced |
| Wrong PIN or card | If PIN retry is permitted, remain in the flow and re-enter. For the wrong card on a saved wallet, retain review, show the target card name, and allow another card tap or return to review. Reject signing on account mismatch |
| Card removal | Show completed progress. To continue, retap the original card and re-enter PIN if needed, then return to signing progress. See [01 section 7](../01-product-specification.md#7-transaction-review-signing-and-return) for resumption conditions |
| Back during signing or pause | First confirm whether to continue or abandon. Abandoning a transaction being signed ends the session; abandoning a paused transaction discards verified signing progress |
| Signed transaction | Display a return QR. For multisig distinguish awaiting additional signatures from verified threshold reached. Return to the original wallet after the watch-only wallet scans it; a temporary wallet can also be cleared and exited |

## 6. Card Initialization and Recovery

From “Card tools → Initialize new card,” choose a card type and tap, or enter from the blank-card prompt while adding a wallet. Continue from missing steps according to identification; for a card with an existing wallet, offer account reading or a separately initiated reset.

### Initialization Wizard

- **Satochip**: Set up card → write key → write card. If no PIN is set, enter the new PIN twice; after a match show “Confirm PIN setup” and choose “Tap card to set up.” If a PIN is set but no wallet written, enter the existing PIN once, show “Confirm PIN verification,” warn that an incorrect PIN reduces remaining attempts, and choose “Tap card to verify.” Tap-waiting and processing prompts match the selected operation. Both paths proceed to source selection after verification.
- **Keycard**: Write identity → set PIN/PUK → create wallet. Reuse first-tap identification and skip completed steps.

| Source | Page order and return |
| --- | --- |
| Create a new mnemonic | Prepare entropy → re-enter PIN if needed → explicitly tap for randomness → transcribe 24 words → re-enter all words and submit. On entropy failure retry or explicitly confirm fallback according to available options |
| Review or abandon a new backup | After failed verification, revisit the same original words or re-enter from the first word. When abandoning the displayed backup and returning to source selection, warn that previously transcribed material is no longer applicable |
| Import an existing mnemonic | Go directly to 12-word entry. Switching to 24 retains input; switching back requires confirmation before clearing only when more than 12 words have been entered. Individual words can be edited after validation failure. Returning with nonempty input requires confirmation before clearing |

Both paths converge on passphrase selection. Without a passphrase, continue to wallet fingerprint review. With one, enter → review plaintext or return to edit → re-enter and confirm → review fingerprint. After user confirmation, tap the original card to write and verify by readback. For an unknown outcome, guide the user to retain the backup and check the original card; do not rewrite directly.

On success the wallet can be named and saved. When entered from card tools, saving can be deferred and the user can return to card tools. After an explicit abort and cleanup, return to card tools or Home according to origin; do not automatically return if backgrounding, screen lock, or loss of security conditions occurs during cleanup.

## 7. Card Management and Reset

Home's “Card tools” provides “My Cards,” “Initialize new card,” and “Reset card.” Management started from a saved card's details carries the target directly, without selecting another card of the same model.

### My Cards

- Tap a card record for details, where the user can rename it, expand its hardware public key, or see associated wallets across networks. Same-network wallets open directly; cross-network wallets prompt the user to switch networks in settings first.
- “Remove from this device” first refreshes associated wallets. Block removal and explain if associations exist or the query fails; otherwise show removal confirmation.
- “Verify another card” appears in the list only when at least one card is recorded. It opens read-only identification, showing the recognized card name or an indication that the card is not recorded locally, with expandable technical details. It is absent from the empty state and neither enrolls a card nor starts authorization.

### Changing PIN and Resetting a Card

| Task | Page order and exception handling |
| --- | --- |
| Change PIN | Card details → read-only status check → enter old PIN, set and confirm new PIN → tap to submit. A card not fully set up can proceed to initialization |
| PIN blocked | Guide an enrolled Keycard to PUK entry and new PIN setup. Explain reset and backup recovery for Satochip. For an unknown credential-submission outcome, guide a read-only check and, where allowed, one explicit new-PIN verification |
| Before reset | Select model in card tools or enter from card details → identify target → review erase scope and backup requirements → check that backup exists and irreversibility is understood → start reset. Explain if the card is already blank |
| Execute and check | Satochip 0.12 prompts to tap, hold, remove, and continue over five rounds, counting only completed rounds. 0.16 and Keycard execute in one tap. Show result after readback verification |
| Stop or interrupt | Back first confirms whether to stop. After ordinary focus loss, re-identify according to state, tap the original card to check the result, or view the verified result. After session termination, Home indicates an unverified result and does not automatically erase again |

## 8. Settings and Help

The upper-right gear on Home opens settings; Back returns through the hierarchy to Home.

- “Security and preferences” controls password protection, strict fee verification, Bitcoin network, and interface language. Enabling password protection first requires system authentication. End active sessions before switching networks. Selecting a language saves and closes the menu; outside tap or Back only closes it.
- “Help and About” opens the user guide, security information, terms of use and privacy policy, or About. Terms are for offline reading only and return to settings, with no separate consent step. The Home empty state can also open the guide. Security information expands by topic; About shows version, APK signing certificate fingerprint, and open-source licenses expandable by component.

### User Guide

Enter from “Learn how to use” on Home or “User Guide” in settings; initially show “Preparation.” Steps are prepare devices, add wallet, connect watch-only wallet, verify receive address, scan and sign transaction, and return and broadcast transaction. Tap a step directly or use “Previous” and “Next.” The last page shows a backup reminder; “Finish reading” and Back both return to this entry point.

The first five steps can each open “Backup reminder.” Both the guide and backup reminder can open “Security information,” returning through the hierarchy to the original step. Reopening the guide from an entry starts at the first step.
