<!-- source-sha256: ceedc2c97a4ab9d3f404d4c9d7e364b8be515c755049ea08e9c39aeb43f34bc8 -->

# Android UI Design Guidelines

> **Audience**: Designers, developers, and agents adding, changing, or reviewing Android interfaces.

Use this document to determine page layout, control feedback, and when risks appear. See [Page Flows](page-flow.md) for existing entry points, branches, and return destinations, and [01 Product Specification](../01-product-specification.md) for feature scope.

## 1. Design Principles

1. Organize each page around one primary task. First make the wallet, card, or transaction being operated on clear, then offer the next step. Use consistent names and feedback for the same action across entry points.
2. Show information needed for decisions directly. Risks, irreversible consequences, and verification scope must be visible before confirmation. Supporting information such as technical mechanisms and hardware public keys may be expandable on demand.
3. Prefer the existing [theme](../../../app-android/src/main/java/org/oms/signer/ui/Theme.kt) and [shared components](../../../app-android/src/main/java/org/oms/signer/ui/Components.kt). Prototypes check information hierarchy, form, and interaction intent; Android dimensions, typography, and adaptation come from the corresponding components. Prototype canvas dimensions and demo controls do not enter the product.
4. When adding a page, also design applicable normal, empty, waiting, cancelled, failed, and unknown-outcome states. Avoid intermediary pages whose sole purpose is explaining a technical process.

## 2. Page Structure and Layout

- **Top bar** identifies the current location; the body heading explains the task or result. Avoid synonymous repetition and decorative English labels. Align Back, title, and right-side actions on the same horizontal centerline. The Signet banner indicates network state; it is not a network switch.
- **Content area** uses the shared page's 20 dp horizontal margins. Left-align lists, forms, transaction review, and settings; center illustrations, tap-card waiting, and result conclusions. Leave clear space between wallet detail cards and the function list below; use soft shadows on cards.
- **Selection and grouping**: Mutually exclusive paths use whole-card clickable options with consistent minimum heights. Two-way switches have equal widths, with the selected item flush to its corresponding outer edge. Group parallel functions and settings in white cards, using consistent list rows and whitespace without dividers between rows. Group dangerous actions separately. Align the home title with the content's left edge.
- **Dividers** are only for content checked item by item, such as transaction review, address lists, account and device information, key-value tables, and numbered instructions. Use `Hairline` consistently. Do not add dividers to entry, menu, or settings lists.
- **Action area**: When space permits, place the next action at the bottom aligned with the body. On short viewports, allow the action area to scroll with content; it must not cover input, warnings, or the last item. QR pages prioritize visibility of the complete code and quiet zone.

## 3. Visual Language

