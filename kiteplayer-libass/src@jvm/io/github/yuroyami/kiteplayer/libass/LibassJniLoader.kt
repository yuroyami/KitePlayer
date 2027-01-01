package io.github.yuroyami.kiteplayer.libass

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions

/**
 * Finds and loads `kiteplayer_libass_jni` on a desktop JVM, the same three ways KiteFFmpeg's own
 * loader finds its adapter, in the same order:
 *
 * 1. `-Dkiteplayer.libass.jni.path=/abs/path` wins outright.
 * 2. The absolute folders of `java.library.path`, for packagers that ship their own copy. The JVM adds the
 *    current directory to that list on macOS and Windows, and a library there is somebody else's.
 * 3. The copy bundled in this jar under `kiteplayer-libass-native/<os>-<arch>/`, extracted to a
 *    temporary folder named for its contents and reused by every later launch (see
 *    [extractBundle]). This is what makes one dependency line enough on a desktop.
 *
 * The bundled library is self-contained: libass, HarfBuzz, FreeType and FriBidi are linked into it
 * statically, so one file is the whole adapter and the manifest names exactly one entry.
 */
internal actual fun loadLibassJni() {
    val override = System.getProperty("kiteplayer.libass.jni.path")
    if (!override.isNullOrBlank()) {
        System.load(override)
        return
    }
    val installed = installedLibraries(System.getProperty("java.library.path").orEmpty(), System.mapLibraryName(LIBRARY_NAME))
    if (installed.any { runCatching { System.load(it.path) }.isSuccess }) return

    val directoryResource = "/$RESOURCE_ROOT/$platformDirectory"
    val manifest = LibassTypesetter::class.java.getResourceAsStream("$directoryResource/$MANIFEST_NAME")
        ?.bufferedReader()?.use { it.readLines() }
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?: throw UnsatisfiedLinkError(
            "kiteplayer_libass_jni is neither in an absolute folder of java.library.path nor bundled at $directoryResource. " +
                "This build of kiteplayer-libass carries no native library for $platformDirectory; " +
                "supply one with -Dkiteplayer.libass.jni.path or -Djava.library.path.",
        )
    val files = manifest.associateWith { name ->
        LibassTypesetter::class.java.getResourceAsStream("$directoryResource/$name")?.use { it.readBytes() }
            ?: throw UnsatisfiedLinkError("the bundle manifest names $name but $directoryResource/$name is not in the jar.")
    }
    if (fileName !in files) throw UnsatisfiedLinkError("the bundle at $directoryResource carries no $fileName.")
    loadBundle(File(System.getProperty("java.io.tmpdir")), files, fileName, System::load)
}

/** The files called [name] in the absolute folders of [path], a list as `java.library.path` is one. */
internal fun installedLibraries(path: String, name: String): List<File> =
    path.split(File.pathSeparatorChar).map(::File).filter { it.isAbsolute }.map { File(it, name) }.filter { it.isFile }

/**
 * Unpacks [files] under [temp] and hands [library] of them to [load] (#1176).
 *
 * The JVM refuses a path that another class loader of this process has loaded, as with two plugins
 * of one host. Such a refusal of the shared copy gets one more copy in a private folder.
 */
internal fun loadBundle(temp: File, files: Map<String, ByteArray>, library: String, load: (String) -> Unit) {
    val shared = File(extractBundle(temp, files), library).absolutePath
    try {
        load(shared)
        return
    } catch (first: UnsatisfiedLinkError) {
        val private = File(writeBundle(privateDirectory(temp), files, temporary = true), library).absolutePath
        try {
            load(private)
        } catch (second: UnsatisfiedLinkError) {
            val failure = if (private.all { it.code < 128 }) {
                second
            } else {
                // Windows turns the path into the code page of the system, and a letter outside it is lost.
                UnsatisfiedLinkError(
                    "${second.message}. The path $private has a letter that this system may not open. Name another " +
                        "temporary folder with -Djava.io.tmpdir, or the library itself with -Dkiteplayer.libass.jni.path.",
                ).apply { initCause(second) }
            }
            failure.addSuppressed(first)
            throw failure
        }
    }
}

private fun privateDirectory(temp: File): File =
    Files.createTempDirectory(temp.toPath(), EXTRACT_PREFIX).toFile().apply { deleteOnExit() }

