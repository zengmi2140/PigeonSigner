package org.oms.signer

import android.app.Instrumentation
import android.content.Intent
import androidx.activity.compose.setContent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import org.oms.signer.bindings.AccountType
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.WalletSnapshot
import org.oms.signer.session.CardIdentityRecord
import org.oms.signer.session.CardIdentityRecordSource
import org.oms.signer.session.AccountSelection
import org.oms.signer.session.CardSessionUiState
import org.oms.signer.session.CardWalletReference
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.ui.CardFingerprintScreen
import org.oms.signer.ui.CardPinKeyboard
import org.oms.signer.ui.AccountScreen
import org.oms.signer.ui.LocalPageScroll

/** Public fixture for the first card account selection page only. */
fun checkCardAccountSelectionUi(test: Instrumentation): String {
    val ui = UiActions(test)
    val activity = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    ui.await { activity.hasWindowFocus() }
    val types = java.util.Arrays.asList(AccountType.P2PKH, AccountType.P2SH_P2WPKH, AccountType.P2WPKH, AccountType.P2WSH)
    val wallet = WalletSnapshot(AccountType.P2WPKH, types, byteArrayOf(1, 2, 3, 4),
        AppNetwork.SIGNET, 0u, "m/84h/1h/0h", "")
    val selectionTypes = types + listOf(AccountType.P2SH_P2WSH, AccountType.P2SH_MULTISIG)
    val state = HostState(page = HostPage.ACCOUNT, accountSelection = AccountSelection(HostPage.CARD_ACTIONS, selectionTypes))
    UiSnapshots.state(test, activity, state, "card-first-account-product-shell")
    var applied: Pair<UInt, AccountType>? = null
    test.runOnMainSync {
        activity.setContent {
            CompositionLocalProvider(LocalPageScroll provides rememberScrollState()) {
                AccountScreen(state) { account, kind ->
                    applied = account to kind
                }
            }
        }
    }
    test.waitForIdleSync()
    ui.seek(R.string.account_address_format_native_witness)
    ui.onScreen(R.string.account_address_type_label)
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.account_derivation_path_label) == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.account_network_label) == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_access_recognized, "Satochip 0.16") == null)
    UiSnapshots.capture(test, "card-first-account-selection-initial")
    ui.click(R.string.common_continue)
    check(applied == (0u to AccountType.P2WPKH))
    ui.click(R.string.account_choice_legacy_p2pkh)
    ui.click(R.string.account_index_add_description)
    ui.click(R.string.common_continue)
    check(applied == (1u to AccountType.P2PKH))
    ui.click(R.string.account_index_subtract_description)
    ui.click(R.string.common_continue)
    check(applied == (0u to AccountType.P2PKH))
    UiSnapshots.capture(test, "card-first-account-selection")
    ui.click(R.string.account_mode_multisig)
    ui.seek(R.string.account_choice_native_multisig)
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.account_choice_nested_multisig) == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.account_choice_legacy_multisig) == null)
    UiSnapshots.capture(test, "card-multisig-default")
    ui.click(R.string.common_continue)
    check(applied == (0u to AccountType.P2WSH))
    ui.click(R.string.account_mode_singlesig)
    ui.click(R.string.common_continue)
    check(applied == (0u to AccountType.P2WPKH))
    applied = null
    val editing = state.copy(wallet = wallet, accountSelection = null, editingAccount = true)
    test.runOnMainSync {
        activity.setContent {
            CompositionLocalProvider(LocalPageScroll provides rememberScrollState()) {
                AccountScreen(editing) { account, kind -> applied = account to kind }
            }
        }
    }
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, R.string.account_mode_multisig) == null }
    ui.seek(R.string.account_address_format_native_witness)
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.account_mode_multisig) == null)
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.account_choice_native_multisig) == null)
    ui.click(R.string.account_choice_legacy_p2pkh)
    ui.click(R.string.account_index_add_description)
    ui.click(R.string.account_apply_card)
    check(applied == (1u to AccountType.P2PKH))
    UiSnapshots.capture(test, "card-single-account-settings")

    val cardKey = ByteArray(33) { if (it == 0) 2 else 0x11 }
    val record = CardIdentityRecord(cardKey, CardIdentityRecordSource.NFC_SETUP, CardModel.SATOCHIP_V0_16, "Satochip #1")
    val reference = CardWalletReference(
        path = "m/84h/1h/0h",
        xpub = "tpub-public-account-xpub",
        firstReceiveAddress = "tb1q-public-receive-address",
    )
    val fingerprintBase = HostState(
        page = HostPage.CARD_FINGERPRINT,
        homeNetwork = AppNetwork.SIGNET,
        enrollingWallet = true,
        cardSession = CardSessionUiState(
            fingerprintPreview = "73C5DA0A",
            targetAccount = 0u,
            walletReference = reference,
        ),
    )
    fun renderFingerprint(state: HostState) {
        test.runOnMainSync {
            activity.setContent {
                CompositionLocalProvider(LocalPageScroll provides rememberScrollState()) {
                    CardFingerprintScreen(state, activity.session)
                }
            }
        }
        test.waitForIdleSync()
    }
    renderFingerprint(fingerprintBase)
    ui.seek(R.string.account_receive_address_zero_label)
    ui.seek(R.string.card_access_ownership)
    check(ui.onScreen("73C5 DA0A").top < ui.onScreen(R.string.account_xpub_label).top)
    check(ui.find(test.uiAutomation.rootInActiveWindow, "请核对下方钱包指纹、派生路径、账户 xpub 与收款地址 0。") == null)
    UiSnapshots.capture(test, "card-first-enrollment-fingerprint-unregistered")
    renderFingerprint(fingerprintBase.copy(cardSession = fingerprintBase.cardSession.copy(matchedRecord = record)))
    ui.seek(R.string.account_xpub_label)
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, R.string.account_receive_address_zero_label) == null }
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.account_receive_address_zero_label) == null) {
        "a registered card must not show the first receive address on the enrollment review"
    }
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.card_access_ownership) == null) {
        "a registered card must keep neutral account confirmation copy"
    }
    renderFingerprint(fingerprintBase.copy(cardSession = fingerprintBase.cardSession.copy(
        walletReference = reference.copy(firstReceiveAddress = null, accountType = AccountType.P2WSH),
    )))
    ui.seek(R.string.account_choice_native_multisig)
    ui.seek(R.string.account_wallet_save_policy_and_continue)
    ui.await { ui.find(test.uiAutomation.rootInActiveWindow, R.string.account_receive_address_zero_label) == null }
    check(ui.find(test.uiAutomation.rootInActiveWindow, R.string.account_receive_address_zero_label) == null) {
        "multisig account confirmation must not show a single-signature receive address"
    }
    checkSharedPinKeyboard(test, activity, ui)
    return "PASS: P13/P14 account selection and disclosure, P25 Satochip/Keycard shared keypad"
}

