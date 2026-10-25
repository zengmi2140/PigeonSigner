package org.oms.signer.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import org.oms.signer.bindings.AppNetwork

fun main() = runBlocking {
    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    var now = 100L
    var exits = 0
    val controller = SessionController(true, { now }, dispatcher, { exits++ })
    suspend fun idle() = withTimeout(5000) {
        while (controller.state.value.busy) delay(1)
    }
    check(controller.state.value.page == HostPage.HOME)
    val submittedPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    check(controller.stagePendingCardPin(submittedPin))
    check(submittedPin.all { it == 0.toByte() })
    val detachedPin = controller.takePendingCardPin()
    check(detachedPin != null)
    detachedPin.cancel()
    val cancelledPin = byteArrayOf(0x35, 0x36, 0x37, 0x38)
    check(controller.stagePendingCardPin(cancelledPin))
    check(cancelledPin.all { it == 0.toByte() })
    controller.pauseDisplay()
    check(controller.takePendingCardPin() == null) { "rotation/background must erase a PIN awaiting the card" }
    controller.foreground()
    controller.beginImport()
    idle()
    check(controller.state.value.page == HostPage.IMPORT)
    for (index in 0 until 11) { controller.pushWord(0u); idle() }
    controller.pushWord(3u); idle()
    check(controller.state.value.wordCount == 12)
    controller.finishWords(); idle()
    check(controller.state.value.page == HostPage.PASSPHRASE_CHOICE)
    val invalid = byteArrayOf(-1)
    controller.choosePassphrase(invalid); idle()
    check(invalid.all { it == 0.toByte() })
    check(controller.state.value.error == HostError.INVALID_PASSPHRASE)
    controller.dismissError()
    val empty = ByteArray(0)
    controller.choosePassphrase(empty)
    controller.requestEnd()
    idle()
    check(controller.state.value.endConfirmation)
    controller.keepSession()
    check(!controller.state.value.endConfirmation)
    check(controller.state.value.fingerprint == "73c5da0a")
    controller.confirmFingerprint(); idle()
    check(controller.state.value.page == HostPage.ACCOUNT)
    check(controller.state.value.wallet?.network == AppNetwork.SIGNET)
    controller.changeAccount(AppNetwork.BITCOIN, 0u); idle()
    check(controller.state.value.wallet?.network == AppNetwork.BITCOIN)
    controller.showAccountSettings()
    check(controller.state.value.editingAccount)
    controller.keepAccount()
    check(controller.state.value.page == HostPage.WALLET)
    check(controller.state.value.wallet?.network == AppNetwork.BITCOIN)
    controller.pauseDisplay()
    now += 60000
    controller.foreground()
    check(exits == 0 && controller.state.value.foreground)
    controller.background()
    check(!controller.state.value.foreground)
    now += 29999
    controller.foreground()
    check(exits == 0 && controller.state.value.foreground)
    val pendingCamera=java.util.concurrent.CompletableFuture<Unit>()
    check(controller.trackCameraDrain(pendingCamera))
    controller.background()
    now += 15000
    controller.background()
    now += 15000
    controller.foreground()
    delay(50)
    check(exits==0) {"shutdown did not drain camera work"}
    pendingCamera.complete(Unit)
    withTimeout(5000) { while (exits == 0) delay(1) }
    check(exits == 1)
    check(controller.state.value.page == HostPage.ENDED)
    check(controller.state.value.wallet == null && controller.state.value.fingerprint == null)
    val afterEnd = byteArrayOf(84, 82, 69, 90, 79, 82)
    controller.choosePassphrase(afterEnd)
    check(afterEnd.all { it == 0.toByte() })
    controller.endSession()
    delay(10)
    check(exits == 1)
    val fresh = SessionController(false, { now }, dispatcher, { exits++ })
    check(fresh.state.value.page == HostPage.GUIDE)
    check(fresh.state.value.wallet == null && fresh.state.value.wordCount == 0)
    fresh.endSession()
    withTimeout(5000) { while (exits != 2) delay(1) }
    var pending = ByteArray(0)
    var pendingExited = false
    val interrupted = SessionController(true, { now }, dispatcher, {
        check(pending.all { it == 0.toByte() })
        pendingExited = true
    })
    suspend fun waitInterrupted() = withTimeout(5000) {
        while (interrupted.state.value.busy) delay(1)
    }
    interrupted.beginImport(); waitInterrupted()
    for (index in 0 until 11) { interrupted.pushWord(0u); waitInterrupted() }
    interrupted.pushWord(3u); waitInterrupted()
    interrupted.finishWords(); waitInterrupted()
    pending = byteArrayOf(84, 82, 69, 90, 79, 82)
    interrupted.choosePassphrase(pending)
    val rejected = byteArrayOf(65, 66)
    interrupted.choosePassphrase(rejected)
    check(rejected.all { it == 0.toByte() })
    interrupted.endSession()
    withTimeout(5000) { while (!pendingExited) delay(1) }
    check(interrupted.state.value.page == HostPage.ENDED)
    check(interrupted.state.value.fingerprint == null && interrupted.state.value.wallet == null)
    val wrongThreadBytes = byteArrayOf(65)
    val wrongThread = Thread {
        try {
            interrupted.choosePassphrase(wrongThreadBytes)
            error("wrong-thread action accepted")
        } catch (_: IllegalStateException) { }
    }
    wrongThread.start()
    wrongThread.join()
    check(wrongThreadBytes.all { it == 0.toByte() })
    val wrongThreadPin = byteArrayOf(0x31, 0x32, 0x33, 0x34)
    val wrongThreadPinAction = Thread {
        try {
            interrupted.stagePendingCardPin(wrongThreadPin)
            error("wrong-thread PIN action accepted")
        } catch (_: IllegalStateException) { }
    }
    wrongThreadPinAction.start()
    wrongThreadPinAction.join()
    check(wrongThreadPin.all { it == 0.toByte() })
    val gated = SessionController(true, { now }, dispatcher, { exits++ })
    gated.updateConnectivity(Connectivity(airplane = true, wifi = true, bluetooth = false))
    check(gated.state.value.page == HostPage.HOME && exits == 2) { "entry pages show the gate instead of ending" }
    gated.beginImport(); gated.showCardFirstTap(); delay(10)
    check(gated.state.value.page == HostPage.HOME && !gated.state.value.busy) { "online entry must be refused" }
    gated.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = false))
    gated.beginImport(); withTimeout(5000) { while (gated.state.value.busy) delay(1) }
    check(gated.state.value.page == HostPage.IMPORT)
    gated.updateConnectivity(Connectivity(airplane = true, wifi = false, bluetooth = true))
    check(gated.state.value.page == HostPage.ENDED && gated.state.value.externalConnection)
    withTimeout(5000) { while (exits != 3) delay(1) }
    println("PASS: native host session, explicit passphrase, input wiping, deadline boundary, no extension, idempotent shutdown fresh state, busy rejection and shutdown during JNI, offline gate and mid-session connection end")
}