| Use | Specification |
| --- | --- |
| Background and containers | Cool white `AppBg` (#F2F4F8); pure white for cards and QR frames. Wallet cards retain six colors, hardware cards three. Color aids recognition; still show name and source |
| Text | Primary `TextPrimary` (#0F172A), explanatory `TextSecondary` (#475569), auxiliary `TextTertiary` (#64748B). Do not weaken critical risks into auxiliary labels |
| Typography | Use `AppText`. H1 21/28 sp, H2 17/24 sp, RowTitle 16/22 sp, Body 15/22 sp, Secondary 14/20 sp, Small for row subtitles and compact descriptions 13/18 sp, Caption for badges and short labels 12/18 sp; values are font size / line height. Use monospaced Display or Value styles for prominent large numbers. UI text is at least 12 sp; do not define separate page-level sizes. Addresses, mnemonics, card faces, and fixed canvas layouts for checking may use sizes at least 12 sp as the layout requires. Unicode code-point annotations in passphrase character cells are the sole exception below 12 sp due to cell width |
| Emphasis and state | Standard primary buttons use `DeepInk`. Brand blue `BrandBlue` (#1D4ED8) emphasizes selection, enabled state, etc. Information blue, success green, warning amber, danger red, and neutral gray use theme foreground/background/border combinations with text or icons. Brand blue denotes switches, selection, current step, and key clickable actions only, not decoration. Danger red denotes dangerous actions, errors, and rejection only. Use theme colors rather than page-level literals. Illustration, card-face, and brand-graphic colors belong to their graphic definitions |
| Corners | Reuse `AppShape`: large cards 24 dp, embedded cards 16 dp, inputs and similar controls 12 dp, small containers 8 dp. Buttons are pill-shaped; bottom drawers have 24 dp top corners only |
| Icons | Shared icons are monochrome linear vectors, consistently using 1.6-unit strokes, round caps, and rounded joins on a 20-unit grid. Icons represent objects or actions; avoid giving one graphic multiple meanings. Use a receive arrow for receive addresses, sliders for management, a book for the guide, a shield for security information, and wallet and ID-card graphics for wallet and card identity. List lines, ellipsis, and warning triangle are reserved for list view, overflow menu, and actual warnings. Use dedicated pigeon and card-brand graphics rather than emoji or text symbols |

## 4. Shared Controls

| Control | Usage |
| --- | --- |
| Primary and secondary actions | `Primary` has a deep-ink background and white text; `Ghost` is outlined; `Quiet` is low-emphasis. Action buttons have a 48 dp minimum height; disabled buttons use theme grays and explain the missing condition |
| Dangerous actions | Use `DangerGhost` to enter a dangerous action; explicit confirmation may use red `DangerPrimary` with white text. Name object and action, such as “Remove wallet” or “Reset card,” instead of only “Confirm” |
| Hint cards | `HintCard` describes impact with a short title and body, with expandable details if needed. Information needed to decide whether to continue remains visible when collapsed |
| Steps and progress | `PhaseSteps` indicates steps only, with green completion. Hide normal steps on abnormal termination and show the appropriate recovery guidance. Use indeterminate progress for waiting and actual progress when the total is known |
| Public names | Wallet naming and card renaming use `AppTextField`, white with a darker border on focus, one-tap clear, and live character count |
| List rows | Entries, menus, and settings share `ListRow`. Minimum height 60 dp; icon well 40 dp with 12 dp corners and `IconWell` background; icon 22 dp; 14 dp icon-to-text spacing. The pigeon logo fills its black icon well. Title uses RowTitle, subtitle uses regular-weight Small and `TextSecondary`. Right chevron is 18 dp in `Chevron`, or may be replaced by state, switch, or two-way selector. At large font sizes move two-way selectors below titles without truncating them. Dangerous rows use danger foreground and background. White cards use `ListGroup`, without a border on cool-white pages and with a fine border inside white drawers |
| Settings | Align switches and labels within their group. Network uses a two-way selector; the language menu shows the current choice and does not steal main-window focus when open. The guide begins with watch-only wallet, pigeon logo, and hardware card illustrations of QR and NFC connections. Six numbered items with short labels in a white card are clickable; brand blue highlights the current step. Headings do not repeat numbers; navigation is at the card bottom and can scroll with the body on short screens or large fonts. Security information and licenses collapse by topic or component |

### Shared Composition Patterns

- Align key-value rows to the first text baseline. Step-bar progress segments are equal width, with text on a separate line aligned to its first baseline. Use vector icons for plus/minus, close, and directional indicators on buttons, retaining the action name. Secondary buttons on light backgrounds share disabled text color and a subtle border.
- Drag ordering uses the same long-press trigger and release-to-commit feedback in stacked-card and list views. Swiping a list row left provides shortcuts; the full menu remains available through More.
- Scroll-to-confirm pages with overflowing content use a bottom gradient and downward prompt to guide reading to the end before unlocking the primary action. Display long fingerprints or certificate fingerprints in monospaced groups of four characters for visual comparison.
- See [Page Flows](page-flow.md) and implementation for individual entry positions, item counts, and flows.

## 5. Navigation and Back

Top-bar and system Back follow the same hierarchy. Close menus, panels, or drawers before leaving the page. After viewing details, return to the original object and reading position. Normal exit returns silently without repeating generic cleanup messages.

When abandoning an unfinished transaction, clearing entered mnemonic words, exiting a temporary wallet, or stopping a reset, use a bottom confirmation drawer explaining what will be lost and the consequences of actions already taken. Continuing closes the drawer only. Security cleanup triggered by loss of focus does not wait for confirmation.

## 6. Feedback and State

- **Tap and busy**: Give feedback through selection, expansion, or result changes. Disable gray pressed ripples while retaining keyboard-focus feedback. Submit buttons reuse the component's 300 ms mount guard and repeated-tap throttling; block duplicate submission while busy.
- **Errors and interruptions**: Explain what happened, then known effects or remaining attempts, then an actionable next step. Retain safe context when recovery is possible. Unknown outcome takes precedence over a generic error; do not infer a write failed, guarantee funds are safe, or direct immediate resubmission.
- **Haptics and animation**: Input, confirmation, success, and rejection reuse [local haptic feedback](../../../app-android/src/main/java/org/oms/signer/ui/AppHaptics.kt), respect device preferences, and add no permissions. Animation follows the system reduced-motion setting and cannot replace state confirmation.

## 7. Forms and Secret Input

- PIN, PUK, mnemonic, and passphrase input use only built-in keyboards. Randomize the PIN and PUK 0–9 keys at the start of each new input, retry, or confirmation step, keeping them fixed during a single entry; keep Clear and Backspace in fixed positions at all times. Changes in layout must not affect accessibility descriptions, input cleanup, or submission boundaries. Place PIN and passphrase keyboards and confirmation near the bottom, retaining the target card and necessary risk prompts. PIN/PUK digit, clear, and backspace keys have equal heights of at least 48 dp, with 16 dp between keyboard and confirmation button. Shrink dots for longer PINs and use two rows above ten digits. Display the complete Keycard PUK on one monospaced line in groups of four.
- Use numbered two-column mnemonic cells. Outline the current cell in brand blue with a light-blue background. The cell area scrolls independently; candidate words and keyboard remain fixed below. Permit individual edits and retain correctable input after validation failure. The user explicitly submits a filled re-entry check.
- Mask passphrases by default; wrap mode keys when space is limited. A separate review page displays a four-column grid of characters with show/hide controls. Re-entry is a separate step with an explicit submit action.

## 8. Bitcoin and Hardware Card Interactions

- **Accounts and addresses**: A deep-blue card highlights the eight-character wallet fingerprint. Use monospace for paths, addresses, fingerprints, and public keys. Long public keys use `StackedMonoValue`, full-width below the label, on a light background and left-aligned. Group complete addresses in fours with subtly alternating brightness; do not specially bold the start or end. Separator spaces aid reading only; the same-window panel supports character-by-character comparison.
- **Scanning and QR display**: The top bar names the scan target. The dark viewfinder is square and adapts to available width (maximum `420 dp`, also protected by viewport height), with static corner guides and instructions at the bottom. Show collection progress below it for fragmented codes. The QR matrix includes a four-module quiet zone; borders must not intrude. Use `QrFrame`: watch-only wallet and signed-transaction export pages use `0 dp` inner padding and a square adapting to width (maximum `420 dp`, also protected by viewport height); the receive-address QR dialog keeps the default `14 dp` padding. Account export switches directly between text code and UR above the code, labels account type and path below, and shows no playback controls. Signed-transaction export puts density and speed in expandable settings; multi-frame codes show progress and support pause/resume.
- **Transaction review**: Always identify wallet origin. Present total and fee conclusions first, then each output's index, complete address, and amount. Mint green is reserved for verified change; suspected change stays under payments. Only after scrolling to the end enable the horizontal slide-to-confirm track (thumb with right arrow). Submit and give haptic feedback only on release at the end; release midway springs back. The bottom contains only the track and unread-content scroll prompt; use Back to abandon review. Highlight high fees, unverified fees, and limited-verification risks with warning emphasis. A new transaction resets reading progress and slider. Fields and warning language follow [04 section 3.2](../04-interfaces.md#32-transaction-confirmation-screen).
- **Tapping and signing**: Show phone and card separately during preparation; while waiting, move the card from the right to the back of the phone, showing overlap while held in place. Drive progress from actual card reads and signature verification. Use segmented progress for 1–8 signatures and continuous progress above that. Separately label locally verified signatures and the number of multisig inputs expected to reach threshold.

## 9. Security-Related Design Constraints

Show risks in the pre-use notice according to the [security model](../02-threat-model.md). Settings' “Help and About” provides access to “Terms of Use and Privacy Policy.”

Present first trust, fallback randomness, limited verification, and irreversible-operation warnings at the decision point, not only in help. When PIN retry is allowed, clear the keyboard and show a red banner above it; show remaining attempts only when reported by the card. Provide distinct paths for wrong card, account mismatch, and blocked PIN.

When designing a new page, use [02 section 4](../02-threat-model.md#4-secret-handling-and-lifecycle) to check secret display, screenshot protection, focus-loss cleanup, and return state. Collapse, masking, and navigation cannot substitute for actual cleanup.

## 10. Localization and Screen Adaptation

Copy and resources follow [Android UI Localization](../development/android-localization.md). Check key tasks in Simplified Chinese and English, on short viewports, and with enlarged text. Long warnings, complete addresses, amounts, and action buttons must remain readable and reachable; wrap, expand, or scroll when needed, without truncating values used for checking. Check menu focus, keyboard obstruction, slide confirmation, and QR quiet zones using relevant cases from [Device Acceptance](../development/testing/android-device-testing.md).
