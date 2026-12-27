<!-- source-sha256: 418107ed6297271a6903c8e68436fd593e74acd21d97e07a8c8397f053e817e5 -->

# Pigeon Signer: Product Specification

> **Audience**: Product owners, designers, developers, and agents.

This document defines the tasks users can perform in the Android product and the expected outcomes on success, cancellation, interruption, or insufficient information. See [Page Flow](design/page-flow.md) for navigation, [UI Guidelines](design/ui-guidelines.md) for layouts and controls, [02](02-threat-model.md) for security conditions and risks, and [04](04-interfaces.md) for interfaces, transaction rules, and formats. Hardware compatibility is documented in [Test Results and Coverage](development/testing/evidence.md#compatibility-and-validation-scope); check the [security requirements](02-threat-model.md#before-using-real-assets) before using real assets.

## 1. Product Positioning and Responsibilities

Pigeon Signer serves users who keep Bitcoin signing keys on hardware cards and want to independently review transactions on a dedicated offline Android phone. Three parties cooperate on each transaction.

| Participant | Responsibility | Functional boundary |
| --- | --- | --- |
| Watch-only wallet such as Sparrow | Manage public accounts, construct transactions, combine signatures, finalize, and broadcast | Cannot confirm a payment on the phone for the user or replace the wallet policy confirmed on the phone |
| Offline phone | Exchange public data and transactions by QR code, verify accounts, addresses, and transactions, display review results, request signatures over NFC, and verify each signature | Does not query balances or transaction history online, broadcast transactions, or provide mnemonic-only signing |
| Satochip or Keycard | Store keys and sign as authorized | Routine signing private keys stay on the card. The card cannot verify the recipient, amount, or fee for the user; review depends on the trusted phone display |

The phone must be used in a single window, with airplane mode on and Wi-Fi and Bluetooth off. If offline conditions are not met, the app blocks use and identifies the missing conditions; if they are lost during use, it terminates sensitive sessions. First use and important safety-notice updates require confirmation. Camera permission is requested only when scanning public data or transactions; denying it does not prevent browsing local profiles. Secrets are entered only through the built-in keyboard; SeedQR is neither generated nor scanned.

## 2. Initialization and Card Writing

Users can explicitly initialize a new card or enter initialization after a blank card is identified while adding a wallet. The app continues setup according to card type and completed steps. A card with an existing wallet enters account reading; initialization cannot directly overwrite the wallet.

- **Set up the card.** Lock the target card identity and set required credentials. If Keycard lacks an identity, establish one first, then set the PIN and show the user the PUK for separate safekeeping.
- **Create a wallet.** Generate 24 BIP39 words. By default mix phone and card randomness; if card entropy fails or is unavailable, apply the [entropy-source rules](02-threat-model.md#42-creating-mnemonics-and-entropy-sources), switching to phone randomness alone only with explicit confirmation. The user must re-enter the complete backup in order and match every word to continue. Regenerating after abandonment changes the entire word set; previously written words no longer correspond to the new wallet.
- **Restore from backup.** Import and validate 12 or 24 BIP39 words. Both creation and recovery support a passphrase, which must be reviewed and entered again. Different passphrases produce different wallets; mnemonic validation cannot determine whether the passphrase is correct.
- **Write and verify.** Write only to the same card and report success only after reading back and checking the expected account. The user may save the default native SegWit account 0 as a wallet. When entering from card tools, the user may also finish initialization without creating a profile yet.

Backgrounding or locking the screen clears any mnemonic being processed. An interruption before writing permits card-writing material to be prepared again. If writing may have been sent, retain the backup and recheck the original card and expected account; automatic rewriting is forbidden. Exiting the app cannot undo operations already performed by the card.

## 3. Card Management

A card record identifies a physical card; a wallet profile identifies an account and policy on a network. They are managed separately, and the card hardware public key and wallet master fingerprint are not interchangeable.

| User goal | Expected behavior and limits |
| --- | --- |
| View and verify | Remember cards during initialization and wallet saving. Local records, hardware public keys, and associated wallets across networks remain viewable even without NFC. Support renaming and tap-to-verify; users must explicitly switch networks before opening a wallet on another network |
| Remove a record | Remove only the local record. Removal is forbidden while an associated wallet exists on any network or profile state cannot be established. No card identity backup code export or QR recovery is provided |
| Change PIN | Start from a registered card and verify identity and status first. Initialized, unlocked cards can change PIN |
| Unlock | Only a registered Keycard with a locked PIN can be unlocked with PUK and assigned a new PIN. Satochip PUK unlock is unavailable. The app does not manage card 2FA |
| Factory reset | Identify the target card, explain the irreversible scope of erasure, and require backup confirmation. Reset according to card type and report completion only after verifying the original card's state. Reset does not depend on a local record |

If communication is interrupted after changing credentials or resetting, distinguish not performed, unknown outcome, and verified completion. For an unknown outcome, first check the original card read-only; automatic retransmission and PIN guessing are forbidden. See [Shared Card Interface](protocols/card-interface.md) for details.

## 4. Creating and Managing Wallets

The local signing account must be read from a hardware card. First use handles identity trust according to card type; required risk confirmation for an unregistered card cannot be skipped. The user selects account type and index, checks network, master fingerprint, derivation path, and account public key, and decides whether to save. Matching master fingerprints alone cannot establish account equality.

Singlesig defaults to native SegWit account 0. Users may instead select legacy, nested SegWit, or a card-supported Taproot key-path account. If card policy disallows the selection, prompt the user to choose again; do not silently substitute an account. Supported scope is in [04 section 3.4](04-interfaces.md#34-singlesig-account-types).

| Behavior | Temporary use for this session | Saved wallet |
| --- | --- | --- |
| Later use | Valid only in this session; may be converted to a saved wallet | Confirmed public profile protected with a hardware key. Browse, scan, and review directly; signing still requires authorization by the original card |
| Change account | Singlesig type or index can be changed by tapping the card again. Switching between singlesig and multisig, changing a multisig account, or changing cards requires a new session | The profile is bound to the original account; another account requires a separate wallet |
| After signing | Session remains valid and can continue or be cleared | End the current signing session while retaining the public profile |
| Exit and removal | Read the card again after session end; temporary policy is cleared with the session | Rename or remove locally. Removing a wallet does not erase the card or automatically remove its card record |

Only one current wallet is operated at a time. Home separates profiles by network, supports stacked-card and list views, and remembers the view preference and wallet order per network. Report an explicit error if a profile cannot be saved or read securely. The phone does not save mnemonics, passphrases, PINs, or signing private keys.

## 5. Account Export and Address Verification

- **Create a watch-only wallet.** Export the public account for singlesig, or the local cosigner public key and derivation origin for multisig. Animated QR and text QR are supported for import into a watch-only wallet. Both sides should be able to compare network, account type, path, master fingerprint, and receiving and change addresses.
- **View addresses.** Independently derive receiving and change addresses for the current wallet, with paginated browsing and individual address QR codes. Multisig requires confirmation of the complete configuration first.
- **Verify an external address.** Scan an address or `bitcoin:` URI and search a bounded range on both chains of the current network and account. On a match, display the chain, index, and complete path. If no match is found, state the searched range and advise against using the address; do not assert that it does not belong to the wallet under any path.

See [04 section 3.3](04-interfaces.md#33-current-wallet) for address search ranges and [QR Codes and Data Exchange](protocols/qr-codes.md) for QR formats and scanning limits.

## 6. Multisig Wallets

Android supports BIP48 native P2WSH multisig. Users may first save their own account, then have the watch-only wallet collect participants' public keys and threshold and return the complete public configuration. A complete configuration can also be scanned to create a multisig profile. A confirmed local account can be reused only when network, complete derivation origin, and extended public key all match; otherwise a card tap is required to verify it on the spot. The phone must distinguish these two states.

| Configuration state | Available actions | Transaction review |
| --- | --- | --- |
| Pending configuration | Export the local public key and import configuration. Wallet addresses cannot be derived. Before each transaction scan, choose to complete configuration or explicitly accept limited-verification risk | Verify signability only against the local public key and transaction script, persistently warning that complete ownership cannot be proven. Display all outputs as external payments; even suspected change counts as payment |
| Confirmed | View the complete policy, derive and verify addresses | Verify inputs and change against the complete policy and show the number of inputs verified to meet the threshold. Reject signing on verification failure; do not fall back to limited verification |

Import must match the local account, and the user must verify network, script, threshold, and each cosigner's fingerprint, derivation path, and complete extended public key. A new policy cannot be adopted before confirmation. Configuration changes invalidate earlier review. A public key from the same card may be used to create a separate multisig wallet; the original profile's policy remains unchanged. See [04 section 3.3](04-interfaces.md#33-current-wallet) for import formats and matching conditions.

## 7. Transaction Review, Signing, and Return

1. **Import.** The watch-only wallet constructs a PSBT v0 and the phone receives it by QR code. A transaction cannot create or replace a wallet. Reject unsupported formats, contradictory transaction data, or transactions with no locally signable input within the current verification scope. A different transaction requires a new scan and review.
2. **Review.** Display the current wallet, input ownership, complete address and amount for each payment, change, fees, and risk warnings. Unprovable change counts as payment. When the fee is verifiable, display total spending including the fee. Otherwise, sum payments only, warn separately that the fee is unverified, omit verified total spending and fee percentage, and warn against repeat signing.
3. **Authorize each transaction.** Long review content must be scrolled to the bottom before confirmation. Transaction contents must not change after confirmation; any change requires reimport and review. The user enters the PIN for this transaction and taps the card. Signing authorization with a locked identity first checks the bound identity, then verifies the PIN and rechecks the complete account live. Never send the PIN to a wrong card. An account mismatch clears temporary credentials and rejects signing. A PIN used to read an account cannot authorize a payment. On first reading an unregistered card, lock the identity confirmed on the first tap before sending the PIN, with no card-type exception ([first-use trust boundary](02-threat-model.md#5-satochip-security-boundary)).
4. **Sign and return.** The phone independently verifies each signature before counting progress. Singlesig returns a trimmed signed PSBT; multisig retains the original transaction, existing signatures, and locally added signatures. The watch-only wallet scans, combines, and finalizes it. A signed result on the phone means only that local signing is complete; it does not establish that a multisig threshold is met or the transaction broadcast.

**Cancellation and resumption.** Before any verified signature exists, cancelling authorization clears the transaction PIN and returns to review. If the card disconnects, the same session may retain verified progress and sign only unfinished items after rechecking the original card and complete account. PIN re-entry may be omitted only for the same transaction while recovery credentials remain valid. Focus loss clears the PIN; the [session cleanup rules](02-threat-model.md#45-focus-loss-screen-off-and-session-termination) determine what state may remain. Abandonment discards progress and late results; a new transaction requires new authorization. Resumption is unavailable after session end, and same-session repeat-signing protection does not extend across sessions or devices.

See [04 sections 3.1–3.2](04-interfaces.md#31-psbt-validation-rules) for review and rejection conditions and [02 section 2.2](02-threat-model.md#22-transaction-authorization-and-resumption) for authorization and interruption boundaries.

## 8. Settings and Help

| Setting | Effect on the user |
| --- | --- |
| Bitcoin network | Mainnet by default; switch to Signet when no wallet session is active. Switching does not migrate profiles or change the network of an already reviewed transaction |
| Password Protection | Off by default. Enabling requires a secure system lock screen and authentication. Protects wallet and card records; reauthentication is required on cold start or return from background or screen off. Cancelling authentication leaves the app locked; repeated authentication is unnecessary within one unlocked session. System authentication does not replace the card PIN |
| Strict fee verification | Defaults to compatibility with compact watch-only-wallet transactions. When enabled, transactions that would otherwise warn of an unverified fee because complete previous transactions are missing are rejected |
| Interface language | English or Simplified Chinese can be selected in the app. Without a manual selection, match the system's preferred languages and fall back to English if unsupported; there is no in-app “follow system” option. Language changes do not alter security rules for user names, addresses, transaction data, or authorization state. See [Android UI Localization](development/android-localization.md#1-language-selection-and-system-fallback-contract) for system settings and matching rules |
| Help and About | Provide an in-app guide, security information, Terms of Use and Privacy Policy, version, open-source licenses, and the package signing certificate's SHA-256 fingerprint for independent source verification |

## 9. Backup and Recovery

Restoring signing capability depends on an offline paper mnemonic backup and the passphrase used at creation. The app cannot read the original mnemonic from a used card or recover a forgotten passphrase using a PIN, PUK, or phone profile. Multisig also requires a separate backup of the complete public configuration; the local account alone cannot restore the cosigning policy.

- **Replace the phone.** Read the account again from the original card and check addresses; reimport multisig configuration. Protected local profiles cannot be migrated through system backup.
- **Replace the card.** Initialize a compatible blank card from the backup, recheck the account and addresses, and establish a new card binding. Restoring the same account does not copy the original card's hardware identity.
- **Rebuild the watch-only wallet.** Re-export the public account for singlesig or use the complete public configuration for multisig; verify receiving and change addresses before use.

See [02 section 3.1](02-threat-model.md#31-loss-damage-and-recovery) for loss, damage, and backup exposure.
