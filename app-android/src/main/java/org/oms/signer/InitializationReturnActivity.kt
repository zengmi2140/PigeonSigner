package org.oms.signer

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import android.widget.TextView

internal const val RETURN_PROFILE = "initialization_profile"
private const val OLD_PROCESS = "old_process"

/** Non-exported fresh-process entry; an external launch cannot suppress the startup notice. */
class InitializationReturnActivity : MainActivity()

internal fun Activity.returnAfterInitialization(profile: Int) {
    val extras = Bundle().apply {
        putBinder(OLD_PROCESS, Binder())
        putInt(RETURN_PROFILE, profile)
    }
    startActivity(Intent(this, InitializationHandoffActivity::class.java).putExtras(extras))
}

/** Lives in :initialization_return and never receives a secret or a wallet. */
class InitializationHandoffActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var oldProcess: IBinder? = null
    private var dead = false
    private var abandoned = false
    private var returning = false
    private var focusedOnce = false
    private var resumed = false
    private val death = IBinder.DeathRecipient {
        handler.post { dead = true; maybeReturn() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(TextView(this).apply {
            text = "正在返回卡片操作"
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(0xfff6f1e6.toInt())
            setTextColor(0xff1a2643.toInt())
        })
        val profile = intent.getIntExtra(RETURN_PROFILE, -1)
        if (savedInstanceState != null || profile !in 0..1) { abandon(); return }
        oldProcess = intent.extras?.getBinder(OLD_PROCESS)
        val binder = oldProcess
        if (binder == null) { abandon(); return }
        try {
            binder.linkToDeath(death, 0)
        } catch (_: android.os.RemoteException) {
            dead = true
        }
        handler.postDelayed({ if (!returning) abandon() }, 10_000)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        maybeReturn()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            focusedOnce = true
            maybeReturn()
        } else if (focusedOnce && !returning) abandon()
    }

    private fun maybeReturn() {
        if (abandoned || returning || !resumed || !hasWindowFocus() || !dead) return
        if (isInMultiWindowMode || !safeInitializationReturn()) { abandon(); return }
        returning = true
        startActivity(Intent(this, InitializationReturnActivity::class.java)
            .putExtra(RETURN_PROFILE, intent.getIntExtra(RETURN_PROFILE, -1))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }

    private fun abandon() {
        abandoned = true
        finish()
    }

    override fun onPause() {
        resumed = false
        if (!returning) abandon()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        runCatching { oldProcess?.unlinkToDeath(death, 0) }
        super.onDestroy()
    }
}

internal fun Context.safeInitializationReturn(): Boolean {
    fun radioOff(setting: String, feature: String): Boolean =
        !packageManager.hasSystemFeature(feature) ||
            Settings.Global.getInt(contentResolver, setting, 1) !in 1..2
    return !getSystemService(KeyguardManager::class.java).isKeyguardLocked &&
        getSystemService(PowerManager::class.java).isInteractive &&
        Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1 &&
        radioOff(Settings.Global.WIFI_ON, PackageManager.FEATURE_WIFI) &&
        radioOff(Settings.Global.BLUETOOTH_ON, PackageManager.FEATURE_BLUETOOTH)
}
