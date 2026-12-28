package io.github.yuroyami.kiteplayer.smb

import org.junit.AssumptionViolatedException
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * A private Samba server for one test: its own configuration, state and password database in a
 * temporary folder, on a free port of the loopback address. It serves [shareDir] as the share
 * `media`, read only and open to guests, and knows one user, the account the test runs as, with
 * [PASSWORD].
 *
 * [extra] adds lines to the global section, such as `server max protocol = SMB2_10` or
 * `server smb encrypt = required`, and may add shares behind it.
 */
internal class SambaServer(val shareDir: File, extra: List<String> = emptyList()) : AutoCloseable {
    val port: Int = ServerSocket(0).use { it.localPort }
    val user: String = System.getProperty("user.name")
    private val root: File = Files.createTempDirectory("kite-samba").toFile()
    private val config = File(root, "smb.conf")
    private val process: Process

    init {
        for (name in listOf("private", "lock", "state", "cache", "pid", "ncalrpc", "log")) File(root, name).mkdirs()
        config.writeText(
            buildString {
                appendLine("[global]")
                appendLine("  server role = standalone server")
                appendLine("  workgroup = WORKGROUP")
                appendLine("  smb ports = $port")
                appendLine("  bind interfaces only = yes")
                appendLine("  interfaces = lo")
                appendLine("  disable netbios = yes")
                appendLine("  private dir = ${File(root, "private")}")
                appendLine("  lock directory = ${File(root, "lock")}")
                appendLine("  state directory = ${File(root, "state")}")
                appendLine("  cache directory = ${File(root, "cache")}")
                appendLine("  pid directory = ${File(root, "pid")}")
                appendLine("  ncalrpc dir = ${File(root, "ncalrpc")}")
                appendLine("  log file = ${File(root, "log")}/%m.log")
                appendLine("  passdb backend = tdbsam:${File(root, "private/passdb.tdb")}")
                appendLine("  map to guest = Bad User")
                appendLine("  load printers = no")
                appendLine("  printing = bsd")
                appendLine("  printcap name = /dev/null")
                appendLine("  server min protocol = SMB2_10")
                extra.forEach { appendLine("  $it") }
                appendLine("[media]")
                appendLine("  path = ${shareDir.absolutePath}")
                appendLine("  read only = yes")
                appendLine("  guest ok = yes")
            },
        )
        // pdbedit, not smbpasswd: smbpasswd adds a user only when run as root, and CI runs as a user.
        val add = ProcessBuilder("pdbedit", "-s", config.absolutePath, "-a", "-t", "-u", user).redirectErrorStream(true).start()
        add.outputStream.use { it.write("$PASSWORD\n$PASSWORD\n".toByteArray()) }
        check(add.waitFor(30, TimeUnit.SECONDS) && add.exitValue() == 0) { "pdbedit failed: ${add.inputStream.readBytes().decodeToString()}" }
        // In a session of its own: smbd signals its whole process group as it stops, which would
        // otherwise be the test runner's.
        process = ProcessBuilder("setsid", "smbd", "-s", config.absolutePath, "-F", "--no-process-group", "--debug-stdout")
            .redirectErrorStream(true)
            .redirectOutput(File(root, "log/smbd.out"))
            .start()
        val deadline = System.nanoTime() + 15_000_000_000L
        while (true) {
            val up = runCatching { Socket("127.0.0.1", port).close() }.isSuccess
            if (up) break
            check(process.isAlive) { "smbd stopped: ${File(root, "log/smbd.out").readText()}" }
            check(System.nanoTime() < deadline) { "smbd did not listen on $port" }
            Thread.sleep(100)
        }
    }

    fun address(path: String, user: String? = this.user, password: String = PASSWORD): String {
        val credentials = if (user == null) "" else "${encode(user)}:${encode(password)}@"
        return "smb://${credentials}127.0.0.1:$port/media/$path"
    }

    override fun close() {
        process.destroy()
        if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
        root.deleteRecursively()
    }

    private fun encode(text: String): String = java.net.URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

    companion object {
        const val PASSWORD: String = "kite-p@ss:w/rd"

        /** True when smbd and pdbedit are installed. */
        val available: Boolean by lazy {
            listOf("smbd", "pdbedit").all { name ->
                (System.getenv("PATH") ?: "").split(File.pathSeparator).any { File(it, name).canExecute() } ||
                    File("/usr/sbin/$name").canExecute()
            }
        }

        /**
         * Skips the test where there is no smbd, so the report counts it as skipped (#1159), unless
         * `KITEPLAYER_REQUIRE_SAMBA` is 1, as in CI's Linux job, where a missing smbd fails them.
         */
        fun requireHere(suite: String) {
            if (available) return
            check(System.getenv("KITEPLAYER_REQUIRE_SAMBA") != "1") { "$suite: KITEPLAYER_REQUIRE_SAMBA is set and there is no smbd" }
            throw AssumptionViolatedException("$suite: no smbd on this machine. Install samba to run it")
        }
    }
}
