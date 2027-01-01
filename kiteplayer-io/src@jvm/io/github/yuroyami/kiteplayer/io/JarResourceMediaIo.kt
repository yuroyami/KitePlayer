package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoFactory
import java.net.JarURLConnection
import java.net.URI

/**
 * Plays the address a Compose Multiplatform resource has in a packaged desktop app (#457), the
 * `jar:file:...!/composeResources/...` that `Res.getUri` returns there, by reading the entry out of
 * the app's jar. The entry seeks, by opening it again when a seek goes back, because it is stored
 * compressed. Null for any other address, a jar on a server or on a network share included, because a
 * resource of the app is in a jar on this machine. Such an address then plays as it is: a `file:` address through
 * FFmpeg's own file reader, as when `Res.getUri` runs from the build directory.
 *
 * The player does this by itself for an item with no reader of its own, so `MediaItem(Res.getUri(...))`
 * plays as it is. This door is for an app that configures a resolver of its own, which the player
 * asks first and alone.
 */
public fun MediaIo.Companion.ofResourceUri(uri: String): MediaIoFactory? {
    if (!namesLocalJar(uri)) return null
    val url = URI(uri).toURL()
    return MediaIoFactory {
        val connection = url.openConnection() as JarURLConnection
        val entry = connection.jarEntry ?: throw MediaIoException("$uri names no entry of its jar")
        val size = entry.size.takeIf { it >= 0 } ?: throw MediaIoException("$uri does not say how long it is")
        ReopeningStreamMediaIo({ (url.openConnection() as JarURLConnection).inputStream }, size)
    }
}

/** Whether [uri] is a `jar:file:` address with no host. Java would download any other jar whole, past every setting of the player. */
private fun namesLocalJar(uri: String): Boolean {
    if (!uri.startsWith("jar:file:", ignoreCase = true)) return false
    val path = uri.substring("jar:file:".length)
    // Three slashes name no host, and a fourth one would be a network share on Windows.
    return if (path.startsWith("//")) path.startsWith("///") && !path.startsWith("////") else path.startsWith("/")
}
