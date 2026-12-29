@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import java.io.File
import java.io.IOException
import java.nio.channels.ByteChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** The display hold of the desktop (#1598), with a real session bus on Linux and the real programs left to their systems. */
class DesktopDisplayAwakeTest {
    private val starts = AtomicInteger()
    private val ends = AtomicInteger()
    private val hold = CountedHold(200.milliseconds) { starts.incrementAndGet(); AutoCloseable { ends.incrementAndGet() } }
    private var bus: Process? = null

    @AfterTest
    fun stopTheBus() {
        bus?.destroy()
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        repeat(250) { if (condition()) return else Thread.sleep(20) }
        assertTrue(condition(), what)
    }

    @Test
    fun twoPlayersShareOneHoldThatEndsWithTheLast() {
        hold.setHeld(true)
        hold.setHeld(true)
        hold.setHeld(false)
        Thread.sleep(500)
        assertEquals(1 to 0, starts.get() to ends.get())
        hold.setHeld(false)
        waitFor("the hold did not end") { ends.get() == 1 }
        hold.setHeld(true)
        waitFor("the hold did not come back") { starts.get() == 2 }
    }

    @Test
    fun aShortBreakKeepsTheHold() {
        hold.setHeld(true)
        hold.setHeld(false)
        hold.setHeld(true)
        Thread.sleep(500)
        assertEquals(1 to 0, starts.get() to ends.get())
    }

    @Test
    fun eachSystemRunsItsOwnProgram() {
        assertEquals(listOf("/usr/bin/caffeinate", "-d", "-w", "42"), displayCommand("Mac OS X", null, 42))
        val windows = assertNotNull(displayCommand("Windows 11", "D:\\Win", 42))
        assertEquals("D:\\Win\\System32\\WindowsPowerShell\\v1.0\\powershell.exe", windows.first())
        assertTrue(windows.none { '"' in it }, "a double quote splits the command line")
        assertNull(displayCommand("Linux", null, 42))
    }

    @Test
    fun aProgramRunsUntilTheHoldEnds() {
        if (!File("/bin/cat").exists()) return
        val running = CommandHold(listOf("/bin/cat"))
        assertTrue(running.process.isAlive)
        running.close()
        waitFor("the program still runs") { !running.process.isAlive }
    }

    @Test
    fun aMacListsTheHoldWhileItStands() {
        val command = displayCommand(System.getProperty("os.name"), null, ProcessHandle.current().pid()) ?: return
        if (!File("/usr/bin/pmset").exists()) return
        val running = CommandHold(command)
        fun listed() = ProcessBuilder("/usr/bin/pmset", "-g", "assertions").start().inputStream.bufferedReader().readLines()
            .any { "pid ${running.process.pid()}(" in it && "PreventUserIdleDisplaySleep" in it }
        waitFor("pmset does not list the hold") { listed() }
        running.close()
        waitFor("pmset still lists the hold") { !listed() }
    }

    /** A session bus of this test's own, or null where there is none to start. */
    private fun startBus(): String? {
        if (!File("/usr/bin/dbus-daemon").exists()) return null
        val process = ProcessBuilder("/usr/bin/dbus-daemon", "--session", "--nofork", "--print-address=1").start().also { bus = it }
        return DBusSessionBus.socketPath(process.inputStream.bufferedReader().readLine(), null)
    }

    private fun connect(path: String): ByteChannel {
        val address = Class.forName("java.net.UnixDomainSocketAddress").getMethod("of", String::class.java).invoke(null, path)
        return SocketChannel.open(address as java.net.SocketAddress)
    }

    /** A service called [name] on the bus at [path] that takes requests to stay awake, and says when the asker went away. */
    private inner class Service(path: String, private val name: String) {
        private val channel = connect(path)
        private var serial = 0
        val asked = java.util.concurrent.CopyOnWriteArrayList<DBusMessage>()
        val gone = AtomicInteger()

        init {
            DBusSessionBus.authenticate(channel, DBusSessionBus.userNumber())
            bus("Hello")
            bus("RequestName", name, 4)
            bus("AddMatch", "type='signal',member='NameOwnerChanged'")
            // The bus answers the third call last, so the name is taken once that answer is here.
            while (DBusWire.read(channel).replySerial != 3) Unit
            kotlin.concurrent.thread(isDaemon = true) { serve() }
        }

        private fun bus(member: String, vararg body: Any) = DBusWire.write(
            channel,
            DBusWire.encode(DBusMessage(DBusMessage.CALL, ++serial, path = "/org/freedesktop/DBus", face = "org.freedesktop.DBus", member = member, destination = "org.freedesktop.DBus", body = body.toList())),
        )

        private fun serve() = try {
            while (true) {
                val message = DBusWire.read(channel)
                if (message.member == "Inhibit") {
                    asked += message
                    DBusWire.write(channel, DBusWire.encode(DBusMessage(DBusMessage.RETURN, ++serial, destination = message.sender, replySerial = message.serial, body = listOf(7))))
                }
                if (message.member == "NameOwnerChanged" && asked.any { it.sender == message.body[0] } && message.body[2] == "") gone.incrementAndGet()
            }
        } catch (_: IOException) {
        }
    }

    @Test
    fun theScreenSaverOfTheSessionIsAskedAndHearsTheEnd() {
        val path = startBus() ?: return
        val saver = Service(path, "org.freedesktop.ScreenSaver")
        val held = assertNotNull(holdOverDBus(connect(path), DBusSessionBus.userNumber()))
        assertEquals("/org/freedesktop/ScreenSaver" to listOf<Any?>("KitePlayer", "Playing a video"), saver.asked.single().let { it.path to it.body })
        assertEquals(0, saver.gone.get())
        held.close()
        waitFor("the asker is still there") { saver.gone.get() == 1 }
    }

    @Test
    fun thePortalIsAskedWhereThereIsNoScreenSaver() {
        val path = startBus() ?: return
        val portal = Service(path, "org.freedesktop.portal.Desktop")
        val held = assertNotNull(holdOverDBus(connect(path), DBusSessionBus.userNumber()))
        assertEquals(listOf<Any?>("", 8, mapOf("reason" to "Playing a video")), portal.asked.single().body)
        held.close()
        waitFor("the asker is still there") { portal.gone.get() == 1 }
    }

    @Test
    fun aSessionThatTakesNoRequestLeavesNothingOpen() {
        val path = startBus() ?: return
        val channel = connect(path)
        assertNull(holdOverDBus(channel, DBusSessionBus.userNumber()))
        assertTrue(!channel.isOpen)
    }

    @Test
    fun aViewHoldsOnlyWhileItIsOnScreenAndThePlayerPlays() {
        val calls = mutableListOf<Boolean>()
        val view = KitePlayerAwtView().also { it.onDisplayHold = calls::add }
        view.displayAwake.playing = true
        assertEquals(emptyList(), calls)
        view.floatingCanvas = java.awt.Canvas()
        assertEquals(listOf(true), calls)
        view.keepDisplayAwake = false
        view.keepDisplayAwake = true
        view.floatingCanvas = null
        assertEquals(listOf(true, false, true, false), calls)
    }
}
