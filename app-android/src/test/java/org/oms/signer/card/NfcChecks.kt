package org.oms.signer.card

import org.oms.signer.bindings.CardChannelException
import org.oms.signer.bindings.CardChannel
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

private class TestTag(override val identifier: ByteArray = byteArrayOf(1, 2, 3, 4)) : NfcTagHandle

private class TestNfcPlatform(var current: NfcAvailability) : NfcReaderPlatform {
    private var callback: ((NfcTagHandle) -> Unit)? = null
    var enables = 0
    var disables = 0
    var removalAccepted = true
    var removal: (() -> Unit)? = null

    override fun availability(): NfcAvailability = current
    override fun enableReaderMode(onTag: (NfcTagHandle) -> Unit) {
        enables++
        callback = onTag
    }
    override fun disableReaderMode() {
        disables++
        callback = null
    }
    fun discover(tag: NfcTagHandle) { callback?.invoke(tag) }
    override fun waitForRemoval(tag: NfcTagHandle, onRemoved: () -> Unit): Boolean {
        removal = onRemoved
        return removalAccepted
    }
}

private class TestIsoDep(
    override val maxTransceiveLength: Int = 32,
    private val connectBlock: () -> Unit = {},
    private val transceiveBlock: (ByteArray) -> ByteArray = { it + byteArrayOf(0x90.toByte(), 0x00) },
) : IsoDepTransport {
    @Volatile var connected = false
    @Volatile var closed = false
    var timeoutMs = 0
    var connectThread: Thread? = null
    var transceiveThread: Thread? = null
    var commands = Collections.synchronizedList(mutableListOf<ByteArray>())
    var closeCount = AtomicInteger()

    override val isConnected: Boolean get() = connected && !closed
    override fun connect() {
        connectThread = Thread.currentThread()
        connectBlock()
        connected = true
    }
    override fun transceive(command: ByteArray): ByteArray {
        transceiveThread = Thread.currentThread()
        commands.add(command.copyOf())
        return transceiveBlock(command)
    }
    override fun setTimeout(timeoutMs: Int) { this.timeoutMs = timeoutMs }
    override fun close() {
        closeCount.incrementAndGet()
        closed = true
        connected = false
    }
}

private val standaloneWorkers = mutableListOf<java.util.concurrent.ExecutorService>()

private fun channelFor(link: TestIsoDep): IsoDepCardChannel {
    val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "test-iso-dep").apply { isDaemon = true }
    }
    standaloneWorkers += worker
    worker.submit { link.connect() }.get(2, TimeUnit.SECONDS)
    return IsoDepCardChannel(link, worker)
}

private fun defaultTimeoutReachesTransportBeforeDelivery() {
    val platform = TestNfcPlatform(NfcAvailability.ENABLED)
    val link = TestIsoDep()
    val controller = NfcReaderController(platform, IsoDepTransportFactory { link },
        Executors.newSingleThreadExecutor(), Executor { it.run() })
    val delivered = CountDownLatch(1)
    var timeoutAtDelivery = 0
    try {
        controller.onForeground()
        controller.start { timeoutAtDelivery = link.timeoutMs; delivered.countDown() }
        platform.discover(TestTag())
        check(delivered.await(2, TimeUnit.SECONDS))
        check(timeoutAtDelivery == 10_000) { "the initial NFC timeout must reach IsoDep before the channel is delivered" }
    } finally { controller.destroy() }
}

