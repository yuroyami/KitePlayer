package io.github.yuroyami.kiteplayer.view

internal actual fun displayLanguage(tag: String, inLanguage: String?): String? =
    languageNameIn(tag, inLanguage)?.takeIf { it.isNotEmpty() && !it.equals(tag, ignoreCase = true) }?.replaceFirstChar { it.titlecase() }

@Suppress("UNUSED_PARAMETER")
private fun languageNameIn(tag: String, language: String?): String? =
    // The object has a statement of its own: Kotlin/JS writes `new A(x).of(tag)` as `new (A(x).of)(tag)`.
    js("(function () { try { var names = new Intl.DisplayNames(language || undefined, { type: 'language' }); return names.of(tag) || null; } catch (e) { return null; } })()")

internal actual fun appLanguage(): String? = pageLanguage()

private fun pageLanguage(): String? =
    js("(typeof document !== 'undefined' && document.documentElement && document.documentElement.lang) || (typeof navigator !== 'undefined' && navigator.language) || null")
