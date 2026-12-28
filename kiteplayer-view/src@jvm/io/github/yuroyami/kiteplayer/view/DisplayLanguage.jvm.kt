package io.github.yuroyami.kiteplayer.view

import java.util.Locale

internal actual fun displayLanguage(tag: String, inLanguage: String?): String? {
    val name = Locale.forLanguageTag(tag).getDisplayName(inLanguage?.let(Locale::forLanguageTag) ?: Locale.getDefault(Locale.Category.DISPLAY))
    // Java gives back the code of a language that it does not know.
    return name.takeIf { it.isNotEmpty() && !it.equals(tag, ignoreCase = true) }?.replaceFirstChar { it.titlecase() }
}

internal actual fun appLanguage(): String? = Locale.getDefault(Locale.Category.DISPLAY).toLanguageTag()
