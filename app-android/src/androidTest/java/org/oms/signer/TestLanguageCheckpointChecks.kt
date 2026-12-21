package org.oms.signer

import android.content.Context
import org.oms.signer.i18n.AppLanguage
import java.util.UUID

/** Exercises real platform preferences using public language tags and isolated checkpoints. */
internal fun checkTestLanguageCheckpoint(context: Context): String {
    val original = TestLanguageState(context)
    fun token() = UUID.randomUUID().toString().replace("-", "")
    val systemToken = token()
    val chineseToken = token()
    val missingToken = token()
    try {
        original.write(null)
        val system = TestLanguageState(context)
        system.saveForProcessDeath(systemToken)

        original.select(AppLanguage.SIMPLIFIED_CHINESE)
        val chinese = TestLanguageState(context)
        chinese.saveForProcessDeath(chineseToken)
        original.select(AppLanguage.ENGLISH)

        check(!original.restoreAfterProcessDeath(missingToken))
        check(original.read() == AppLanguage.ENGLISH.localeTag)
        check(original.restoreAfterProcessDeath(systemToken))
        check(original.read() == null)
        check(original.restoreAfterProcessDeath(chineseToken))
        check(original.read() == AppLanguage.SIMPLIFIED_CHINESE.localeTag)
        check(!original.restoreAfterProcessDeath(chineseToken))
        check(original.read() == AppLanguage.SIMPLIFIED_CHINESE.localeTag)
    } finally {
        try {
            original.restoreAfterProcessDeath(systemToken)
            original.restoreAfterProcessDeath(chineseToken)
        } finally {
            original.restore()
        }
    }
    return "PASS: isolated language checkpoints, missing checkpoint and system preference"
}
