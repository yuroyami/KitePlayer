@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import java.io.EOFException
import java.io.IOException
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.ByteChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Paths

/**
 * An object path of D-Bus, which its wire format keeps apart from a string.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@KitePlayerInternalApi
public class DBusPath(public val path: String) {
    override fun equals(other: Any?): Boolean = other is DBusPath && other.path == path

    override fun hashCode(): Int = path.hashCode()

    override fun toString(): String = "DBusPath(path=$path)"
}

/**
 * A value with its D-Bus type, where the Kotlin type alone does not say it: an empty list has none.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@KitePlayerInternalApi
public class DBusStrings(public val values: List<String>)

/**
 * One message of D-Bus, with only the header fields that a small server reads and writes.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@KitePlayerInternalApi
public class DBusMessage(
    public val type: Int,
    public val serial: Int = 0,
    public val path: String? = null,
    public val face: String? = null,
    public val member: String? = null,
    public val sender: String? = null,
    public val destination: String? = null,
    public val replySerial: Int? = null,
    public val error: String? = null,
    public val noReply: Boolean = false,
    public val body: List<Any?> = emptyList(),
) {
    public companion object {
        /** The type of a message that asks for something. */
        public const val CALL: Int = 1
        /** The type of a message that answers a call. */
        public const val RETURN: Int = 2
        /** The type of a message that refuses a call. */
        public const val ERROR: Int = 3
        /** The type of a message that tells of a change. */
        public const val SIGNAL: Int = 4
    }
}

