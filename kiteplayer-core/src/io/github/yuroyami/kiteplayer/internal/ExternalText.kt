package io.github.yuroyami.kiteplayer.internal

/** What reading a local subtitle file found. */
internal sealed interface ExternalFile {
    class Read(val bytes: ByteArray) : ExternalFile

    /** The file holds more than the limit it was read with. Nothing past the limit was read. */
    data object TooLarge : ExternalFile

    data object Unreadable : ExternalFile
}

/**
 * Reads a LOCAL file whole, for external subtitle files, but never more than [limit]
 * allows for how it begins.
 *
 * Local means a filesystem path, and the browser targets have no filesystem, so their actuals
 * answer [ExternalFile.Unreadable] and the caller warns typed instead of pretending. The limit is
 * what stops a film picked by mistake from being read into memory whole (#243).
 *
 * BYTES, not text. This used to decode as UTF-8 here, on the belief that "UTF-8 with an optional
 * BOM is what every subtitle file in the wild is". Windows-1256 Arabic and Windows-1251 Cyrillic
 * subtitles are ordinary and are neither, so the encoding is decided from the bytes by
 * [decodeSubtitleBytes] rather than assumed by whichever actual happened to read them.
 */
internal expect fun readExternalFile(path: String, limit: FileLimit = SubtitleFileLimit): ExternalFile

/**
 * Up to [length] bytes of the file at [path] from [from] on: fewer at its end, none past it, and null when there is no
 * such file to read (#1712).
 */
internal expect fun readExternalRange(path: String, from: Long, length: Int): ByteArray?

/** The most bytes a file of one kind may have, and what its refusal calls it (#1254). */
internal class FileLimit(val bytes: Int, val noun: String, private val pictureBytes: Int = bytes) {
    /** The limit of a file whose first [length] bytes are in [head]. Pictures may take more (#1094). */
    fun of(head: ByteArray, length: Int = head.size): Int = if (isPictureSubtitle(head, length)) pictureBytes else bytes

    /** The limit until the first bytes are read. */
    val most: Int get() = maxOf(bytes, pictureBytes)
}

/** What an external subtitle file may hold. */
internal val SubtitleFileLimit: FileLimit = FileLimit(MAX_TEXT_SUBTITLE_BYTES, "subtitle file", MAX_PICTURE_SUBTITLE_BYTES)

/** What the cover picture of an item may hold (#1681). */
internal val CoverFileLimit: FileLimit = FileLimit(16 * 1024 * 1024, "cover picture")

/** What an entry of an HLS stream's session data may hold (#1590). */
internal val SessionDataLimit: FileLimit = FileLimit(16 * 1024 * 1024, "session data entry")

/**
 * True when the first [length] bytes of [head] open a Blu-ray `.sup` file, which is `PG`, two times
 * of four bytes and a segment type, or the MPEG pack of a VobSub `.sub` file.
 */
internal fun isPictureSubtitle(head: ByteArray, length: Int = head.size): Boolean {
    fun at(index: Int) = head[index].toInt() and 0xFF
    if (length >= 4 && at(0) == 0 && at(1) == 0 && at(2) == 1 && at(3) == 0xBA) return true
    if (length < SUBTITLE_HEAD_BYTES || at(0) != 'P'.code || at(1) != 'G'.code) return false
    return at(10) in 0x14..0x17 || at(10) == 0x80
}

/** True when [head] opens an EBU STL file, whose text has an encoding of its own (#1647). */
internal fun isEbuStl(head: ByteArray): Boolean = head.size > 7 && head.decodeToString(3, 6) == "STL" && head[6] in DIGITS && head[7] in DIGITS

private val DIGITS = '0'.code.toByte()..'9'.code.toByte()

/** How many bytes at the start of a file [isPictureSubtitle] needs. */
internal const val SUBTITLE_HEAD_BYTES: Int = 11

/** Text is small. The cap stops a film, picked by mistake, from being read into memory whole (#243). */
internal const val MAX_TEXT_SUBTITLE_BYTES: Int = 16 * 1024 * 1024

/** The pictures of a whole film are often 20 to 50 MB, and more on some discs (#1094). */
internal const val MAX_PICTURE_SUBTITLE_BYTES: Int = 128 * 1024 * 1024

/** One word for the support bundle's platform block: jvm, android, native, js, wasm. */
internal expect val playerPlatformName: String

/**
 * The system a support bundle comes from: its name, its version and the processor type, as far as
 * the platform tells them (#1131). Nothing that names the device's owner or the device itself.
 */
internal expect fun playerSystemDescription(): String
