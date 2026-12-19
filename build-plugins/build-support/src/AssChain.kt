/* Copyright 2026 yuroyami. Apache License, Version 2.0 (see LICENSE). */

package io.github.yuroyami.kiteplayer.build

import java.io.File
import java.util.zip.ZipInputStream

/**
 * The libass chain of one target: the static archives of libass, HarfBuzz, FreeType and FriBidi plus
 * their headers. KiteFFmpeg cross-builds it.
 *
 * A build finds a chain in three places, in this order:
 * 1. `KITEPLAYER_LIBASS_ROOT`, a KiteFFmpeg `native-libs/deps` folder.
 * 2. `../KiteFFmpeg/native-libs/deps` next to this repository, except in a [releaseBuild].
 * 3. The pinned release asset `ass-chain-<target>.zip` of KiteFFmpeg, downloaded into the cache.
 *
 * A local chain is checked against the pin, and a release refuses one that differs (#931).
 */
object AssChain {
    const val RELEASE_TAG: String = "ass-chain-r3"
    const val RELEASE_BASE_URL: String = "https://github.com/yuroyami/KiteFFmpeg/releases/download"
    const val ARCHIVE_NAME: String = "libkiteass.a"
    val MEMBERS: List<String> = listOf("libass", "libharfbuzz", "libfreetype", "libfribidi")

    /** The chain folder name of each Kotlin/Native target that `kiteplayer-libass` builds for. */
    val NATIVE_CHAIN_DIRS: Map<String, String> = mapOf(
        "macos_arm64" to "macos-arm64",
        "ios_arm64" to "ios-arm64",
        "ios_simulator_arm64" to "ios-simulator-arm64",
        "ios_x64" to "ios-x64",
        "tvos_arm64" to "tvos-arm64",
        "tvos_simulator_arm64" to "tvos-simulator-arm64",
        "linux_x64" to "linux-x64",
        "linux_arm64" to "linux-arm64",
        "mingw_x64" to "mingw-x64",
        "android_arm32" to "android-arm32",
        "android_arm64" to "android-arm64",
        "android_x64" to "android-x64",
    )

    /** The pins of `ass-chain.sha256`: chain folder name to the SHA-256 of its release asset. */
    fun readPins(pinFile: File): Map<String, String> = pinFile.takeIf { it.isFile }?.readLines().orEmpty()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .associate { line ->
            val (sha, asset) = line.split(Regex("\\s+"), limit = 2)
            asset.removePrefix("ass-chain-").removeSuffix(".zip") to sha
        }

    /** A chain folder holds `lib/` and `include/`. */
    class Chain(val dirName: String, val root: File) {
        val includeDir: File get() = root.resolve("include")
        val libDir: File get() = root.resolve("lib")
    }

    /** The chain root that `KITEPLAYER_LIBASS_ROOT` names on purpose, or null. */
    private fun chosenRoot(): File? =
        System.getenv("KITEPLAYER_LIBASS_ROOT")?.takeIf { it.isNotBlank() }?.let { File(it).absoluteFile.normalize() }

    /**
     * A release build: one that must link every half. A release links the pinned chain and never
     * the sibling checkout's, whose recipe can have moved past the pin (#931).
     */
    val releaseBuild: Boolean get() = System.getenv("KITEPLAYER_LIBASS_REQUIRE_ALL_HOST_JNI") == "true" ||
        System.getenv("KITEPLAYER_LIBASS_REQUIRE_ANDROID_JNI") == "true"

    /** The local chain roots, in lookup order. [repoRoot] is the KitePlayer checkout. */
    fun localRoots(repoRoot: File): List<File> = listOfNotNull(
        chosenRoot(),
        repoRoot.resolve("../KiteFFmpeg/native-libs/deps").normalize().takeIf { it.isDirectory && !releaseBuild },
    )

    /**
     * The chain of [dirName], local or downloaded into [cacheDir]. Returns null when no chain exists
     * locally and [pins] has no line for it.
     *
     * A local chain is compared with the pinned asset by recipe: the same archives, the same headers
     * and the same libass patches (#931). The archive bytes are not compared, because two builds of
     * one recipe differ there (#974). A difference fails a [releaseBuild] and is a loud warning
     * otherwise, since a developer rebuilding the chain is the reason a local one exists.
     */
    fun find(dirName: String, repoRoot: File, pins: Map<String, String>, cacheDir: File, log: (String) -> Unit): Chain? {
        val local = localRoots(repoRoot).map { it.resolve("$dirName/ass-chain") }
            .firstOrNull { it.resolve("lib/libass.a").isFile }
        val pin = pins[dirName]
        if (local != null) {
            if (pin != null) checkAgainstPin(Chain(dirName, local), pin, cacheDir.resolve(dirName), log)
            return Chain(dirName, local)
        }
        if (pin == null) return null
        return Chain(dirName, fetchPinned(dirName, pin, cacheDir.resolve(dirName), log))
    }

