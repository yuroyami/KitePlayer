package io.github.yuroyami.kiteplayer.view

import java.util.Locale

internal actual fun displayLanguage(tag: String): String? {
    val name = Locale.forLanguageTag(tag).displayName
    // Java gives back the code of a language that it does not know.
    return name.takeIf { it.isNotEmpty() && !it.equals(tag, ignoreCase = true) }?.replaceFirstChar { it.titlecase() }
}