fun main() {
    defaultTimeoutReachesTransportBeforeDelivery()
    responseBuffersAreZeroedOnNextTransmitAndClose()
    repeatedCloseNeverReachesIsoDepAgain()
    val unavailable = TestNfcPlatform(NfcAvailability.NO_HARDWARE)
    val unavailableController = NfcReaderController(
        unavailable, IsoDepTransportFactory { null },
        Executors.newSingleThreadExecutor(), Executor { it.run() },
    )
    unavailableController.onForeground()
    unavailableController.start { error("a missing NFC adapter cannot produce a channel") }
    check(unavailableController.state.value.status == NfcReaderStatus.UNAVAILABLE)
    check(unavailable.enables == 0)
    unavailableController.destroy()

    val disabled = TestNfcPlatform(NfcAvailability.DISABLED)
    val disabledController = NfcReaderController(
        disabled, IsoDepTransportFactory { null },
        Executors.newSingleThreadExecutor(), Executor { it.run() },
    )
    disabledController.onForeground()
    disabledController.start { error("disabled NFC cannot produce a channel") }
    check(disabledController.state.value.status == NfcReaderStatus.NFC_DISABLED)
    check(disabled.enables == 0)
    disabledController.destroy()

    val platform = TestNfcPlatform(NfcAvailability.ENABLED)
    val unsupportedController = NfcReaderController(
        platform, IsoDepTransportFactory { null },
        Executors.newSingleThreadExecutor(), Executor { it.run() },
    )
    var unsupportedPinCancellations = 0
    unsupportedController.setOnPinAttemptCancelled { unsupportedPinCancellations++ }
    unsupportedController.onForeground()
    unsupportedController.start { error("a non-ISO-DEP tag cannot produce a channel") }
    platform.discover(TestTag())
    check(unsupportedController.awaitStatus(NfcReaderStatus.UNSUPPORTED_TAG))
    check(unsupportedPinCancellations == 1) { "an unsupported tag must discard its staged PIN" }
    check(platform.enables == 1 && platform.disables == 0) { "inspecting a tag must not toggle reader mode" }
    unsupportedController.stop()
    check(unsupportedController.state.value.status == NfcReaderStatus.UNSUPPORTED_TAG) {
        "tearing down the wait must keep the tap failure visible"
    }
    unsupportedController.destroy()

    val waitingPlatform = TestNfcPlatform(NfcAvailability.ENABLED)
    val waitingController = NfcReaderController(
        waitingPlatform, IsoDepTransportFactory { null },
        Executors.newSingleThreadExecutor(), Executor { it.run() },
    )
    var waitingPinCancellations = 0
    waitingController.setOnPinAttemptCancelled { waitingPinCancellations++ }
    waitingController.onForeground()
    waitingController.start { error("a cancelled wait cannot produce a channel") }
    waitingController.stop()
    check(waitingPinCancellations == 1) { "cancelling the tap wait must discard its staged PIN" }
    waitingController.destroy()

    val failedPlatform = TestNfcPlatform(NfcAvailability.ENABLED)
    val failedController = NfcReaderController(
        failedPlatform, IsoDepTransportFactory { throw IOException("synthetic connection failure") },
        Executors.newSingleThreadExecutor(), Executor { it.run() },
    )
    var failedPinCancellations = 0
    failedController.setOnPinAttemptCancelled { failedPinCancellations++ }
    failedController.onForeground()
    failedController.start { error("a failed connection cannot produce a channel") }
    failedPlatform.discover(TestTag())
    check(failedController.awaitStatus(NfcReaderStatus.CONNECTION_FAILED))
    check(failedPinCancellations == 1) { "a connection failure must discard its staged PIN" }
    check(failedPlatform.disables == 0) { "a failed connection must not toggle reader mode" }
    failedController.stop()
    check(failedController.state.value.status == NfcReaderStatus.CONNECTION_FAILED) {
        "tearing down the wait must keep the connection failure visible"
    }
    failedController.onForeground()
    failedController.start { error("no tag is presented on retry") }
    check(failedController.state.value.status == NfcReaderStatus.SCANNING) { "a new tap wait must replace the old failure" }
    failedController.destroy()

    val focusPlatform = TestNfcPlatform(NfcAvailability.ENABLED)
    val focusController = NfcReaderController(
        focusPlatform, IsoDepTransportFactory { null },
        Executors.newSingleThreadExecutor(), Executor { it.run() },
    )
    focusController.onForeground()
    focusController.onBackground()
    focusController.start { error("background must not deliver a channel") }
    check(focusPlatform.enables == 0) { "a backgrounded reader must not enable reader mode" }
    focusController.onForeground()
    check(focusPlatform.enables == 1 && focusController.state.value.status == NfcReaderStatus.SCANNING) {
        "returning to the foreground must resume a pending tap wait"
    }
    focusController.destroy()

    val togglePlatform = TestNfcPlatform(NfcAvailability.DISABLED)
    val toggleController = NfcReaderController(
        togglePlatform, IsoDepTransportFactory { null },
        Executors.newSingleThreadExecutor(), Executor { it.run() },
    )
    var togglePinCancellations = 0
    toggleController.setOnPinAttemptCancelled { togglePinCancellations++ }
    toggleController.onForeground()
    check(toggleController.state.value.availability == NfcAvailability.DISABLED)
    togglePlatform.current = NfcAvailability.ENABLED
    toggleController.onAvailabilityChanged()
    check(toggleController.state.value.availability == NfcAvailability.ENABLED) {
        "turning NFC on must update availability without an Activity resume"
    }
    toggleController.start { error("no tag is presented") }
    check(toggleController.state.value.status == NfcReaderStatus.SCANNING)
    togglePlatform.current = NfcAvailability.DISABLED
    toggleController.onAvailabilityChanged()
    check(togglePlatform.disables == 1 && togglePinCancellations == 1) {
        "turning NFC off must end the tap wait and discard its staged PIN"
    }
    check(toggleController.state.value.availability == NfcAvailability.DISABLED)
    toggleController.destroy()

    val links = Collections.synchronizedList(mutableListOf<TestIsoDep>())
    val connectedPlatform = TestNfcPlatform(NfcAvailability.ENABLED)
    val connectionController = NfcReaderController(
        connectedPlatform,
        IsoDepTransportFactory { TestIsoDep().also(links::add) },
        Executors.newSingleThreadExecutor(), Executor { it.run() },
    )
    connectionController.onForeground()
    val delivered = CountDownLatch(1)
    val channels = Collections.synchronizedList(mutableListOf<IsoDepCardChannel>())
    connectionController.start { channel -> channels += channel as IsoDepCardChannel; delivered.countDown() }
    val tag = TestTag()
    connectedPlatform.discover(tag)
    connectedPlatform.discover(tag)
    check(delivered.await(2, TimeUnit.SECONDS))
    check(channels.size == 1 && links.size == 1) { "duplicate tag callbacks must create one connection" }
    check(links.single().connectThread !== Thread.currentThread()) { "connect ran on the caller thread" }
    check(connectionController.state.value.status == NfcReaderStatus.CONNECTED)
    check(connectedPlatform.disables == 0) { "reader mode must stay enabled while the tag is connected" }

    val firstChannel = channels.single()
    val link = links.single()
    firstChannel.setTimeout(750u)
    check(link.timeoutMs == 750) { "timeout must be applied to IsoDep" }
    val request = byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00)
    val expectedCommand = request.copyOf()
    val expectedResponse = request.copyOf() + byteArrayOf(0x90.toByte(), 0x00)
    check(firstChannel.transmit(request).contentEquals(expectedResponse))
    check(link.transceiveThread !== Thread.currentThread()) { "transceive ran on the caller thread" }
    check(link.commands.single().contentEquals(expectedCommand))
    val tooLong = ByteArray(link.maxTransceiveLength + 1)
    val oversized = runCatching { firstChannel.transmit(tooLong) }.exceptionOrNull()
    check(oversized is CardChannelException.Transport)
    check(tooLong.all { it == 0.toByte() }) { "rejected command bytes must still be erased" }
    check(link.commands.size == 1) { "oversized APDU was sent or split" }

    connectionController.onBackground()
    check(connectedPlatform.disables == 1) { "reader mode must be disabled on background" }
    check(link.closeCount.get() == 1 && !firstChannel.isConnected())
    check(connectionController.state.value.status == NfcReaderStatus.IDLE)

    val retryLatch = CountDownLatch(1)
    connectionController.onForeground()
    connectionController.start { channel -> channels += channel as IsoDepCardChannel; retryLatch.countDown() }
    connectedPlatform.discover(TestTag())
    check(retryLatch.await(2, TimeUnit.SECONDS))
    check(links.size == 2 && channels.last() !== firstChannel) { "re-tap must create a fresh channel generation" }
    connectionController.destroy()
    check(links.last().closeCount.get() == 1) { "Activity destruction must close the current channel" }

    val transferredPlatform = TestNfcPlatform(NfcAvailability.ENABLED)
    val transferredLink = TestIsoDep()
    val transferredController = NfcReaderController(
        transferredPlatform,
        IsoDepTransportFactory { transferredLink },
        Executors.newSingleThreadExecutor(), Executor { it.run() },
    )
    transferredController.onForeground()
    val transferredLatch = CountDownLatch(1)
    var transferredChannel: CardChannel? = null
    transferredController.start { channel ->
        check(transferredController.transferChannel(channel))
        transferredChannel = channel
        transferredLatch.countDown()
    }
    transferredPlatform.discover(TestTag())
    check(transferredLatch.await(2, TimeUnit.SECONDS))
    transferredController.stop()
    val rustOwnedChannel = checkNotNull(transferredChannel)
    check(transferredLink.closeCount.get() == 0 && rustOwnedChannel.isConnected()) {
        "stopping reader mode must leave a Rust-owned authorized tap open"
    }
    check(transferredPlatform.disables == 0) { "reader mode must stay enabled while Rust uses the tap" }
    check(rustOwnedChannel.transmit(byteArrayOf(0x00)).takeLast(2).toByteArray()
        .contentEquals(byteArrayOf(0x90.toByte(), 0x00)))
    rustOwnedChannel.close()
    check(transferredPlatform.disables == 1) { "closing the Rust-owned tap must release reader mode" }
    transferredController.destroy()
    check(transferredLink.closeCount.get() == 1) { "the transferred owner must close the transport" }

    val heldLinks = Collections.synchronizedList(mutableListOf<TestIsoDep>())
    val heldPlatform = TestNfcPlatform(NfcAvailability.ENABLED)
    val heldController = NfcReaderController(
        heldPlatform, IsoDepTransportFactory { TestIsoDep().also(heldLinks::add) },
        Executors.newSingleThreadExecutor(), Executor { it.run() },
    )
    heldController.onForeground()
    val heldLatch = CountDownLatch(1)
    heldController.start { channel -> check(heldController.transferChannel(channel)); heldLatch.countDown() }
    heldPlatform.discover(TestTag())
    check(heldLatch.await(2, TimeUnit.SECONDS))
    heldController.stop()
    val retapLatch = CountDownLatch(1)
    heldController.start { channel -> check(heldController.transferChannel(channel)); retapLatch.countDown() }
    check(heldLinks.first().closeCount.get() == 1) { "a new tap wait must close the previous Rust-owned tap" }
    check(heldPlatform.disables == 1 && heldPlatform.enables == 2) {
        "a new tap wait must restart discovery so a card left in place is found again"
    }
    heldPlatform.discover(TestTag())
    check(retapLatch.await(2, TimeUnit.SECONDS))
    heldController.onBackground()
    check(heldLinks.last().closeCount.get() == 1) { "background must close a Rust-owned tap" }
    check(heldPlatform.disables == 2)
    heldController.destroy()

    val serialActive = AtomicInteger()
    val serialMaximum = AtomicInteger()
    val serialLink = TestIsoDep(transceiveBlock = { command ->
        val active = serialActive.incrementAndGet()
        serialMaximum.updateAndGet { maxOf(it, active) }
        Thread.sleep(30)
        serialActive.decrementAndGet()
        command + byteArrayOf(0x90.toByte(), 0x00)
    })
    val serialChannel = channelFor(serialLink)
    val releaseConcurrent = CountDownLatch(1)
    val sends = (0..1).map { index ->
        thread(start = true) {
            releaseConcurrent.await()
            serialChannel.transmit(byteArrayOf(index.toByte()))
        }
    }
    releaseConcurrent.countDown()
    sends.forEach { it.join(1_000); check(!it.isAlive) }
    check(serialMaximum.get() == 1) { "APDUs must never overlap on one ISO-DEP channel" }
    serialChannel.close()

    val connectEntered = CountDownLatch(1)
    val finishConnect = CountDownLatch(1)
    val staleLink = TestIsoDep(connectBlock = {
        connectEntered.countDown()
        finishConnect.await(2, TimeUnit.SECONDS)
    })
    val stalePlatform = TestNfcPlatform(NfcAvailability.ENABLED)
    val staleController = NfcReaderController(
        stalePlatform, IsoDepTransportFactory { staleLink },
        Executors.newSingleThreadExecutor(), Executor { it.run() },
    )
    val staleDelivered = java.util.concurrent.atomic.AtomicBoolean(false)
    staleController.onForeground()
    staleController.start { staleDelivered.set(true) }
    stalePlatform.discover(TestTag())
    check(connectEntered.await(1, TimeUnit.SECONDS))
    staleController.onBackground()
    check(staleLink.closeCount.get() == 1) { "background must close an in-flight connection" }
    finishConnect.countDown()
    check(staleController.awaitStatus(NfcReaderStatus.IDLE))
    staleController.destroy()
    check(!staleDelivered.get()) { "a late connection must not revive a closed generation" }

    val lostLink = TestIsoDep(transceiveBlock = { throw IsoDepLinkLostException() })
    val lostChannel = channelFor(lostLink)
    val lost = runCatching { lostChannel.transmit(byteArrayOf(0x00)) }.exceptionOrNull()
    check(lost is CardChannelException.Disconnected)
    check(lostLink.closeCount.get() == 1 && !lostChannel.isConnected())

    val ioFailureLink = TestIsoDep(transceiveBlock = { throw IOException("generic transport error") })
    val ioFailureChannel = channelFor(ioFailureLink)
    val ioFailure = runCatching { ioFailureChannel.transmit(byteArrayOf(0x00)) }.exceptionOrNull()
    check(ioFailure is CardChannelException.Transport) { "generic I/O must not be called a timeout" }
    check(ioFailureLink.closeCount.get() == 1)

    val timeoutEntered = CountDownLatch(1)
    val timeoutLink = TestIsoDep(transceiveBlock = {
        timeoutEntered.countDown()
        Thread.sleep(500)
        byteArrayOf(0x90.toByte(), 0x00)
    })
    val timeoutChannel = channelFor(timeoutLink)
    timeoutChannel.setTimeout(25u)
    val timeout = runCatching { timeoutChannel.transmit(byteArrayOf(0x00)) }.exceptionOrNull()
    check(timeoutEntered.await(1, TimeUnit.SECONDS))
    check(timeout is CardChannelException.Timeout)
    check(timeoutLink.closeCount.get() == 1)

    val inFlightEntered = CountDownLatch(1)
    val releaseInFlight = CountDownLatch(1)
    val inFlightLinkClosed = java.util.concurrent.atomic.AtomicBoolean(false)
    val inFlightLink = TestIsoDep(transceiveBlock = {
        inFlightEntered.countDown()
        releaseInFlight.await(2, TimeUnit.SECONDS)
        if (inFlightLinkClosed.get()) throw IsoDepLinkLostException()
        byteArrayOf(0x90.toByte(), 0x00)
    })
    val inFlightChannel = channelFor(inFlightLink)
    val send = thread(start = true) { runCatching { inFlightChannel.transmit(byteArrayOf(0x00)) } }
    check(inFlightEntered.await(1, TimeUnit.SECONDS))
    val closeStarted = System.nanoTime()
    inFlightChannel.close()
    check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStarted) < 100) {
        "close must not wait on the in-flight transceive worker"
    }
    inFlightLinkClosed.set(true)
    releaseInFlight.countDown()
    send.join(1_000)
    check(!send.isAlive && inFlightLink.closeCount.get() == 1)
    standaloneWorkers.forEach { it.shutdownNow() }

    resetRemovalChecks()

    println("PASS: NFC availability, reader lifecycle, ISO-DEP transport, error mapping, limits, generations and concurrent close")
}

