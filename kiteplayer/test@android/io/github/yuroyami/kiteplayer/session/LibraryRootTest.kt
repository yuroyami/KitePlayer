package io.github.yuroyami.kiteplayer.session

import android.os.Build
import android.os.Process
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Who may browse the library service, and what its root answers (#644). */
class LibraryRootTest {

    private val own = 10_123

    private fun accepts(
        uid: Int,
        sdk: Int = Build.VERSION_CODES.P,
        trusted: Boolean = false,
        permission: Boolean = false,
        known: Boolean = false,
    ) = defaultAcceptsClient(uid, own, sdk, { trusted }, { permission }, { known })

    @Test
    fun theResumeCardHintKeepsTheResumptionPath() {
        assertEquals(LibraryRootAnswer.Recent, libraryRootAnswer(recentHint = true) { error("the caller check runs only for the library") })
    }

    @Test
    fun anAcceptedCallerGetsTheLibraryAndOthersNothing() {
        assertEquals(LibraryRootAnswer.Library, libraryRootAnswer(recentHint = false) { true })
        assertEquals(LibraryRootAnswer.Refused, libraryRootAnswer(recentHint = false) { false })
    }

    @Test
    fun thisAppAndTheSystemAreAlwaysLetIn() {
        assertTrue(accepts(own))
        assertTrue(accepts(Process.SYSTEM_UID))
        assertFalse(accepts(10_999))
    }

    @Test
    fun fromAndroidNineTheTrustCheckDecides() {
        assertTrue(accepts(10_999, sdk = Build.VERSION_CODES.P, trusted = true))
        assertFalse(accepts(10_999, sdk = Build.VERSION_CODES.P, permission = true), "the permission alone is the old check")
    }

    @Test
    fun beforeAndroidNineThePermissionDecides() {
        assertTrue(accepts(10_999, sdk = Build.VERSION_CODES.O_MR1, permission = true))
        assertFalse(accepts(10_999, sdk = Build.VERSION_CODES.O_MR1, trusted = true), "the trust check needs Android 9")
    }

    @Test
    fun aKnownCallerIsLetInOnAnyVersion() {
        assertTrue(accepts(10_999, sdk = Build.VERSION_CODES.O, known = true))
        assertTrue(accepts(10_999, sdk = Build.VERSION_CODES.TIRAMISU, known = true))
    }

    @Test
    fun theHashIsTheLowerCaseSha256OfTheCertificate() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sha256Hex("abc".encodeToByteArray()))
    }

    @Test
    fun aKnownPackageNeedsExactlyOneMatchingCertificate() {
        val certificate = "a certificate".encodeToByteArray()
        val keys = mapOf("car.app" to setOf(sha256Hex(certificate)))
        assertTrue(knownCaller(keys, "car.app", listOf(certificate)))
        assertFalse(knownCaller(keys, "car.app", listOf("another".encodeToByteArray())), "another certificate")
        assertFalse(knownCaller(keys, "car.app", listOf(certificate, certificate)), "two signers")
        assertFalse(knownCaller(keys, "car.app", null), "not installed")
        assertFalse(knownCaller(keys, "other.app", listOf(certificate)), "an unknown package")
    }

    @Test
    fun theListHoldsTheCarVoiceAndWatchApps() {
        assertEquals(
            setOf(
                "com.google.android.projection.gearhead",
                "com.google.android.wearable.app",
                "com.google.android.autosimulator",
                "com.google.android.googlequicksearchbox",
                "com.google.android.carassistant",
            ),
            KnownCallers.keys.keys,
        )
        assertTrue(
            "fdb00c43dbde8b51cb312aa81d3b5fa17713adb94b28f598d77f8eb89daceedf" in KnownCallers.keys.getValue("com.google.android.projection.gearhead"),
            "the Android Auto release key",
        )
        for ((pkg, hashes) in KnownCallers.keys) {
            for (hash in hashes) assertTrue(Regex("[0-9a-f]{64}").matches(hash), "$pkg has a malformed key $hash")
        }
    }
}
