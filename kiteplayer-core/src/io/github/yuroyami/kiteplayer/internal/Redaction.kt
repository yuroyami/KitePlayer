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
        // A path of Windows is cut too, because its folders hold the name of the account.
        stripped.substringAfterLast('/').substringAfterLast('\\')
    } else {
        val rest = stripped.substring(schemeEnd + 3)
        if ('/' in rest) rest.substringAfterLast('/') else ""
    }
    return basename.ifEmpty { "(redacted)" }
}

/** The name a menu shows for the file at [uri]: as [redactUri] has it, or the server when the address has no path. */
internal fun nameOfFile(uri: String): String {
    val server = withoutQuery(uri).substringAfter("://", "")
    return if (server.isEmpty() || '/' in server) redactUri(uri) else server.substringAfterLast('@')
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
internal fun redactUrisIn(text: String): String {
    var mark = text.indexOf("://")
    if (mark < 0) return text
    val out = StringBuilder(text.length)
    var done = 0
    // A scan and not an expression, which would read a long run of letters again from each of them.
    while (mark >= 0) {
        val start = schemeStart(text, done, mark)
        if (start == mark) {
            mark = text.indexOf("://", mark + 3)
            continue
        }
        var end = mark + 3
        while (end < text.length && !text[end].isWhitespace() && text[end] !in "\"'<>") end++
        val found = text.substring(start, end)
        val trailing = found.takeLastWhile { it in TRAILING_PUNCTUATION }
        out.append(text, done, start).append(redactUri(found.dropLast(trailing.length))).append(trailing)
        done = end
        mark = text.indexOf("://", end)
    }
    return out.append(text, done, text.length).toString()
}

/** Where the scheme before the `://` at [mark] starts, not before [from], or [mark] when there is none. */
private fun schemeStart(text: String, from: Int, mark: Int): Int {
    var start = mark
    while (start > from && mark - start < MAX_SCHEME && text[start - 1].isSchemeChar()) start--
    while (start < mark && text[start].lowercaseChar() !in 'a'..'z') start++
    return start
}

private fun Char.isSchemeChar(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this in "+.-"

/** Longer than any scheme in use. */
private const val MAX_SCHEME = 32

private const val TRAILING_PUNCTUATION: String = ".,;:!?)]}"
