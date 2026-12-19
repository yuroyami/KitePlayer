/* Copyright 2026 yuroyami. Apache License, Version 2.0 (see LICENSE). */

package io.github.yuroyami.kiteplayer.build.web

import io.github.yuroyami.kiteplayer.build.AssChain
import io.github.yuroyami.kiteplayer.build.BuildFailure
import io.github.yuroyami.kiteplayer.build.LibassAdapters
import io.github.yuroyami.kiteplayer.build.download
import io.github.yuroyami.kiteplayer.build.sha256
import org.jetbrains.amper.plugins.ExecutionAvoidance
import org.jetbrains.amper.plugins.Output
import org.jetbrains.amper.plugins.TaskAction
import java.io.File
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipInputStream

private val log: (String) -> Unit = { println("[web-assets] $it") }

private const val CENTRAL = "https://repo1.maven.org/maven2"
/** Where KiteFFmpeg publishes the files of its web build. Releases after 0.5.1 put them at the root of a jar. */
private fun codecArchives(version: String): List<String> = listOf(
    "io/github/yuroyami/kiteffmpeg-web/$version/kiteffmpeg-web-$version.jar",
    "io/github/yuroyami/kiteffmpeg-wasm-js/$version/kiteffmpeg-wasm-js-$version-web.zip",
)

/** Where KiteFFmpeg publishes its async codec modules, which the player in a web worker reads through (#568). */
private fun asyncCodecArchives(version: String): List<String> = listOf(
    "io/github/yuroyami/kiteffmpeg-web-async/$version/kiteffmpeg-web-async-$version.jar",
)

/** True for a cached archive of the codec module, not of the async modules. */
private fun isCodecArchive(name: String): Boolean =
    (name.startsWith("kiteffmpeg-web-") && !name.startsWith("kiteffmpeg-web-async-")) || name.startsWith("kiteffmpeg-wasm-js-")

private fun isAsyncCodecArchive(name: String): Boolean = name.startsWith("kiteffmpeg-web-async-")

/** The files of the async jar that a page serves. Its licenses are the codec module's, which are copied already. */
private fun isAsyncModule(name: String): Boolean = name.startsWith("kite-jspi.") || name.startsWith("kite-asyncify.")

/**
 * Writes the files of [settings] into `<moduleDir>/<directory>`, which the toolchain copies beside the
 * page (`resources/`) or the tests (`testResources@wasmJs/`). [marker] is an empty source folder: it
 * only makes the compile wait for this task. The task always runs and rewrites only what changed.
 */
@TaskAction(ExecutionAvoidance.Disabled)
fun prepareWebAssets(
    settings: WebAssetsSettings,
    forTests: Boolean,
    directory: String,
    repoRoot: String,
    moduleDir: String,
    @Output cacheDir: Path,
    @Output marker: Path,
) {
    marker.toFile().mkdirs()
    val set = if (forTests) settings.tests else settings.page
    if (!set.codec && !set.libass && !set.clip && !set.song) return
    val root = File(repoRoot)
    val target = File(moduleDir).resolve(directory).also { it.mkdirs() }
    val cache = cacheDir.toFile().also { it.mkdirs() }
    if (set.codec) unpackCodec(root, cache, target)
    if (set.libass) {
        // The test files serve only the wasmJs tests, but this task runs before the tests of every
        // platform, so a linuxX64 or a Kotlin/JS run on a machine with no emcc failed here. Only
        // those tests read the module, and a run that must build every half still fails.
        val requireAll = System.getenv("KITEPLAYER_LIBASS_REQUIRE_ALL_HOST_JNI") == "true"
        if (forTests && !requireAll && LibassAdapters.findEmcc() == null) {
            log("no emcc on PATH, so the wasmJs tests have no libass web module; every other platform's tests need none")
        } else {
            linkLibass(root, cache, target)
        }
    }
    if (set.clip) copyClip(root, target)
    if (set.song) copyIfNewer(root.resolve("kiteplayer-sample-shared/media/bad-cat.mp3"), target.resolve("song.mp3"))
}

