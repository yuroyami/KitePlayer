@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.AudioSource
import io.github.yuroyami.kiteplayer.CoverSource
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.SubtitleSource
import io.github.yuroyami.kiteplayer.internal.languageInFileName
import io.github.yuroyami.kiteplayer.uri.FileUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * This item with the subtitle files, the sound files and the cover picture that lie beside it on the disk (#1632).
 *
 * ```kotlin
 * val player = KitePlayer {
 *     itemResolver = MediaItemResolver { item -> item.withFilesBeside() }
 * }
 * ```
 *
 * A file belongs to `Film.mkv` when its name is `Film`, or `Film` and more after a dot, as in `Film.en.forced.srt` and
 * `Film.commentary.ac3`. When `Film.2.mkv` is there too, `Film.2.srt` is that one's. The rest of the name gives the
 * language and the marks, as [SubtitleSource] says. A `Subs` or `Subtitles` folder counts as well: the files in it with
 * the name of the film, all files of a folder in it with that name, and all of them when the film is the only one
 * in its folder. The cover is a picture with the name of the film, or one called `cover`, `folder`, `poster` or
 * `front`, and a picture inside the film goes before it.
 *
 * What the item already has stays, and no file is added twice. An item that is no local file, and one with an
 * [MediaItem.io], comes back as it is. An item of several files ([MediaItem.parts]) gets only a cover, because the subtitles
 * and the sounds beside one of its files are timed for that file alone. So does every item in a browser, which shows a page no folder. An app on Android
 * or iOS often sees only the one file that the viewer picked, and then nothing is found beside it.
 */
public suspend fun MediaItem.withFilesBeside(): MediaItem {
    if (io != null) return this
    val path = FileUri.localPath(uri) ?: return this
    val beside = withContext(Dispatchers.Default) { filesBeside(path, ::namesInFolder) }
    val has = (externalSubtitles.map { it.uri } + externalAudio.map { it.uri }).mapNotNullTo(HashSet(), FileUri::localPath)
    // What lies beside one file of a film in several files is of that file alone.
    val subtitles = beside.subtitles.filterNot { it in has || parts.isNotEmpty() }
    val sounds = beside.sounds.filterNot { it in has || parts.isNotEmpty() }
    val picture = beside.cover.takeIf { cover == null }
    if (subtitles.isEmpty() && sounds.isEmpty() && picture == null) return this
    return copy(
        externalSubtitles = externalSubtitles + subtitles.map { SubtitleSource(it) },
        externalAudio = externalAudio + sounds.map { AudioSource(it, language = languageInFileName(it)) },
        cover = cover ?: picture?.let { CoverSource(it, preferFile = true) },
    )
}

/** The names in the folder at [path], or none when there is no such folder or it cannot be read. */
internal expect fun namesInFolder(path: String): List<String>

internal class FilesBeside(val subtitles: List<String>, val sounds: List<String>, val cover: String?)

/** The files that belong to the film at [path], where [names] answers what is in a folder. */
internal fun filesBeside(path: String, names: (String) -> List<String>): FilesBeside {
    val end = path.lastIndexOfAny(charArrayOf('/', '\\'))
    val folder = path.substring(0, end + 1)
    val separator = if (end >= 0) path[end] else '/'
    val name = path.substring(end + 1)
    val here = names(folder.ifEmpty { "." }).sorted()
    val film = name.stem()
    // A bare name with a colon would read as an address.
    fun at(name: String) = if (folder.isEmpty() && ':' in name) "./$name" else folder + name

    val films = here.filter { it.ending() in FILMS }.mapTo(LinkedHashSet()) { it.stem().lowercase() }.apply { add(film.lowercase()) }
    // The longest name of a film that a file begins with is the one it belongs to.
    fun belongs(name: String): Boolean {
        val lower = name.lowercase()
        return films.filter { lower.startsWith("$it.") }.maxByOrNull { it.length } == film.lowercase()
    }

    fun subtitlesOf(names: List<String>): List<String> {
        val indexes = names.filter { it.ending() == "idx" }.mapTo(HashSet()) { it.stem().lowercase() }
        // The pictures of a VobSub pair, which the player reads through the index.
        return names.filter { it.ending() in SUBTITLES && !(it.ending() == "sub" && it.stem().lowercase() in indexes) }
    }

    val subtitles = subtitlesOf(here.filter { it != name && belongs(it) }).mapTo(ArrayList(), ::at)
    for (inner in here.filter { it.lowercase() in SUBTITLE_FOLDERS }) {
        val inside = names(folder + inner).sorted()
        subtitles += subtitlesOf(inside.filter { films.size == 1 || belongs(it) }).map { "$folder$inner$separator$it" }
        for (own in inside.filter { it.equals(film, ignoreCase = true) }) {
            subtitles += subtitlesOf(names("$folder$inner$separator$own").sorted()).map { "$folder$inner$separator$own$separator$it" }
        }
    }
    val sounds = if (name.ending() in SOUNDS) emptyList() else here.filter { it != name && it.ending() in SOUNDS && belongs(it) }.map(::at)
    val pictures = here.filter { it != name && it.ending() in PICTURES }
    val cover = if (name.ending() in PICTURES) null else pictures.firstOrNull { it.stem().equals(film, ignoreCase = true) }
        ?: COVERS.firstNotNullOfOrNull { usual -> pictures.firstOrNull { it.stem().equals(usual, ignoreCase = true) } }
    return FilesBeside(subtitles, sounds, cover?.let(::at))
}

internal fun String.ending(): String = substringAfterLast('.', "").lowercase()

internal fun String.stem(): String = substringBeforeLast('.')

private val SUBTITLE_FOLDERS = setOf("subs", "subtitles")
private val COVERS = listOf("cover", "folder", "poster", "front")
private val PICTURES = setOf("jpg", "jpeg", "png", "webp")
private val SUBTITLES = setOf(
    "srt", "ass", "ssa", "vtt", "ttml", "dfxp", "smi", "sami", "sub", "idx", "sup", "sbv", "stl", "scc", "lrc", "mpl", "jss", "pjs", "rt",
)
private val SOUNDS = setOf(
    "ac3", "eac3", "ec3", "dts", "dtshd", "thd", "truehd", "mka", "aac", "m4a", "mp3", "mp2", "flac", "opus", "ogg", "oga", "wav", "ac4",
)
/** The files that play as a song: every sound that can lie beside a film, and the ones that never do. */
internal val SONGS: Set<String> = SOUNDS + setOf("wma", "ape", "wv", "aiff", "aif", "aifc", "mpc", "tta", "tak", "dsf", "dff", "m4b", "m4r", "spx", "amr", "au", "caf")

internal val FILMS: Set<String> = setOf(
    "mkv", "mk3d", "mp4", "m4v", "mov", "webm", "avi", "ts", "m2ts", "mts", "mpg", "mpeg", "vob", "wmv", "asf", "flv", "ogv", "ogm",
    "3gp", "3g2", "divx", "rmvb", "rm", "mxf", "f4v",
)
