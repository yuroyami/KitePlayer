package io.github.yuroyami.kiteplayer.srt

import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.TimeUnit

internal actual fun startProcess(command: List<String>): TestProcess {
    val process = ProcessBuilder(command)
        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start()
    return object : TestProcess {
        override fun stop() {
            process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
        }
    }
}

internal actual fun freeUdpPort(): Int = DatagramSocket(0, InetAddress.getLoopbackAddress()).use { it.localPort }

internal actual fun testMediaDirectory(): String =
    System.getenv("KITEPLAYER_TESTMEDIA") ?: error("KITEPLAYER_TESTMEDIA is not set: run scripts/testmedia.sh first")
