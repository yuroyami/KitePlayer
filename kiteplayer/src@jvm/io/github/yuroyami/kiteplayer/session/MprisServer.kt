@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.view.DBusMessage
import io.github.yuroyami.kiteplayer.view.DBusPath
import io.github.yuroyami.kiteplayer.view.DBusSessionBus
import io.github.yuroyami.kiteplayer.view.DBusStrings
import io.github.yuroyami.kiteplayer.view.DBusVariant
import io.github.yuroyami.kiteplayer.view.DBusWire
import java.io.IOException
import java.nio.channels.ByteChannel
import java.util.concurrent.atomic.AtomicInteger

/** What the desktop reads of a player and asks of it. Every member may be called on any thread. */
internal interface MprisPlayer {
    val status: String
    val rate: Double
    val rates: ClosedFloatingPointRange<Double>
    val volume: Double
    val positionMicros: Long
    val canGoNext: Boolean
    val canGoPrevious: Boolean
    val canSeek: Boolean
    val metadata: Map<String, Any>

    fun play()
    fun pause()
    fun playPause()
    fun stop()
    fun next()
    fun previous()
    fun seekBy(micros: Long)
    fun setPosition(track: String, micros: Long)
    fun setRate(value: Double)
    fun setVolume(value: Double)
}

/**
 * The media player interface that GNOME, KDE and the media keys of a Linux desktop read, MPRIS, as a
 * server on the session bus. [run] serves [channel] until either side closes it (#1295).
 */
