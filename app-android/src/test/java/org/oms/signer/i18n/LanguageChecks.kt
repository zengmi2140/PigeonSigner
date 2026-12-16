package org.oms.signer.i18n

fun main() {
    check(AppLanguage.entries.map { it.localeTag } == listOf("en", "zh-Hans"))
    val cases = mapOf(
        "en-US" to AppLanguage.ENGLISH,
        "en-GB" to AppLanguage.ENGLISH,
        "zh" to AppLanguage.SIMPLIFIED_CHINESE,
        "zh-CN" to AppLanguage.SIMPLIFIED_CHINESE,
        "zh-SG" to AppLanguage.SIMPLIFIED_CHINESE,
        "zh-Hans" to AppLanguage.SIMPLIFIED_CHINESE,
        "zh-Hans-TW" to AppLanguage.SIMPLIFIED_CHINESE,
        "zh-Hant" to AppLanguage.ENGLISH,
        "zh-TW" to AppLanguage.ENGLISH,
        "zh-HK" to AppLanguage.ENGLISH,
        "zh-MO" to AppLanguage.ENGLISH,
        "zh-Hant-CN" to AppLanguage.ENGLISH,
        "zh-!" to AppLanguage.ENGLISH,
        "es" to AppLanguage.ENGLISH,
        "" to AppLanguage.ENGLISH,
    )
    cases.forEach { (tag, expected) ->
        check(AppLanguages.languageForTag(tag) == expected) {
            "Unexpected language for $tag"
        }
    }
    val testOnlySpanish = listOf(
        LanguageRegistration("en", "test-en"),
        LanguageRegistration("zh-Hans", "test-zh-Hans"),
        LanguageRegistration("es", "test-es"),
    )
    check(resolveRegisteredLanguageTag("es-ES", testOnlySpanish, "test-en") == "test-es")
    check(resolveRegisteredLanguageTag("eo", testOnlySpanish, "test-en") == "test-en")
    check(resolveRegisteredLanguageTag("es-ES", testOnlySpanish.take(2), "test-en") == "test-en")
    check(AppLanguages.languageForTag("es-ES") == AppLanguage.ENGLISH)

    check(AppLanguages.languageForTag(null) == AppLanguage.ENGLISH)
    val directory = java.nio.file.Files.createTempDirectory("language-checks").toFile()
    try {
        val file = directory.resolve("app-language")
        val legacy = FileLanguagePreference(file)
        checkSelection(legacy, FileLanguagePreference(file))
        check(file.readText() == "en")
    } finally {
        directory.deleteRecursively()
    }

    val framework = object : LanguagePreference {
        var tag: String? = null
        var writes = 0
        override fun read() = tag
        override fun write(tag: String) {
            this.tag = tag
            writes++
        }
    }
    checkSelection(framework, framework)
    check(framework.writes == 3)
    framework.tag = "zh-Hans"
    check(AppLanguages.resolve(framework, listOf("en")) == AppLanguage.SIMPLIFIED_CHINESE)
    framework.tag = null
    check(AppLanguages.resolve(framework, listOf("es", "zh-CN")) == AppLanguage.ENGLISH)
    check(AppLanguages.resolve(framework, listOf("zh-CN")) == AppLanguage.SIMPLIFIED_CHINESE)
    check(framework.writes == 3)
    checkPublicCopy()
    checkUiMessages()
    println("PASS: language selection, restart, external changes, UI messages")
}

private fun checkSelection(entry: LanguagePreference, session: LanguagePreference) {
    val english = AppLanguage.ENGLISH
    val chinese = AppLanguage.SIMPLIFIED_CHINESE
    check(AppLanguages.resolve(entry, emptyList()) == english)
    check(AppLanguages.resolve(entry, listOf("es", "zh-CN")) == english)
    check(AppLanguages.resolve(entry, listOf("eo", "zh-CN")) == english)
    check(AppLanguages.resolve(session, listOf("zh-SG")) == chinese)
    check(entry.read() == null)
    // Selecting the item already shown by automatic resolution still records an explicit preference.
    check(AppLanguages.resolve(entry, listOf("en-US")) == english)
    check(AppLanguages.save(entry, english))
    check(entry.read() == "en")
    check(AppLanguages.save(entry, chinese))
    check(entry.read() == "zh-Hans")
    check(AppLanguages.resolve(session, listOf("en-GB")) == chinese)
    check(AppLanguages.save(entry, chinese))
    check(AppLanguages.save(entry, english))
    check(AppLanguages.resolve(session, listOf("zh")) == english)
}
