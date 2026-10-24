package org.oms.signer

import android.Manifest
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import org.oms.signer.session.HostPage
import org.oms.signer.session.SessionController
import org.oms.signer.card.AndroidIsoDepTransportFactory
import org.oms.signer.card.AndroidNfcReaderPlatform
import org.oms.signer.card.NfcReaderController
import org.oms.signer.ui.CameraPermission
import org.oms.signer.ui.SignerApp

class MainActivity : ComponentActivity() {
    lateinit var session: SessionController
        private set
    private lateinit var nfcReader: NfcReaderController
    private var contentVisible by mutableStateOf(false)
    private var permission by mutableStateOf(CameraPermission())
    private var airplaneMode by mutableStateOf(false)
    private val cameraRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permission = CameraPermission(granted, !granted && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA))
    }
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // Screen broadcasts can arrive after wake; current power state is authoritative.
            if (intent?.action == Intent.ACTION_SCREEN_OFF && !getSystemService(PowerManager::class.java).isInteractive) {
                contentVisible = false
                session.background()
            }
        }
    }

    private val nfcStateChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == NfcAdapter.ACTION_ADAPTER_STATE_CHANGED) nfcReader.onAvailabilityChanged()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        nfcReader = NfcReaderController(AndroidNfcReaderPlatform(this), AndroidIsoDepTransportFactory())
        val preferences = getSharedPreferences("onboarding", MODE_PRIVATE)
        // The public BIP39 dictionary is product data; entered words never exist as Kotlin strings.
        val wordList = assets.open("bip39-english.txt").bufferedReader().use { it.readLines() }
        session = ViewModelProvider(this, object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass == SessionController::class.java)
                return modelClass.cast(SessionController(preferences.getBoolean("deployment_camera_checked", false)))!!
            }
        })[SessionController::class.java]
        nfcReader.setOnPinAttemptCancelled(session::onCardAttemptCancelled)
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
                    HostPage.HOME, HostPage.GUIDE -> session.endSession()
                    HostPage.CARD_FIRST_TAP, HostPage.CARD_REAUTHORIZE,
                    HostPage.CARD_FINGERPRINT -> session.cancelCardIdentityFlow()
                    HostPage.IMPORT -> session.cancelEmptyImport()
                    HostPage.SEED_SCAN,HostPage.PSBT_SCAN,HostPage.ADDRESS_SCAN -> session.leaveScanner()
                    HostPage.REVIEW,HostPage.REJECTED,HostPage.SIGNED_QR -> session.discardTransaction()
                    HostPage.ADDRESS_DETAIL -> session.returnToReview()
                    HostPage.ACCOUNT_QR,HostPage.ADDRESS -> session.returnToWallet()
                    HostPage.ACCOUNT -> if (state.editingAccount) session.keepAccount() else session.requestEnd()
                    else -> session.requestEnd()
                }
            }
        })
        setContent {
            val state by session.state.collectAsStateWithLifecycle()
            SignerApp(state, session, nfcReader, contentVisible, permission, airplaneMode, wordList,
                requestCamera = { cameraRequest.launch(Manifest.permission.CAMERA) },
                openSettings = {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                },
                completeGuide = {
                    if (contentVisible && permission.granted && airplaneMode && state.page == HostPage.CAMERA_CHECK) {
                        session.completeGuide()
                        preferences.edit { putBoolean("deployment_camera_checked", true) }
                    }
                })
        }
    }
    override fun onResume() {
        super.onResume()
        refreshForeground()
        nfcReader.onForeground()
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
        airplaneMode = Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
        val unlocked = !getSystemService(KeyguardManager::class.java).isKeyguardLocked
        val interactive = getSystemService(PowerManager::class.java).isInteractive
        if (unlocked && interactive) {
            session.foreground()
            contentVisible = true
            // Focus can return without onResume (notification shade, quick settings); the reader must leave background too.
            nfcReader.onForeground()
        } else {
            contentVisible = false
            session.background()
        }
    }
    override fun onPause() {
        contentVisible = false
        session.pauseDisplay()
        nfcReader.onBackground()
        super.onPause()
    }
    override fun onStop() {
        if (!isChangingConfigurations) session.background()
        super.onStop()
    }
    override fun onDestroy() {
        unregisterReceiver(screenOff)
        unregisterReceiver(nfcStateChanged)
        nfcReader.destroy()
        super.onDestroy()
    }
}
