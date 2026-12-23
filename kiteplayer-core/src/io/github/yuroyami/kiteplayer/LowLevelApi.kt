package io.github.yuroyami.kiteplayer

/**
 * Marks low-level API: text that goes to FFmpeg as it is, and the seams for authors of modules.
 *
 * ## Raw FFmpeg text
 *
 * The rest of KitePlayer is typed and backend-neutral by construction: a `VideoScale`, a
 * `HwdecPolicy`, a `TrackId`. Those describe what you want and every backend has to honour them or
 * refuse. The options behind this annotation do not: they carry text that only FFmpeg parses, so they
 * mean nothing to a WebCodecs or platform-decoder backend and cannot be checked here.
 *
 * What opting in means:
 *
 * - The string is validated by the BACKEND, at open, not by the compiler and not by this library.
 *   A typo is a refused open with FFmpeg's message, not a compile error.
 * - It ties that call to FFmpeg. A build that swaps the backend loses it silently or fails.
 * - There is no stability promise on the accepted syntax; it is whatever the linked FFmpeg parses.
 *
 * ## Seams for authors of modules
 *
 * The providers and registries of network readers and of subtitle typesetters, the flash guard and
 * `WebDisplayAwake` have nothing to do with FFmpeg (#1278). They are for a module that plugs into the
 * engine, and an application needs none of them. Opting in means that such a type can change between
 * minor versions, so build the module against the version it runs with.
 *
 * This mirrors the sibling library's own `KiteFFmpegLowLevelApi` seam, and for the same reason: an
 * escape hatch is worth having and worth being unable to reach by accident.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Low-level API: raw FFmpeg text, which only an FFmpeg backend can read, or a seam for authors " +
        "of modules, which can change between minor versions. Opt in with " +
        "@OptIn(KitePlayerLowLevelApi::class) when you accept that.",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.TYPEALIAS)
public annotation class KitePlayerLowLevelApi
