@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.view.DBusMessage
import io.github.yuroyami.kiteplayer.view.DBusPath
import io.github.yuroyami.kiteplayer.view.DBusSessionBus
import io.github.yuroyami.kiteplayer.view.DBusStrings
import io.github.yuroyami.kiteplayer.view.DBusVariant
import io.github.yuroyami.kiteplayer.view.DBusWire
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The media keys and the now playing card of a Linux desktop, with this test as the bus (#1295). */
class MprisServerTest {

    private class Recorded : MprisPlayer {
        val calls = mutableListOf<String>()
        override var status = "Playing"
        override val rate = 1.0
        override val rates = 0.25..4.0
        override val volume = 0.5
        override val positionMicros = 12_000_000L
        override val canGoNext = true
        override val canGoPrevious = false
        override val canSeek = true
        override val metadata = mapOf(
            "mpris:trackid" to DBusPath("/track/3"),
            "mpris:length" to 90_000_000L,
            "xesam:title" to "Ünï cøde",
            "xesam:artist" to DBusStrings(listOf("One", "Two")),
        )

        override fun play() = said("play")
        override fun pause() = said("pause")
        override fun playPause() {
            status = if (status == "Playing") "Paused" else "Playing"
            said("playPause")
        }
        override fun stop() = said("stop")
        override fun next() = said("next")
        override fun previous() = said("previous")
        override fun seekBy(micros: Long) = said("seekBy $micros")
        override fun setPosition(track: String, micros: Long) = said("setPosition $track $micros")
        override fun setRate(value: Double) = said("setRate $value")
        override fun setVolume(value: Double) = said("setVolume $value")
        private fun said(call: String) {
            calls += call
        }
    }

    private fun served(test: (Bus, Recorded, MprisServer) -> Unit) {
        ServerSocketChannel.open().bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).use { listener ->
            val ours = SocketChannel.open(listener.localAddress)
            val theirs = listener.accept()
            val player = Recorded()
            val server = MprisServer(theirs, player, "Test app")
            val lane = thread(isDaemon = true) {
                server.open(user = 1000)
                server.run()
            }
            ours.use { test(Bus(it), player, server) }
            lane.join(5_000)
            assertFalse(lane.isAlive, "the server's thread outlived its connection")
        }
    }

    @Test
    fun theMediaKeysReachThePlayer() = served { bus, player, _ ->
        assertTrue(bus.greet().startsWith("org.mpris.MediaPlayer2.kiteplayer.instance"))
        assertEquals("Playing", bus.property("PlaybackStatus"))
        for (key in listOf("PlayPause", "Next", "Previous", "Stop", "Play", "Pause")) {
            assertEquals(DBusMessage.RETURN, bus.call(MprisServer.PLAYER, key).type)
        }
        assertEquals("Paused", bus.property("PlaybackStatus"))
        bus.call(MprisServer.PLAYER, "Seek", -5_000_000L)
        bus.call(MprisServer.PLAYER, "SetPosition", DBusPath("/track/3"), 7L)
        assertEquals(
            listOf("playPause", "next", "previous", "stop", "play", "pause", "seekBy -5000000", "setPosition /track/3 7"),
            player.calls,
        )
    }

    @Test
    fun theCardReadsTheTitleTheArtistAndThePosition() = served { bus, _, _ ->
        bus.greet()
        val all = assertIs<Map<*, *>>(bus.call("org.freedesktop.DBus.Properties", "GetAll", MprisServer.PLAYER).body.single())
        assertEquals(12_000_000L, all["Position"])
        assertEquals(0.5, all["Volume"])
        assertEquals(true, all["CanGoNext"])
        assertEquals(false, all["CanGoPrevious"])
        val metadata = assertIs<Map<*, *>>(all["Metadata"])
        assertEquals("Ünï cøde", metadata["xesam:title"])
        assertEquals(listOf("One", "Two"), metadata["xesam:artist"])
        assertEquals(DBusPath("/track/3"), metadata["mpris:trackid"])
        assertEquals(90_000_000L, metadata["mpris:length"])
        val root = assertIs<Map<*, *>>(bus.call("org.freedesktop.DBus.Properties", "GetAll", MprisServer.ROOT).body.single())
        assertEquals("Test app", root["Identity"])
        assertEquals(emptyList<Any>(), root["SupportedMimeTypes"])
    }

    @Test
    fun theVolumeOfTheCardReachesThePlayer() = served { bus, player, _ ->
        bus.greet()
        bus.call("org.freedesktop.DBus.Properties", "Set", MprisServer.PLAYER, "Volume", DBusVariant(0.25))
        bus.call("org.freedesktop.DBus.Properties", "Set", MprisServer.PLAYER, "Rate", DBusVariant(1.5))
        assertEquals(listOf("setVolume 0.25", "setRate 1.5"), player.calls)
    }

    @Test
    fun aChangeIsToldToTheDesktop() = served { bus, _, server ->
        bus.greet()
        server.changed(listOf("PlaybackStatus", "Metadata"))
        val change = bus.read()
        assertEquals(DBusMessage.SIGNAL, change.type)
        assertEquals("PropertiesChanged", change.member)
        assertEquals(MprisServer.PLAYER, change.body[0])
        assertEquals("Playing", assertIs<Map<*, *>>(change.body[1])["PlaybackStatus"])
        server.seeked()
        val seeked = bus.read()
        assertEquals("Seeked", seeked.member)
        assertEquals(listOf<Any?>(12_000_000L), seeked.body)
    }

    /** One wrong call must not end the server, which the media keys then lost. */
    @Test
    fun aCallThatDoesNotFitGetsAnErrorAndTheNextOneIsAnswered() = served { bus, _, _ ->
        bus.greet()
        assertEquals("org.freedesktop.DBus.Error.UnknownMethod", bus.call(MprisServer.PLAYER, "Dance").error)
        assertEquals("org.freedesktop.DBus.Error.InvalidArgs", bus.call(MprisServer.PLAYER, "Seek", "far").error)
        assertEquals("org.freedesktop.DBus.Error.InvalidArgs", bus.call(MprisServer.PLAYER, "Seek").error)
        assertEquals(
            "org.freedesktop.DBus.Error.InvalidArgs",
            bus.call("org.freedesktop.DBus.Properties", "Get", MprisServer.PLAYER, "Colour").error,
        )
        assertEquals("Playing", bus.property("PlaybackStatus"))
    }

    @Test
    fun theSocketOfTheBusIsFoundFromTheAddress() {
        assertEquals("/run/user/1/bus", DBusSessionBus.socketPath("unix:path=/run/user/1/bus,guid=77", null))
        assertEquals("/a b+c", DBusSessionBus.socketPath("tcp:host=x;unix:path=/a%20b+c", "/run/user/1"))
        assertEquals("/run/user/1/bus", DBusSessionBus.socketPath(null, "/run/user/1"))
        assertNull(DBusSessionBus.socketPath("unix:abstract=/tmp/dbus-x", "/run/user/1"))
        assertNull(DBusSessionBus.socketPath(null, null))
    }

    /** A real bus and a real client agree with the wire format, where this machine has them. */
    @Test
    fun aRealBusReadsTheTitle() {
        val runner = listOf("/usr/bin/dbus-run-session", "/usr/bin/dbus-send").map { java.io.File(it) }
        if (Runtime.version().feature() < 16 || runner.any { !it.canExecute() }) return
        val folder = java.nio.file.Files.createTempDirectory("bus").toFile()
        val address = java.io.File(folder, "address")
        val bus = ProcessBuilder("/usr/bin/dbus-run-session", "--", "sh", "-c", "printf %s \"\$DBUS_SESSION_BUS_ADDRESS\" > '$address.part'; mv '$address.part' '$address'; exec sleep 60")
            .redirectErrorStream(true).redirectOutput(java.io.File(folder, "log")).start()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (!address.exists() && bus.isAlive && System.nanoTime() < deadline) Thread.sleep(20)
            // The daemon refuses to run in some containers, and then there is nothing to prove here.
            if (!address.exists()) return
            val path = DBusSessionBus.socketPath(address.readText(), null) ?: return
            val socket = Class.forName("java.net.UnixDomainSocketAddress").getMethod("of", String::class.java).invoke(null, path)
            val server = MprisServer(SocketChannel.open(socket as java.net.SocketAddress), Recorded(), "Test app")
            server.open(DBusSessionBus.userNumber())
            thread(isDaemon = true) { server.run() }
            fun send(vararg arguments: String): String {
                val process = ProcessBuilder("/usr/bin/dbus-send", "--print-reply", *arguments).redirectErrorStream(true)
                    .also { it.environment()["DBUS_SESSION_BUS_ADDRESS"] = address.readText() }.start()
                return process.inputStream.bufferedReader().readText().also { process.waitFor() }
            }
            val names = send("--dest=org.freedesktop.DBus", "/", "org.freedesktop.DBus.ListNames")
            val name = Regex("org\\.mpris\\.MediaPlayer2\\.kiteplayer\\.instance\\w+").find(names)?.value
            val answer = send("--dest=$name", MprisServer.OBJECT, "org.freedesktop.DBus.Properties.GetAll", "string:${MprisServer.PLAYER}")
            assertTrue("Ünï cøde" in answer && "int64 90000000" in answer, "names: $names answer: $answer")
            server.close()
        } finally {
            bus.descendants().forEach { it.destroy() }
            bus.destroy()
            folder.deleteRecursively()
        }
    }
}

