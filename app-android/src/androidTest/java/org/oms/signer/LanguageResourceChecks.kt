package org.oms.signer

import android.app.Instrumentation
import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import android.os.SystemClock
import org.oms.signer.i18n.AppLanguage
import org.oms.signer.i18n.AppLanguages
import org.oms.signer.i18n.UiMessage
import org.oms.signer.i18n.UiMessages

private const val LANGUAGE_STATUS = "language-status.txt"

private fun checkTitle(context: Context, expected: String) {
    val title = UiMessage.Text(R.string.settings_language_title)
    check(UiMessages.resolve(context, title) == expected) { "Unexpected language resource" }
}

private fun checkTestOnlyLocaleFallback(test: Instrumentation) {
    val context = test.context
    val french = context.createConfigurationContext(Configuration().apply {
        setLocales(LocaleList.forLanguageTags("fr"))
    })
    fun fixtureId(name: String): Int = context.resources.getIdentifier(name, "string", context.packageName)
        .also { check(it != 0) { "Missing test-only locale resource: $name" } }
    check(french.getString(fixtureId("test_locale_fixture_title")) == "Vérifier la carte")
    check(french.getString(fixtureId("test_locale_fixture_fallback")) == "Check the card backup.")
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
            SystemClock.sleep(800)
            test.runOnMainSync { activity.session.endSession() }
            SystemClock.sleep(15_000)
        }
        return null
    }
    checkTestOnlyLocaleFallback(test)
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