/**
 * Writes [files] into a folder of [temp] named for their contents and for this user, and answers
 * that folder (#651, #885).
 *
 * A launch reuses the copy an earlier one wrote and writes only a file that is missing or differs,
 * so the folder holds one copy per build of the library rather than one per launch. Windows
 * cannot delete a library that is loaded, so a folder made fresh at every launch and left to
 * `deleteOnExit` stayed behind at every launch, 5 MB each time.
 *
 * On Linux [temp] is the shared `/tmp`, where another account can make a folder of the same name
 * first and put its own library in it. So the folder is made owner-only, and it is used only while
 * this user owns it and nobody else can write to it; otherwise this launch extracts into a private
 * folder of its own. On Windows the folder counts as this user's when it has the owner that a new file of
 * this process gets, and a directory junction never does. The other folders of this prefix, those of other builds and of the old
 * one-per-launch loader, are deleted once they are an hour old, so a process that is just starting
 * keeps the copy it is about to load. That cleanup never follows a link, leaves a folder another
 * user owns alone, and deletes only regular files: a planted link to a folder of this user's would
 * otherwise have it emptied. A delete that fails, because a running process holds the library, is
 * left for a later launch.
 */
internal fun extractBundle(temp: File, files: Map<String, ByteArray>, nowMillis: Long = System.currentTimeMillis()): File {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    for ((name, bytes) in files.toSortedMap()) {
        digest.update(name.encodeToByteArray())
        digest.update(0)
        digest.update(bytes)
    }
    val tag = digest.digest().take(12).joinToString("") { ((it.toInt() and 0xFF) + 0x100).toString(16).substring(1) }
    val shared = File(temp, "$EXTRACT_PREFIX-$tag-${userTag()}")
    removeStale(temp, keep = shared, nowMillis = nowMillis)
    if (!ownedDirectory(shared)) return writeBundle(privateDirectory(temp), files, temporary = true)
    // Fresh at every launch, so a launch of another build leaves a folder in use alone.
    shared.setLastModified(nowMillis)
    return writeBundle(shared, files, temporary = false)
}

/** Puts [files] into [directory], and leaves a file alone that is there already with the same bytes. */
private fun writeBundle(directory: File, files: Map<String, ByteArray>, temporary: Boolean): File {
    for ((name, bytes) in files) {
        val target = File(directory, name)
        if (target.isFile && target.length() == bytes.size.toLong() && target.readBytes().contentEquals(bytes)) continue
        // Written beside its place and moved there whole, so a launch at the same moment never
        // loads half a file.
        val partial = Files.createTempFile(directory.toPath(), "$name.", ".part")
        try {
            Files.write(partial, bytes)
            try {
                Files.move(partial, target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(partial, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (failure: java.io.IOException) {
            // A loaded library on Windows cannot be replaced; the same bytes already there serve.
            if (!(target.isFile && target.readBytes().contentEquals(bytes))) throw failure
        } finally {
            Files.deleteIfExists(partial)
        }
        if (temporary) target.deleteOnExit()
    }
    return directory
}

/**
 * Makes [directory] when it is missing and says whether this process may use it: on a POSIX
 * system only while this user owns it and nobody else can write to it, and elsewhere only while it
 * has the owner that a file this process makes there gets.
 */
private fun ownedDirectory(directory: File): Boolean {
    val path = directory.toPath()
    val posix = "posix" in path.fileSystem.supportedFileAttributeViews()
    if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
        val _ = runCatching {
            if (posix) {
                Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            } else {
                Files.createDirectory(path)
            }
        }
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return false
    }
    if (isLink(path)) return false
    if (!posix) {
        return runCatching {
            val probe = Files.createTempFile(directory.parentFile.toPath(), EXTRACT_PREFIX, ".probe")
            try {
                Files.getOwner(probe) == Files.getOwner(path, LinkOption.NOFOLLOW_LINKS)
            } finally {
                Files.deleteIfExists(probe)
            }
        }.getOrDefault(false)
    }
    return runCatching {
        val owner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).name
        val permissions = PosixFilePermissions.toString(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS))
        owner == System.getProperty("user.name") && permissions.substring(3) == "------"
    }.getOrDefault(false)
}

/** Whether [path] is a link to another folder. Java calls a directory junction of Windows `isOther`, not a symbolic link. */
private fun isLink(path: java.nio.file.Path): Boolean = runCatching {
    Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).let { it.isSymbolicLink || it.isOther }
}.getOrDefault(true)

