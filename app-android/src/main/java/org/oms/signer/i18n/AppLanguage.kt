package org.oms.signer.i18n

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import androidx.annotation.RequiresApi
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.IllformedLocaleException
import java.util.Locale

internal enum class AppLanguage(val localeTag: String, val nativeName: String) {
    ENGLISH("en", "English"),
    SIMPLIFIED_CHINESE("zh-Hans", "简体中文"),
}

internal data class LanguageRegistration<T>(val localeTag: String, val value: T)

internal interface LanguagePreference {
    fun read(): String?
    fun write(tag: String)
}

// Only the entry process writes. Each new session opens the last committed file.
internal class FileLanguagePreference(private val file: File) : LanguagePreference {
    override fun read(): String? = if (file.exists()) file.readText() else null

    override fun write(tag: String) {
        val pending = File.createTempFile("language", ".tmp", file.parentFile)
        try {
            pending.writeText(tag)
            Files.move(pending.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            pending.delete()
        }
    }
}

@RequiresApi(33)
private class FrameworkLanguagePreference(private val manager: LocaleManager) : LanguagePreference {
    override fun read(): String? = manager.applicationLocales.takeUnless { it.isEmpty }?.get(0)?.toLanguageTag()

    override fun write(tag: String) {
        manager.applicationLocales = LocaleList.forLanguageTags(tag)
    }
}

internal object AppLanguages {
    private val registrations = AppLanguage.entries.map { LanguageRegistration(it.localeTag, it) }

    fun wrap(base: Context): Context = localizedContext(base, current(base))

    fun localizedContext(base: Context, language: AppLanguage): Context {
        val configuration = Configuration().apply {
            setLocales(LocaleList.forLanguageTags(language.localeTag))
        }
        return base.createConfigurationContext(configuration)
    }

    private fun preference(context: Context): LanguagePreference =
        if (Build.VERSION.SDK_INT >= 33) {
            FrameworkLanguagePreference(checkNotNull(context.getSystemService(LocaleManager::class.java)))
        } else {
            FileLanguagePreference(File(context.noBackupFilesDir, "app-language"))
        }

    fun current(context: Context): AppLanguage {
        return try {
            val system = if (Build.VERSION.SDK_INT >= 33) {
                checkNotNull(context.getSystemService(LocaleManager::class.java)).systemLocales
            } else {
                Resources.getSystem().configuration.locales
            }
            resolve(preference(context), if (system.isEmpty) emptyList() else listOf(system[0].toLanguageTag()))
        } catch (_: Exception) {
            AppLanguage.ENGLISH
        }
    }

    fun select(context: Context, language: AppLanguage): Boolean {
        return try {
            save(preference(context), language)
        } catch (_: Exception) {
            false
        }
    }

    internal fun resolve(preference: LanguagePreference, systemTags: List<String>): AppLanguage =
        languageForTag(preference.read() ?: systemTags.firstOrNull())

    internal fun save(preference: LanguagePreference, language: AppLanguage): Boolean {
        if (preference.read() != language.localeTag) preference.write(language.localeTag)
        return preference.read() == language.localeTag
    }

    internal fun languageForTag(tag: String?): AppLanguage {
        return resolveRegisteredLanguageTag(tag, registrations, AppLanguage.ENGLISH)
    }
}

internal fun <T> resolveRegisteredLanguageTag(
    tag: String?,
    registrations: List<LanguageRegistration<T>>,
    fallback: T,
): T {
    if (tag.isNullOrBlank()) return fallback
    val locale = try {
        Locale.Builder().setLanguageTag(tag).build()
    } catch (_: IllformedLocaleException) {
        return fallback
    }
    if (locale.language == "zh" && locale.script.isEmpty()) {
        if (locale.country in setOf("", "CN", "SG")) {
            registrations.firstOrNull { registration ->
                val candidate = Locale.forLanguageTag(registration.localeTag)
                candidate.language == "zh" && candidate.script == "Hans"
            }?.let { return it.value }
        }
    }
    return registrations.firstOrNull { registration ->
        val candidate = Locale.forLanguageTag(registration.localeTag)
        candidate.language == locale.language && candidate.script == locale.script
    }?.value ?: fallback
}