private fun resetRemovalChecks() {
    for (accepted in listOf(true, false)) {
        val platform = TestNfcPlatform(NfcAvailability.ENABLED).also { it.removalAccepted = accepted }
        val link = TestIsoDep()
        val controller = NfcReaderController(platform, IsoDepTransportFactory { link },
            Executors.newSingleThreadExecutor(), Executor { it.run() })
        val delivered = CountDownLatch(1)
        val removals = mutableListOf<Boolean>()
        var held: CardChannel? = null
        controller.onForeground()
        controller.startReset(onChannel = { channel, id ->
            check(id.contentEquals(byteArrayOf(1, 2, 3, 4)))
            check(controller.transferChannel(channel))
            held = channel
            delivered.countDown()
        }, onRemoved = { removals += it })
        platform.discover(TestTag())
        check(delivered.await(2, TimeUnit.SECONDS))
        platform.discover(TestTag())
        held!!.close()
        if (accepted) {
            controller.stop()
            check(platform.disables == 0) { "closing a reset tap must keep discovery until removal is reported" }
            check(removals.isEmpty()) { "channel close is not evidence that the card left the field" }
            val callback = platform.removal!!
            callback(); callback()
            check(removals == listOf(true)) { "removal must only be delivered once" }
        } else check(removals == listOf(false))
        check(link.closeCount.get() == 1)
        controller.destroy()
    }

    for (disableNfc in listOf(false, true)) {
        val platform = TestNfcPlatform(NfcAvailability.ENABLED)
        val controller = NfcReaderController(platform, IsoDepTransportFactory { TestIsoDep() },
            Executors.newSingleThreadExecutor(), Executor { it.run() })
        val delivered = CountDownLatch(1)
        var lateRemoval = 0
        var cancelled = 0
        controller.setOnPinAttemptCancelled { cancelled++ }
        controller.onForeground()
        controller.startReset(onChannel = { channel, _ ->
            controller.transferChannel(channel); channel.close(); delivered.countDown()
        }, onRemoved = { lateRemoval++ })
        platform.discover(TestTag())
        check(delivered.await(2, TimeUnit.SECONDS))
        val callback = platform.removal!!
        if (disableNfc) {
            platform.current = NfcAvailability.DISABLED
            controller.onAvailabilityChanged()
            check(cancelled == 1) { "NFC-off must stop a reset that is waiting for removal" }
        } else controller.onBackground()
        callback()
        check(lateRemoval == 0) { "ending discovery must discard the pending removal callback" }
        controller.destroy()
    }
}