/**
 * The wire format of D-Bus, as much of it as a media session and a hold of the display need. It writes strings, object paths,
 * 64 bit integers, doubles, booleans, lists of strings and maps of variants, and it reads every type
 * but a file descriptor. Written from the public specification, for a JVM that has no D-Bus library.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@KitePlayerInternalApi
public object DBusWire {

    /** The bytes of [message], which the bus reads as they are. */
    public fun encode(message: DBusMessage): ByteArray {
        val body = Writer()
        val signature = StringBuilder()
        for (value in message.body) signature.append(body.value(value ?: error("D-Bus has no null")))
        val out = Writer()
        out.byte('l'.code)
        out.byte(message.type)
        out.byte(if (message.noReply) NO_REPLY else 0)
        out.byte(1)
        out.uint(body.size)
        out.uint(message.serial)
        out.array(8) {
            fun field(code: Int, type: String, write: () -> Unit) {
                out.align(8)
                out.byte(code)
                out.signature(type)
                write()
            }
            message.path?.let { field(1, "o") { out.string(it) } }
            message.face?.let { field(2, "s") { out.string(it) } }
            message.member?.let { field(3, "s") { out.string(it) } }
            message.error?.let { field(4, "s") { out.string(it) } }
            message.replySerial?.let { field(5, "u") { out.uint(it) } }
            message.destination?.let { field(6, "s") { out.string(it) } }
            if (signature.isNotEmpty()) field(8, "g") { out.signature(signature.toString()) }
        }
        out.align(8)
        return out.bytes() + body.bytes()
    }

    /** Reads the next message of [channel], or throws [IOException] when the other side went away or sent no message. */
    public fun read(channel: ByteChannel): DBusMessage = try {
        readMessage(channel)
    } catch (broken: RuntimeException) {
        // A number past the end of the message, or a field of another type than the format gives it.
        throw IOException("a D-Bus message this player cannot read", broken)
    }

    private fun readMessage(channel: ByteChannel): DBusMessage {
        val fixed = fill(channel, 16)
        val order = if (fixed[0].toInt() == 'B'.code) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        val head = ByteBuffer.wrap(fixed).order(order)
        val bodySize = head.getInt(4)
        val fieldSize = head.getInt(12)
        if (bodySize !in 0..MAX_BYTES || fieldSize !in 0..MAX_BYTES) throw IOException("a D-Bus message of a size out of range")
        val padded = (fieldSize + 7) / 8 * 8
        val rest = fill(channel, padded + bodySize)
        // The fields start at 16, a multiple of 8, so what they align to is the same from here.
        val fields = Reader(ByteBuffer.wrap(rest, 0, padded).slice().order(order))
        var path: String? = null
        var face: String? = null
        var member: String? = null
        var error: String? = null
        var reply: Int? = null
        var destination: String? = null
        var sender: String? = null
        var signature = ""
        while (fields.position < fieldSize) {
            fields.align(8)
            val code = fields.byte()
            val value = fields.variant()
            when (code) {
                1 -> path = (value as DBusPath).path
                2 -> face = value as String
                3 -> member = value as String
                4 -> error = value as String
                5 -> reply = value as Int
                6 -> destination = value as String
                7 -> sender = value as String
                8 -> signature = value as String
            }
        }
        val body = Reader(ByteBuffer.wrap(rest, padded, bodySize).slice().order(order)).values(signature)
        return DBusMessage(
            type = fixed[1].toInt(),
            serial = head.getInt(8),
            path = path,
            face = face,
            member = member,
            sender = sender,
            destination = destination,
            replySerial = reply,
            error = error,
            noReply = fixed[2].toInt() and NO_REPLY != 0,
            body = body,
        )
    }

    /** Writes all of [bytes] to [channel]. */
    public fun write(channel: ByteChannel, bytes: ByteArray) {
        val buffer = ByteBuffer.wrap(bytes)
        while (buffer.hasRemaining()) channel.write(buffer)
    }

    private fun fill(channel: ByteChannel, count: Int): ByteArray {
        val buffer = ByteBuffer.allocate(count)
        while (buffer.hasRemaining()) if (channel.read(buffer) < 0) throw EOFException("the bus closed the connection")
        return buffer.array()
    }

    private class Writer {
        private val out = java.io.ByteArrayOutputStream()
        val size: Int get() = out.size()

        fun bytes(): ByteArray = out.toByteArray()

        fun align(to: Int) {
            while (out.size() % to != 0) out.write(0)
        }

        fun byte(value: Int) = out.write(value)

        fun uint(value: Int) {
            align(4)
            for (shift in 0..24 step 8) out.write(value ushr shift)
        }

        fun long(value: Long) {
            align(8)
            for (shift in 0..56 step 8) out.write((value ushr shift).toInt())
        }

        fun string(value: String) {
            val bytes = value.toByteArray()
            uint(bytes.size)
            out.write(bytes, 0, bytes.size)
            out.write(0)
        }

        fun signature(value: String) {
            out.write(value.length)
            value.forEach { out.write(it.code) }
            out.write(0)
        }

        /** An array whose length counts its [content] and not the padding in front, as the format says. */
        fun array(elementAlign: Int, content: () -> Unit) {
            // Written into this same stream, so that the content aligns as it will stand.
            uint(0)
            val lengthAt = out.size() - 4
            align(elementAlign)
            val from = out.size()
            content()
            val whole = out.toByteArray()
            val length = whole.size - from
            for (i in 0..3) whole[lengthAt + i] = (length ushr (8 * i)).toByte()
            out.reset()
            out.write(whole, 0, whole.size)
        }

        /** Writes [value] and answers its signature. */
        fun value(value: Any): String = when (value) {
            is String -> "s".also { string(value) }
            is DBusPath -> "o".also { string(value.path) }
            is Boolean -> "b".also { uint(if (value) 1 else 0) }
            is Int -> "u".also { uint(value) }
            is Long -> "x".also { long(value) }
            is Double -> "d".also { long(value.toRawBits()) }
            is DBusStrings -> "as".also { array(4) { value.values.forEach(::string) } }
            is Map<*, *> -> "a{sv}".also {
                array(8) {
                    for ((key, held) in value) {
                        align(8)
                        string(key as String)
                        variant(held ?: error("D-Bus has no null"))
                    }
                }
            }
            is DBusVariant -> "v".also { variant(value.value) }
            else -> error("no D-Bus type for ${value::class}")
        }

        private fun variant(value: Any) {
            signature(typeOf(value))
            val _ = value(value)
        }

        private fun typeOf(value: Any): String = when (value) {
            is String -> "s"
            is DBusPath -> "o"
            is Boolean -> "b"
            is Int -> "u"
            is Long -> "x"
            is Double -> "d"
            is DBusStrings -> "as"
            is Map<*, *> -> "a{sv}"
            is DBusVariant -> "v"
            else -> error("no D-Bus type for ${value::class}")
        }
    }

    private class Reader(private val from: ByteBuffer) {
        val position: Int get() = from.position()

        /** How many values the current one stands in. */
        private var depth = 0

        fun align(to: Int) {
            while (from.position() % to != 0) from.get()
        }

        fun byte(): Int = from.get().toInt() and 0xFF

        private fun int(): Int {
            align(4)
            return from.getInt()
        }

        private fun text(length: Int): String {
            if (length !in 0 until from.remaining()) throw IOException("a D-Bus string that ends after its message")
            val bytes = ByteArray(length)
            from.get(bytes)
            from.get()
            return String(bytes)
        }

        fun variant(): Any = values(text(byte())).single()

        fun values(signature: String): List<Any> {
            // The specification's limit, which also bounds how deep a type can go.
            if (signature.length > 255) throw IOException("a D-Bus signature of ${signature.length} letters")
            val out = ArrayList<Any>()
            var at = 0
            while (at < signature.length) {
                val end = endOfType(signature, at)
                out += value(signature.substring(at, end))
                at = end
            }
            return out
        }

        private fun value(type: String): Any {
            if (depth == MAX_DEPTH) throw IOException("a D-Bus value more than $MAX_DEPTH levels deep")
            depth++
            return valueOf(type).also { depth-- }
        }

        private fun valueOf(type: String): Any = when (type[0]) {
            'y' -> byte()
            'b' -> int() != 0
            'n', 'q' -> { align(2); from.getShort().toInt() }
            'i', 'u', 'h' -> int()
            'x', 't' -> { align(8); from.getLong() }
            'd' -> { align(8); from.getDouble() }
            's' -> text(int())
            'o' -> DBusPath(text(int()))
            'g' -> text(byte())
            'v' -> variant()
            '(' -> { if (type == "()") throw IOException("a D-Bus structure of nothing"); align(8); values(type.substring(1, type.length - 1)) }
            '{' -> { align(8); values(type.substring(1, type.length - 1)).let { it[0] to it[1] } }
            'a' -> array(type.substring(1))
            else -> throw IOException("a D-Bus type this player does not read: $type")
        }

        private fun array(element: String): Any {
            val length = int()
            align(alignmentOf(element[0]))
            if (length !in 0..from.remaining()) throw IOException("a D-Bus array that ends after its message")
            val end = from.position() + length
            val items = ArrayList<Any>()
            while (from.position() < end) items += value(element)
            return if (element[0] == '{') items.associate { val pair = it as Pair<*, *>; pair.first to pair.second } else items
        }

        private fun alignmentOf(type: Char): Int = when (type) {
            'y', 'g', 'v' -> 1
            'n', 'q' -> 2
            'x', 't', 'd', '(', '{' -> 8
            else -> 4
        }

        private fun endOfType(signature: String, at: Int): Int = when (signature[at]) {
            'a' -> if (at + 1 < signature.length) endOfType(signature, at + 1) else throw IOException("a D-Bus array of nothing")
            '(', '{' -> {
                var depth = 0
                var i = at
                do {
                    if (i >= signature.length) throw IOException("a D-Bus type that does not end")
                    when (signature[i++]) {
                        '(', '{' -> depth++
                        ')', '}' -> depth--
                    }
                } while (depth > 0)
                i
            }
            else -> at + 1
        }
    }

    private const val NO_REPLY = 1

    /** The specification's own limit is 128 MiB. A media session gets a few hundred bytes. */
    private const val MAX_BYTES = 1 shl 20

    /** How deep the specification lets values stand in each other. */
    private const val MAX_DEPTH = 64
}