private fun removeStale(temp: File, keep: File, nowMillis: Long) {
    for (other in temp.listFiles().orEmpty()) {
        if (other == keep || !other.name.startsWith(EXTRACT_PREFIX)) continue
        val path = other.toPath()
        val attributes = runCatching {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: continue
        if (!attributes.isDirectory || attributes.isSymbolicLink || attributes.isOther) continue
        if (nowMillis - attributes.lastModifiedTime().toMillis() <= STALE_AFTER_MILLIS) continue
        // Only where the folder is shared between users, which is POSIX: Windows names an owner
        // DOMAIN\user, or the Administrators group for an elevated process, never user.name, so
        // the check there kept every old copy. Its temporary folder is each user's own.
        if ("posix" in path.fileSystem.supportedFileAttributeViews()) {
            val owner = runCatching { Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).name }.getOrNull()
            if (owner != null && owner != System.getProperty("user.name")) continue
        }
        val inside = other.listFiles().orEmpty()
        if (inside.all { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) } && inside.all { it.delete() }) {
            other.delete()
        }
    }
}

/**
 * Keeps two users of one machine out of each other's folder name. A hash and not the name, because
 * Windows cannot load a library whose path has a letter outside the code page of the system (#1176).
 */
private fun userTag(): String = System.getProperty("user.name").orEmpty().hashCode().toUInt().toString(16)

/** The folder name of every copy this loader writes, and of the folders the earlier loader made. */
internal const val EXTRACT_PREFIX = "kiteplayer-libass-jni"

/** How old another copy's folder must be before a launch deletes it. */
private const val STALE_AFTER_MILLIS = 60 * 60 * 1000L

/** `macos-arm64`, `linux-x64`, `windows-x64`: the same names KiteFFmpeg's vendored trees use. */
private val platformDirectory: String by lazy {
    platformDirectoryOf(System.getProperty("os.name").orEmpty(), System.getProperty("os.arch").orEmpty())
}

/** The bundle folder for a system, or an [UnsatisfiedLinkError] that names a system with none (#1186). */
internal fun platformDirectoryOf(osName: String, osArch: String): String {
    val name = osName.lowercase()
    val os = when {
        "mac" in name || "darwin" in name -> "macos"
        "win" in name -> "windows"
        "linux" in name -> "linux"
        else -> null
    }
    val cpu = when (osArch.lowercase()) {
        "aarch64", "arm64" -> "arm64"
        "x86_64", "amd64", "x64" -> "x64"
        else -> null
    }
    if (os != null && cpu != null) return "$os-$cpu"
    throw UnsatisfiedLinkError(
        "kiteplayer_libass_jni is not on java.library.path, and this build of kiteplayer-libass carries no native " +
            "library for os.name=$osName and os.arch=$osArch; " +
            "supply one with -Dkiteplayer.libass.jni.path or -Djava.library.path.",
    )
}

private val fileName: String by lazy {
    when {
        platformDirectory.startsWith("macos") -> "lib$LIBRARY_NAME.dylib"
        platformDirectory.startsWith("windows") -> "$LIBRARY_NAME.dll"
        else -> "lib$LIBRARY_NAME.so"
    }
}

private const val LIBRARY_NAME = "kiteplayer_libass_jni"
internal const val RESOURCE_ROOT = "kiteplayer-libass-native"
private const val MANIFEST_NAME = "manifest.txt"

/** Linux desktops keep fonts in these; macOS and Windows never read the list. */
internal actual fun defaultFontDirectories(): List<String> {
    if (!platformNeedsSystemFontFiles) return emptyList()
    val home = System.getProperty("user.home").orEmpty()
    return listOf("/usr/share/fonts", "/usr/local/share/fonts", "$home/.fonts", "$home/.local/share/fonts")
}

/** Only Linux: the macOS and Windows chains carry CoreText and DirectWrite providers. */
internal actual val platformNeedsSystemFontFiles: Boolean = System.getProperty("os.name").orEmpty().lowercase().let {
    "mac" !in it && "darwin" !in it && "win" !in it
}