internal class MprisServer(
    private val channel: ByteChannel,
    private val player: MprisPlayer,
    private val identity: String,
) : AutoCloseable {
    private val serial = AtomicInteger()
    private val writes = Any()

    /** Greets the bus as the user of number [user]. [changed] and [seeked] may be called from here on. */
    fun open(user: Int) {
        DBusSessionBus.authenticate(channel, user)
        callBus("Hello")
        val name = "$PLAYER_PREFIX.kiteplayer.instance${ProcessHandle.current().pid()}_${instances.incrementAndGet()}"
        callBus("RequestName", name, DO_NOT_QUEUE)
    }

    /** Answers the bus until it, or [close], ends the connection. Blocks its thread. */
    fun run() {
        try {
            while (true) {
                val message = DBusWire.read(channel)
                if (message.type == DBusMessage.CALL) answer(message)
            }
        } catch (_: IOException) {
            // The bus went away with the desktop session, or close() ended the wait.
        }
    }

    override fun close() {
        try {
            channel.close()
        } catch (_: IOException) {
            // It was gone already.
        }
    }

    /** Tells the desktop that [names] have new values. */
    fun changed(names: Collection<String>) {
        val values = names.associateWith { playerProperty(it) ?: return }
        send(signal("org.freedesktop.DBus.Properties", "PropertiesChanged", PLAYER, values, DBusStrings(emptyList())))
    }

    /** Tells the desktop that the position is not the one it counted to. */
    fun seeked() = send(signal(PLAYER, "Seeked", player.positionMicros))

    private fun signal(face: String, member: String, vararg body: Any) =
        DBusMessage(DBusMessage.SIGNAL, serial.incrementAndGet(), path = OBJECT, face = face, member = member, body = body.toList())

    private fun callBus(member: String, vararg body: Any) = send(
        DBusMessage(
            DBusMessage.CALL,
            serial.incrementAndGet(),
            path = "/org/freedesktop/DBus",
            face = "org.freedesktop.DBus",
            member = member,
            destination = "org.freedesktop.DBus",
            body = body.toList(),
        ),
    )

    private fun send(message: DBusMessage) {
        val bytes = DBusWire.encode(message)
        try {
            synchronized(writes) { DBusWire.write(channel, bytes) }
        } catch (_: IOException) {
            // run() ends on the same broken connection.
        }
    }

    private fun answer(call: DBusMessage) {
        val body = try {
            bodyFor(call)
        } catch (wrong: RuntimeException) {
            // A caller with other argument types than the interface has.
            refuse(call, "org.freedesktop.DBus.Error.InvalidArgs", wrong.message ?: "the arguments do not fit")
            return
        }
        when {
            body == null -> refuse(call, "org.freedesktop.DBus.Error.UnknownMethod", "no ${call.face}.${call.member} here")
            !call.noReply -> send(reply(call, DBusMessage.RETURN, body))
        }
    }

    private fun refuse(call: DBusMessage, error: String, why: String) {
        if (!call.noReply) send(reply(call, DBusMessage.ERROR, listOf(why), error))
    }

    private fun reply(call: DBusMessage, type: Int, body: List<Any?>, error: String? = null) =
        DBusMessage(type, serial.incrementAndGet(), destination = call.sender, replySerial = call.serial, error = error, body = body)

    /** Does what [call] asks and answers with the values it returns, or null for a call unknown here. */
    private fun bodyFor(call: DBusMessage): List<Any?>? {
        when (call.face) {
            "org.freedesktop.DBus.Peer" -> return if (call.member == "Ping") emptyList() else null
            "org.freedesktop.DBus.Introspectable" -> return if (call.member == "Introspect") listOf(INTROSPECTION) else null
        }
        if (call.path != OBJECT) return null
        return when (call.face) {
            "org.freedesktop.DBus.Properties" -> properties(call)
            // A window is the application's own, so neither of these does anything, as CanRaise says.
            ROOT -> if (call.member == "Raise" || call.member == "Quit") emptyList() else null
            PLAYER, null -> press(call)
            else -> null
        }
    }

    private fun press(call: DBusMessage): List<Any?>? {
        when (call.member) {
            "Play" -> player.play()
            "Pause" -> player.pause()
            "PlayPause" -> player.playPause()
            "Stop" -> player.stop()
            "Next" -> player.next()
            "Previous" -> player.previous()
            "Seek" -> player.seekBy(call.body[0] as Long)
            "SetPosition" -> player.setPosition((call.body[0] as DBusPath).path, call.body[1] as Long)
            else -> return null
        }
        return emptyList()
    }

    private fun properties(call: DBusMessage): List<Any?>? {
        val face = call.body[0] as String
        val names = when (face) {
            ROOT -> ROOT_PROPERTIES
            PLAYER -> PLAYER_PROPERTIES
            else -> throw IllegalArgumentException("no interface $face here")
        }
        fun read(name: String): Any? = if (face == ROOT) rootProperty(name) else playerProperty(name)
        return when (call.member) {
            "GetAll" -> listOf(names.associateWith { read(it) })
            "Get" -> {
                val name = call.body[1] as String
                listOf(DBusVariant(requireNotNull(read(name)) { "no property $name here" }))
            }
            "Set" -> {
                val name = call.body[1] as String
                when {
                    face == PLAYER && name == "Volume" -> player.setVolume(call.body[2] as Double)
                    face == PLAYER && name == "Rate" -> player.setRate(call.body[2] as Double)
                    else -> throw IllegalArgumentException("$name cannot be set")
                }
                emptyList()
            }
            else -> null
        }
    }

    private fun rootProperty(name: String): Any? = when (name) {
        "Identity" -> identity
        "CanQuit", "CanRaise", "HasTrackList" -> false
        "SupportedUriSchemes", "SupportedMimeTypes" -> DBusStrings(emptyList())
        else -> null
    }

    private fun playerProperty(name: String): Any? = when (name) {
        "PlaybackStatus" -> player.status
        "Rate" -> player.rate
        "MinimumRate" -> player.rates.start
        "MaximumRate" -> player.rates.endInclusive
        "Metadata" -> player.metadata
        "Volume" -> player.volume
        "Position" -> player.positionMicros
        "CanGoNext" -> player.canGoNext
        "CanGoPrevious" -> player.canGoPrevious
        "CanSeek" -> player.canSeek
        "CanPlay", "CanPause", "CanControl" -> true
        else -> null
    }

    companion object {
        const val OBJECT = "/org/mpris/MediaPlayer2"
        const val ROOT = "org.mpris.MediaPlayer2"
        const val PLAYER = "org.mpris.MediaPlayer2.Player"

        /** The track of a player that has none, by the name the interface gives it. */
        const val NO_TRACK = "/org/mpris/MediaPlayer2/TrackList/NoTrack"

        private const val PLAYER_PREFIX = ROOT
        private const val DO_NOT_QUEUE = 4
        private val instances = AtomicInteger()

        private val ROOT_PROPERTIES =
            listOf("Identity", "CanQuit", "CanRaise", "HasTrackList", "SupportedUriSchemes", "SupportedMimeTypes")

        private val PLAYER_PROPERTIES = listOf(
            "PlaybackStatus", "Rate", "MinimumRate", "MaximumRate", "Metadata", "Volume", "Position",
            "CanGoNext", "CanGoPrevious", "CanSeek", "CanPlay", "CanPause", "CanControl",
        )

        private val INTROSPECTION: String = buildString {
            fun property(name: String, type: String, access: String = "read") =
                append("""<property name="$name" type="$type" access="$access"/>""")
            append("""<!DOCTYPE node PUBLIC "-//freedesktop//DTD D-BUS Object Introspection 1.0//EN" """)
            append(""""http://www.freedesktop.org/standards/dbus/1.0/introspect.dtd"><node>""")
            append("""<interface name="$ROOT"><method name="Raise"/><method name="Quit"/>""")
            for (name in ROOT_PROPERTIES) {
                property(name, if (name == "Identity") "s" else if (name.startsWith("Supported")) "as" else "b")
            }
            append("""</interface><interface name="$PLAYER">""")
            for (name in listOf("Next", "Previous", "Pause", "PlayPause", "Stop", "Play")) append("""<method name="$name"/>""")
            append("""<method name="Seek"><arg direction="in" name="Offset" type="x"/></method>""")
            append("""<method name="SetPosition"><arg direction="in" name="TrackId" type="o"/>""")
            append("""<arg direction="in" name="Position" type="x"/></method>""")
            append("""<signal name="Seeked"><arg name="Position" type="x"/></signal>""")
            for (name in PLAYER_PROPERTIES) {
                when (name) {
                    "PlaybackStatus" -> property(name, "s")
                    "Metadata" -> property(name, "a{sv}")
                    "Position" -> property(name, "x")
                    "Rate", "Volume" -> property(name, "d", "readwrite")
                    "MinimumRate", "MaximumRate" -> property(name, "d")
                    else -> property(name, "b")
                }
            }
            append("</interface></node>")
        }
    }
}
