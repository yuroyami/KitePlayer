package io.github.yuroyami.kiteplayer.internal

/**
 * The one redaction law the support bundle uses.
 *
 * The bundle used `substringAfterLast('/')`, which keeps everything after the last slash. That is
 * exactly where credentials live: `https://host/video.mp4?token=SECRET` came out as
 * `video.mp4?token=SECRET`, and support bundles get pasted into issue trackers.
 *
 * A redacted URI is its basename and nothing else. The query and the fragment go first, so no
 * token, signature or session id can survive; anything before the last slash goes with them, so
 * no host, path or `user:password@` userinfo survives either.
 *
 * A URI with a scheme and no path has no basename, and its last slash is the one inside `://`:
 * taking what follows that slash hands back the whole authority, password included. Past the
 * scheme, only a slash that starts a path counts, and no path means nothing comes out.
 */
internal fun redactUri(uri: String): String {
    val stripped = withoutQuery(uri)
    val schemeEnd = stripped.indexOf("://")
    val basename = if (schemeEnd < 0) {
        stripped.substringAfterLast('/')
    } else {
        val rest = stripped.substring(schemeEnd + 3)
        if ('/' in rest) rest.substringAfterLast('/') else ""
    }
    return basename.ifEmpty { "(redacted)" }
}

/**
 * [uri] without its query and its fragment. Only an address with a scheme has them: in a bare path
 * `#` and `?` are part of the name, as in `/music/Symphony #40.mp3` (#1110).
 */
internal fun withoutQuery(uri: String): String {
    val barePath = !uri.startsWith("file:", ignoreCase = true) && localPathOf(uri) != null
    return if (barePath) uri else uri.substringBefore('#').substringBefore('?')
}

/**
 * Every URI inside free text, redacted by [redactUri].
 *
 * Error messages and warnings quote the URI they failed on, so redacting only the dedicated path
 * lines left the secret in the bundle one line further down. Trailing punctuation is put back, so
 * `cannot open https://host/a.mp4?t=S: 404` reads `cannot open a.mp4: 404`.
 */
internal fun redactUrisIn(text: String): String = URI_IN_TEXT.replace(text) { match ->
    val trailing = match.value.takeLastWhile { it in TRAILING_PUNCTUATION }
    redactUri(match.value.dropLast(trailing.length)) + trailing
}

/** `scheme://` and then anything that is not whitespace or a quote. */
private val URI_IN_TEXT = Regex("""[A-Za-z][A-Za-z0-9+.\-]*://[^\s"'<>]*""")

private const val TRAILING_PUNCTUATION: String = ".,;:!?)]}"