private fun responseBuffersAreZeroedOnNextTransmitAndClose() {
    val first = byteArrayOf(0x11, 0x22, 0x90.toByte(), 0x00)
    val second = byteArrayOf(0x33, 0x44, 0x90.toByte(), 0x00)
    var call = 0
    val link = TestIsoDep(transceiveBlock = { if (call++ == 0) first else second })
    val channel = channelFor(link)
    val r1 = channel.transmit(byteArrayOf(0x00, 0x01))
    check(r1 contentEquals first)
    val r2 = channel.transmit(byteArrayOf(0x00, 0x02))
    check(first.all { it == 0.toByte() }) { "previous response buffer must be wiped on next transmit" }
    check(r2 contentEquals second)
    channel.close()
    check(second.all { it == 0.toByte() }) { "last response buffer must be wiped on close" }
}

private fun repeatedCloseNeverReachesIsoDepAgain() {
    val link = TestIsoDep()
    val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "test-iso-dep").apply { isDaemon = true }
    }
    standaloneWorkers += worker
    worker.submit { link.connect() }.get(2, TimeUnit.SECONDS)
    val closedCallbacks = AtomicInteger()
    val channel = IsoDepCardChannel(link, worker) { closedCallbacks.incrementAndGet() }
    channel.setTimeout(500u)
    check(channel.transmit(byteArrayOf(0x00, 0x01)).isNotEmpty())

    channel.close()
    channel.close()
    check(link.closeCount.get() == 1 && closedCallbacks.get() == 1) {
        "repeated close must not reach IsoDep or the close callback again"
    }
    check(!channel.isConnected())

    val afterClose = byteArrayOf(0x00, 0x02)
    val sendError = runCatching { channel.transmit(afterClose) }.exceptionOrNull()
    check(sendError is CardChannelException.NotConnected) { "transmit after close must report NotConnected" }
    check(afterClose.all { it == 0.toByte() }) { "rejected command bytes must still be erased" }
    val timeoutError = runCatching { channel.setTimeout(750u) }.exceptionOrNull()
    check(timeoutError is CardChannelException.NotConnected) { "set_timeout after close must report NotConnected" }
    check(link.commands.size == 1 && link.timeoutMs == 500) { "a closed channel must not reach IsoDep" }
}
private fun NfcReaderController.awaitStatus(status: NfcReaderStatus): Boolean {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
    while (System.nanoTime() < deadline) {
        if (state.value.status == status) return true
        Thread.sleep(5)
    }
    return false
}
