package io.github.yuroyami.kiteplayer.view

internal actual fun displayLanguage(tag: String): String? =
    languageNameIn(tag)?.takeIf { it.isNotEmpty() && !it.equals(tag, ignoreCase = true) }?.replaceFirstChar { it.titlecase() }

@Suppress("UNUSED_PARAMETER")
private fun languageNameIn(tag: String): String? =
    // The object has a statement of its own: Kotlin/JS writes `new A(x).of(tag)` as `new (A(x).of)(tag)`.
    js("(function () { try { var names = new Intl.DisplayNames(undefined, { type: 'language' }); return names.of(tag) || null; } catch (e) { return null; } })()")
