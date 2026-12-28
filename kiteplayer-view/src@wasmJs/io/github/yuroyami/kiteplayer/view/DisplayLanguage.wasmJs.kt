package io.github.yuroyami.kiteplayer.view

internal actual fun displayLanguage(tag: String, inLanguage: String?): String? =
    languageNameIn(tag, inLanguage)?.takeIf { it.isNotEmpty() && !it.equals(tag, ignoreCase = true) }?.replaceFirstChar { it.titlecase() }

@Suppress("UNUSED_PARAMETER")
private fun languageNameIn(tag: String, language: String?): String? =
    js("{ try { return new Intl.DisplayNames(language || undefined, { type: 'language' }).of(tag) || null; } catch (e) { return null; } }")

internal actual fun appLanguage(): String? = pageLanguage()

private fun pageLanguage(): String? =
    js("(typeof document !== 'undefined' && document.documentElement && document.documentElement.lang) || (typeof navigator !== 'undefined' && navigator.language) || null")
