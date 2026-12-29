@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import java.io.File
import java.io.IOException
import java.nio.channels.ByteChannel
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Keeps the display of a desktop awake while a picture plays (#1598). The JDK has no call for it, so each system is asked in
 * the way that needs no library of its own:
 *
 * - macOS runs `caffeinate -d`, which is part of the system and which `pmset -g assertions` lists.
 * - Windows runs PowerShell, which calls `SetThreadExecutionState` and waits. `powercfg /requests` lists it.
 * - Linux asks the session's screen saver over D-Bus, or the desktop portal when there is none.
 *
 * What holds the display ends with this process, also when the process is killed.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@KitePlayerInternalApi
public object DesktopDisplayAwake {
    private val hold = CountedHold(GRACE) { holdDisplay() }

    /** One caller more that needs the display when [held], or one less. Any thread may call it, and nothing blocks. */
    public fun setHeld(held: Boolean): Unit = hold.setHeld(held)
}

/** How long the display stays held after the last caller let go, so a seek does not start a new process each time. */
private val GRACE = 2.seconds

/** Holds what [start] answers while at least one caller wants it, and for [grace] longer. [start] runs on a thread of its own. */
internal class CountedHold(private val grace: Duration, private val start: () -> AutoCloseable?) {
    private val worker = ScheduledThreadPoolExecutor(1) { task -> Thread(task, "kiteplayer-display").also { it.isDaemon = true } }.also {
        it.setKeepAliveTime(5, TimeUnit.SECONDS)
        it.allowCoreThreadTimeOut(true)
    }

    // Both belong to the worker's one thread.
    private var callers = 0
    private var held: AutoCloseable? = null

    fun setHeld(wanted: Boolean) {
        worker.execute {
            callers += if (wanted) 1 else -1
            if (callers == 1 && wanted && held == null) held = runCatching(start).getOrNull()
            if (callers == 0) worker.schedule(::letGo, grace.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        }
    }

    private fun letGo() {
        if (callers > 0) return
        val ended = held ?: return
        held = null
        runCatching { ended.close() }
    }
}

/** Asks this system to keep the display on until the answer is closed, or answers null where nothing takes the request. */
private fun holdDisplay(): AutoCloseable? {
    val command = displayCommand(System.getProperty("os.name").orEmpty(), System.getenv("SystemRoot"), ProcessHandle.current().pid())
    return if (command != null) CommandHold(command) else DBusSessionBus.connect()?.let { holdOverDBus(it, DBusSessionBus.userNumber()) }
}

/** The program that keeps the display of [system] on while it runs, or null for a system that has none. */
internal fun displayCommand(system: String, windowsFolder: String?, process: Long): List<String>? = when {
    system.startsWith("Mac") -> listOf("/usr/bin/caffeinate", "-d", "-w", process.toString())
    system.startsWith("Windows") -> listOf(
        "${windowsFolder ?: "C:\\Windows"}\\System32\\WindowsPowerShell\\v1.0\\powershell.exe",
        "-NoProfile", "-NonInteractive", "-Command", KEEP_WINDOWS_AWAKE,
    )
    else -> null
}

/**
 * Asks for the display and the system, 0x80000003, and waits for the end of its input, which comes with the end of this
 * process too. It holds no double quote, because Windows splits a command line at them.
 */
private const val KEEP_WINDOWS_AWAKE =
    "\$q=[char]34; " +
        "\$k=Add-Type -PassThru -Namespace KitePlayer -Name Display -MemberDefinition " +
        "('[DllImport('+\$q+'kernel32.dll'+\$q+')] public static extern uint SetThreadExecutionState(uint flags);'); " +
        "[void]\$k::SetThreadExecutionState([uint32]2147483651); " +
        "[void][Console]::In.ReadLine()"

/** Runs [command] until this is closed. */
internal class CommandHold(command: List<String>) : AutoCloseable {
    internal val process: Process = ProcessBuilder(command)
        .redirectErrorStream(true)
        .redirectOutput(File(if (File.separatorChar == '\\') "NUL" else "/dev/null"))
        .start()

    override fun close() {
        runCatching { process.outputStream.close() }
        process.destroy()
    }
}

/**
 * Asks the screen saver of the session behind [channel], or else its portal, to stay away. The request lives as long as the
 * connection. Answers null, with [channel] closed, when neither takes it.
 */
internal fun holdOverDBus(channel: ByteChannel, user: Int): AutoCloseable? {
    var serial = 0
    fun call(name: String, path: String, face: String, member: String, vararg body: Any): DBusMessage {
        val own = ++serial
        val message = DBusMessage(DBusMessage.CALL, own, path = path, face = face, member = member, destination = name, body = body.toList())
        DBusWire.write(channel, DBusWire.encode(message))
        while (true) {
            val answer = DBusWire.read(channel)
            if (answer.replySerial == own) return answer
        }
    }
    try {
        DBusSessionBus.authenticate(channel, user)
        val _ = call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "Hello")
        val saver = call(SCREEN_SAVER, "/org/freedesktop/ScreenSaver", SCREEN_SAVER, "Inhibit", "KitePlayer", WHY)
        if (saver.type == DBusMessage.RETURN) return AutoCloseable(channel::close)
        val portal = call(
            "org.freedesktop.portal.Desktop",
            "/org/freedesktop/portal/desktop",
            "org.freedesktop.portal.Inhibit",
            "Inhibit",
            "",
            IDLE,
            mapOf("reason" to WHY),
        )
        if (portal.type == DBusMessage.RETURN) return AutoCloseable(channel::close)
    } catch (_: IOException) {
        // The bus went away, or it is not one.
    }
    runCatching { channel.close() }
    return null
}

private const val SCREEN_SAVER = "org.freedesktop.ScreenSaver"
private const val WHY = "Playing a video"

/** The portal's flag for a session that counts as in use. */
private const val IDLE = 8