/**
 * A value sent as a variant where it stands alone in a body, as the answer of `Properties.Get` is.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@KitePlayerInternalApi
public class DBusVariant(public val value: Any)

/**
 * Finds the session bus of this user and connects to it.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@KitePlayerInternalApi
public object DBusSessionBus {

    /**
     * The path of the bus's socket from [address], the value of `DBUS_SESSION_BUS_ADDRESS`, or the
     * usual place under [runtimeFolder] when that names none. Null when there is neither. An abstract
     * socket, which the JDK cannot open, is passed over.
     */
    public fun socketPath(address: String?, runtimeFolder: String?): String? {
        val named = address.orEmpty().split(';').firstNotNullOfOrNull { entry ->
            if (!entry.startsWith("unix:")) return@firstNotNullOfOrNull null
            entry.removePrefix("unix:").split(',').firstOrNull { it.startsWith("path=") }?.removePrefix("path=")
        }
        if (named != null) return unescaped(named)
        if (!address.isNullOrEmpty()) return null
        return runtimeFolder?.takeIf { it.isNotEmpty() }?.let { "$it/bus" }
    }

    /** An address writes a byte it cannot carry as a percent sign and two hexadecimal digits. */
    private fun unescaped(text: String): String =
        java.net.URLDecoder.decode(text.replace("+", "%2B"), "UTF-8")

    /** An open connection that has not said a word yet, or null where there is none to have. */
    public fun connect(): ByteChannel? {
        if (!System.getProperty("os.name").orEmpty().startsWith("Linux")) return null
        val path = socketPath(System.getenv("DBUS_SESSION_BUS_ADDRESS"), System.getenv("XDG_RUNTIME_DIR")) ?: return null
        return try {
            if (!Files.exists(Paths.get(path))) return null
            // The class came with Java 16, and this library runs on 11, so it is asked for by name.
            val address = Class.forName("java.net.UnixDomainSocketAddress").getMethod("of", String::class.java).invoke(null, path)
            SocketChannel.open(address as SocketAddress)
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    /** Says who this is, by the number of the user, and starts the conversation. */
    public fun authenticate(channel: ByteChannel, user: Int) {
        val hex = user.toString().toByteArray().joinToString("") { "%02x".format(it) }
        DBusWire.write(channel, "\u0000AUTH EXTERNAL $hex\r\n".toByteArray())
        val answer = StringBuilder()
        val one = ByteBuffer.allocate(1)
        while (!answer.endsWith("\r\n")) {
            one.clear()
            if (channel.read(one) < 0) throw EOFException("the bus closed the connection")
            answer.append(one.get(0).toInt().toChar())
            if (answer.length > 1024) throw IOException("the bus answers without end")
        }
        if (!answer.startsWith("OK ")) throw IOException("the bus refused this user: ${answer.trim()}")
        DBusWire.write(channel, "BEGIN\r\n".toByteArray())
    }

    /** The number of the user that runs this process. */
    public fun userNumber(): Int = Files.getAttribute(Paths.get("/proc/self"), "unix:uid") as Int
}