/** The KiteFFmpeg version of `libs.versions.toml`, the one the modules compile against. */
private fun kiteffmpegVersion(root: File): String {
    val catalog = root.resolve("libs.versions.toml")
    return catalog.readLines().firstNotNullOfOrNull { line ->
        Regex("""^\s*kiteffmpeg\s*=\s*"([^"]+)"""").find(line)?.groupValues?.get(1)
    } ?: throw BuildFailure("No kiteffmpeg version in $catalog.")
}

/**
 * The KiteFFmpeg web files from Maven Local when they are there, else from Maven Central, checked against
 * their SHA-1. The jar of a newer release comes first. The web zip of 0.5.1 and earlier is the fallback.
 * The async codec modules, `kite-jspi` and `kite-asyncify`, come from their own jar.
 */
private fun unpackCodec(root: File, cache: File, target: File) {
    val version = kiteffmpegVersion(root)
    unpack(findArchive(version, codecArchives(version), cache, ::isCodecArchive), target) { true }
    unpack(findArchive(version, asyncCodecArchives(version), cache, ::isAsyncCodecArchive), target, ::isAsyncModule)
}

private fun findArchive(version: String, paths: List<String>, cache: File, family: (String) -> Boolean): File {
    val mavenLocal = File(System.getProperty("user.home"), ".m2/repository")
    return paths.firstNotNullOfOrNull { path -> mavenLocal.resolve(path).takeIf { it.isFile } }
        ?: paths.firstNotNullOfOrNull { path -> cache.resolve(path.substringAfterLast('/')).takeIf { it.isFile } }
        ?: fetchCodec(version, paths, cache, family)
}

/** Writes the entries of [archive] that [keep] names into [target]. */
private fun unpack(archive: File, target: File, keep: (String) -> Boolean) {
    ZipInputStream(archive.inputStream().buffered()).use { stream ->
        while (true) {
            val entry = stream.nextEntry ?: break
            // A jar also carries its manifest, which is not a web file.
            if (entry.name.startsWith("META-INF/") || !keep(entry.name)) continue
            val file = target.resolve(entry.name).normalize()
            if (!file.startsWith(target)) throw BuildFailure("$archive carries an entry outside its root: ${entry.name}")
            if (entry.isDirectory) file.mkdirs() else writeIfDifferent(file, stream.readBytes())
        }
    }
}

/**
 * Downloads the first of [paths] that Maven Central has, checks its SHA-1 and keeps only that archive
 * of its [family] in [cache].
 */
private fun fetchCodec(version: String, paths: List<String>, cache: File, family: (String) -> Boolean): File {
    for (path in paths) {
        val url = "$CENTRAL/$path"
        log("fetching $url")
        val bytes = try {
            download(url, log)
        } catch (failure: BuildFailure) {
            if (failure.message.orEmpty().contains("HTTP 404")) continue
            throw failure
        }
        val expected = String(download("$url.sha1", log)).trim().take(40).lowercase()
        val actual = MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }
        if (actual != expected) throw BuildFailure("$url has SHA-1 $actual, Maven Central says $expected.")
        cache.listFiles().orEmpty()
            .filter { it.isFile && family(it.name) }
            .forEach { it.delete() }
        return cache.resolve(path.substringAfterLast('/')).also { it.writeBytes(bytes) }
    }
    throw BuildFailure("Maven Central has no web files for KiteFFmpeg $version. Tried: ${paths.joinToString()}.")
}

/** Links the libass web module once per chain, then copies it. Needs `emcc` on PATH. */
private fun linkLibass(root: File, cache: File, target: File) {
    val emcc = LibassAdapters.findEmcc()
        ?: throw BuildFailure("No emcc on PATH, so there is no libass web module. Install the pinned emscripten with scripts/install-emscripten.sh.")
    val pins = AssChain.readPins(root.resolve("kiteplayer-libass/ass-chain.sha256"))
    val chain = AssChain.find("wasm32", root, pins, cache.resolve("ass-chain"), log)
        ?: throw BuildFailure("No wasm32 ass chain: no local KiteFFmpeg chain and no pin in kiteplayer-libass/ass-chain.sha256.")
    val source = root.resolve("kiteplayer-libass/native/src/kite_ass_wasm.c")
    val driverDir = root.resolve("kiteplayer-libass/native/src")
    val built = cache.resolve("kiteass")
    val stamp = built.resolve(".inputs")
    // The chain's archives by content: a sibling chain rebuilt in place keeps its folder, so the
    // folder alone left the old module standing (#929). The compiler too, since a new one links
    // different bytes from the same sources.
    val archives = chain.libDir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".a") }
        .sortedBy { it.name }.joinToString(",") { "${it.name}:${sha256(it)}" }
    val inputs = listOf(chain.root.absolutePath, archives, emcc, source.readText().hashCode().toString(), driverDir.listFiles().orEmpty()
        .filter { it.isFile }.sortedBy { it.name }.joinToString(",") { "${it.name}:${it.length()}:${it.lastModified()}" })
        .joinToString("\n")
    if (!stamp.isFile || stamp.readText() != inputs || !built.resolve(LibassAdapters.WASM_NAME).isFile) {
        LibassAdapters.buildWasmModule(emcc, source, driverDir, chain, built, log)
        stamp.writeText(inputs)
    }
    listOf(LibassAdapters.WASM_MODULE_NAME, LibassAdapters.WASM_NAME).forEach { name ->
        writeIfDifferent(target.resolve(name), built.resolve(name).readBytes())
    }
}

private fun copyClip(root: File, target: File) {
    val clip = root.resolve("testmedia/sync1080p30.mp4")
    if (!clip.isFile) throw BuildFailure("No $clip. Run ./scripts/testmedia.sh once to make the test clips.")
    copyIfNewer(clip, target.resolve("clip.mp4"))
}

private fun copyIfNewer(source: File, copy: File) {
    if (!source.isFile) throw BuildFailure("No $source.")
    if (copy.length() != source.length() || copy.lastModified() < source.lastModified()) source.copyTo(copy, overwrite = true)
}

/** Keeps the file date when the bytes are the same, so the toolchain sees no change. */
private fun writeIfDifferent(file: File, bytes: ByteArray) {
    if (file.isFile && file.length() == bytes.size.toLong() && file.readBytes().contentEquals(bytes)) return
    file.parentFile.mkdirs()
    file.writeBytes(bytes)
}
