package org.oms.signer

import android.Manifest
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import org.oms.signer.session.STARTUP_NOTICE_PREFERENCE
import org.oms.signer.session.STARTUP_NOTICE_REVISION
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import org.oms.signer.session.Connectivity
import org.oms.signer.session.HostPage
import org.oms.signer.session.SessionController
import org.oms.signer.session.AndroidRegistryFile
import org.oms.signer.session.KeycardRegistry
import org.oms.signer.session.AndroidKeycardSetupJournal
import org.oms.signer.session.AndroidKeycardPendingReset
import org.oms.signer.card.AndroidIsoDepTransportFactory
import org.oms.signer.card.AndroidNfcReaderPlatform
import org.oms.signer.card.NfcReaderController
import org.oms.signer.ui.CameraPermission
import org.oms.signer.ui.SignerApp

open class MainActivity : ComponentActivity() {
    lateinit var session: SessionController
        private set
    private lateinit var nfcReader: NfcReaderController
    private var resumed = false
    private var internalReturnModel: org.oms.signer.bindings.CardModel? = null
    private var contentVisible by mutableStateOf(false)
    private var permission by mutableStateOf(CameraPermission())
    private val cameraRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permission = CameraPermission(granted, !granted && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA))
        session.updateCameraPermission(granted)
    }
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // A late screen-off event must still invalidate the old session.
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                contentVisible = false
                session.background()
                nfcReader.onBackground()
            }
        }
    }

    private val nfcStateChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == NfcAdapter.ACTION_ADAPTER_STATE_CHANGED) nfcReader.onAvailabilityChanged()
        }
    }

    private val connectivityChanged = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            if (::session.isInitialized) session.updateConnectivity(readConnectivity())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (this is InitializationReturnActivity && savedInstanceState == null) {
            internalReturnModel = when (intent.getIntExtra(RETURN_PROFILE, -1)) {
                0 -> org.oms.signer.bindings.CardModel.SATOCHIP_V0_12
                1 -> org.oms.signer.bindings.CardModel.SATOCHIP_V0_16
                else -> null
            }
            intent.removeExtra(RETURN_PROFILE)
        }
        // Debug permits UI screenshots; non-debuggable release windows remain protected (A-102).
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        }
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        nfcReader = NfcReaderController(AndroidNfcReaderPlatform(this), AndroidIsoDepTransportFactory())
        val preferences = getSharedPreferences("onboarding", MODE_PRIVATE)
        // The public BIP39 dictionary is product data; entered words never exist as Kotlin strings.
        val wordList = assets.open("bip39-english.txt").bufferedReader().use { it.readLines() }
        val setupJournal = AndroidKeycardSetupJournal(runCatching { noBackupFilesDir }.getOrNull())
        session = ViewModelProvider(this, object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass == SessionController::class.java)
                return modelClass.cast(SessionController(preferences.getBoolean("deployment_camera_checked", false),
                    startupNoticeRevision = runCatching { preferences.getInt(STARTUP_NOTICE_PREFERENCE, 0) }.getOrDefault(0),
                    keycardRegistry = KeycardRegistry(AndroidRegistryFile(runCatching { noBackupFilesDir }.getOrNull()), setupJournal),
                    keycardSetupJournal = setupJournal,
                    keycardPendingReset = AndroidKeycardPendingReset(runCatching { noBackupFilesDir }.getOrNull()),
                    onAccountRestartRequired = {
                        android.widget.Toast.makeText(applicationContext, "账户状态已变化，会话已结束。请重新打开应用。", android.widget.Toast.LENGTH_LONG).show()
                    }))!!
            }
        })[SessionController::class.java]
        if (savedInstanceState != null) session.resetHomeNetworkAfterRecreation()
        session.background()
        session.updateCameraPermission(checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
        nfcReader.setOnPinAttemptCancelled(session::onCardAttemptCancelled)
        session.updateConnectivity(readConnectivity())
        for (name in listOf(Settings.Global.AIRPLANE_MODE_ON, Settings.Global.WIFI_ON, Settings.Global.BLUETOOTH_ON)) {
            contentResolver.registerContentObserver(Settings.Global.getUriFor(name), false, connectivityChanged)
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        val nfcFilter = IntentFilter(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenOff, filter, RECEIVER_NOT_EXPORTED)
            registerReceiver(nfcStateChanged, nfcFilter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenOff, filter)
            registerReceiver(nfcStateChanged, nfcFilter)
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val state = session.state.value
                if (state.endConfirmation) { session.keepSession(); return }
                if (state.error != null) { session.dismissError(); return }
                when (state.page) {
                    HostPage.CAMERA_CHECK -> session.showGuide()
                    HostPage.HOME, HostPage.GUIDE -> finish()
                    HostPage.CARD_TYPES -> session.backToHome()
                    HostPage.CARD_VERSION -> session.backToCardTypes()
                    HostPage.CARD_ACTIONS -> session.backToCardVersions()
                    HostPage.KEYCARD_REGISTRY -> session.backFromKeycardRegistry()
                    HostPage.KEYCARD_DETAIL, HostPage.KEYCARD_BACKUP, HostPage.KEYCARD_RECOVERY -> session.showKeycardRegistry()
                    HostPage.KEYCARD_SETUP -> session.leaveKeycardSetup()
                    HostPage.KEYCARD_CREDENTIALS -> session.leaveKeycardCredentials()
                    HostPage.CARD_FIRST_TAP -> session.cancelCardIdentityFlow()
                    HostPage.CARD_REAUTHORIZE, HostPage.CARD_FINGERPRINT -> session.cancelCardIdentityFlow()
                    HostPage.IMPORT -> session.cancelEmptyImport()
                    HostPage.WORDS -> when {
                        state.pendingWordTarget != null -> session.cancelWordTarget()
                        state.editingWord != null -> session.cancelWordEdit()
                        else -> session.cancelWords()
                    }
                    HostPage.CARD_INIT -> if (!session.cardInit.back()) session.cancelCardInit()
                    HostPage.CARD_RESET -> session.cancelCardReset()
                    HostPage.SEED_SCAN,HostPage.PSBT_SCAN,HostPage.ADDRESS_SCAN,HostPage.POLICY_SCAN,HostPage.KEYCARD_SCAN -> session.leaveScanner()
                    HostPage.ADDRESS_RESULT -> session.returnToAddressList()
                    HostPage.REVIEW,HostPage.REJECTED,HostPage.SIGNED_QR -> session.discardTransaction()
                    HostPage.ADDRESS_DETAIL -> session.returnToReview()
                    HostPage.ADDRESS -> if (state.addressQr != null) session.hideAddressQr() else session.returnToWallet()
                    HostPage.ACCOUNT_QR, HostPage.POLICY_REVIEW -> session.returnToWallet()
                    HostPage.ACCOUNT -> session.leaveAccountSelection()
                    HostPage.WALLET -> session.requestEnd()
                    else -> session.requestEnd()
                }
            }
        })
        setContent {
            val state by session.state.collectAsStateWithLifecycle()
            androidx.compose.runtime.LaunchedEffect(state.initializationReturn) {
                state.initializationReturn?.let { model ->
                    try {
                        if (resumed && hasWindowFocus() && !isInMultiWindowMode && safeInitializationReturn()) {
                            returnAfterInitialization(if (model == org.oms.signer.bindings.CardModel.SATOCHIP_V0_16) 1 else 0)
                        }
                    } finally {
                        android.os.Process.killProcess(android.os.Process.myPid())
                    }
                }
            }
            SignerApp(state, session, nfcReader, contentVisible, permission, wordList,
                acknowledgeStartupRisk = {
                    session.saveStartupRisk {
                        val previous = runCatching { preferences.getInt(STARTUP_NOTICE_PREFERENCE, 0) }.getOrDefault(0)
                        val written = runCatching {
                            val editor = preferences.edit()
                            editor.putInt(STARTUP_NOTICE_PREFERENCE, STARTUP_NOTICE_REVISION)
                            val committed = editor.commit()
                            committed
                        }.getOrDefault(false)
                        // commit updates the memory cache even if the disk write fails.
                        if (!written) runCatching {
                            val rollback = preferences.edit()
                            rollback.putInt(STARTUP_NOTICE_PREFERENCE, previous)
                            val restored = rollback.commit()
                            restored
                        }
                        written
                    }
                },
                requestCamera = { if (session.prepareExternalUi()) cameraRequest.launch(Manifest.permission.CAMERA) },
                openSettings = {
                    if (session.prepareExternalUi()) startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                },
                openSystemSettings = { if (session.prepareExternalUi()) startActivity(Intent(Settings.ACTION_SETTINGS)) },
                back = { onBackPressedDispatcher.onBackPressed() },
                completeGuide = {
                    if (contentVisible && permission.granted && state.connectivity.offline && state.page == HostPage.CAMERA_CHECK) {
                        session.completeGuide()
                        preferences.edit { putBoolean("deployment_camera_checked", true) }
                    }
                })
        }
    }
    override fun onResume() {
        super.onResume()
        resumed = true
        refreshForeground()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!::session.isInitialized) return
        if (hasFocus) refreshForeground() else {
            contentVisible = false
            session.pauseDisplay()
            nfcReader.onBackground()
        }
    }
    private fun refreshForeground() {
        permission = permission.copy(granted = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
        session.updateCameraPermission(permission.granted)
        session.updateConnectivity(readConnectivity())
        val unlocked = !getSystemService(KeyguardManager::class.java).isKeyguardLocked
        val interactive = getSystemService(PowerManager::class.java).isInteractive
        if (resumed && hasWindowFocus() && unlocked && interactive && !isInMultiWindowMode) {
            session.foreground()
            internalReturnModel?.let {
                internalReturnModel = null
                session.restoreCardActions(it)
            }
            contentVisible = true
            // Focus can return without onResume (notification shade, quick settings); the reader must leave background too.
            nfcReader.onForeground()
        } else {
            contentVisible = false
            session.background()
            nfcReader.onBackground()
        }
    }
    /**
     * Reads the persisted radio settings without new permissions. Wi-Fi/Bluetooth store 1 or 2 when
     * on (2 = kept on in airplane mode); a missing value counts as on unless the hardware is absent.
     */
    private fun readConnectivity(): Connectivity {
        fun radioOn(name: String, feature: String): Boolean {
            if (!packageManager.hasSystemFeature(feature)) return false
            return Settings.Global.getInt(contentResolver, name, 1) in 1..2
        }
        return Connectivity(
            airplane = Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1,
            wifi = radioOn(Settings.Global.WIFI_ON, PackageManager.FEATURE_WIFI),
            bluetooth = radioOn(Settings.Global.BLUETOOTH_ON, PackageManager.FEATURE_BLUETOOTH),
        )
    }
    override fun onPause() {
        internalReturnModel = null
        resumed = false
        contentVisible = false
        session.pauseDisplay()
        nfcReader.onBackground()
        super.onPause()
    }
    override fun onStop() {
        session.background()
        super.onStop()
    }
    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        refreshForeground()
    }
    override fun onDestroy() {
        session.background()
        unregisterReceiver(screenOff)
        unregisterReceiver(nfcStateChanged)
        contentResolver.unregisterContentObserver(connectivityChanged)
        nfcReader.destroy()
        super.onDestroy()
    }
}