private fun checkSharedPinKeyboard(test: Instrumentation, activity: MainActivity, ui: UiActions) {
    val model = mutableStateOf(CardModel.SATOCHIP_V0_16)
    val revision = mutableIntStateOf(0)
    val cardName = mutableStateOf("Satochip #1")
    var submittedLength = 0
    var cleanup: (() -> Unit)? = null
    test.runOnMainSync {
        activity.setContent {
            CompositionLocalProvider(LocalPageScroll provides rememberScrollState()) {
                CardPinKeyboard(
                    model = model.value,
                    revision = revision.intValue,
                    targetCard = cardName.value,
                    registerCleanup = { erase -> cleanup = erase; { cleanup = null } },
                    onSubmit = { submittedLength = it.size; false },
                    onCancel = {},
                )
            }
        }
    }
    fun pressDigits(count: Int) = repeat(count) { ui.click(R.string.card_access_digit, 1) }
    fun verifyLength(length: Int, valid: Boolean) {
        ui.seek(R.string.card_access_length, "PIN", length)
        check(ui.hasEnabledAction(R.string.card_access_confirm_tap) == valid) { "PIN length $length has wrong submit state" }
    }

    ui.seek(R.string.card_access_target, "Satochip #1")
    val digitBounds = (0..9).map { ui.onScreen(R.string.card_access_digit, it) }
    val digitOneBounds = digitBounds[1]
    val clearBounds = ui.onScreen(R.string.card_access_clear_credential, "PIN")
    val deleteBounds = ui.onScreen(R.string.card_access_delete_digit, "PIN")
    check(kotlin.math.abs(clearBounds.top - deleteBounds.top) <= 2 && clearBounds.right < deleteBounds.left) {
        "clear and delete keys must flank the bottom PIN row"
    }
    for (bounds in digitBounds + listOf(clearBounds, deleteBounds)) {
        check(kotlin.math.abs(bounds.width() - clearBounds.width()) <= 2) {
            "PIN keypad keys must share uniform 3-column width"
        }
    }
    val bottomRowDigits = digitBounds.filter { kotlin.math.abs(it.top - clearBounds.top) <= 2 }
    check(bottomRowDigits.size == 1 &&
        clearBounds.right <= bottomRowDigits[0].left &&
        bottomRowDigits[0].right <= deleteBounds.left) {
        "bottom PIN row must place the 10th randomized digit between clear and delete"
    }
    val upperDigits = digitBounds.filter { it.bottom <= clearBounds.top }
    val upperRows = upperDigits.groupBy { it.top / 4 }.values.map { it.size }.sorted()
    check(upperDigits.size == 9 && upperRows == listOf(3, 3, 3)) {
        "upper PIN keypad must have 3 rows of 3 digits: rows=$upperRows"
    }
    pressDigits(3)
    check(ui.onScreen(R.string.card_access_digit, 1) == digitOneBounds) { "PIN keypad moved during one input" }
    check(ui.onScreen(R.string.card_access_clear_credential, "PIN") == clearBounds) { "clear key moved during one input" }
    check(ui.onScreen(R.string.card_access_delete_digit, "PIN") == deleteBounds) { "delete key moved during one input" }
    verifyLength(3, false)
    pressDigits(1)
    verifyLength(4, true)
    pressDigits(2)
    verifyLength(6, true)
    pressDigits(1)
    verifyLength(7, true)
    pressDigits(3)
    verifyLength(10, true)
    pressDigits(1)
    verifyLength(11, true)
    test.runOnMainSync { cardName.value = "Satochip #2" }
    ui.seek(R.string.card_access_target, "Satochip #2")
    verifyLength(11, true)
    ui.click(R.string.card_access_delete_digit, "PIN")
    verifyLength(10, true)
    pressDigits(6)
    verifyLength(16, true)
    check(!ui.hasEnabledAction(R.string.card_access_digit, 1))
    test.runOnMainSync {
        checkNotNull(cleanup).invoke()
        revision.intValue++
    }
    verifyLength(0, false)

    test.runOnMainSync {
        model.value = CardModel.KEYCARD4
        cardName.value = "Keycard #1"
    }
    ui.seek(R.string.card_access_target, "Keycard #1")
    pressDigits(5)
    verifyLength(5, false)
    pressDigits(1)
    verifyLength(6, true)
    check(!ui.hasEnabledAction(R.string.card_access_digit, 1))
    ui.click(R.string.card_access_confirm_tap)
    check(submittedLength == 6)
    verifyLength(0, false)
}
