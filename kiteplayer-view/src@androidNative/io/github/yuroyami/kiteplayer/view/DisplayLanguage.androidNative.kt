package io.github.yuroyami.kiteplayer.view

/** No list of names comes with this target, so a menu shows the tag. */
internal actual fun displayLanguage(tag: String, inLanguage: String?): String? = null

/** This target has no view that shows words. */
internal actual fun appLanguage(): String? = null
