package io.github.yuroyami.kiteplayer

import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Checks the hand-written members of a value type that can grow (#676), through JVM reflection.
 *
 * A data class got `equals`, `hashCode`, `toString` and `copy` from the compiler, so none of them
 * could leave a property out. The plain classes write them by hand, and this harness proves that
 * each constructor property still takes part in each one. It changes one property at a time in a
 * copy and checks that the copy then differs from the original.
 */
internal object ValueTypeContract {

    /**
     * Checks [value]. [donors] holds a sample of each value type, so a property whose type is
     * another value type can take a different value. [hidesText] skips the `toString` checks for
     * a type whose text leaves values out on purpose, as `MediaItem` does with credentials.
     * [skipFields] names properties that the test cannot give another value, each for a reason
     * that the caller states.
     */
    fun check(value: Any, donors: List<Any>, hidesText: Boolean = false, skipFields: Set<String> = emptySet()) {
        val type = value.javaClass
        val copy = copyMethod(type)
        val fields = constructorFields(type, copy.parameterCount)

        val full = copy.invoke(value, *fields.map { it.get(value) }.toTypedArray())
        assertNotSame(value, full, "${type.simpleName}.copy with every argument returned the same object")
        assertEquals(value, full, "${type.simpleName}.copy with every argument")
        assertEquals(value.hashCode(), full.hashCode(), "${type.simpleName}.copy with every argument")

        val defaulted = copyWithDefaults(type, value, copy)
        assertNotSame(value, defaulted, "${type.simpleName}.copy() returned the same object")
        assertEquals(value, defaulted, "${type.simpleName}.copy()")
        assertEquals(value.hashCode(), defaulted.hashCode(), "${type.simpleName}.copy()")
        assertEquals(value.toString(), defaulted.toString(), "${type.simpleName}.copy()")

        if (!hidesText) {
            val text = value.toString()
            assertTrue(text.startsWith("${type.simpleName}("), "$text does not start with ${type.simpleName}(")
            assertTrue(text.endsWith(")"), "$text does not end with )")
            var at = 0
            for (field in fields) {
                val found = text.indexOf("${field.name}=", at)
                assertTrue(found >= at, "${type.simpleName}.toString lists no ${field.name} after position $at: $text")
                at = found
            }
        }

        assertTrue(type.declaredMethods.none { it.name.startsWith("component") }, "${type.simpleName} still destructures")

        for (field in fields) {
            if (field.name in skipFields) continue
            val changed = copy.invoke(value, *fields.map { it.get(value) }.toTypedArray())
            val other = otherValue(field, field.get(value), donors)
            field.set(changed, other.value)
            val where = "${type.simpleName}.${field.name}"
            assertNotEquals(value, changed, "$where does not take part in equals")
            assertNotEquals(changed, value, "$where does not take part in equals")
            // The class hash can differ only when the property's own hash does.
            if (other.hashable && propertyHash(other.value) != propertyHash(field.get(value))) {
                assertNotEquals(value.hashCode(), changed.hashCode(), "$where does not take part in hashCode")
            }
            if (other.printable && !hidesText) {
                assertNotEquals(value.toString(), changed.toString(), "$where does not take part in toString")
            }
        }
    }

    /**
     * The step for a Long. Large enough that a `Duration` (counted in nanoseconds twice over) or a
     * `Pts` (in microseconds) prints differently, and even, so a `Duration` keeps its unit bit.
     */
    private const val LONG_STEP = 2_000_000L

    private fun propertyHash(value: Any?): Int = when (value) {
        null -> 0
        is ByteArray -> value.contentHashCode()
        is FloatArray -> value.contentHashCode()
        is IntArray -> value.contentHashCode()
        is LongArray -> value.contentHashCode()
        is ShortArray -> value.contentHashCode()
        is DoubleArray -> value.contentHashCode()
        else -> value.hashCode()
    }

    private fun copyMethod(type: Class<*>): Method {
        val copies = type.declaredMethods.filter {
            (it.name == "copy" || it.name.startsWith("copy-")) && !it.isSynthetic && !Modifier.isStatic(it.modifiers) &&
                Modifier.isPublic(it.modifiers)
        }
        if (copies.size != 1) fail("${type.simpleName} has ${copies.size} public copy functions")
        return copies.single()
    }

    /** Kotlin writes the fields of the constructor properties first, in their order. */
    private fun constructorFields(type: Class<*>, count: Int): List<Field> {
        val fields = type.declaredFields.filter { !Modifier.isStatic(it.modifiers) }.take(count)
        assertEquals(count, fields.size, "${type.simpleName} has fewer fields than copy parameters")
        for (field in fields) field.isAccessible = true
        return fields
    }

    /** Calls the default-argument bridge of `copy` with every bit of its masks set. */
    private fun copyWithDefaults(type: Class<*>, value: Any, copy: Method): Any {
        val count = copy.parameterCount
        val masks = (count + 31) / 32
        // A type that grew keeps its old copy, hidden, with a bridge of its own and fewer parameters.
        val bridge = type.declaredMethods.single {
            it.name == "${copy.name}\$default" && Modifier.isStatic(it.modifiers) && it.parameterCount == count + masks + 2
        }
        val arguments = ArrayList<Any?>()
        arguments += value
        for (parameter in copy.parameterTypes) arguments += zeroOf(parameter)
        repeat(masks) { arguments += -1 }
        arguments += null
        return bridge.invoke(null, *arguments.toTypedArray())
    }

    private fun zeroOf(type: Class<*>): Any? = when (type) {
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        java.lang.Boolean.TYPE -> false
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Character.TYPE -> 0.toChar()
        else -> null
    }

    /** A value for [field] that differs from [current], and which checks it can carry. */
    private class Other(val value: Any?, val hashable: Boolean, val printable: Boolean)

    private fun otherValue(field: Field, current: Any?, donors: List<Any>): Other {
        val type = field.type
        fun plain(v: Any?) = Other(v, hashable = true, printable = true)
        when (type) {
            java.lang.Integer.TYPE -> return plain((current as Int) + 1)
            java.lang.Long.TYPE -> return plain((current as Long) + LONG_STEP)
            java.lang.Float.TYPE -> return plain(if ((current as Float).isNaN()) 0f else current + 1f)
            java.lang.Double.TYPE -> return plain(if ((current as Double).isNaN()) 0.0 else current + 1.0)
            java.lang.Boolean.TYPE -> return plain(!(current as Boolean))
            java.lang.Short.TYPE -> return plain(((current as Short) + 1).toShort())
            java.lang.Byte.TYPE -> return plain(((current as Byte) + 1).toByte())
        }
        if (type.isArray) {
            val length = if (current == null) 0 else java.lang.reflect.Array.getLength(current)
            return plain(java.lang.reflect.Array.newInstance(type.componentType, length + 1))
        }
        when {
            type == String::class.java || type == CharSequence::class.java -> return plain("${current ?: ""}x")
            type == java.lang.Integer::class.java -> return plain(((current as Int?) ?: 0) + 1)
            type == java.lang.Long::class.java -> return plain(((current as Long?) ?: 0L) + 1)
            type == java.lang.Float::class.java -> return plain(((current as Float?) ?: 0f) + 1f)
            type == java.lang.Double::class.java -> return plain(((current as Double?) ?: 0.0) + 1.0)
            type == java.lang.Boolean::class.java -> return plain(!((current as Boolean?) ?: false))
            type == kotlin.time.Instant::class.java ->
                return plain(((current as kotlin.time.Instant?) ?: kotlin.time.Instant.fromEpochSeconds(0)) + kotlin.time.Duration.parse("1s"))
            type == List::class.java -> return plain(if ((current as List<*>?).isNullOrEmpty()) listOf("x") else emptyList<Any>())
            type == Set::class.java -> return plain(if ((current as Set<*>?).isNullOrEmpty()) setOf("x") else emptySet<Any>())
            type == Map::class.java -> return plain(if ((current as Map<*, *>?).isNullOrEmpty()) mapOf("x" to "y") else emptyMap<Any, Any>())
            type.isEnum -> {
                val constants = type.enumConstants
                if (constants.size > 1) return plain(constants.first { it != current })
            }
        }
        boxedValueClass(type, current)?.let { return plain(it) }
        donors.firstOrNull { type.isInstance(it) && it != current }?.let { return plain(it) }
        if (current != null) return Other(null, hashable = false, printable = true)
        if (type.isInterface) {
            val proxy = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, arguments ->
                when (method.name) {
                    "equals" -> self === arguments?.get(0)
                    "hashCode" -> 7
                    "toString" -> "proxy"
                    else -> null
                }
            }
            return Other(proxy, hashable = false, printable = true)
        }
        fail("no other value for ${field.declaringClass.simpleName}.${field.name} of ${type.name}")
    }

    /** A boxed value class such as `Duration` or `TrackId`, with its underlying value changed. */
    private fun boxedValueClass(type: Class<*>, current: Any?): Any? {
        val box = type.declaredMethods.firstOrNull { it.name == "box-impl" && Modifier.isStatic(it.modifiers) } ?: return null
        val underlying = box.parameterTypes.single()
        val raw = if (current == null) zeroOf(underlying) else type.getDeclaredMethod("unbox-impl").invoke(current)
        val next: Any = when (raw) {
            is Int -> raw + 1
            is Long -> raw + LONG_STEP
            is Float -> raw + 1f
            is Double -> raw + 1.0
            else -> return null
        }
        return box.invoke(null, next)
    }
}
