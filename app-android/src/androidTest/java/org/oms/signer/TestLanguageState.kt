package org.oms.signer

import android.app.LocaleManager
import android.content.Context
import android.os.Build
import android.os.LocaleList
import org.oms.signer.i18n.AppLanguage
import org.oms.signer.i18n.AppLanguages
import org.oms.signer.i18n.FileLanguagePreference
import java.io.File

/** Only the entry process owns the package preference. Null means follow the system. */
internal class TestLanguageState(private val context: Context) {
    private val file = File(context.noBackupFilesDir, "app-language")
    private val original = read()

    fun read(): String? = if (Build.VERSION.SDK_INT >= 33) {
        checkNotNull(context.getSystemService(LocaleManager::class.java)).applicationLocales
            .takeUnless { it.isEmpty }?.toLanguageTags()
    } else {
        FileLanguagePreference(file).read()
    }

    fun select(language: AppLanguage) {
        check(AppLanguages.select(context, language) && AppLanguages.current(context) == language) {
            "Could not select ${language.localeTag} for the test"
        }
    }

    fun restore() = write(original)

    // The host checks process death before it starts a new instrumented process for cleanup.
    private fun checkpoint(token: String): File {
        require(token.matches(Regex("[a-f0-9]{32}"))) { "Invalid test language checkpoint" }
        return File(context.noBackupFilesDir, "instrumentation-language-$token")
    }

    fun saveForProcessDeath(token: String) {
        val checkpoint = checkpoint(token)
        check(!checkpoint.exists()) { "Test language checkpoint already exists" }
        // Keep an absent preference distinct from an existing empty pre-33 file.
        FileLanguagePreference(checkpoint).write(if (original == null) "system" else "tags=$original")
    }

    fun restoreAfterProcessDeath(token: String): Boolean {
        val checkpoint = checkpoint(token)
        val saved = FileLanguagePreference(checkpoint).read() ?: return false
        check(saved == "system" || saved.startsWith("tags="))
        write(if (saved == "system") null else saved.removePrefix("tags="))
        check(checkpoint.delete()) { "Could not remove the test language checkpoint" }
        return true
    }

    fun write(tags: String?) {
        if (read() == tags) return
        if (Build.VERSION.SDK_INT >= 33) {
            checkNotNull(context.getSystemService(LocaleManager::class.java)).applicationLocales =
                LocaleList.forLanguageTags(tags.orEmpty())
        } else if (tags == null) {
            check(!file.exists() || file.delete()) { "Could not clear the language preference" }
        } else {
            FileLanguagePreference(file).write(tags)
        }
        check(read() == tags) { "Could not restore the application language preference" }
    }
}
