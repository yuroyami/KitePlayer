package io.github.yuroyami.kiteplayer.internal

/**
 * The class name of [value] for a log line, or null for an object without one.
 *
 * R8 drops the nesting of a class in an Android release build, and the platform then answers
 * `PlaybackWarning$FrameDropping` for a nested class, so only the last part counts (#1127). The rules in
 * `kiteplayer-core.pro` keep the names themselves.
 */
internal fun typeName(value: Any): String? = nestedName(value::class.simpleName)

/** [name] without the classes around it, or null when only the number of an anonymous class is left. */
internal fun nestedName(name: String?): String? =
    name?.substringAfterLast('$')?.takeUnless { last -> last.isEmpty() || last.all { it.isDigit() } }
