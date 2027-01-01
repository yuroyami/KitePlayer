package io.github.yuroyami.kiteplayer.ffmpeg

import androidx.test.platform.app.InstrumentationRegistry

/**
 * The matrix clips are pushed once, after install, into the instrumentation package's own
 * external files directory, which needs no permission to read:
 * `adb push testmedia/. /storage/emulated/0/Android/data/<pkg>/files/testmedia/`.
 *
 * Two sharp edges, both measured: a directory created over adb belongs to the shell
 * uid and the emulated-storage FUSE answers the app EACCES for everything under it, so after
 * the push run `adb root` and `chown -R <appId>:ext_data_rw` on the pushed tree (the app id is
 * in `dumpsys package <pkg>`), then `adb unroot`; and the managed connectedAndroidDeviceTest
 * task reinstalls the APK, which orphans the pushed tree, so run the installed instrumentation
 * directly: `adb shell am instrument -w -e class <this class> <pkg>/androidx.test.runner.AndroidJUnitRunner`.
 */
internal actual fun formatMatrixMediaDir(): String? {
    val context = InstrumentationRegistry.getInstrumentation().context
    // A phone without root cannot hand clips to the external directory, but `run-as` can write the
    // app's own files: `adb shell "run-as <pkg> sh -c 'mkdir -p files/testmedia && cat >
    // files/testmedia/<clip>'" < testmedia/<clip>`. Clips found there win.
    val internal = java.io.File(context.filesDir, "testmedia")
    if (internal.isDirectory) return internal.absolutePath
    val root = context.getExternalFilesDir(null) ?: return null
    // No folder means that nobody pushed the clips, and a shared test that reads them then skips.
    return java.io.File(root, "testmedia").takeIf { it.isDirectory }?.absolutePath
}

internal actual fun writeConformanceReport(fileName: String, markdown: String): String? {
    val dir = java.io.File(
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .targetContext.getExternalFilesDir(null),
        "conformance",
    )
    dir.mkdirs()
    val file = java.io.File(dir, fileName)
    file.writeText(markdown)
    return file.path
}

internal actual fun conformancePlatformName(): String =
    "android-" + android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
