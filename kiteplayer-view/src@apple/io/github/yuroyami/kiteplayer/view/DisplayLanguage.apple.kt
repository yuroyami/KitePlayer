package io.github.yuroyami.kiteplayer.view

import platform.Foundation.NSBundle
import platform.Foundation.NSLocale
import platform.Foundation.NSLocaleIdentifier
import platform.Foundation.currentLocale

internal actual fun displayLanguage(tag: String, inLanguage: String?): String? =
    (inLanguage?.let { NSLocale(localeIdentifier = it) } ?: NSLocale.currentLocale).displayNameForKey(NSLocaleIdentifier, tag)
        ?.takeIf { it.isNotEmpty() && !it.equals(tag, ignoreCase = true) }
        ?.replaceFirstChar { it.titlecase() }

/** The localization that the system chose for the app, which the bundle lists first. */
internal actual fun appLanguage(): String? = NSBundle.mainBundle.preferredLocalizations.firstOrNull() as? String
