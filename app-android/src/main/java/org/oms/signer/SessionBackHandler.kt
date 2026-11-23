package org.oms.signer

import org.oms.signer.session.HostPage
import org.oms.signer.session.SessionController

internal fun handleSessionBackPress(session: SessionController, onFinish: () -> Unit) {
    val state = session.state.value
    if (state.endConfirmation) {
        session.keepSession()
        return
    }
    if (state.error != null) {
        session.dismissError()
        return
    }
    when (state.page) {
        HostPage.CAMERA_CHECK -> session.showGuide()
        HostPage.HOME, HostPage.GUIDE -> onFinish()
        HostPage.CARD_IDENTIFY -> session.cancelCardIdentify()
        HostPage.CARD_VERSION -> session.leaveCardVersions()
        HostPage.CARD_ACTIONS -> session.backFromCardActions()
        HostPage.KEYCARD_REGISTRY -> session.backFromKeycardRegistry()
        HostPage.KEYCARD_MANAGE -> session.leaveKeycardManage()
        HostPage.KEYCARD_DETAIL, HostPage.KEYCARD_BACKUP -> session.showKeycardRegistry()
        HostPage.KEYCARD_RECOVERY -> session.leaveKeycardRecovery()
        HostPage.KEYCARD_SETUP -> session.leaveKeycardSetup()
        HostPage.KEYCARD_CREDENTIALS -> session.leaveKeycardCredentials()
        HostPage.CARD_FIRST_TAP -> session.cancelCardIdentityFlow()
        HostPage.CARD_REAUTHORIZE, HostPage.CARD_FINGERPRINT -> session.cancelCardIdentityFlow()
        HostPage.IMPORT -> session.cancelEmptyImport()
        HostPage.WORDS -> when {
            state.seedDraft.pendingWordTarget != null -> session.cancelWordTarget()
            state.seedDraft.editingWord != null -> session.cancelWordEdit()
            else -> session.cancelWords()
        }
        HostPage.CARD_INIT -> if (!session.cardInit.back()) session.cancelCardInit()
        HostPage.CARD_RESET -> session.cancelCardReset()
        HostPage.CARD_PIN_MANAGE -> if (!session.cardPinManage.back()) session.leaveCardPinManage()
        HostPage.SEED_SCAN, HostPage.PSBT_SCAN, HostPage.ADDRESS_SCAN, HostPage.POLICY_SCAN, HostPage.KEYCARD_SCAN -> session.leaveScanner()
        HostPage.ADDRESS_RESULT -> session.returnToAddressList()
        HostPage.REVIEW, HostPage.REJECTED, HostPage.SIGNED_QR -> session.discardTransaction()
        HostPage.ADDRESS_DETAIL -> session.returnToReview()
        HostPage.ADDRESS -> if (state.addressBook.qrIndex != null) session.hideAddressQr() else session.returnToWallet()
        HostPage.ACCOUNT_QR, HostPage.POLICY_REVIEW -> session.returnToWallet()
        HostPage.ACCOUNT -> session.leaveAccountSelection()
        HostPage.WALLET -> session.requestEnd()
        else -> session.requestEnd()
    }
}
