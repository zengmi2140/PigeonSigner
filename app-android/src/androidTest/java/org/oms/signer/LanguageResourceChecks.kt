package org.oms.signer

import android.app.Instrumentation
import android.content.Context
import org.oms.signer.i18n.AppLanguage
import org.oms.signer.i18n.AppLanguages
import org.oms.signer.i18n.UiMessage
import org.oms.signer.i18n.UiMessages

private const val LANGUAGE_STATUS = "language-status.txt"

private fun checkTitle(context: Context, expected: String) {
    val title = UiMessage.Text(R.string.settings_language_title)
    check(UiMessages.resolve(context, title) == expected) { "Unexpected language resource" }
}

/** Assert the installed app's resources independently of the language resolver. */
internal fun checkLanguageResources(test: Instrumentation, expected: String, sessionProcess: Boolean): String? {
    val title = when (expected) {
        "en" -> "Language"
        "zh-Hans" -> "界面语言"
        else -> error("Expected en or zh-Hans")
    }
    if (sessionProcess) {
        runInSession(test, LANGUAGE_STATUS) {
            val activity = awaitSessionActivity()
            checkTitle(activity, title)
            writeSessionStatus(test, LANGUAGE_STATUS, "PASS: entry and session resources $expected")
            test.runOnMainSync { activity.session.endSession() }
        }
        return null
    }
    clearSessionStatus(test, LANGUAGE_STATUS)
    val home = startEntryHome(test)
    checkTitle(home, title)
    checkTitle(AppLanguages.localizedContext(home, AppLanguage.ENGLISH), "Language")
    checkTitle(AppLanguages.localizedContext(home, AppLanguage.SIMPLIFIED_CHINESE), "界面语言")
    checkTitle(home, title)
    launchSessionFromHome(home, SessionAction.CARD_PIN_MANAGE, null)
    val summary = awaitSessionStatus(test, LANGUAGE_STATUS)
    check(summary.startsWith("PASS:")) { summary }
    return summary
}
