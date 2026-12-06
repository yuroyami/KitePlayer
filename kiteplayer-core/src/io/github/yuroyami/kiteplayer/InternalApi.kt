package io.github.yuroyami.kiteplayer

/**
 * Marks declarations that are public only so that KitePlayer's own modules can share them.
 *
 * KitePlayer's modules are released together, at one version, so a declaration that one of them
 * uses from another can change or go in any release, without notice and without a deprecation.
 * Nothing behind this annotation is meant for an application. The bounded XML reader that the
 * subtitle and network modules share is the first (#492).
 *
 * A KitePlayer module that uses one opts in once, in its build file, for all of its source sets.
 *
 * Only the Kotlin compiler reads this annotation, so each marked declaration also carries
 * `@HiddenFromObjC`, which keeps it out of the Objective-C header. A marked function or property
 * also carries `@JvmSynthetic`, which hides it from Java. A marked class stays visible on the JVM,
 * because `@JvmSynthetic` cannot go on a class: Java callers must not use it.
 * A source folder that never builds for Apple, such as `src@wasmJs` or `src@mingw`, is the
 * exception. No Objective-C header comes from it, and on the web Kotlin refuses the annotation.
 * `scripts/check-internal-api.py` fails any other marked declaration that lacks `@HiddenFromObjC`
 * (#919).
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Shared between KitePlayer's own modules, which ship together, with no compatibility " +
        "promise to anyone else. It can change in any release.",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.TYPEALIAS)
public annotation class KitePlayerInternalApi
