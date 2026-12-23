package io.github.yuroyami.kiteplayer.view

internal actual fun displayLanguage(tag: String): String? =
    languageNameIn(tag)?.takeIf { it.isNotEmpty() && !it.equals(tag, ignoreCase = true) }?.replaceFirstChar { it.titlecase() }

@Suppress("UNUSED_PARAMETER")
private fun languageNameIn(tag: String): String? =
    js("(function () { try { return new Intl.DisplayNames(undefined, { type: 'language' }).of(tag) || null; } catch (e) { return null; } })()")