/** The other end of the server's connection. */
internal class Bus(private val channel: SocketChannel) {
    private var serial = 100

    /** Plays the bus's half of the greeting and answers the name the player asked for. */
    fun greet(user: Int = 1000): String {
        val number = user.toString().map { "3$it" }.joinToString("")
        assertEquals("\u0000AUTH EXTERNAL $number", line())
        DBusWire.write(channel, "OK 1234deadbeef\r\n".toByteArray())
        assertEquals("BEGIN", line())
        assertEquals("Hello", DBusWire.read(channel).member)
        val name = DBusWire.read(channel)
        assertEquals("RequestName", name.member)
        return name.body[0] as String
    }

    fun call(face: String, member: String, vararg body: Any, path: String = MprisServer.OBJECT): DBusMessage {
        val asked = ++serial
        val call = DBusMessage(
            DBusMessage.CALL, asked, path, face, member, destination = "org.mpris.MediaPlayer2.kiteplayer", body = body.toList(),
        )
        DBusWire.write(channel, DBusWire.encode(call))
        var answer = DBusWire.read(channel)
        // What the player tells the desktop on its own comes between.
        while (answer.type == DBusMessage.SIGNAL) answer = DBusWire.read(channel)
        assertEquals(asked, answer.replySerial)
        return answer
    }

    fun read(): DBusMessage = DBusWire.read(channel)

    fun property(name: String): Any? =
        call("org.freedesktop.DBus.Properties", "Get", MprisServer.PLAYER, name).also { assertNull(it.error, "$name: ${it.body}") }.body.single()

    private fun line(): String {
        val out = StringBuilder()
        val one = ByteBuffer.allocate(1)
        while (!out.endsWith("\r\n")) {
            one.clear()
            assertEquals(1, channel.read(one))
            out.append(one.get(0).toInt().toChar())
        }
        return out.removeSuffix("\r\n").toString()
    }
}
