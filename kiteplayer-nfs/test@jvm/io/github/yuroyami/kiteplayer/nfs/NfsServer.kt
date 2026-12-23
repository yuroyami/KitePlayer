package io.github.yuroyami.kiteplayer.nfs

import org.junit.AssumptionViolatedException
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * A private NFS-Ganesha server on the loopback address, shared by every test of this JVM (#1011).
 * It serves two read-only NFS version 3 exports on free ports and registers them with the port
 * mapper on port 111, starting `rpcbind` first when nothing listens there:
 *
 * - [mediaDir], open to requests from any port, as the `insecure` option of a Linux export allows;
 * - [secureDir], which holds [SECURE_FILE] and takes requests only from ports under 1024, as a
 *   Linux export does by default.
 *
 * Ganesha's VFS layer needs root, so on an account that is not root the server and `rpcbind` start
 * through `sudo -n`, as on a CI runner.
 */
internal class NfsServer private constructor(val mediaDir: File) : AutoCloseable {
    val nfsPort: Int = freePort()
    val mountPort: Int = freePort()
    private val root: File = Files.createTempDirectory("kite-nfs").toFile().also { it.setReadable(true, false); it.setExecutable(true, false) }
    val secureDir: File = File(root, "secure").also { it.mkdirs() }
    private val log = File(root, "ganesha.log")
    private val pidFile = File(root, "ganesha.pid")
    private val ganesha: Process
    private val rpcbind: Process?

    init {
        File(secureDir, SECURE_FILE).writeBytes(ByteArray(65_536) { it.toByte() })
        val config = File(root, "ganesha.conf")
        config.writeText(
            """
            NFS_CORE_PARAM {
              Protocols = 3;
              NFS_Port = $nfsPort;
              MNT_Port = $mountPort;
              Enable_NLM = false;
              Enable_RQUOTA = false;
            }
            NFSV4 { Graceless = true; }
            LOG { Default_Log_Level = EVENT; }
            ${export(1, mediaDir.canonicalPath, privilegedPort = false)}
            ${export(2, secureDir.canonicalPath, privilegedPort = true)}
            """.trimIndent(),
        )
        rpcbind = if (listening(111)) null else start(listOf("rpcbind", "-f", "-w"), File(root, "rpcbind.out")).also { process ->
            waitUntil("rpcbind did not listen on port 111") { listening(111) || !process.isAlive }
            check(process.isAlive) { "rpcbind stopped: ${File(root, "rpcbind.out").readText()}" }
        }
        // In a session of its own, so no signal it sends its group reaches the test runner.
        ganesha = start(
            listOf("setsid", "ganesha.nfsd", "-F", "-f", config.path, "-L", log.path, "-p", pidFile.path),
            File(root, "ganesha.out"),
        )
        waitUntil("Ganesha did not start") {
            check(ganesha.isAlive) { "Ganesha stopped: ${runCatching { log.readText() }.getOrDefault("")}" }
            runCatching { "NFS SERVER INITIALIZED" in log.readText() }.getOrDefault(false)
        }
    }

    /** An `nfs://` address for [name] in [mediaDir], through the port mapper unless [direct]. */
    fun address(name: String, direct: Boolean = false): String =
        if (direct) "nfs://127.0.0.1:$nfsPort${mediaDir.canonicalPath}/$name?mountport=$mountPort" else "nfs://127.0.0.1${mediaDir.canonicalPath}/$name"

    /** The address of [SECURE_FILE] in the export that takes only privileged ports. */
    fun secureAddress(): String = "nfs://127.0.0.1${secureDir.canonicalPath}/$SECURE_FILE"

    override fun close() {
        val pid = runCatching { pidFile.readText().trim() }.getOrNull()
        if (pid != null) run(listOf("kill", pid))
        if (!ganesha.waitFor(10, TimeUnit.SECONDS)) ganesha.destroyForcibly()
        rpcbind?.let { process ->
            run(listOf("pkill", "-x", "rpcbind"))
            process.waitFor(5, TimeUnit.SECONDS)
        }
        run(listOf("rm", "-rf", root.path))
    }

    private fun export(id: Int, path: String, privilegedPort: Boolean): String =
        """
        EXPORT {
          Export_Id = $id;
          Path = $path;
          Pseudo = $path;
          Protocols = 3;
          Access_Type = RO;
          Squash = No_Root_Squash;
          SecType = sys;
          PrivilegedPort = $privilegedPort;
          FSAL { Name = VFS; }
        }
        """.trimIndent()

    companion object {
        const val SECURE_FILE: String = "secure.bin"

        private val isRoot: Boolean by lazy {
            runCatching { ProcessBuilder("id", "-u").start().inputStream.readBytes().decodeToString().trim() == "0" }.getOrDefault(false)
        }

        private val prefix: List<String> get() = if (isRoot) emptyList() else listOf("sudo", "-n")

        /** True when Ganesha and rpcbind are installed and this account may run them as root. */
        val available: Boolean by lazy {
            val installed = listOf("ganesha.nfsd", "rpcbind").all { name ->
                (System.getenv("PATH") ?: "").split(File.pathSeparator).any { File(it, name).canExecute() } ||
                    listOf("/usr/bin", "/usr/sbin", "/sbin").any { File(it, name).canExecute() }
            }
            installed && (isRoot || runCatching { ProcessBuilder("sudo", "-n", "true").start().waitFor() == 0 }.getOrDefault(false))
        }

        /** The one server of this JVM, started on first use and stopped as the JVM exits. */
        val shared: NfsServer by lazy {
            val dir = File(System.getenv("KITEPLAYER_TESTMEDIA") ?: "../testmedia").canonicalFile
            NfsServer(dir).also { server -> Runtime.getRuntime().addShutdownHook(Thread { server.close() }) }
        }

        /**
         * Skips the test where there is no Ganesha, so the report counts it as skipped (#1159), unless
         * `KITEPLAYER_REQUIRE_NFS` is 1, as in CI's Linux job, where a missing server fails them.
         */
        fun requireHere(suite: String) {
            if (available) return
            check(System.getenv("KITEPLAYER_REQUIRE_NFS") != "1") { "$suite: KITEPLAYER_REQUIRE_NFS is set and Ganesha cannot run" }
            throw AssumptionViolatedException("$suite: no NFS-Ganesha that this account can run. Install nfs-ganesha-vfs to run it")
        }

        private fun start(command: List<String>, output: File): Process =
            ProcessBuilder(prefix + command).redirectErrorStream(true).redirectOutput(output).start()

        private fun run(command: List<String>) {
            runCatching { ProcessBuilder(prefix + command).redirectErrorStream(true).start().waitFor(10, TimeUnit.SECONDS) }
        }

        private fun freePort(): Int = ServerSocket(0).use { it.localPort }

        private fun listening(port: Int): Boolean =
            runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) } }.isSuccess

        private fun waitUntil(failure: String, condition: () -> Boolean) {
            val deadline = System.nanoTime() + 30_000_000_000L
            while (!condition()) {
                check(System.nanoTime() < deadline) { failure }
                Thread.sleep(100)
            }
        }
    }
}