    private fun fetchPinned(dirName: String, pin: String, fetched: File, log: (String) -> Unit): File {
        val marker = fetched.resolve(".sha256")
        if (!marker.isFile || marker.readText().trim() != pin || !fetched.resolve("lib/libass.a").isFile) {
            fetch(dirName, pin, fetched, log)
            marker.writeText(pin + "\n")
        }
        return fetched
    }

    /** The archives of [local] that differ from the pinned asset's, or that only one side has. */
    private fun checkAgainstPin(local: Chain, pin: String, fetched: File, log: (String) -> Unit) {
        val pinned = try {
            Chain(local.dirName, fetchPinned(local.dirName, pin, fetched, log))
        } catch (e: BuildFailure) {
            if (releaseBuild) throw e
            log("WARNING: the local ${local.dirName} chain at ${local.root} cannot be checked against its pin: ${e.message}")
            return
        }
        val differs = differingRecipe(local, pinned)
        if (differs.isEmpty()) return
        val message = "The local ${local.dirName} chain at ${local.root} is not the pinned one in " +
            "kiteplayer-libass/ass-chain.sha256: ${differs.take(5).joinToString()}" +
            (if (differs.size > 5) " and ${differs.size - 5} more" else "") + " differ. " +
            "Rebuild the chain in KiteFFmpeg with its pinned recipe, or package and release a new one with " +
            "KiteFFmpeg's scripts/package-ass-chain.sh and move the pin, or unset KITEPLAYER_LIBASS_ROOT."
        if (releaseBuild) throw BuildFailure(message)
        log("WARNING: $message This build links the local chain.")
    }

