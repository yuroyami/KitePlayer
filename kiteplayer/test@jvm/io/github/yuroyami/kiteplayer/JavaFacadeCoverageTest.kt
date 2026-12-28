package io.github.yuroyami.kiteplayer

import kotlin.coroutines.Continuation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Every call of [KitePlayer] that suspends has a `CompletableFuture` in [KitePlayerJava], so a
 * Java app can make it (#650). Six calls added after the facade had none, and nothing noticed.
 */
class JavaFacadeCoverageTest {

    @Test
    fun everySuspendingCallHasAFuture() {
        val suspending = KitePlayer::class.java.methods
            // A synthetic one is for the player's own modules, and Java does not see it.
            .filter { method -> method.parameterTypes.lastOrNull() == Continuation::class.java && !method.isSynthetic }
            // A value class in the signature adds a suffix to the JVM name.
            .map { it.name.substringBefore('-') }
            .toSortedSet()
        val futures = KitePlayerJava::class.java.methods.map { it.name }.toSet()
        val missing = suspending.filter { name ->
            "${name}Async" !in futures && "${name.removeSuffix("AndAwait")}Async" !in futures
        }
        assertTrue(suspending.size > 30, "the reflection found only $suspending")
        assertEquals(emptyList(), missing, "suspending calls with no Async in KitePlayerJava")
    }

    /**
     * Every member of [KitePlayer] whose JVM name a value class such as `Duration` mangles has a
     * form in [KitePlayerJava] under its own name, with `Millis` or with `Async`, and every member
     * that takes an interface speaking in `Duration` has a `Millis` form that takes one Java can
     * implement (#918). `setExternalClock` was not mangled, so only the second rule finds it.
     */
    @Test
    fun everyCallInDurationsHasAJavaForm() {
        val facade = KitePlayerJava::class.java.methods.map { it.name }.toSet()
        fun hasTwin(name: String) = name in facade || "${name}Millis" in facade || "${name}Async" in facade
        val members = KitePlayer::class.java.methods.filter { !it.isAnnotationPresent(Deprecated::class.java) && !it.name.endsWith("\$default") }
        val mangled = members.filter { '-' in it.name }.map { it.name.substringBefore('-') }.toSortedSet()
        // An interface Java cannot implement: one that answers or takes a boxed Duration, as
        // ExternalClock answers, or one whose abstract method a value class such as Pts mangles,
        // as AudioTap's does (#970).
        val javaCannotImplement = { type: Class<*> ->
            type.isInterface && type.methods.any { m ->
                m.returnType == kotlin.time.Duration::class.java ||
                    m.parameterTypes.any { it == kotlin.time.Duration::class.java } ||
                    ('-' in m.name && java.lang.reflect.Modifier.isAbstract(m.modifiers))
            }
        }
        val throughInterface = members.filter { method -> method.parameterTypes.any(javaCannotImplement) }
        // Its Java form has a twin's name and takes no such interface itself.
        val javaForms = KitePlayerJava::class.java.methods.filter { form -> form.parameterTypes.none(javaCannotImplement) }.map { it.name }.toSet()
        val unserved = throughInterface.map { it.name.substringBefore('-') }.toSortedSet().filter { name ->
            name !in javaForms && "${name}Millis" !in javaForms && "${name}Async" !in javaForms
        }
        assertTrue("position" in mangled, "the reflection found only $mangled")
        assertTrue(throughInterface.any { it.name == "setExternalClock" }, "the reflection found only $throughInterface")
        assertTrue(throughInterface.any { it.name == "attachAudioTap" }, "the reflection found only $throughInterface")
        assertEquals(emptyList(), mangled.filterNot(::hasTwin), "calls in Durations with no Java form")
        assertEquals(emptyList(), unserved, "calls taking an interface Java cannot implement, with no Java form")
    }

    /**
     * Every field of [DemuxPolicy] has a call of its own in [MediaItemBuilder] that Java can make,
     * because the constructor takes a `Duration`, which hides it from Java (#1082). `streamRun` is
     * left out: the player sets it, and an app has no key to give.
     */
    @Test
    fun everyDemuxFieldHasABuilderCall() {
        val fields = DemuxPolicy::class.java.declaredFields
            .filterNot { it.isSynthetic || java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .map { it.name }.toSortedSet()
        val calls = MediaItemBuilder::class.java.methods.map { it.name }.toSet()
        assertTrue("maxVideoHeight" in fields, "the reflection found only $fields")
        val missing = (fields - "streamRun").filter { it !in calls && "${it}Millis" !in calls }
        assertEquals(emptyList(), missing, "fields of DemuxPolicy with no call in MediaItemBuilder")
    }

    @Test
    fun aMarkerIsMadeInMilliseconds() {
        assertEquals(Marker(1_500.milliseconds, "intro"), KitePlayerJava.marker(1_500, "intro"))
    }

    /**
     * Every builder and every value that the player publishes answers its times in milliseconds too,
     * because Kotlin mangles the name of a member with a `Duration` and Java cannot write it (#1241).
     */
    @Test
    fun everyTimeOfABuilderOrAPublishedValueHasAMillisForm() {
        val ours = "io.github.yuroyami.kiteplayer"
        val seen = linkedSetOf<Class<*>>()
        fun visit(type: java.lang.reflect.Type) {
            when (type) {
                is java.lang.reflect.ParameterizedType -> { visit(type.rawType); type.actualTypeArguments.forEach(::visit) }
                is java.lang.reflect.WildcardType -> type.upperBounds.forEach(::visit)
                is Class<*> -> if (type.name.startsWith(ours) && !type.isEnum && seen.add(type)) {
                    type.methods.filter { it.name.startsWith("get") && it.parameterCount == 0 }.forEach { visit(it.genericReturnType) }
                    type.permittedSubclasses?.forEach(::visit)
                }
            }
        }
        val builders = listOf(
            PlayerConfigBuilder::class, AudioConfigBuilder::class, SubtitleConfigBuilder::class, NetworkConfigBuilder::class,
            IoCachePolicyBuilder::class, BufferPolicyBuilder::class, QueueConfigBuilder::class,
        ).map { it.java }
        (listOf(PlayerSnapshot::class.java, Progress::class.java) + builders).forEach(::visit)
        assertTrue(Chapter::class.java in seen, "the walk found only $seen")
        // The hash after the dash names the types: these are "() -> Duration" and "() -> Duration?".
        val times = setOf("UwyO8pc", "FghU774")
        val missing = seen.flatMap { type ->
            val names = type.methods.map { it.name }.toSet()
            type.methods.filter { it.name.substringAfter('-', "") in times && !it.name.startsWith("component") }.map { it.name.substringBefore('-') }
                .flatMap { getter -> listOf(getter) + listOf(getter.replaceFirst("get", "set")).filter { set -> names.any { it.startsWith("$set-") } } }
                .filter { "${it}Millis" !in names }.map { "${type.simpleName}.$it" }
        }
        assertEquals(emptyList(), missing.sorted(), "times that Java cannot read or set")
        assertTrue(Progress::class.java.methods.any { it.name == "getBufferedRangesMillis" }, "the buffered ranges hold Durations")
    }
}
