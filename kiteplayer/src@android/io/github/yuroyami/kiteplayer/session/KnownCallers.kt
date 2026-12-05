package io.github.yuroyami.kiteplayer.session

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

/**
 * The car, voice and watch apps that [KitePlayerLibraryService] lets in by default, each by the
 * SHA-256 of its signing certificate.
 *
 * Two sources, as of 2022-12-12:
 * - Android Auto, the Android Auto simulator and Wear OS: the `allowed_callers.xml` of Google's
 *   Universal Android Music Player sample (github.com/android/uamp, Apache License 2.0), last
 *   changed on 2022-12-12.
 * - Google and Google Assistant on Android Automotive: developer.android.com/media/implement/assistant.
 *
 * The maintainer checks both sources at each release. An app that needs another caller overrides
 * [KitePlayerLibraryService.acceptsClient].
 */
internal object KnownCallers {
    private const val DEV_KEY = "1975b2f17177bc89a5dff31f9e64a6cae281a53dc1d1d59b1d147fe1c82afa00"

    val keys: Map<String, Set<String>> = mapOf(
        // Android Auto
        "com.google.android.projection.gearhead" to setOf(
            DEV_KEY,
            "70811a3eacfd2e83e18da9bfede52df16ce91f2e69a44d21f18ab66991130771",
            "fdb00c43dbde8b51cb312aa81d3b5fa17713adb94b28f598d77f8eb89daceedf",
            "1ca8dcc0bed3cbd872d2cb791200c0292ca9975768a82d676b8b424fb65b5295",
        ),
        // Wear OS
        "com.google.android.wearable.app" to setOf(
            "69d072169a2c6b2f5acc590ce433a11ac3df551adfee5d5f63c083b722762e19",
            "85cd5973541be6f477d847a0bcc6aa2527684b819cd5968529664cb07157b6fe",
        ),
        // Android Auto simulator
        "com.google.android.autosimulator" to setOf(DEV_KEY),
        // Google, which carries the Assistant on a phone
        "com.google.android.googlequicksearchbox" to setOf(
            DEV_KEY,
            "f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83",
        ),
        // Google Assistant on Android Automotive
        "com.google.android.carassistant" to setOf(
            "17e28111062f97a860797a83705bf82c7cc02935566d4622bc4ecfee1bebf815",
            "74b6fbf710e8d90d44d340125889b42306a62c4379d0e5a66220e3a68abf90e2",
        ),
    )

    /** Whether [packageName], as installed, is a known caller. */
    fun isKnown(packageManager: PackageManager, packageName: String): Boolean {
        if (packageName !in keys) return false
        return knownCaller(keys, packageName, signingCertificates(packageManager, packageName))
    }
}

/** Whether [keys] holds [packageName] and it is signed by exactly one of its [certificates]. */
internal fun knownCaller(keys: Map<String, Set<String>>, packageName: String, certificates: List<ByteArray>?): Boolean {
    val allowed = keys[packageName] ?: return false
    val only = certificates?.singleOrNull() ?: return false
    return sha256Hex(only) in allowed
}

/** The lower-case hex SHA-256 of [bytes]. */
internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/**
 * The signing certificates of [packageName], or null when it is not installed. From API 28 the
 * current signers, below it the old signatures.
 */
@Suppress("DEPRECATION")
internal fun signingCertificates(packageManager: PackageManager, packageName: String): List<ByteArray>? {
    val info: PackageInfo = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
        }
    } catch (missing: PackageManager.NameNotFoundException) {
        return null
    }
    val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        info.signingInfo?.apkContentsSigners
    } else {
        info.signatures
    }
    return signatures?.map { it.toByteArray() }
}
