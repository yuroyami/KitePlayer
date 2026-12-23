package io.github.yuroyami.kiteplayer.view

import platform.Foundation.NSLocale
import platform.Foundation.NSLocaleIdentifier
import platform.Foundation.currentLocale

internal actual fun displayLanguage(tag: String): String? =
    NSLocale.currentLocale.displayNameForKey(NSLocaleIdentifier, tag)
        ?.takeIf { it.isNotEmpty() && !it.equals(tag, ignoreCase = true) }
        ?.replaceFirstChar { it.titlecase() }
