package io.github.yuroyami.kiteplayer

import java.io.File
import java.lang.reflect.Modifier
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What an app calls and Java cannot (#1222): a public function on [KitePlayer] outside the class, and
 * a public constructor, each hidden because a parameter is a `Duration`. Each needs a form for Java.
 */
class JavaReachTest {

    /** Every public class that the runtime and the core compile to. */
    private val classes: List<Class<*>> = listOf(KitePlayerJava::class.java, KitePlayer::class.java)
        .map { File(it.protectionDomain.codeSource.location.toURI()) }.distinct()
        .flatMap(::classNamesIn)
        .filter { it.startsWith("io.github.yuroyami.kiteplayer") && !it.startsWith("io.github.yuroyami.kiteplayer.internal.") }
        .mapNotNull { name -> runCatching { Class.forName(name, false, javaClass.classLoader) }.getOrNull() }
        .filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic && !it.isAnonymousClass }

    private fun classNamesIn(place: File): List<String> {
        val paths = if (place.isDirectory) {
            place.walk().filter { it.isFile }.map { it.relativeTo(place).invariantSeparatorsPath }.toList()
        } else {
            ZipFile(place).use { zip -> zip.entries().asSequence().map { it.name }.toList() }
        }
        return paths.filter { it.endsWith(".class") }.map { it.removeSuffix(".class").replace('/', '.') }
    }

    /** Whether some public static function of [classes] that Java can write answers a [type] it was not given. */
    private fun hasFactory(type: Class<*>): Boolean = classes.any { owner ->
        methodsOf(owner).any {
            Modifier.isPublic(it.modifiers) && '-' !in it.name && !it.isSynthetic && it.returnType == type &&
                type !in it.parameterTypes && (Modifier.isStatic(it.modifiers) || owner.simpleName == "Companion" || it.name == "build")
        }
    }

    private fun isCompanion(type: Class<*>): Boolean =
        type.enclosingClass?.declaredFields.orEmpty().any { Modifier.isStatic(it.modifiers) && it.type == type && it.name == type.simpleName }

    private fun methodsOf(owner: Class<*>) = runCatching { owner.declaredMethods.toList() }.getOrDefault(emptyList())

    @Test
    fun everyFunctionOnThePlayerHasAFormThatJavaCanWrite() {
        val functions = classes.flatMap { owner -> methodsOf(owner).map { owner to it } }
            .filter { (_, method) ->
                Modifier.isPublic(method.modifiers) && Modifier.isStatic(method.modifiers) && !method.isSynthetic &&
                    !method.isAnnotationPresent(Deprecated::class.java) && method.parameterTypes.firstOrNull() == KitePlayer::class.java
            }
        val hidden = functions.filter { (_, method) -> '-' in method.name }
        assertTrue(hidden.any { (_, method) -> method.name.startsWith("attachMediaSession-") }, "the reflection found only $functions")
        val missing = hidden.filterNot { (_, method) -> hasFactory(method.returnType) }.map { (owner, method) -> "${owner.simpleName}.${method.name}" }
        assertEquals(emptyList(), missing, "functions on KitePlayer that Java cannot write")
    }

    @Test
    fun everyValueAnAppMakesCanBeMadeInJava() {
        val hidden = classes.filter { type ->
            val constructors = runCatching { type.declaredConstructors.toList() }.getOrDefault(emptyList())
            val visible = constructors.any { Modifier.isPublic(it.modifiers) && !it.isSynthetic && !it.isAnnotationPresent(Deprecated::class.java) }
            // Kotlin makes such a constructor private and adds a synthetic public one with a marker.
            val marked = constructors.any { made ->
                Modifier.isPublic(made.modifiers) && made.isSynthetic &&
                    made.parameterTypes.last().simpleName == "DefaultConstructorMarker" &&
                    constructors.any { Modifier.isPrivate(it.modifiers) && it.parameterCount == made.parameterCount - 1 }
            }
            // Nobody makes an abstract or a sealed class itself, or a companion, which may have a name.
            marked && !visible && !Modifier.isAbstract(type.modifiers) && !isCompanion(type)
        }
        assertTrue(MediaItem::class.java in hidden, "the reflection found only $hidden")
        val missing = hidden.filterNot(::hasFactory).map { it.name.substringAfterLast('.').replace('$', '.') }.toSortedSet()
        assertEquals(NOT_MADE_BY_AN_APP, missing, "a public value that Java cannot make, or one that it can make now")
    }

    private companion object {
        /**
         * Values that the player or a media backend hands out. An app reads them and makes none. A
         * sleep timer is the exception, and `KitePlayerJava.sleepAfter` and `sleepAt` make one.
         */
        val NOT_MADE_BY_AN_APP = sortedSetOf(
            "AudioClockSnapshot", "AudioPlayback", "AudioScanResult", "DashEvent", "FramePosition", "HlsDateRange", "InspectedRun",
            "InterstitialPlayback", "LibraryBrowser", "MediaEdition", "MediaInspection", "MediaNotificationDecision",
            "MediaNotificationMachine", "PeriodStart", "PlaybackError.SourceStalled",
            "PlaybackWarning.PathologicalInterleaving", "PlaybackWarning.SourceDamaged",
            "PlaybackWarning.StartPositionIgnored", "PlaybackWarning.StreamRunSkipped",
            "PlaybackWarning.TrackDeselected", "PlayerEvent.FirstFrameRendered", "PlayerEvent.FramePresented",
            "PlayerEvent.SeekCompleted", "PlayerEvent.TrackChosenByPlayer", "PlayerStreamInfo", "PlaylistEntry", "QualityTime",
            "RendererEvent.FramePresented", "Scte35Splice", "SleepTimer.After", "SleepTimer.At", "SourceEditionPart",
            "SourceRun", "StreamRecordingState", "StreamThumbnail", "SubtitleLines", "TimedMetadata", "TrackChange.Applied", "TrackChange.Superseded",
            "TrackInfo", "VariantState",
        )
    }
}
