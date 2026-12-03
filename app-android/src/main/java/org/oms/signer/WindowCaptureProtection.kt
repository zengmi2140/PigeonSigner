package org.oms.signer

import android.os.Build
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.view.doOnPreDraw
import org.oms.signer.session.CardInitStage
import org.oms.signer.session.HostPage
import org.oms.signer.session.HostState
import org.oms.signer.session.KeycardCredentialStage

internal fun HostState.requiresCaptureProtection(): Boolean = when (page) {
    HostPage.CARD_INIT -> when (cardInit?.stage) {
        CardInitStage.SHOW_WORD, CardInitStage.BACKUP_WORDS, CardInitStage.REENTER -> true
        CardInitStage.PASSPHRASE -> cardInit.passphraseReviewing
        else -> false
    }
    HostPage.KEYCARD_CREDENTIALS -> keycardCredentials?.stage == KeycardCredentialStage.PUK
    else -> false
}

/** Gates protected content on the window update and keeps the flag through the first safe draw. */
@Composable
internal fun captureWindowReady(window: Window, protectedContent: Boolean): Boolean {
    var ready by remember(window, protectedContent) { mutableStateOf(false) }
    DisposableEffect(window, protectedContent) {
        val decor = window.decorView
        var active = true
        var frameCommit: Runnable? = null
        if (protectedContent) window.addFlags(FLAG_SECURE)

        val listener = if (window.attributes.flags and FLAG_SECURE != 0) {
            decor.doOnPreDraw {
                if (Build.VERSION.SDK_INT >= 29 && decor.isHardwareAccelerated) {
                    frameCommit = Runnable {
                        decor.postOnAnimation {
                            if (active) {
                                if (protectedContent) ready = true
                                else window.clearFlags(FLAG_SECURE)
                            }
                        }
                    }.also(decor.viewTreeObserver::registerFrameCommitCallback)
                } else if (protectedContent) {
                    // The window relayout runs before pre-draw. Keep protection until close
                    // on windows that cannot confirm a replacement frame was submitted.
                    decor.post { if (active) ready = true }
                }
            }.also { decor.invalidate() }
        } else {
            null
        }
        onDispose {
            active = false
            listener?.removeListener()
            if (Build.VERSION.SDK_INT >= 29) {
                val observer = decor.viewTreeObserver
                if (observer.isAlive) frameCommit?.let(observer::unregisterFrameCommitCallback)
            }
        }
    }
    return !protectedContent || ready
}