    /**
     * What differs in recipe between [a] and [b]: an archive or a header only one has, a header
     * whose bytes differ, or the list of libass patches. Headers carry each library's version and
     * build options, and two builds of one recipe write them the same (#974).
     */
    fun differingRecipe(a: Chain, b: Chain): List<String> {
        fun archives(chain: Chain) = chain.libDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".a") }.map { it.name }.toSet()
        fun headers(chain: Chain) = chain.includeDir.walkTopDown().filter { it.isFile }
            .associateBy { it.relativeTo(chain.includeDir).invariantSeparatorsPath }
        val names = archives(a)
        val otherNames = archives(b)
        val left = headers(a)
        val right = headers(b)
        val archiveDiffers = (names + otherNames).filter { it !in names || it !in otherNames }.sorted()
        val headerDiffers = (left.keys + right.keys).sorted().filter { path ->
            val x = left[path]
            val y = right[path]
            x == null || y == null || x.length() != y.length() || sha256(x) != sha256(y)
        }.map { "include/$it" }
        val patches = if (patchList(a) == patchList(b)) emptyList() else listOf("the libass patches")
        return archiveDiffers + headerDiffers + patches
    }

    /**
     * The libass patches a chain was built with, as `<file>  sha256=<digest>` lines, or null when
     * the chain records none. A built chain names them in `lib/kiteffmpeg/libass-patches.txt`, and
     * a packaged asset in `CHAIN.txt`.
     */
    fun patchList(chain: Chain): List<String>? {
        val record = listOf(chain.libDir.resolve("kiteffmpeg/libass-patches.txt"), chain.root.resolve("CHAIN.txt"))
            .firstOrNull { it.isFile } ?: return null
        return record.readLines().map { it.trim() }.filter { ".patch " in it && "sha256=" in it }.sorted()
    }

    /** Downloads one chain asset, checks its pin and unpacks it into [outputDir]. */
    fun fetch(dirName: String, expectedSha256: String, outputDir: File, log: (String) -> Unit) {
        val asset = "ass-chain-$dirName.zip"
        val url = "$RELEASE_BASE_URL/$RELEASE_TAG/$asset"
        outputDir.deleteRecursively()
        outputDir.mkdirs()
        log("fetching $url")
        val bytes = download(url, log)
        val digest = sha256(bytes)
        if (digest != expectedSha256.lowercase()) {
            throw BuildFailure(
                "$asset from $url has SHA-256 $digest, expected $expectedSha256. " +
                    "The pin lives in kiteplayer-libass/ass-chain.sha256; a new chain build means a new pin.",
            )
        }
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val target = outputDir.resolve(entry.name).normalize()
                if (!target.startsWith(outputDir)) throw BuildFailure("$asset carries an entry outside its root: ${entry.name}")
                if (entry.isDirectory) {
                    target.mkdirs()
                } else {
                    target.parentFile.mkdirs()
                    target.outputStream().use { zip.copyTo(it) }
                }
                zip.closeEntry()
            }
        }
        if (!outputDir.resolve("lib/libass.a").isFile || !outputDir.resolve("include/ass/ass.h").isFile) {
            throw BuildFailure("$asset unpacked without lib/libass.a or include/ass/ass.h; not an ass chain.")
        }
    }

    /** The `llvm-ar` format of the merged archive: Apple's linker reads only the darwin one. */
    fun archiveFormat(konanTargetName: String): String =
        if (listOf("macos", "ios", "tvos").any { konanTargetName.startsWith(it) }) "darwin" else "gnu"

    /**
     * Merges the four chain archives into one `libkiteass.a` for one Kotlin/Native target.
     * One archive, because a consumer's final link sees cinterop's static libraries in any order. Each
     * object gets its library's prefix, so two libraries with a `utils.o` cannot shadow each other.
     * An Android native target also gets the C shims of [androidShimDir], which supply what the
     * Kotlin/Native link for Android lacks.
     */
    fun merge(
        chain: Chain,
        konanTargetName: String,
        konanDataDir: File,
        outputDir: File,
        log: (String) -> Unit,
        androidShimDir: File? = null,
    ): File {
        outputDir.deleteRecursively()
        outputDir.mkdirs()
        val llvmBin = CompileKiteRt.resolveLlvmBinDir(konanDataDir.resolve("dependencies"), CompileKiteRt.DEFAULT_LLVM_PACKAGE, log)
        val archiver = CompileKiteRt.resolveTool(llvmBin, "llvm-ar")
            ?: throw BuildFailure("No llvm-ar in the konan LLVM package; a Kotlin/Native compile provisions it.")
        val objects = mutableListOf<File>()
        MEMBERS.forEach { member ->
            val archive = chain.libDir.resolve("$member.a")
            if (!archive.isFile) throw BuildFailure("The ass chain at ${chain.libDir} has no $member.a.")
            val extractDir = outputDir.resolve("objects/$member").also { it.mkdirs() }
            runProcess(listOf(archiver.absolutePath, "x", archive.absolutePath), workingDir = extractDir)
            extractDir.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }.forEach { file ->
                val renamed = extractDir.resolve("${member}__${file.name}")
                check(file.renameTo(renamed)) { "could not rename ${file.absolutePath}" }
                objects += renamed
            }
        }
        if (objects.isEmpty()) throw BuildFailure("The ass chain at ${chain.libDir} produced no objects.")
        if (konanTargetName.startsWith("android_")) {
            val shimDir = androidShimDir ?: throw BuildFailure("Merging the ass chain for $konanTargetName needs the Android shim folder.")
            objects += androidShims(konanTargetName, shimDir, konanDataDir, llvmBin, outputDir.resolve("objects/android"))
        }
        val merged = outputDir.resolve(ARCHIVE_NAME)
        val format = archiveFormat(konanTargetName)
        runProcess(listOf(archiver.absolutePath, "crs", "--format=$format", merged.absolutePath) + objects.map { it.absolutePath })
        if (!merged.isFile) throw BuildFailure("llvm-ar reported success but produced no $merged.")
        outputDir.resolve("objects").deleteRecursively()
        log("$konanTargetName: ${merged.name} from ${objects.size} objects (${merged.length()} bytes)")
        return merged
    }

    /**
     * Compiles each C file of [shimDir] into one object for an Android native target. The chain is
     * built for API 24, and Kotlin/Native links Android binaries against the libc of API 21 with no
     * outline atomics helpers, so the shims define `stdout`, `stderr` and the helpers the chain calls.
     */
    private fun androidShims(konanTargetName: String, shimDir: File, konanDataDir: File, llvmBin: File, objectDir: File): List<File> {
        val spec = CompileKiteRt.specFor(konanTargetName)
        val clang = CompileKiteRt.resolveTool(llvmBin, "clang")
            ?: throw BuildFailure("No clang in the konan LLVM package; a Kotlin/Native compile provisions it.")
        val sysroot = konanDataDir.resolve("dependencies").resolve(
            spec.konanSysroot ?: throw BuildFailure("No konan sysroot is known for $konanTargetName."),
        )
        if (!sysroot.isDirectory) throw BuildFailure("No sysroot at $sysroot. A Kotlin/Native compile for $konanTargetName provisions it.")
        val sources = shimDir.listFiles().orEmpty().filter { it.isFile && it.extension == "c" }.sortedBy { it.name }
        if (sources.isEmpty()) throw BuildFailure("No Android shims under $shimDir.")
        objectDir.mkdirs()
        return sources.map { source ->
            val objectFile = objectDir.resolve("android__${source.nameWithoutExtension}.o")
            runProcess(
                listOf(clang.absolutePath, "-target", spec.triple, "--sysroot=${sysroot.absolutePath}") +
                    CompileKiteRt.COMPILER_FLAGS + spec.extraFlags + listOf("-c", source.absolutePath, "-o", objectFile.absolutePath),
            )
            objectFile
        }
    }
}

/** Lower-case hex SHA-256 of a file. */
fun sha256(file: File): String = sha256(file.readBytes())
